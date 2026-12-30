package com.aliothmoon.maameow.domain.service

import android.content.Context
import android.os.Build
import android.os.IBinder
import android.os.RemoteException
import com.alibaba.fastjson2.JSON
import com.aliothmoon.maameow.MaaCoreService
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.constant.DefaultDisplayConfig
import com.aliothmoon.maameow.constant.Packages
import com.aliothmoon.maameow.constant.VirtualDisplayUpgradeOutcome
import com.aliothmoon.maameow.data.core.CoreMountPlanner
import com.aliothmoon.maameow.data.model.LogLevel
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.orchestration.OrchestrationExecution
import com.aliothmoon.maameow.domain.models.RemoteBackend
import com.aliothmoon.maameow.domain.models.RunDurationLimit
import com.aliothmoon.maameow.domain.models.RunMode
import com.aliothmoon.maameow.domain.models.VirtualDisplayBackend
import com.aliothmoon.maameow.domain.models.WorkerStartException
import com.aliothmoon.maameow.domain.notification.LiveSessionCoordinator
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.domain.state.isIdle
import com.aliothmoon.maameow.maa.AsstMsg
import com.aliothmoon.maameow.maa.MaaInstanceOptions.ANDROID
import com.aliothmoon.maameow.maa.MaaInstanceOptions.DEPLOYMENT_WITH_PAUSE
import com.aliothmoon.maameow.maa.MaaInstanceOptions.TOUCH_MODE
import com.aliothmoon.maameow.maa.callback.MaaCallbackDispatcher
import com.aliothmoon.maameow.maa.callback.MaaExecutionStateHolder
import com.aliothmoon.maameow.maa.callback.SetParamsErrorSignal
import com.aliothmoon.maameow.maa.callback.SubTaskHandler
import com.aliothmoon.maameow.maa.callback.TaskChainStatusTracker
import com.aliothmoon.maameow.maa.callback.ToolboxResultCollector
import com.aliothmoon.maameow.domain.models.TaskFallbackChain
import com.aliothmoon.maameow.domain.models.appendFirstSuccessful
import com.aliothmoon.maameow.maa.task.MaaTaskParams
import com.aliothmoon.maameow.maa.task.TaskSlot
import com.aliothmoon.maameow.manager.RemoteAccessCoordinator
import com.aliothmoon.maameow.manager.RemoteCallStuckException
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.manager.ColorOsPermissionMonitorProbe
import com.aliothmoon.maameow.manager.RemoteServiceManager.useRemoteService
import com.aliothmoon.maameow.remote.PermissionGrantRequest
import com.aliothmoon.maameow.remote.VirtualDisplayStatus
import com.aliothmoon.maameow.utils.EyeProtectionDetector
import com.aliothmoon.maameow.utils.Misc
import com.aliothmoon.maameow.utils.device.ColorOsPermissionMonitor
import com.aliothmoon.maameow.utils.device.XiaomiAdbInput
import com.aliothmoon.maameow.utils.i18n.UiText
import com.aliothmoon.maameow.utils.i18n.resolve
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class MaaCompositionService(
    private val context: Context,
    private val resourceLoader: MaaResourceLoader,
    private val appSettings: AppSettingsManager,
    private val gameMuteCoordinator: GameMuteCoordinator,
    private val unifiedStateDispatcher: UnifiedStateDispatcher,
    private val sessionLogger: MaaSessionLogger,
    private val appWatchdog: AppWatchdog,
    private val gameFpsWatcher: GameFpsWatcher,
    private val taskChainState: TaskChainState,
    private val subTaskHandler: SubTaskHandler,
    private val taskChainStatusTracker: TaskChainStatusTracker,
    private val notificationCenter: MaaNotificationCenter,
    private val liveCoordinator: LiveSessionCoordinator,
    private val dropsRefresher: FightDropsRefresher,
    private val setParamsErrors: SetParamsErrorSignal,
    private val toolboxResultCollector: ToolboxResultCollector,
    private val coreSession: CoreSession,
    private val mountPlanner: CoreMountPlanner,
    private val telemetry: RunTelemetry,
    private val screenGate: ForegroundScreenGate,
    private val processExitJournal: ProcessExitJournal,
    private val hotUpdate: HotUpdateGate,
) : MaaExecutionStateHolder, CoreFilesGate {

    private val _state = MutableStateFlow(MaaExecutionState.IDLE)
    val state: StateFlow<MaaExecutionState> = _state.asStateFlow()

    /** 停止发起方：用户操作 / 回调侧（掉线等）中止 / 到达运行时长上限 / 触发启动接管在跑的任务 */
    enum class StopOrigin {
        USER,
        CALLBACK,
        RUN_DURATION_LIMIT,
        /** 被新一轮调度/启动强制接管，属于外部抢占 */
        PREEMPTED,
        /** 编排运行器主动中止自己拥有的步骤（切号失败、步骤超时等内部失败） */
        ORCHESTRATION_ABORT,
    }

    private val runDeadlineGuard = RunDeadlineGuard()
    private val runWakeLock = RunWakeLock(context)

    /** 本轮运行时长上限的截止时间（elapsedRealtime），未计时为 null */
    val runDeadline: StateFlow<Long?> = runDeadlineGuard.deadline

    /** 本轮 STOPPING 的发起方，STARTING 时复位；供 TaskEndRegistry 区分手动停止、异常中止与到达时长上限 */
    @Volatile
    var lastStopOrigin: StopOrigin = StopOrigin.USER
        private set

    /** 编排因某档出错而主动中止该档时，待写入统计的出错任务（在 stop() 时刻快照，避免被下一档 reset 清掉） */
    @Volatile
    private var preemptedErrors: List<String> = emptyList()

    private val defaultResolution = DefaultDisplayConfig.Resolution(
        DefaultDisplayConfig.WIDTH, DefaultDisplayConfig.HEIGHT, DefaultDisplayConfig.DPI
    )
    private val _displayResolution = MutableStateFlow(defaultResolution)
    val displayResolution: StateFlow<DefaultDisplayConfig.Resolution> =
        _displayResolution.asStateFlow()

    // 建屏成功后更新；VDM 改分辨率先拆后建，不能拿分辨率作重建信号
    private val _backgroundDisplayId = MutableStateFlow(DefaultDisplayConfig.DISPLAY_NONE)
    val backgroundDisplayId: StateFlow<Int> = _backgroundDisplayId.asStateFlow()

    override fun currentRunState(): MaaExecutionState = _state.value

    override fun reportRunState(state: MaaExecutionState) {
        // STOPPING 期间，回调不主动设 IDLE — 由 finishStop() 统一处理
        if (_state.value == MaaExecutionState.STOPPING && state == MaaExecutionState.IDLE) {
            return
        }
        setRunState(state)
    }

    override fun requestStopFromCallback() {
        val current = _state.value
        if (current != MaaExecutionState.RUNNING && current != MaaExecutionState.STARTING) {
            Timber.d("忽略回调侧停止请求：当前状态 $current")
            return
        }
        // 掉线弹窗会连着触发 OfflineConfirm 与 OfflineConfirmAfterBattle，去重后只停一次
        if (!callbackStopRequested.compareAndSet(false, true)) {
            Timber.d("回调侧停止请求已在处理中")
            return
        }
        scope.launch {
            try {
                stop(StopOrigin.CALLBACK)
            } finally {
                callbackStopRequested.set(false)
            }
        }
    }

    private fun setRunState(state: MaaExecutionState) {
        // 仅在 STARTING 拉起前台服务；终态不做外部 stopService —
        // 快速失败时 stopService 可能抢在服务创建之前到达，系统会因
        // startForeground 契约未履行直接杀进程（RemoteServiceException）。
        // 服务自身观察状态流，startForeground 后对 IDLE/ERROR 自行 stopSelf
        if (state != MaaExecutionState.STARTING) {
            // 自然完成走回调直接置 IDLE，不经过 finishStop，统一在这里撤掉计时、唤醒锁和后台监视
            val enteringTerminal = state == MaaExecutionState.IDLE || state == MaaExecutionState.ERROR
            if (enteringTerminal) {
                runDeadlineGuard.disarm()
                runWakeLock.release()
                appWatchdog.stopWatching()
                gameFpsWatcher.stop()
            }
            _state.value = state
            if (enteringTerminal) {
                stopRemoteMonitors()
            }
            return
        }
        runWakeLock.acquire()
        // specialUse 被系统拒绝时拉起 FGS 必崩，本轮降级为无进度通知运行
        val withFgs = !SpecialUseFgsGate.isDenied(context)
        lastStopOrigin = StopOrigin.USER
        val runToken = liveCoordinator.beginRun()
        // 顺带提前拿断网闸门：这里在 IO 线程，留给 FGS 的 startForeground 拿会占主线程
        // 不起 FGS 就没人撤进度通知，闸门不能拿
        if (withFgs) liveCoordinator.prepareProgress(runToken)
        _state.value = state
        if (withFgs) {
            TaskExecutionService.start(context)
        } else {
            SpecialUseFgsGate.appendDeniedLog(context, sessionLogger)
        }
    }

    private val callbackDispatcher: MaaCallbackDispatcher by inject(MaaCallbackDispatcher::class.java)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // 串行，保证开关顺序
    private val keepAliveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    // 虚拟屏归建它的特权进程，进程一换就没了
    private class BackgroundGame(val binder: IBinder, val packageName: String)

    private val backgroundGame = MutableStateFlow<BackgroundGame?>(null)

    val backgroundDisplayPackage: StateFlow<String?> =
        combine(backgroundGame, RemoteServiceManager.state) { game, remote ->
            val binder = (remote as? RemoteServiceManager.ServiceState.Connected)?.service?.asBinder()
            game?.takeIf { it.binder === binder }?.packageName
        }.stateIn(scope, SharingStarted.Eagerly, null)

    /** AsyncConnect 回调可能先于返回值到达，先按 callId 暂存 */
    private class ConnectWaiter {
        private val lock = Any()
        private var expectedCallId: Int? = null
        private val earlyResults = HashMap<Int, Boolean>()
        val deferred = CompletableDeferred<Boolean>()

        fun expect(callId: Int) {
            val matched = synchronized(lock) {
                expectedCallId = callId
                earlyResults[callId]
            }
            if (matched != null) deferred.complete(matched)
        }

        fun onResult(callId: Int, ret: Boolean) {
            val shouldComplete = synchronized(lock) {
                val expected = expectedCallId
                if (expected != null) {
                    callId == expected
                } else {
                    earlyResults[callId] = ret
                    false
                }
            }
            if (shouldComplete) deferred.complete(ret)
        }
    }

    private val connectWaiter = AtomicReference<ConnectWaiter?>()

    /** 启动期回调闸门：上一轮迟到的终态回调不能在 AppendTask 前把新会话置 IDLE */
    private enum class CallbackGate { NORMAL, DRAINING, CONNECTING }

    private val callbackGate = AtomicReference(CallbackGate.NORMAL)

    /** 回调侧停止请求的去重闸门 */
    private val callbackStopRequested = AtomicBoolean(false)

    /** 启动途中进程死亡已由死亡处理结束会话并通知，启动流程随后的失败不再重复上报 */
    private val startEndedByDeath = AtomicBoolean(false)

    @Volatile
    private var startUnbindMark = 0

    /** 启动期间服务被主动断开过，之后的失败都算它连带的 */
    private fun unboundDuringStart(result: StartResult) =
        result !is StartResult.ServiceUnbound && RemoteServiceManager.explicitUnbindCount != startUnbindMark

    sealed class StartResult {
        data class Success(val version: String) : StartResult()

        /** 资源加载失败（网络/IO/解压） */
        data class ResourceError(
            val exception: Throwable? = null
        ) : StartResult()

        data object EnvironmentUnsupported : StartResult()

        /** MaaCore 实例初始化失败（创建实例、设置选项） */
        data class InitializationError(
            val phase: InitPhase,
        ) : StartResult() {
            enum class InitPhase {
                CREATE_INSTANCE,
                SET_TOUCH_MODE,
            }
        }

        /** 显示/连接层失败（虚拟屏幕、连接） */
        data class ConnectionError(
            val phase: ConnectPhase,
        ) : StartResult() {
            enum class ConnectPhase {
                DISPLAY_MODE,
                VIRTUAL_DISPLAY,
                MAA_CONNECT,
            }
        }

        /** MaaCore 运行时启动失败 */
        data object StartError : StartResult()

        /** 前台模式下检测到竖屏（高 > 宽），需要横屏才能运行 */
        data object PortraitOrientationError : StartResult()

        /** 前台模式下物理分辨率不是 16:9，MAA 识别要求 16:9 */
        data object InvalidAspectRatioError : StartResult()

        /** 远程服务正在连接中，任务无法立即启动 */
        data object ServiceConnecting : StartResult()

        /** 远程后端（Shizuku/Root）不可用或无法获取，任务拒绝启动 */
        data class RemoteAccessUnavailable(val backend: RemoteBackend) : StartResult()

        /** 后端在运行但没授权；授权只能由用户在界面上完成，启动链路不代为请求 */
        data class RemoteAccessNotGranted(val backend: RemoteBackend) : StartResult()

        /** 已有任务在启动/运行/停止，拒绝重入 */
        data object AlreadyRunning : StartResult()

        /** 提权侧调用卡死，进程已重启 */
        data object RemoteCallStuck : StartResult()

        /** 启动途中服务被主动断开 */
        data object ServiceUnbound : StartResult()
    }

    sealed class StopResult {
        data object Success : StopResult()
        data object Failed : StopResult()
    }


    init {
        scope.launch {
            unifiedStateDispatcher.serviceDiedEvent.collect { death ->
                if (_state.value == MaaExecutionState.STARTING) startEndedByDeath.set(true)
                telemetry.onServiceDied(_state.value, death)
                stopBackgroundMonitors()
                setRunState(MaaExecutionState.ERROR)
                // adb 模式的 Shizuku 一掉，经它起的提权进程跟着没了
                val shizukuGone = (death.cause == ServiceDeathInfo.Cause.REMOTE_DIED ||
                    death.cause == ServiceDeathInfo.Cause.REMOTE_ERROR) &&
                    RemoteAccessCoordinator.configuredBackend() == RemoteBackend.SHIZUKU &&
                    RemoteAccessCoordinator.awaitShizukuGone()
                when (death.cause) {
                    ServiceDeathInfo.Cause.CORE_DIED -> {
                        sessionLogger.appendAndWait(
                            context.getString(R.string.runlog_core_terminated),
                            LogLevel.ERROR,
                        )
                        // worker 是提权进程的子进程，不受厂商后台管控，不给保活提示
                        death.exit?.let {
                            sessionLogger.appendAndWait(
                                context.getString(R.string.runlog_core_exit_worker, it.describe()),
                                LogLevel.WARNING,
                            )
                        }
                        sessionLogger.completeSessionAndWait("SERVICE_DIED")
                    }

                    ServiceDeathInfo.Cause.REMOTE_DIED,
                    ServiceDeathInfo.Cause.REMOTE_ERROR -> {
                        sessionLogger.completeSessionAndWait(
                            "SERVICE_DIED",
                            context.getString(
                                if (shizukuGone) R.string.service_died_shizuku_stopped
                                else R.string.runlog_remote_service_disconnected
                            ),
                            LogLevel.ERROR,
                        )
                    }

                    ServiceDeathInfo.Cause.REMOTE_REPLACED -> {
                        sessionLogger.completeSessionAndWait(
                            "SERVICE_DIED",
                            context.getString(R.string.runlog_service_terminated),
                            LogLevel.ERROR,
                        )
                    }
                }
                notificationCenter.notifyServiceDied(shizukuGone)
            }
        }

        scope.launch {
            appWatchdog.appDiedEvent.collect { packageName ->
                Timber.w("App watchdog detected app died: %s", packageName)
                sessionLogger.appendAndWait(
                    context.getString(R.string.runlog_game_process_gone, packageName),
                    LogLevel.ERROR
                )
                val cause = processExitJournal.recordGame(packageName)
                if (cause != null) {
                    sessionLogger.appendAndWait(describeGameExit(cause), LogLevel.WARNING)
                }
                if (GameExitOemHints.shouldShowKeepAliveHint(cause)) {
                    sessionLogger.appendAndWait(
                        context.getString(GameExitOemHints.hintResOrGeneric()),
                        LogLevel.WARNING,
                    )
                }
                telemetry.onGameProcessGone(cause?.kind)
                // 游戏没了剩下的任务链也是白跑，整轮中止
                if (_state.value == MaaExecutionState.RUNNING) {
                    if (!OrchestrationExecution.isActive) {
                        notificationCenter.notifySubTaskFailure(
                            context.getString(GameExitOemHints.notificationResFor(cause)),
                            sendExternal = true,
                        )
                    }
                    requestStopFromCallback()
                }
            }
        }

        scope.launch {
            appWatchdog.displayDriftEvent.collect { packageName ->
                Timber.w("App watchdog detected display drift: %s", packageName)
                val message = context.getString(R.string.runlog_game_left_virtual_display, packageName)
                sessionLogger.appendAndWait(message, LogLevel.WARNING)
                if (!OrchestrationExecution.isActive) notificationCenter.notifySubTaskFailure(message)
            }
        }
    }

    private fun describeGameExit(cause: GameExitCause): String {
        val time = EXIT_TIME.format(Instant.ofEpochMilli(cause.timestamp).atZone(ZoneId.systemDefault()))
        return context.getString(cause.kind.messageRes, time, cause.tag)
    }

    fun handleCallback(msg: Int, json: String?) {
        if (onAsyncConnectCallback(msg, json)) return
        val gate = callbackGate.get()
        if (gate == CallbackGate.NORMAL || gate == CallbackGate.CONNECTING && msg == AsstMsg.ConnectionInfo.value) {
            callbackDispatcher.onEvent(msg, json)
        } else {
            Timber.d("Ignoring stale callback during %s: msg=%d", gate, msg)
        }
    }

    val callback = CoreSession.Callback { msg, json -> handleCallback(msg, json) }

    private fun onAsyncConnectCallback(msg: Int, json: String?): Boolean {
        if (msg != AsstMsg.AsyncCallInfo.value) return false
        val waiter = connectWaiter.get() ?: return true
        val obj = runCatching { JSON.parseObject(json) }.getOrNull() ?: return true
        if (obj.getString("what") != "Connect") return true
        val callId = obj.getIntValue("async_call_id", -1)
        if (callId <= 0) return true
        val details = obj.getJSONObject("details") ?: return true
        waiter.onResult(callId, details.getBooleanValue("ret", false))
        return true
    }

    /** [profileRunDurationLimitMinutes] 与 [profileId] 须与 [tasks] 同一时刻取自同一配置 */
    suspend fun start(
        tasks: List<MaaTaskParams>,
        clientType: String,
        profileRunDurationLimitMinutes: Int?,
        preflightLogs: List<Pair<UiText, LogLevel>> = emptyList(),
        fallbacks: Map<TaskSlot, TaskFallbackChain> = emptyMap(),
        profileId: String? = null,
        launchSource: RunLaunchSource = RunLaunchSource.MANUAL,
        coldWake: Boolean? = null,
        trigger: RunTrigger? = null,
        onSessionStarted: (suspend () -> Unit)? = null,
    ): StartResult = executeStart(
        kind = RunKind.CHAIN,
        tasks = tasks,
        clientType = clientType,
        fallbacks = fallbacks,
        startMessage = context.getString(R.string.runlog_task_start, tasks.size),
        successMessage = context.getString(R.string.runlog_task_started),
        preflightLogs = preflightLogs,
        onSessionStarted = onSessionStarted,
        runDurationLimitMinutes = RunDurationLimit.resolve(
            profileMinutes = profileRunDurationLimitMinutes,
            globalEnabled = appSettings.runDurationLimitEnabled.value,
            globalMinutes = appSettings.runDurationLimitMinutes.value,
        ),
        profileId = profileId,
        launchSource = launchSource,
        coldWake = coldWake,
        trigger = trigger,
    )

    // 抄作业 / 工具箱 / 小游戏不受运行时长上限约束
    suspend fun startCopilot(
        tasks: List<MaaTaskParams>,
        clientType: String = taskChainState.clientType,
        profileId: String? = null,
    ): StartResult = executeStart(
        kind = RunKind.AUX,
        tasks = tasks,
        clientType = clientType,
        profileId = profileId,
        startMessage = context.getString(R.string.runlog_copilot_start),
        successMessage = context.getString(R.string.runlog_copilot_started),
    )

    private suspend fun failStart(
        message: String, sessionStatus: String, result: StartResult, cause: Throwable? = null,
    ): StartResult {
        if (startEndedByDeath.get()) {
            Timber.w("Start failed after the run was ended by process death: %s", sessionStatus)
            return result
        }
        if (unboundDuringStart(result)) return rejectUnbound(message, sessionStatus)
        telemetry.onStartFailed(sessionStatus, cause)
        setRunState(MaaExecutionState.ERROR)
        sessionLogger.appendAndWait(message, LogLevel.ERROR)
        sessionLogger.endSessionAndWait(sessionStatus)
        if (!OrchestrationExecution.isActive) notificationCenter.notifyStartFailed(message)
        return result
    }

    /** 人为断开不算故障，统一回 IDLE；原始失败留在会话日志里备查 */
    private suspend fun rejectUnbound(message: String, sessionStatus: String): StartResult {
        Timber.w("Start failed after the service was unbound: %s", sessionStatus)
        sessionLogger.appendToFileOnly("[Unbound] $sessionStatus: $message", LogLevel.WARNING)
        return rejectStart(
            context.getString(R.string.runlog_remote_unbound_during_start), "REMOTE_UNBOUND",
            StartResult.ServiceUnbound,
        )
    }

    /** 服务尚未就绪，任务拒绝启动但不进入 ERROR 状态（服务本身没有故障） */
    private suspend fun rejectStart(
        message: String, sessionStatus: String, result: StartResult, cause: Throwable? = null,
    ): StartResult {
        // 启动中进程死了抛出来的 DeadObjectException 也落到这，死亡处理已置 ERROR 并上报
        if (startEndedByDeath.get()) {
            Timber.w("Start rejected after the run was ended by process death: %s", sessionStatus)
            return result
        }
        if (unboundDuringStart(result)) return rejectUnbound(message, sessionStatus)
        telemetry.onStartFailed(sessionStatus, cause ?: (result as? StartResult.ResourceError)?.exception)
        setRunState(MaaExecutionState.IDLE)
        sessionLogger.appendAndWait(message, LogLevel.WARNING)
        sessionLogger.endSessionAndWait(sessionStatus)
        // 前置失败未进 STARTING；先 beginRun 刷新 token，否则 notifyStartFailed 会因旧 run 已 claim 结果而被吞
        liveCoordinator.beginRun()
        if (!OrchestrationExecution.isActive) notificationCenter.notifyStartFailed(message)
        return result
    }

    /**
     * 启动前对齐资源档，必须早于 mute——换进程会让旧进程收尾时解除游戏静音
     * 持 [startMutex] 挡住并发启动，加锁顺序与 [executeStart] 一致
     * 失败交给 [checkPreconditions] 统一报错
     *
     * @param awaitHotUpdate 调用方刚按 [HotUpdateGate.AWAIT_BUDGET] 等过热更时传 false，免得弱网下再叠一轮
     */
    suspend fun prepareResources(clientType: String, awaitHotUpdate: Boolean = true) {
        // 锁外快判：busy 时热更落盘要等任务结束，等了也白等
        if (!_state.value.isIdle) {
            Timber.i("Skip resource prepare while busy: %s", _state.value)
            return
        }
        if (awaitHotUpdate) {
            // 必须在锁外等：热更落盘走 whenIdle，与这里共用 startMutex
            hotUpdate.awaitFresh(clientType, HotUpdateGate.PRELOAD_BUDGET)
            // 连切多服时这一档已过期，交给后面那次
            if (taskChainState.clientType != clientType) return
        }
        prepareResourcesLocked(clientType)
    }

    private suspend fun prepareResourcesLocked(clientType: String) = startMutex.withLock {
        // 换进程会杀掉虚拟显示器
        if (!_state.value.isIdle) {
            Timber.i("Skip resource prepare while busy: %s", _state.value)
            return@withLock
        }
        // 没授权时加载必然失败，useRemoteService 还会自己发起一次授权请求
        val access = RemoteAccessCoordinator.refresh()
        if (!access.isGranted(access.configuredBackend)) {
            Timber.i("Skip resource prepare: %s not granted", access.configuredBackend)
            return@withLock
        }
        // 可能在主线程调用，解绑是同步 binder 调用
        withContext(Dispatchers.IO) {
            resourceLoader.ensureLoaded(clientType)
        }
        Unit
    }

    private suspend fun checkPreconditions(mode: RunMode, clientType: String): StartResult? {
        // 服务连接中时直接拒绝，避免与后台自动 load() 并发触发 LoadResource
        val serviceState = RemoteServiceManager.state.value
        if (serviceState is RemoteServiceManager.ServiceState.Connecting) {
            return rejectStart(
                context.getString(R.string.runlog_service_connecting),
                "SERVICE_CONNECTING",
                StartResult.ServiceConnecting
            )
        }

        val access = RemoteAccessCoordinator.refresh()
        val backend = access.configuredBackend
        if (!access.isAvailable(backend)) {
            return rejectStart(
                context.getString(R.string.runlog_backend_unavailable, backend.display),
                "BACKEND_UNAVAILABLE",
                StartResult.RemoteAccessUnavailable(backend)
            )
        }
        // 必须早于资源加载：未授权走到 useRemoteService 会等授权弹窗超时，失败还被报成资源错误
        if (!access.isGranted(backend)) {
            return rejectStart(
                context.getString(R.string.runlog_backend_not_granted, backend.display),
                "BACKEND_NOT_GRANTED",
                StartResult.RemoteAccessNotGranted(backend)
            )
        }

        val loaded = resourceLoader.ensureLoaded(clientType)
        if (loaded.isFailure) {
            val error = loaded.exceptionOrNull()
            if (error is MaaResourceLoader.RemoteServiceConnectException) {
                val rootCause = error.cause ?: error
                return rejectStart(
                    context.getString(R.string.runlog_remote_connect_failed, rootCause.message ?: ""),
                    "REMOTE_ACCESS_UNAVAILABLE",
                    StartResult.RemoteAccessUnavailable(backend),
                    cause = rootCause,
                )
            }
            if (error is WorkerStartException && error.environmentUnsupported) {
                return rejectStart(
                    context.getString(R.string.runlog_environment_unsupported),
                    "ENVIRONMENT_UNSUPPORTED",
                    StartResult.EnvironmentUnsupported,
                    cause = error,
                )
            }
            return rejectStart(
                context.getString(R.string.runlog_resource_load_failed),
                "RESOURCE_ERROR",
                StartResult.ResourceError(error)
            )
        }
        // 前台（含定时 / LAUNCH_PROFILE）必须横屏且 16:9；后台走虚拟屏自带 16:9
        if (mode == RunMode.FOREGROUND) {
            val (width, height) = Misc.getScreenSize(context)
            if (height > width) {
                return rejectStart(
                    context.getString(R.string.runlog_portrait_orientation), "PORTRAIT",
                    StartResult.PortraitOrientationError
                )
            }
            if (!Misc.isAspectRatio16x9(width, height)) {
                return rejectStart(
                    context.getString(R.string.runlog_invalid_aspect_ratio, width, height),
                    "INVALID_ASPECT_RATIO",
                    StartResult.InvalidAspectRatioError
                )
            }
        }
        return null
    }

    internal suspend fun ensureMaaInstance(maa: MaaCoreService): StartResult? {
        coreSession.setCallback(callback)
        if (maa.hasInstance()) return null
        if (!maa.CreateInstance()) {
            return failStart(
                context.getString(R.string.runlog_create_instance_failed), "CREATE_INSTANCE_ERROR",
                StartResult.InitializationError(StartResult.InitializationError.InitPhase.CREATE_INSTANCE)
            )
        }
        if (!maa.SetInstanceOption(TOUCH_MODE, ANDROID)) {
            return failStart(
                context.getString(R.string.runlog_set_touch_mode_failed), "SET_TOUCH_MODE_ERROR",
                StartResult.InitializationError(StartResult.InitializationError.InitPhase.SET_TOUCH_MODE)
            )
        }
        return null
    }

    internal suspend fun asyncConnect(maa: MaaCoreService, config: String): StartResult? {
        val entryState = _state.value
        val prevGate = callbackGate.getAndSet(CallbackGate.DRAINING)
        val ok = try {
            val idle = awaitCoreIdle(maa)
            if (!idle) restartStuckCore()
            idle && connectAndAwait(maa, config, entryState)
        } finally {
            callbackGate.set(prevGate)
        }
        if (!ok) {
            val now = _state.value
            if (now != entryState) {
                Timber.w("Run left %s before connected: %s", entryState, now)
                return endedDuringStart(now, maa)
            }
            return failStart(
                context.getString(R.string.runlog_maa_connect_failed), "MAA_CONNECT_ERROR",
                StartResult.ConnectionError(StartResult.ConnectionError.ConnectPhase.MAA_CONNECT)
            )
        }
        return null
    }

    /** 启动途中被停止或进程死了，已由对应流程收尾，不再当启动失败上报 */
    private fun endedDuringStart(now: MaaExecutionState, maa: MaaCoreService): StartResult =
        if (now == MaaExecutionState.ERROR) StartResult.StartError else StartResult.Success(maa.GetVersion())

    private suspend fun connectAndAwait(
        maa: MaaCoreService, config: String, entryState: MaaExecutionState,
    ): Boolean {
        // 排空上一轮滞留与 awaitCoreIdle 里 Stop 产生的回调
        coreSession.syncEvents()
        val waiter = ConnectWaiter()
        connectWaiter.set(waiter)
        callbackGate.set(CallbackGate.CONNECTING)
        try {
            val callId = maa.AsyncConnect("", "Android", config, false)
            if (callId <= 0) {
                Timber.w("AsyncConnect returned invalid callId=%d", callId)
                return false
            }
            waiter.expect(callId)
            repeat(CONNECT_POLL_ROUNDS) {
                withTimeoutOrNull(CONNECT_POLL_MS) { waiter.deferred.await() }?.let { return it }
                if (_state.value != entryState) return false
                coreSession.syncEvents()
            }
            return withTimeoutOrNull(CONNECT_CATCHUP_TIMEOUT_MS) { waiter.deferred.await() } == true
        } finally {
            connectWaiter.compareAndSet(waiter, null)
        }
    }

    /** 只标脏不重载的话，首页会一直停在加载中 */
    private fun restartStuckCore() {
        resourceLoader.invalidate()
        scope.launch {
            _state.first { it.isIdle }
            // 等待期间用户可能已断开服务，不能又把它拉起来；重连时会自己加载
            if (RemoteServiceManager.getInstanceOrNull() == null) return@launch
            prepareResources(taskChainState.clientType, awaitHotUpdate = false)
        }
    }

    /** AllTasksCompleted 后 MaaCore 还要等 task_delay 才回到空闲，期间 AsyncConnect 会被直接拒掉 */
    private suspend fun awaitCoreIdle(maa: MaaCoreService): Boolean {
        if (pollUntilIdle(maa)) return true
        Timber.w("MaaCore still running after %dms, stopping before connect", CORE_IDLE_WAIT_MS)
        if (!maa.Stop()) {
            if (!maa.Running()) return true
            Timber.w("MaaCore Stop() returned false while still running")
            return false
        }
        if (pollUntilIdle(maa)) return true
        Timber.w("MaaCore still running after Stop() + %dms", CORE_IDLE_WAIT_MS)
        return false
    }

    private suspend fun pollUntilIdle(maa: MaaCoreService): Boolean {
        if (!maa.Running()) return true
        Timber.i("MaaCore still running before connect, waiting for idle")
        val settled = withTimeoutOrNull(CORE_IDLE_WAIT_MS) {
            while (maa.Running()) {
                delay(CORE_IDLE_POLL_MS)
            }
            true
        } == true
        return settled || !maa.Running()
    }

    private suspend fun setupDisplayAndConnect(
        service: RemoteService,
        maa: MaaCoreService,
        mode: RunMode,
        clientType: String,
        displayBackend: VirtualDisplayBackend,
    ): StartResult? {
        val config = when (val display = startDisplay(service, mode, clientType, displayBackend)) {
            DisplayStart.BackendBlocked -> return failStart(
                context.getString(R.string.runlog_display_backend_switch_blocked), "DISPLAY_BACKEND_ERROR",
                StartResult.ConnectionError(StartResult.ConnectionError.ConnectPhase.DISPLAY_MODE)
            )

            DisplayStart.ModeFailed -> return failStart(
                context.getString(R.string.runlog_display_mode_failed), "DISPLAY_MODE_ERROR",
                StartResult.ConnectionError(StartResult.ConnectionError.ConnectPhase.DISPLAY_MODE)
            )

            DisplayStart.DisplayFailed -> return failVirtualDisplayStart(
                strictVdm = displayBackend == VirtualDisplayBackend.VDM
                    && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                    && mode == RunMode.BACKGROUND
            )

            is DisplayStart.Ready -> {
                if (mode == RunMode.BACKGROUND) reportVirtualDisplayStatus(service, displayBackend)
                buildConnectConfig(display.width, display.height, display.displayId)
            }
        }
        // 在 MAA 连接（含 force_stop 重启游戏）之前提前授予电池优化豁免与后台不受限权限，
        // 让新进程一启动就处于受保护状态
        grantGameBatteryExemption(clientType)
        // Assistant 实例跨任务复用，关闭时必须显式写 0
        maa.SetInstanceOption(
            DEPLOYMENT_WITH_PAUSE,
            if (appSettings.deployWithPause.value) "1" else "0"
        )
        return asyncConnect(maa, config)
    }

    private sealed interface DisplayStart {
        data object BackendBlocked : DisplayStart
        data object ModeFailed : DisplayStart
        data object DisplayFailed : DisplayStart
        class Ready(val width: Int, val height: Int, val displayId: Int) : DisplayStart
    }

    private fun effectiveRemoteMode(backend: VirtualDisplayBackend, clientType: String): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) backendForClient(backend, clientType).remoteMode
        else VirtualDisplayBackend.LEGACY.remoteMode

    private suspend fun startDisplay(
        service: RemoteService,
        mode: RunMode,
        clientType: String,
        displayBackend: VirtualDisplayBackend,
    ): DisplayStart {
        val remoteMode = effectiveRemoteMode(displayBackend, clientType)
        val setBackend = suspend { service.bounded("setVirtualDisplayBackend") { it.setVirtualDisplayBackend(remoteMode) } }
        if (!setBackend()) {
            // 上一轮的屏还在，换后端前连同上面的游戏一起关掉
            Timber.w("Virtual display backend switch refused, closing leftover display")
            // 关屏会解除调用方启动前设的静音，切换成功后补回
            val remute = gameMuteCoordinator.isMuted.value
            stopVirtualDisplay()
            if (!setBackend()) return DisplayStart.BackendBlocked
            if (remute) gameMuteCoordinator.mute(clientType)
        }
        if (!service.bounded("setVirtualDisplayMode") { it.setVirtualDisplayMode(mode.displayMode) })
            return DisplayStart.ModeFailed
        return when (mode) {
            RunMode.FOREGROUND -> {
                // 切主屏时远端已关掉留着的后台屏
                backgroundGame.value = null
                _backgroundDisplayId.value = DefaultDisplayConfig.DISPLAY_NONE
                val displayId = service.bounded("startVirtualDisplay", START_DISPLAY_TIMEOUT_MS) { it.startVirtualDisplay() }
                if (displayId == -1) return DisplayStart.DisplayFailed
                val (w, h) = Misc.getScreenSize(context)
                DisplayStart.Ready(w, h, displayId)
            }

            RunMode.BACKGROUND -> {
                val r = resolveAndSetResolution(service, clientType)
                val displayId = service.bounded("startVirtualDisplay", START_DISPLAY_TIMEOUT_MS) { it.startVirtualDisplay() }
                if (displayId == -1) return DisplayStart.DisplayFailed
                _backgroundDisplayId.value = displayId
                backgroundGame.value = Packages[clientType]?.let { BackgroundGame(service.asBinder(), it) }
                DisplayStart.Ready(r.width, r.height, displayId)
            }
        }
    }

    suspend fun launchGame(clientType: String): Boolean = startMutex.withLock {
        val pkg = Packages[clientType] ?: return@withLock false
        if (!_state.value.isIdle) return@withLock false
        val mode = appSettings.runMode.value
        var displayStarted = false
        val launched = try {
            withContext(Dispatchers.IO) {
                useRemoteService { service ->
                    val ready = if (mode == RunMode.BACKGROUND) {
                        val displayBackend = appSettings.virtualDisplayBackend.value
                        startDisplay(service, mode, clientType, displayBackend) is DisplayStart.Ready
                    } else {
                        // 前台不起主屏采集，直接起在主屏
                        backgroundGame.value = null
                        service.bounded("setVirtualDisplayMode") { it.setVirtualDisplayMode(mode.displayMode) }
                    }
                    if (!ready) return@useRemoteService false
                    displayStarted = mode == RunMode.BACKGROUND
                    grantGameBatteryExemption(clientType)
                    service.bounded("launchGame", LAUNCH_GAME_TIMEOUT_MS) { it.launchGame(pkg) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "launchGame failed: %s", pkg)
            false
        }
        if (displayStarted && !launched) stopVirtualDisplay()
        launched
    }

    // 先拆虚拟屏再强停：存活虚拟屏上强杀唯一 Activity 会触发 Shell Transition 5s 超时，阻塞主屏上滑
    suspend fun closeGame(packageName: String): Boolean {
        stopVirtualDisplay()
        return try {
            withContext(Dispatchers.IO) {
                useRemoteService { service -> service.bounded("forceStopGame") { it.forceStopGame(packageName) } }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "closeGame failed: %s", packageName)
            false
        }
    }

    private suspend fun reportVirtualDisplayStatus(
        service: RemoteService,
        requestedBackend: VirtualDisplayBackend,
    ) {
        val status = runCatching { service.virtualDisplayStatus }.getOrElse {
            VirtualDisplayStatus(
                displayId = DefaultDisplayConfig.DISPLAY_NONE,
                usingVdm = requestedBackend == VirtualDisplayBackend.VDM,
                flagTier = 0,
                displayGroupId = -1,
                upgradeOutcome = VirtualDisplayUpgradeOutcome.NONE,
            )
        }
        telemetry.onVirtualDisplayStarted(mode = requestedBackend, status = status)
        if (requestedBackend == VirtualDisplayBackend.AUTO && status.usingVdm) {
            sessionLogger.appendToFileOnly(
                "[Display] AUTO upgraded virtual display to VDM (tier=${status.flagTier}, group=${status.displayGroupId})"
            )
        }
        if (status.flagTier > 0) {
            sessionLogger.appendAndWait(
                context.getString(R.string.task_start_virtual_display_compat_warning_log),
                LogLevel.WARNING
            )
        } else if (!status.usingVdm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && status.displayGroupId == 0) {
            val warningRes = if (requestedBackend == VirtualDisplayBackend.LEGACY
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            ) {
                R.string.task_start_virtual_display_group0_legacy_warning_log
            } else {
                R.string.task_start_virtual_display_group0_warning_log
            }
            sessionLogger.appendAndWait(context.getString(warningRes), LogLevel.WARNING)
        }
    }

    private suspend fun failVirtualDisplayStart(strictVdm: Boolean): StartResult = failStart(
        context.getString(
            if (strictVdm) R.string.runlog_vdm_display_failed
            else R.string.runlog_virtual_display_failed
        ),
        if (strictVdm) "VDM_DISPLAY_ERROR" else "VIRTUAL_DISPLAY_ERROR",
        StartResult.ConnectionError(StartResult.ConnectionError.ConnectPhase.VIRTUAL_DISPLAY),
    )

    private suspend fun grantSelfBatteryExemption() {
        val remote = RemoteServiceManager.getInstanceOrNull() ?: return
        val request = PermissionGrantRequest(
            packageName = context.packageName,
            uid = context.applicationInfo.uid,
            permissions = PermissionGrantRequest.PERM_BATTERY or PermissionGrantRequest.PERM_BACKGROUND,
        )
        try {
            remote.bounded("grantSelfBatteryExemption") {
                it.grantPermissions(request)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RemoteCallStuckException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Failed to refresh battery exemption for self")
        }
    }

    private suspend fun grantGameBatteryExemption(clientType: String) {
        val remote = RemoteServiceManager.getInstanceOrNull() ?: return
        val pkg = Packages[clientType] ?: return
        val request = PermissionGrantRequest(
            packageName = pkg,
            permissions = PermissionGrantRequest.PERM_BATTERY or PermissionGrantRequest.PERM_BACKGROUND,
        )
        try {
            remote.bounded("grantGameBatteryExemption") {
                it.grantPermissions(request)
            }
            Timber.d("Battery exemption granted for game: %s", pkg)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RemoteCallStuckException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Failed to grant battery exemption for game")
        }
    }

    private fun logAppendFailed(name: String) {
        sessionLogger.append(
            context.getString(R.string.runlog_append_task_failed, name),
            LogLevel.ERROR,
        )
    }

    /** worker 只读得到 /maa_vfs：参数里引用的文件先暂存，随任务一起挂上 */
    private fun appendTask(maa: MaaCoreService, type: String, params: String): Int {
        val (staged, mounts) = runCatching { mountPlanner.stageTask(type, params) }
            .onFailure { Timber.w(it, "stage task files failed: %s", type) }
            .getOrElse { params to emptyList() }
        return try {
            maa.AppendTaskWithMounts(type, staged, mounts.toTypedArray())
        } finally {
            mounts.forEach { runCatching { it.fd?.close() } }
        }
    }

    /** 主任务被 core 拒绝后按序试后备，首个成功即停；全失败则该任务位本轮无产出 */
    private fun appendFallbacks(
        maa: MaaCoreService,
        slot: TaskSlot,
        chain: TaskFallbackChain,
    ) {
        val hit = chain.appendFirstSuccessful(
            log = { text, level -> sessionLogger.append(text.resolve(context), level) },
            append = { c ->
                sessionLogger.appendToFileOnly("[TaskParams] ${c.type.value}: ${c.params}")
                appendTask(maa, c.type.value, c.params)
            },
            onAppendFailed = { c -> logAppendFailed(c.logName.resolve(context)) },
        ) ?: return
        val (id, c) = hit
        dropsRefresher.stage(slot, c.dropTarget)
        taskChainStatusTracker.register(id, c.type.value, slot, c.logName)
        telemetry.onTaskRegistered(id, c.params)
        dropsRefresher.bind(slot, id)
    }

    private suspend fun appendTasksAndStart(
        maa: MaaCoreService,
        tasks: List<MaaTaskParams>,
        fallbacks: Map<TaskSlot, TaskFallbackChain>,
        successMessage: String,
        mode: RunMode,
        runDurationLimitMinutes: Int?,
    ): StartResult {
        taskChainStatusTracker.clear()
        // 不清 dropsRefresher：stage 已在 Analyze 完成，会话结束/下次 Analyze 再清
        val setParamsErrorsBefore = setParamsErrors.current
        tasks.forEach { t ->
            sessionLogger.appendToFileOnly("[TaskParams] ${t.type.value}: ${t.params}")
            val taskId = appendTask(maa, t.type.value, t.params)
            if (taskId > 0) {
                taskChainStatusTracker.register(taskId, t.type.value, t.slot, t.logName)
                telemetry.onTaskRegistered(taskId, t.params)
                t.slot?.let { dropsRefresher.bind(it, taskId) }
                return@forEach
            }
            // core 拒绝参数才会到这里，此前是静默吞掉，用户看不到任何痕迹
            logAppendFailed(t.logName?.resolve(context) ?: t.type.value)
            val slot = t.slot ?: return@forEach
            fallbacks[slot]?.let { appendFallbacks(maa, slot, it) }
        }
        // 全被拒时不能空队列 Start：core 不发任何回调，状态会一直停在 RUNNING
        if (taskChainStatusTracker.tasks.value.isEmpty()) {
            // shortcut: 超过 1.5 秒仍可能丢日志，若出现再按会话保留迟到回调
            setParamsErrors.awaitAfter(setParamsErrorsBefore, timeoutMs = 1500)
            return failStart(
                context.getString(R.string.runlog_no_task_appended),
                "APPEND_ERROR",
                StartResult.StartError
            )
        }
        if (mode == RunMode.FOREGROUND) {
            screenGate.awaitClear()
        }
        // 启动途中被停止或进程死了，已由对应流程收尾；清掉已追加的任务，免得混进下一轮
        val now = _state.value
        if (now != MaaExecutionState.STARTING) {
            Timber.w("Run left STARTING before Start: %s", now)
            runCatching { maa.Stop() }.onFailure { Timber.w(it, "clear appended tasks failed") }
            return endedDuringStart(now, maa)
        }
        if (!maa.Start()) {
            return failStart(
                context.getString(R.string.runlog_maa_start_failed),
                "START_ERROR",
                StartResult.StartError
            )
        }
        // 计时与后台监视都先于 RUNNING 起，秒完的回调置 IDLE 时才能撤掉
        if (runDurationLimitMinutes != null) {
            runDeadlineGuard.arm(runDurationLimitMinutes) { stopByRunDurationLimit(runDurationLimitMinutes) }
        }
        if (mode == RunMode.BACKGROUND) {
            startBackgroundMonitors()
        }
        // 秒完的回调或 worker 刚 Start 就死掉，状态已被改成 IDLE / ERROR，不能再覆写回 RUNNING
        if (!_state.compareAndSet(MaaExecutionState.STARTING, MaaExecutionState.RUNNING)) {
            val now = _state.value
            Timber.w("Run left STARTING before it was marked running: %s", now)
            // 终态的清理可能早于上面布下计时与监视，再撤一次
            if (now == MaaExecutionState.IDLE || now == MaaExecutionState.ERROR) setRunState(now)
            return endedDuringStart(now, maa)
        }
        sessionLogger.appendAndWait(successMessage, LogLevel.SUCCESS)
        return StartResult.Success(maa.GetVersion())
    }

    private suspend fun stopByRunDurationLimit(limitMinutes: Int) {
        // 检查与切 STOPPING 须原子，被抢先则交给原流程
        if (!_state.compareAndSet(MaaExecutionState.RUNNING, MaaExecutionState.STOPPING)) return
        lastStopOrigin = StopOrigin.RUN_DURATION_LIMIT
        telemetry.onStopRequested(StopOrigin.RUN_DURATION_LIMIT)
        try {
            Timber.i("Run duration limit reached: %d min, stopping", limitMinutes)
            sessionLogger.appendAndWait(
                context.getString(R.string.runlog_run_duration_limit_reached, limitMinutes),
                LogLevel.WARNING,
            )
            performStop()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 计时协程没有异常处理器，漏出去会直接崩进程
            Timber.e(e, "Stop by run duration limit failed")
        }
    }

    /**
     * 启动互斥：前置检查耗时，双入口/双击可能同时穿过 AlreadyRunning 窗口
     * 资源加载与改 core 文件也走它，从加载到进入 STARTING 都持锁，锁内看到的空闲才可靠
     */
    private val startMutex = Mutex()

    override suspend fun <T> whenIdle(block: suspend () -> T): T = startMutex.withLockWhenIdle(_state, block)

    private suspend fun executeStart(
        kind: RunKind,
        tasks: List<MaaTaskParams>,
        clientType: String,
        startMessage: String,
        successMessage: String,
        preflightLogs: List<Pair<UiText, LogLevel>> = emptyList(),
        fallbacks: Map<TaskSlot, TaskFallbackChain> = emptyMap(),
        onSessionStarted: (suspend () -> Unit)? = null,
        runDurationLimitMinutes: Int? = null,
        profileId: String? = null,
        launchSource: RunLaunchSource = RunLaunchSource.MANUAL,
        coldWake: Boolean? = null,
        trigger: RunTrigger? = null,
    ): StartResult = startMutex.withLock {
        // 会话与日志先开；STARTING/FGS 必须在前置检查通过后再进入
        // 否则竖屏等快速失败会 stop 尚未 startForeground 的 FGS，触发
        // ForegroundServiceDidNotStartInTimeException
        when (_state.value) {
            MaaExecutionState.STARTING,
            MaaExecutionState.RUNNING,
            MaaExecutionState.STOPPING -> return@withLock StartResult.AlreadyRunning

            MaaExecutionState.IDLE,
            MaaExecutionState.ERROR -> Unit
        }
        callbackGate.set(CallbackGate.DRAINING)
        try {
            executeStartLocked(
                kind, tasks, clientType, startMessage, successMessage, preflightLogs, fallbacks, onSessionStarted,
                runDurationLimitMinutes, profileId, launchSource, coldWake, trigger,
            )
        } finally {
            callbackGate.set(CallbackGate.NORMAL)
        }
    }

    private suspend fun executeStartLocked(
        kind: RunKind,
        tasks: List<MaaTaskParams>,
        clientType: String,
        startMessage: String,
        successMessage: String,
        preflightLogs: List<Pair<UiText, LogLevel>> = emptyList(),
        fallbacks: Map<TaskSlot, TaskFallbackChain> = emptyMap(),
        onSessionStarted: (suspend () -> Unit)? = null,
        runDurationLimitMinutes: Int?,
        profileId: String?,
        launchSource: RunLaunchSource,
        coldWake: Boolean?,
        trigger: RunTrigger?,
    ): StartResult {
        // 辅助任务不继承启动失败或服务死亡留下的库存登记
        if (kind == RunKind.AUX) dropsRefresher.clear()
        val mode = appSettings.runMode.value
        val displayBackend = appSettings.virtualDisplayBackend.value
        sessionLogger.startSession(tasks.map { it.type.value })
        // 凭这行能从会话日志找到遥测里的那一轮
        telemetry.onRunStarted(kind, tasks, launchSource, coldWake, trigger)
            ?.let { sessionLogger.appendToFileOnly("[Telemetry] run_id=$it") }
        subTaskHandler.resetSessionState()
        // 使用启动瞬间捕获的配置档钉住记账目标，缺省时退回当前活跃档（如工具箱/抄作业）
        subTaskHandler.beginSession(profileId?.takeIf { it.isNotEmpty() } ?: taskChainState.profileId.value)
        toolboxResultCollector.onSessionStart()
        onSessionStarted?.invoke()
        sessionLogger.appendAndWait(startMessage, LogLevel.INFO)
        preflightLogs.forEach { (text, level) ->
            sessionLogger.appendAndWait(text.resolve(context), level)
        }
        sessionLogger.appendAndWait(fetchDeviceMemoryInfo(), LogLevel.INFO)
        val eyeProtection = EyeProtectionDetector.detect(context)
        if (eyeProtection.isEnabled) {
            val eyeProtectionMsg = context.getString(
                R.string.task_start_eye_protection_warning_log,
                eyeProtection.source.orEmpty()
            )
            sessionLogger.appendAndWait(eyeProtectionMsg, LogLevel.WARNING)
            Timber.w("isEyeProtectionEnabled at runtime: true (source=%s)", eyeProtection.source)
        }
        if (XiaomiAdbInput.isRestricted()) {
            sessionLogger.appendAndWait(
                context.getString(R.string.task_start_adb_input_restricted_warning_log),
                LogLevel.WARNING
            )
            Timber.w("adb input restricted at runtime (persist.security.adbinput!=1)")
        }
        logColorOsPermissionMonitorStatus(ColorOsPermissionMonitorProbe.detect())

        return withContext(Dispatchers.IO) {
            // 上一轮的标记不能吞掉这一轮的失败上报
            startEndedByDeath.set(false)
            startUnbindMark = RemoteServiceManager.explicitUnbindCount
            checkPreconditions(mode, clientType)?.let { return@withContext it }

            var enteredStarting = false
            try {
                grantSelfBatteryExemption()
                setRunState(MaaExecutionState.STARTING)
                enteredStarting = true
                useRemoteService(reason = "task-start") { service ->
                    if (mode == RunMode.BACKGROUND
                        && runCatching { service.isSmartResolutionEnabled() }.getOrDefault(false)
                    ) {
                        sessionLogger.appendAndWait(
                            context.getString(R.string.task_start_smart_resolution_warning_log),
                            LogLevel.WARNING
                        )
                        Timber.w("smart resolution enabled at runtime (low_resolution_switch=1)")
                    }
                    val maa = resourceLoader.loadedCoreOrNull()
                        ?: return@useRemoteService failStart(
                            context.getString(R.string.runlog_resource_load_failed),
                            "CORE_NOT_LOADED",
                            StartResult.ResourceError(IllegalStateException("MaaCore worker exited after resource load")),
                        )
                    ensureMaaInstance(maa)?.let { return@useRemoteService it }

                    setupDisplayAndConnect(
                        service,
                        maa,
                        mode,
                        clientType,
                        displayBackend,
                    )?.let { return@useRemoteService it }
                    callbackGate.set(CallbackGate.NORMAL)
                    val result = appendTasksAndStart(
                        maa, tasks, fallbacks, successMessage, mode, runDurationLimitMinutes,
                    )
                    if (result is StartResult.Success) {
                        taskChainState.saveLastUsedClientType(clientType)
                    }
                    result
                }
            } catch (e: CancellationException) {
                if (_state.value == MaaExecutionState.STARTING) {
                    setRunState(MaaExecutionState.IDLE)
                }
                throw e
            } catch (e: RemoteCallStuckException) {
                Timber.e(e, "Elevated service stuck during start")
                // STARTING 前卡死时没开新一轮，先 beginRun 刷新 token，否则启动失败通知会被吞
                if (!enteredStarting) liveCoordinator.beginRun()
                failStart(
                    context.getString(R.string.runlog_remote_call_stuck), "REMOTE_CALL_STUCK",
                    StartResult.RemoteCallStuck,
                    cause = e,
                )
            } catch (e: Exception) {
                Timber.e(e, "Failed to acquire remote service during start")
                rejectStart(
                    context.getString(R.string.runlog_remote_connect_failed, e.message ?: ""),
                    "REMOTE_ACCESS_UNAVAILABLE",
                    StartResult.RemoteAccessUnavailable(RemoteAccessCoordinator.configuredBackend()),
                    cause = e,
                )
            }
        }
    }

    private suspend fun resolveAndSetResolution(
        service: RemoteService,
        clientType: String
    ): DefaultDisplayConfig.Resolution {
        val preference = appSettings.backgroundResolution.value
        val r = DefaultDisplayConfig.resolveResolution(clientType, preference)
        // 屏还在时改分辨率会重建采集，同样可能卡在 native 收尾
        service.bounded("setVirtualDisplayResolution") { it.setVirtualDisplayResolution(r.width, r.height, r.dpi) }
        Timber.i(
            "Virtual display resolution: %dx%d@%d for client=%s, pref=%s",
            r.width,
            r.height,
            r.dpi,
            clientType,
            preference
        )
        _displayResolution.value = r
        return r
    }

    private fun buildConnectConfig(width: Int, height: Int, displayId: Int): String {
        return buildJsonObject {
            // 与 worker dlopen libmaaworker 的路径一致，ControlUnit 拿到的是同一个已加载实例
            put("library_path", File(context.applicationInfo.nativeLibraryDir, "libmaaworker.so").absolutePath)
            put("screen_resolution", buildJsonObject {
                put("width", width)
                put("height", height)
            })
            put("display_id", displayId)
            put("force_stop", true)
        }.toString()
    }


    internal suspend fun logColorOsPermissionMonitorStatus(
        colorOsMonitor: ColorOsPermissionMonitor.DetectionResult,
    ) {
        if (colorOsMonitor.source == ColorOsPermissionMonitor.Source.NON_COLOROS) return
        val skippedWarning = appSettings.skipColorOsPermissionMonitorWarning.value
        val muteActive = gameMuteCoordinator.isMuted.value
        sessionLogger.appendToFileOnly(
            "[Env] coloros_permission_monitor restricted=${colorOsMonitor.isRestricted} remind=${colorOsMonitor.shouldRemind} skipped=$skippedWarning muted=$muteActive source=${colorOsMonitor.source} prop=${colorOsMonitor.rawProp}"
        )
        if (colorOsMonitor.shouldRemind && muteActive) {
            sessionLogger.appendAndWait(
                context.getString(R.string.task_start_coloros_permission_monitor_warning_log),
                LogLevel.WARNING,
            )
            Timber.w(
                "coloros permission monitor restricted at runtime with mute active (skipped=%s, source=%s, prop=%s)",
                skippedWarning,
                colorOsMonitor.source,
                colorOsMonitor.rawProp,
            )
        }
    }

    private fun fetchDeviceMemoryInfo(): String {
        return try {
            val am = context.getSystemService(android.app.ActivityManager::class.java)
                ?: return context.getString(R.string.task_start_device_memory_unavailable)
            val mi = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val mb = 1024L * 1024
            val availMb = mi.availMem / mb
            val totalMb = mi.totalMem / mb
            val usedPercent = if (totalMb > 0) (totalMb - availMb) * 100 / totalMb else 0
            val base = context.getString(
                R.string.task_start_device_memory, availMb, totalMb, usedPercent
            )
            if (mi.lowMemory) base + context.getString(R.string.task_start_device_memory_low) else base
        } catch (e: Exception) {
            Timber.w(e, "读取设备内存信息失败")
            context.getString(R.string.task_start_device_memory_unavailable)
        }
    }

    suspend fun stop(origin: StopOrigin = StopOrigin.USER): StopResult {
        // 先记来源再切状态，TaskEndRegistry 在 STOPPING→IDLE 边沿读取
        lastStopOrigin = origin
        val autoAbort = origin == StopOrigin.ORCHESTRATION_ABORT ||
            (origin == StopOrigin.PREEMPTED && OrchestrationExecution.isActive && OrchestrationExecution.skipRequested)
        if (autoAbort && OrchestrationExecution.isActive &&
            (origin == StopOrigin.ORCHESTRATION_ABORT || OrchestrationExecution.skipRequested)
        ) {
            preemptedErrors = OrchestrationExecution.errorTasks()
                .ifEmpty { listOf(if (OrchestrationExecution.skipRequested) "切号失败" else "执行超时") }
        } else {
            preemptedErrors = emptyList()
        }
        if (origin == StopOrigin.USER && OrchestrationExecution.isActive) OrchestrationExecution.noteUserStop()
        telemetry.onStopRequested(origin)
        setRunState(MaaExecutionState.STOPPING)
        return performStop()
    }

    private suspend fun performStop(): StopResult {
        sessionLogger.appendAndWait(context.getString(R.string.runlog_task_stopping), LogLevel.INFO)

        return withContext(Dispatchers.IO) {
            try {
                val maa = coreSession.getOrNull()
                    ?: return@withContext finishStop(StopResult.Success)
                if (!maa.Running()) {
                    return@withContext finishStop(StopResult.Success)
                }

                if (!maa.Stop()) {
                    restartStuckCore()
                    return@withContext finishStop(StopResult.Failed)
                }

                // 轮询等待 Core 真正停止，60 秒超时
                var elapsed = 0
                while (maa.Running() && elapsed < 60_000) {
                    delay(100)
                    elapsed += 100
                }

                if (maa.Running()) {
                    restartStuckCore()
                    finishStop(StopResult.Failed)
                } else {
                    finishStop(StopResult.Success)
                }
            } catch (e: RemoteException) {
                // 进程已死，Core 随之没了；不收尾会卡在 STOPPING
                Timber.w(e, "performStop: elevated service gone")
                finishStop(StopResult.Success)
            } catch (e: Exception) {
                // 真取消照抛；等连接超时、未授权、连接出错时 Core 停没停不确定
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                Timber.w(e, "performStop: remote service unavailable")
                finishStop(StopResult.Failed)
            }
        }
    }

    // 后台模式随会话启停的监视器：游戏存活/漂移看门狗、帧率、虚拟屏保活
    private fun startBackgroundMonitors() {
        appWatchdog.startWatching()
        gameFpsWatcher.start()
        setUserActivityKeepAlive(true)
    }

    private fun stopBackgroundMonitors() {
        appWatchdog.stopWatching()
        gameFpsWatcher.stop()
        stopRemoteMonitors()
    }

    private fun stopRemoteMonitors() {
        // 残影守卫由 worker 开关，特权侧在它退出时兜底关闭
        setUserActivityKeepAlive(false)
    }

    private fun setUserActivityKeepAlive(enabled: Boolean) {
        keepAliveScope.launch {
            runCatching { RemoteServiceManager.getInstanceOrNull()?.setUserActivityKeepAlive(enabled) }
                .onFailure { Timber.w(it, "setUserActivityKeepAlive(%s) failed", enabled) }
        }
    }

    private suspend fun finishStop(result: StopResult): StopResult {
        setRunState(MaaExecutionState.IDLE)
        val status = when {
            lastStopOrigin in setOf(StopOrigin.PREEMPTED, StopOrigin.ORCHESTRATION_ABORT) &&
                preemptedErrors.isNotEmpty() -> "ERROR"
            result is StopResult.Success -> "STOPPED"
            else -> "STOP_FAILED"
        }
        sessionLogger.append(
            context.getString(R.string.runlog_task_stopped, status),
            if (result is StopResult.Success) LogLevel.INFO else LogLevel.ERROR
        )
        sessionLogger.endSession(status)
        notificationCenter.notifyTaskStopped(lastStopOrigin)
        return result
    }

    suspend fun stopVirtualDisplay() {
        backgroundGame.value = null
        try {
            stopBackgroundMonitors()
            _displayResolution.value = defaultResolution
            _backgroundDisplayId.value = DefaultDisplayConfig.DISPLAY_NONE
            withContext(Dispatchers.IO) {
                val service = RemoteServiceManager.getInstanceOrNull()
                    ?: return@withContext
                try {
                    service.bounded("stopVirtualDisplay") { it.stopVirtualDisplay() }
                } catch (e: RemoteCallStuckException) {
                    telemetry.onRemoteCallStuck(e.call, e.threadDump)
                } catch (e: RemoteException) {
                    // 进程已死，虚拟屏随之销毁
                    Timber.w(e, "stopVirtualDisplay: elevated service gone")
                }
            }
        } finally {
            withContext(NonCancellable) {
                if (!gameMuteCoordinator.unmute()) {
                    Timber.w("Virtual display close did not restore managed game audio; retry pending")
                }
            }
        }
    }

    private suspend fun <R> RemoteService.bounded(
        call: String,
        timeoutMs: Long = DISPLAY_CALL_TIMEOUT_MS,
        block: (RemoteService) -> R,
    ): R = RemoteServiceManager.callOrRestart(
        this, call, timeoutMs,
        onAbandoned = { telemetry.onRemoteCallStuck(it.call, it.threadDump) },
        block = block,
    )
}

// 海外服的游戏在 VDM 屏上一启动就崩（#387），AUTO 暂不升级
private val OVERSEAS_CLIENTS = setOf("YoStarEN", "YoStarJP", "YoStarKR", "txwy")

internal fun backendForClient(backend: VirtualDisplayBackend, clientType: String): VirtualDisplayBackend =
    if (backend == VirtualDisplayBackend.AUTO && clientType in OVERSEAS_CLIENTS) VirtualDisplayBackend.LEGACY
    else backend

// AsyncConnect 回调最多等 9.5s（线上见过 3.8s 才连上）：每 1.5s 补拉一次，最后再等 0.5s
private const val CONNECT_POLL_MS = 1_500L
private const val CONNECT_POLL_ROUNDS = 6
private const val CONNECT_CATCHUP_TIMEOUT_MS = 500L
private const val CORE_IDLE_WAIT_MS = 2_000L
private const val CORE_IDLE_POLL_MS = 25L

// 常规调用毫秒级，授权含 shell 命令；15s 没回视为卡死
private const val DISPLAY_CALL_TIMEOUT_MS = 15_000L

// VDM 关联最长 17s，另加逐档回退
private const val START_DISPLAY_TIMEOUT_MS = 30_000L

private val EXIT_TIME = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)

// 虚拟屏上要等钉屏校验 10s 和首帧 5s
private const val LAUNCH_GAME_TIMEOUT_MS = 30_000L
