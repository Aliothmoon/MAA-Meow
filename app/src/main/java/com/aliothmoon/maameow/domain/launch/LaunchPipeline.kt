package com.aliothmoon.maameow.domain.launch

import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.OrchestrationStore
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.models.RunMode
import com.aliothmoon.maameow.domain.orchestration.OrchestrationRunner
import com.aliothmoon.maameow.domain.service.DeviceShutdown
import com.aliothmoon.maameow.domain.service.MaaCompositionService
import com.aliothmoon.maameow.domain.service.MaaNotificationCenter
import com.aliothmoon.maameow.domain.service.RunLaunchSource
import com.aliothmoon.maameow.domain.service.ScreenPowerController
import com.aliothmoon.maameow.domain.service.ScreenSaverController
import com.aliothmoon.maameow.domain.service.TaskEndRegistry
import com.aliothmoon.maameow.domain.service.UnlockAttempt
import com.aliothmoon.maameow.domain.service.WakeUnlockEngine
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.domain.usecase.TaskStartContext
import com.aliothmoon.maameow.domain.usecase.TaskStartMode
import com.aliothmoon.maameow.schedule.data.ScheduleStrategyRepository
import com.aliothmoon.maameow.schedule.model.ExecutionResult
import com.aliothmoon.maameow.schedule.service.ScheduleTriggerLogger
import com.aliothmoon.maameow.utils.i18n.UiText
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 统一自动化启动管线（定时 + 外部 Intent）
 * Job 挂在 [scope]（进程级），Service 可 join 返回的 Job
 */
class LaunchPipeline(
    private val scope: CoroutineScope,
    private val mutex: LaunchMutex,
    private val appSettingsManager: AppSettingsManager,
    private val wakeUnlockEngine: WakeUnlockEngine,
    private val waker: ScheduleWaker,
    private val chainState: TaskChainState,
    private val compositionService: MaaCompositionService,
    private val triggerLogger: ScheduleTriggerLogger,
    private val scheduleRepository: ScheduleStrategyRepository,
    private val startTaskChain: StartTaskChainUseCase,
    private val orchestrationStore: OrchestrationStore,
    private val orchestrationRunner: OrchestrationRunner,
    private val countdownUI: CountdownUI,
    private val screenSaver: ScreenSaverController,
    private val screenPower: ScreenPowerController,
    private val taskEndRegistry: TaskEndRegistry,
    private val deviceShutdown: DeviceShutdown,
    private val notificationCenter: MaaNotificationCenter,
    private val keyguardLocked: () -> Boolean,
    private val screenInteractive: () -> Boolean,
    /** 提权后端用不了的原因，null = 已连上；会申请授权、等连接 */
    private val remoteAccessBlocker: suspend () -> BackendBlock?,
    /** 主屏可见任务的包名，焦点任务在前；判不出为 null */
    private val foregroundPackages: suspend () -> List<String>?,
    private val appLabel: (String) -> String,
    /** 参数为关服务前是否锁屏休眠 */
    private val terminateApp: suspend (sleep: Boolean) -> Unit,
) {
    private val _session = MutableStateFlow<LaunchSession>(LaunchSession.Idle)
    val session: StateFlow<LaunchSession> = _session.asStateFlow()

    private val executeLock = Any()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val activeRequestId = AtomicReference<String?>(null)
    private val lastCompletedRequestId = AtomicReference<String?>(null)
    private val cancelRequested = AtomicBoolean(false)
    private val startNowRequested = AtomicBoolean(false)

    fun execute(request: LaunchRequest): Job {
        synchronized(executeLock) {
            // 同 requestId 幂等（check + launch 同一把锁，缩小竞窗）
            val inflight = _session.value

            if (inflight is LaunchSession.InFlight && inflight.request.requestId == request.requestId) {
                Timber.i("LaunchPipeline: idempotent skip in-flight %s", request.requestId)
                return jobs[request.requestId] ?: scope.launch { }
            }
            if (lastCompletedRequestId.get() == request.requestId) {
                Timber.i("LaunchPipeline: idempotent skip completed %s", request.requestId)
                return scope.launch { }
            }
            val existing = jobs[request.requestId]
            if (existing != null && existing.isActive) {
                Timber.i("LaunchPipeline: idempotent skip active job %s", request.requestId)
                return existing
            }

            val job = scope.launch {
                runPipeline(request)
            }
            jobs[request.requestId] = job
            job.invokeOnCompletion { jobs.remove(request.requestId, job) }
            return job
        }
    }

    fun submit(event: LaunchUserEvent) {
        when (event) {
            LaunchUserEvent.Cancel -> cancelRequested.set(true)
            LaunchUserEvent.StartNow -> startNowRequested.set(true)
        }
    }

    /** 通知按钮用：留在通知栏的旧按钮不能误伤下一轮 */
    fun submit(event: LaunchUserEvent, requestId: String) {
        if (activeRequestId.get() != requestId) {
            Timber.i("LaunchPipeline: stale %s for %s", event, requestId)
            return
        }
        submit(event)
    }

    private suspend fun runPipeline(request: LaunchRequest) {
        cancelRequested.set(false)
        startNowRequested.set(false)

        if (!mutex.tryAcquire(request.requestId)) {
            if (request.forceStart) {
                // 后端用不了还抢占，只会把别人停了、自己也起不来
                remoteAccessBlocker()?.let {
                    finishWithoutHold(request, ExecutionResult.FAILED_START, it.reason)
                    return
                }
                // 命中黑名单也别抢占在途的
                if (isBackgroundSchedule(request) && !deviceIdle()) {
                    blacklistHit()?.let {
                        finishWithoutHold(request, ExecutionResult.SKIPPED_BLACKLIST, it)
                        return
                    }
                }
                preemptInFlight(request)
                mutex.forceAcquire(request.requestId)
            } else {
                finishWithoutHold(
                    request,
                    ExecutionResult.SKIPPED_BUSY,
                    uiTextOf(R.string.schedule_log_skipped_busy),
                )
                return
            }
        }

        activeRequestId.set(request.requestId)
        var terminalResult: ExecutionResult? = null
        var terminalMessage: UiText? = null
        var presentation = LaunchPresentation.DIALOG
        // finally 要用，声明在 try 外
        val outcome = RunOutcome()
        val log = triggerLogger.open(
            strategyId = request.strategyId,
            strategyName = request.displayName,
            scheduledTimeMs = request.scheduledTimeMs,
            runMode = appSettingsManager.runMode.value.name,
            triggerSource = request.trigger?.source,
        )

        try {
            setPhase(request, LaunchSession.Phase.DevicePrep, presentation)
            log.append(uiTextOf(R.string.schedule_log_received, request.displayName))
            val trigger = request.trigger
            if (trigger != null && trigger.source.byDaemon) {
                log.append(uiTextOf(R.string.schedule_log_woken_by_daemon, trigger.delayMs / 1000L))
            }

            val state = compositionService.state.value
            val busy = state == MaaExecutionState.RUNNING
                    || state == MaaExecutionState.STARTING
                    || state == MaaExecutionState.STOPPING
            if (busy && !request.forceStart) {
                terminalResult = ExecutionResult.SKIPPED_BUSY
                terminalMessage = uiTextOf(R.string.schedule_log_task_running_busy)
                return
            }

            // 解锁、拉起界面、跑任务都靠提权进程，后端没起来就别往下走，否则会被报成锁屏或拉起失败
            // 强制启动也得先查，免得把在跑的停了、自己又起不来
            log.append(uiTextOf(R.string.schedule_log_backend_connecting))
            remoteAccessBlocker()?.let { block ->
                block.detail?.let { log.append(uiTextOf(R.string.schedule_log_backend_connect_cause, it)) }
                terminalResult = ExecutionResult.FAILED_START
                terminalMessage = block.reason
                return
            }

            // 须在唤醒前采样；解锁失败时也要报这一刻的状态
            val beforeWake = screenSnapshot()
            outcome.tookOverIdleDevice = deviceIdle(beforeWake)
            val isForeground = appSettingsManager.runMode.value == RunMode.FOREGROUND
            val inUseSchedule = isBackgroundSchedule(request) && !outcome.tookOverIdleDevice

            // 先于强制启动的接管，命中就别把在跑的停了
            if (inUseSchedule) {
                blacklistHit(log)?.let {
                    terminalResult = ExecutionResult.SKIPPED_BLACKLIST
                    terminalMessage = it
                    return
                }
            }

            if (busy) {
                log.append(uiTextOf(R.string.schedule_log_force_stop_running))
                takeOverFromPreviousRun()
                compositionService.stop(MaaCompositionService.StopOrigin.PREEMPTED)
                compositionService.stopVirtualDisplay()
            }

            val isOrchestration = request.orchestrationId.isNotEmpty()
            val enabled: List<com.aliothmoon.maameow.data.model.TaskChainNode>
            var profileRunDurationLimit: Int? = null
            if (isOrchestration) {
                // 编排会自行逐档切配置；先确认配置加载完并且目标还存在、不是空编排
                log.append(uiTextOf(R.string.schedule_log_wait_orchestration))
                chainState.isLoaded.first { it }
                orchestrationStore.isLoaded.first { it }
                val orchestration = orchestrationStore.orchestrations.value
                    .firstOrNull { it.id == request.orchestrationId }
                if (orchestration == null) {
                    terminalResult = ExecutionResult.FAILED_VALIDATION
                    terminalMessage = uiTextOf(R.string.schedule_log_orchestration_missing)
                    return
                }
                if (orchestration.steps.isEmpty()) {
                    terminalResult = ExecutionResult.FAILED_VALIDATION
                    terminalMessage = uiTextOf(R.string.schedule_log_orchestration_empty)
                    return
                }
                enabled = emptyList()
            } else {
                log.append(uiTextOf(R.string.schedule_log_wait_profile))
                chainState.isLoaded.first { it }
                if (chainState.profileId.value != request.profileId) {
                    // 目标配置可能已删，取不到名字退回 ID
                    val profileName = chainState.profiles.value
                        .find { it.id == request.profileId }?.name ?: request.profileId
                    log.append(uiTextOf(R.string.schedule_log_switch_profile, profileName))
                    chainState.switchProfile(request.profileId)
                }
                if (chainState.profileId.value != request.profileId) {
                    terminalResult = ExecutionResult.FAILED_VALIDATION
                    terminalMessage = uiTextOf(R.string.schedule_log_profile_missing)
                    return
                }
                enabled = chainState.chain.value.filter { it.enabled }
                // 与链同时取，倒计时期间切换配置不串
                profileRunDurationLimit = chainState.activeRunDurationLimitMinutes
                if (enabled.isEmpty()) {
                    terminalResult = ExecutionResult.FAILED_VALIDATION
                    terminalMessage = uiTextOf(R.string.schedule_log_empty_chain)
                    return
                }
            }

            // 前台无倒计时；后台 Dialog 倒计时，控制层需用户曾手动启动
            // 静默只在用手机时：待机没人碰屏幕，要靠拉起的界面保持常亮
            presentation = when {
                isForeground -> LaunchPresentation.NONE
                inUseSchedule && request.silentStartWhenInUse -> LaunchPresentation.NOTIFICATION
                else -> LaunchPresentation.DIALOG
            }
            outcome.backgroundRun = !isForeground
            val needsActivityLaunch = request.source == LaunchSource.Schedule
                    && presentation == LaunchPresentation.DIALOG
            if (presentation == LaunchPresentation.NOTIFICATION) {
                log.append(uiTextOf(R.string.schedule_log_silent_start))
            }

            var runUnlock: UnlockAttempt? = null
            if (request.source == LaunchSource.Schedule) {
                val wake = waker.wake(request, launchUi = needsActivityLaunch, before = beforeWake, log = log)
                outcome.unlock = wake.failed
                runUnlock = wake.failed ?: (wake as? WakeStep.Ready)?.unlocked
                when (wake) {
                    is WakeStep.Ready -> Unit
                    is WakeStep.Locked -> {
                        terminalResult = ExecutionResult.SKIPPED_LOCKED
                        terminalMessage = wake.message
                        return
                    }

                    is WakeStep.UiLaunchFailed -> {
                        terminalResult = ExecutionResult.FAILED_UI_LAUNCH
                        terminalMessage = uiTextOf(R.string.schedule_log_ui_launch_failed)
                        return
                    }

                    is WakeStep.IpcFailed -> {
                        terminalResult = ExecutionResult.FAILED_START
                        terminalMessage = uiTextOf(R.string.schedule_log_backend_ipc_failed)
                        return
                    }
                }
            }

            // 后台 + 待机才盖；用户已开的熄屏挂机不收走，好连跑多轮
            var screenOffPending = false
            if (request.autoScreenSaver && outcome.backgroundRun && outcome.tookOverIdleDevice) {
                when {
                    screenSaver.isShowing() -> log.append(uiTextOf(R.string.schedule_log_screen_saver_kept))
                    screenPower.poweredOff != null -> log.append(uiTextOf(R.string.schedule_log_screen_off_kept))
                    // 倒计时后再关，期间还能取消或立即开始
                    request.hardwareScreenOff -> screenOffPending = true
                    else -> {
                        outcome.screenSaverEngaged = screenSaver.show()
                        log.append(
                            if (outcome.screenSaverEngaged) {
                                uiTextOf(R.string.schedule_log_screen_saver_on)
                            } else {
                                uiTextOf(R.string.schedule_log_screen_saver_failed)
                            },
                        )
                    }
                }
            }

            if (!isForeground) {
                log.append(
                    uiTextOf(R.string.schedule_log_countdown_start, request.countdownSeconds),
                )
                val startNow = countdownUI.await(
                    request = request,
                    onTick = { remaining ->
                        setPhase(request, LaunchSession.Phase.Counting(remaining), presentation)
                    },
                    shouldAbort = {
                        cancelRequested.get() || startNowRequested.get()
                                || activeRequestId.get() != request.requestId
                    },
                )

                if (cancelRequested.get() && !startNowRequested.get()) {
                    terminalResult = ExecutionResult.CANCELLED
                    terminalMessage = uiTextOf(R.string.schedule_log_user_cancelled)
                    return
                }
                if (startNow || startNowRequested.get()) {
                    log.append(uiTextOf(R.string.schedule_log_start_now))
                } else {
                    log.append(uiTextOf(R.string.schedule_log_countdown_done))
                    // 倒计时里可能切进了名单内的应用；点了立即开始、已不在用就不拦
                    if (inUseSchedule && !deviceIdle()) {
                        blacklistHit(log)?.let {
                            terminalResult = ExecutionResult.SKIPPED_BLACKLIST
                            terminalMessage = it
                            return
                        }
                    }
                }
            }

            // 只关不恢复，同手动熄屏挂机；倒计时里已休眠就不关
            if (screenOffPending && screenInteractive()) {
                log.append(
                    if (screenPower.powerOff(ScreenPowerController.Origin.SCHEDULE)) {
                        uiTextOf(R.string.schedule_log_hardware_screen_off_sent)
                    } else {
                        uiTextOf(R.string.schedule_log_hardware_screen_off_failed)
                    },
                )
            }

            setPhase(request, LaunchSession.Phase.Preparing, presentation)
            setPhase(request, LaunchSession.Phase.Starting, presentation)
            if (isOrchestration) {
                val orchestration = orchestrationStore.orchestrations.value
                    .firstOrNull { it.id == request.orchestrationId }
                log.append(
                    uiTextOf(
                        R.string.schedule_log_starting_orchestration,
                        orchestration?.name ?: request.displayName,
                        orchestration?.steps?.size ?: 0,
                    ),
                )
            } else {
                log.append(uiTextOf(R.string.schedule_log_starting_tasks, enabled.size))
            }

            val launchSource = when (request.source) {
                LaunchSource.Schedule -> RunLaunchSource.SCHEDULE
                LaunchSource.External -> RunLaunchSource.EXTERNAL
            }
            val coldWake = if (request.source == LaunchSource.Schedule) !beforeWake.screenOn else null
            if (isOrchestration) {
                // 外层保持：编排内部每档结束都会先被 runner 的保持挡住，真正收尾在本轮 finalize 之后统一触发
                taskEndRegistry.beginOrchestrationHold()
                outcome.orchestrationHold = true
                val summary = orchestrationRunner.runScheduled(
                    orchestrationId = request.orchestrationId,
                    startContext = TaskStartContext(
                        mode = TaskStartMode.SCHEDULED,
                        profileId = "",
                        launchSource = launchSource,
                        coldWake = coldWake,
                        trigger = request.trigger?.copy(unlock = runUnlock),
                    ),
                    scheduleLabel = request.displayName,
                )
                if (summary == null) {
                    terminalResult = ExecutionResult.FAILED_VALIDATION
                    terminalMessage = uiTextOf(R.string.schedule_log_orchestration_missing)
                    log.append(uiTextOf(R.string.schedule_log_start_failed, terminalMessage))
                } else {
                    log.append(
                        uiTextOf(
                            R.string.schedule_log_orchestration_summary,
                            summary.completed,
                            summary.skipped,
                            summary.failed,
                        ),
                    )
                    if (summary.startedAny) {
                        // 多档编排：只要至少一档成功启动，整体就算已启动，任务结束动作在整条编排完成后执行
                        terminalResult = ExecutionResult.STARTED
                        terminalMessage = null
                    } else {
                        terminalResult = summary.lastStartFailure ?: ExecutionResult.FAILED_START
                        terminalMessage = uiTextOf(
                            R.string.schedule_log_orchestration_no_start,
                            summary.skipped,
                            summary.failed,
                        )
                        log.append(uiTextOf(R.string.schedule_log_start_failed, terminalMessage))
                    }
                }
            } else when (
                val result = startTaskChain(
                    chain = enabled,
                    profileRunDurationLimitMinutes = profileRunDurationLimit,
                    context = TaskStartContext(
                        mode = TaskStartMode.SCHEDULED,
                        profileId = request.profileId,
                        launchSource = launchSource,
                        coldWake = coldWake,
                        trigger = request.trigger?.copy(unlock = runUnlock),
                    ),
                    scheduleLabel = request.displayName,
                )
            ) {
                StartTaskChainUseCase.Result.Success -> {
                    terminalResult = ExecutionResult.STARTED
                    terminalMessage = null
                    log.append(uiTextOf(R.string.schedule_log_start_success))
                }

                is StartTaskChainUseCase.Result.SuccessWithoutCore -> {
                    terminalResult = ExecutionResult.STARTED
                    terminalMessage = null
                    log.append(uiTextOf(R.string.schedule_log_side_task_only))
                    // 旁路结果只有定时触发日志能持久保存
                    result.message?.let { log.append(it) }
                }

                is StartTaskChainUseCase.Result.Failed -> {
                    outcome.startFailureNotified = result.startFailureNotified
                    terminalResult = result.executionResult
                    terminalMessage = result.message
                    log.append(uiTextOf(R.string.schedule_log_start_failed, result.message))
                }
            }
        } catch (e: CancellationException) {
            terminalResult = ExecutionResult.CANCELLED
            terminalMessage = uiTextOf(R.string.schedule_log_cancelled_preempt)
            throw e
        } catch (e: Exception) {
            Timber.e(e, "LaunchPipeline failed")
            terminalResult = ExecutionResult.FAILED_START
            terminalMessage = uiTextOf(
                R.string.schedule_log_exception,
                e.message ?: e.javaClass.simpleName,
            )
        } finally {
            withContext(NonCancellable) {
                finalizePipeline(request, log, terminalResult, terminalMessage, outcome)
            }
        }
    }

    private suspend fun finalizePipeline(
        request: LaunchRequest,
        log: ScheduleTriggerLogger.Session,
        terminalResult: ExecutionResult?,
        terminalMessage: UiText?,
        outcome: RunOutcome,
    ) {
        val result = terminalResult ?: ExecutionResult.CANCELLED
        val skipSleep = request.skipAutoSleepIfAwake && !outcome.tookOverIdleDevice
        // 用户熄屏挂机还在就别 lockAndSleep，否则拆掉后面几轮
        val userSaverHang = screenSaver.isShowing() && !outcome.screenSaverEngaged
                || screenPower.poweredOff == ScreenPowerController.Origin.MANUAL
        val autoSleep = request.autoSleepAfterTask && !skipSleep && !userSaverHang
        try {
            if (result == ExecutionResult.STARTED && request.autoSleepAfterTask && skipSleep) {
                log.append(uiTextOf(R.string.schedule_log_auto_sleep_skipped_awake))
            } else if (result == ExecutionResult.STARTED && request.autoSleepAfterTask && userSaverHang) {
                log.append(uiTextOf(R.string.schedule_log_auto_sleep_skipped_screensaver))
            }
            log.end(result, terminalMessage, outcome.unlock)
            if (request.strategyId.isNotEmpty()) {
                scheduleRepository.recordExecutionResult(
                    strategyId = request.strategyId,
                    result = result,
                    message = triggerLogger.resolveMessage(terminalMessage),
                )
            }
            if (result != ExecutionResult.STARTED && result != ExecutionResult.CANCELLED) {
                notificationCenter.notifyLaunchNotStarted(
                    request.displayName, result, terminalMessage,
                    replacesStartFailure = outcome.startFailureNotified,
                )
            }
        } finally {
            lastCompletedRequestId.set(request.requestId)
            activeRequestId.compareAndSet(request.requestId, null)
            mutex.release(request.requestId)
            _session.update { cur ->
                if (cur is LaunchSession.InFlight
                    && cur.request.requestId == request.requestId
                ) {
                    LaunchSession.Idle
                } else {
                    cur
                }
            }
            // 全局关游戏由 TaskEndRegistry 处理，这里不重复
            val closeGame = outcome.backgroundRun
                    && request.closeGameAfterTask
                    && !appSettingsManager.closeAppOnTaskEnd.value
            val screenSaverEngaged = outcome.screenSaverEngaged
            val exitApp = request.exitAppAfterTask
            // Core 未起时 armOnce 看到 IDLE 会当场补跑，不能整段跳过，否则息屏锁屏不执行
            if (result != ExecutionResult.STARTED) {
                if (screenSaverEngaged) screenSaver.hide()
            } else if (closeGame || autoSleep || screenSaverEngaged || exitApp) {
                taskEndRegistry.armOnce { reason ->
                    onTaskEnd(reason, closeGame, autoSleep, screenSaverEngaged, exitApp)
                }
            }
            // 必须最后释放：让整条编排只补发一次结束事件，且此次收尾动作已登记
            if (outcome.orchestrationHold) {
                outcome.orchestrationHold = false
                taskEndRegistry.endOrchestrationHold()
            }
        }
    }

    private suspend fun preemptInFlight(incoming: LaunchRequest) {
        val held = mutex.current
        if (held != null) {
            val oldJob = jobs[held.requestId]
            oldJob?.cancel(CancellationException("preempted by ${incoming.requestId}"))
            withTimeoutOrNull(PREEMPT_JOIN_TIMEOUT_MS) {
                oldJob?.join()
            } ?: Timber.w(
                "LaunchPipeline: preempt join timed out for %s",
                held.requestId,
            )
        }
        takeOverFromPreviousRun()
        compositionService.stop(MaaCompositionService.StopOrigin.PREEMPTED)
        compositionService.stopVirtualDisplay()
        mutex.releaseAny()
        Timber.i("LaunchPipeline: force preempt for %s", incoming.requestId)
    }

    private fun isBackgroundSchedule(request: LaunchRequest): Boolean =
        request.source == LaunchSource.Schedule
                && appSettingsManager.runMode.value != RunMode.FOREGROUND

    private fun screenSnapshot() = WakeSnapshot(screenOn = screenInteractive(), keyguardLocked = keyguardLocked())

    /** 熄屏、锁屏或被熄屏挂机关着屏；无锁屏时熄屏不上锁，两者都看 */
    private fun deviceIdle(screen: WakeSnapshot = screenSnapshot()): Boolean =
        !screen.screenOn || screen.keyguardLocked || screenPower.poweredOff != null

    /** 主屏任一可见应用在名单里就返回跳过原因；[log] 记下探到的包名，判不出也记一笔后放行 */
    private suspend fun blacklistHit(log: ScheduleTriggerLogger.Session? = null): UiText? {
        val blacklist = appSettingsManager.scheduleAppBlacklist.value
        if (blacklist.isEmpty()) return null
        val packages = try {
            foregroundPackages()
        } catch (e: TimeoutCancellationException) {
            // 探测超时不是被抢占，按判不出处理
            Timber.w(e, "LaunchPipeline: foreground probe timed out")
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "LaunchPipeline: foreground probe failed")
            null
        }
        if (packages.isNullOrEmpty()) {
            log?.append(uiTextOf(R.string.schedule_log_blacklist_unknown))
            return null
        }
        log?.append(uiTextOf(R.string.schedule_log_foreground_apps, packages.joinToString(", ")))
        val hit = packages.firstOrNull { it in blacklist } ?: return null
        return uiTextOf(R.string.schedule_log_blacklist_hit, appLabel(hit))
    }

    /** 抢占前撤掉上一轮收尾与屏保，避免 stop 边沿触发旧 autoSleep */
    private suspend fun takeOverFromPreviousRun() {
        taskEndRegistry.disarmOnce()
        screenSaver.hide()
    }

    /** mutex 未拿到时的旁路结果，独立 writeClosed */
    private suspend fun finishWithoutHold(
        request: LaunchRequest,
        result: ExecutionResult,
        message: UiText,
    ) {
        withContext(NonCancellable) {
            triggerLogger.writeClosed(
                strategyId = request.strategyId,
                strategyName = request.displayName,
                scheduledTimeMs = request.scheduledTimeMs,
                result = result,
                message = message,
                runMode = appSettingsManager.runMode.value.name,
                triggerSource = request.trigger?.source,
            )
            if (request.strategyId.isNotEmpty()) {
                scheduleRepository.recordExecutionResult(
                    strategyId = request.strategyId,
                    result = result,
                    message = triggerLogger.resolveMessage(message),
                )
            }
            notificationCenter.notifyLaunchNotStarted(request.displayName, result, message)
            lastCompletedRequestId.set(request.requestId)
        }
    }

    private fun setPhase(
        request: LaunchRequest,
        phase: LaunchSession.Phase,
        presentation: LaunchPresentation,
    ) {
        _session.update { cur ->
            when {
                cur is LaunchSession.Idle ->
                    LaunchSession.InFlight(request, phase, presentation)

                cur is LaunchSession.InFlight
                        && cur.request.requestId == request.requestId ->
                    LaunchSession.InFlight(request, phase, presentation)

                else -> cur
            }
        }
    }

    private suspend fun onTaskEnd(
        reason: TaskEndRegistry.Reason,
        closeGame: Boolean,
        autoSleep: Boolean,
        releaseScreenSaver: Boolean,
        exitApp: Boolean,
    ) {
        Timber.i(
            "LaunchPipeline: task end reason=%s closeGame=%s autoSleep=%s saver=%s exitApp=%s",
            reason, closeGame, autoSleep, releaseScreenSaver, exitApp,
        )
        // 手动停止不关游戏，其余结束（自然完成 / 掉线中止 / 到达时长上限）都关
        if (closeGame && reason != TaskEndRegistry.Reason.MANUAL) {
            compositionService.stopVirtualDisplay()
        }
        // 屏保有 KEEP_SCREEN_ON，须先关再熄屏
        if (releaseScreenSaver) {
            screenSaver.hide()
        }
        // 手动停止说明有人在用，不退；退出要等通知发完，不占 TaskEndRegistry 的收集协程，熄屏也交给它排在关服务前
        // 要关机就不退：退出会断开提权服务，关机就调不了
        if (exitApp && reason != TaskEndRegistry.Reason.MANUAL && !deviceShutdown.armedFor(reason)) {
            scope.launch { terminateApp(autoSleep) }
            return
        }
        if (autoSleep) {
            wakeUnlockEngine.lockAndSleep()
        }
    }

    private class RunOutcome {
        var backgroundRun = false

        /** 本次定时目标是编排：finalize 结束时释放整条编排的结束事件保持 */
        var orchestrationHold = false

        /** 启动采样：熄屏或锁屏 */
        var tookOverIdleDevice = false
        var screenSaverEngaged = false
        var startFailureNotified = false

        /** 唤醒解锁没成时记下，收尾随结果交给遥测 */
        var unlock: UnlockAttempt? = null
    }

    companion object {
        private const val PREEMPT_JOIN_TIMEOUT_MS = 15_000L
    }
}
