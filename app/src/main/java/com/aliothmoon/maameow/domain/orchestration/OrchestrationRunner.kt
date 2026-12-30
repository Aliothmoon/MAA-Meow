package com.aliothmoon.maameow.domain.orchestration

import android.content.Context
import com.aliothmoon.maameow.data.model.LogLevel
import com.aliothmoon.maameow.data.model.TaskChainNode
import com.aliothmoon.maameow.data.model.WakeUpConfig
import com.aliothmoon.maameow.data.preferences.Orchestration
import com.aliothmoon.maameow.data.preferences.OrchestrationStore
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.launch.StartTaskChainUseCase
import com.aliothmoon.maameow.domain.service.MaaCompositionService
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import com.aliothmoon.maameow.domain.service.TaskEndRegistry
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.domain.state.isIdle
import com.aliothmoon.maameow.domain.usecase.TaskStartContext
import com.aliothmoon.maameow.domain.usecase.TaskStartMode
import com.aliothmoon.maameow.schedule.model.ExecutionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 编排执行期间的跨组件共享标记。
 * TaskChainHandler / MaaCompositionService 读取它来：
 *  - 保持界面与日志可见，但抑制「中间档出错」的失败通知（整条编排不因某档出错而中断）
 *  - 让 Runner 知道当前档是否出过错、是否被手动停止
 */
object OrchestrationExecution {
    @Volatile
    var isActive: Boolean = false

    @Volatile
    var currentStepHadError: Boolean = false

    @Volatile
    var currentStepEndedByUser: Boolean = false

    /** 当前档需要提前结束（如切号失败），由 Runner 中止该档并继续下一档 */
    @Volatile
    var skipRequested: Boolean = false

    private val errorTasks = java.util.Collections.synchronizedList(mutableListOf<String>())

    fun resetStep() {
        currentStepHadError = false
        currentStepEndedByUser = false
        skipRequested = false
        errorTasks.clear()
    }

    fun noteTaskError(taskName: String) {
        currentStepHadError = true
        if (!errorTasks.contains(taskName)) errorTasks.add(taskName)
    }

    fun noteUserStop() {
        currentStepEndedByUser = true
    }

    fun requestSkip() {
        skipRequested = true
    }

    fun errorTasks(): List<String> = synchronized(errorTasks) { errorTasks.toList() }

    /**
     * 只认已启用的开始唤醒节点。
     * 任务链分析会过滤掉禁用节点；若这里回退到禁用节点，运行器会误以为能切号，
     * 实际 Core 不会收到切号任务，从而在旧账号上执行本档任务。
     */
    fun effectiveWakeUp(chain: List<TaskChainNode>): WakeUpConfig? =
        chain.firstOrNull { it.enabled && it.config is WakeUpConfig }?.config as? WakeUpConfig
}

/** 编排一轮执行的结果，定时编排据此决定整体终局与日志 */
data class OrchestrationRunSummary(
    val completed: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    /** 是否至少成功启动了其中一档（含仅旁路任务完成） */
    val startedAny: Boolean = false,
    /** 最近一次被配置校验拒绝的终局，供定时侧保留更精确的失败结果 */
    val lastStartFailure: ExecutionResult? = null,
)

enum class OrchestrationPhase {
    CHECKING, WAITING_IDLE, STARTING, RUNNING
}

sealed interface OrchestrationRunState {
    data object Idle : OrchestrationRunState

    data class Running(
        val orchestrationId: String,
        val orchestrationName: String,
        /** 0-based 当前档下标 */
        val index: Int,
        val total: Int,
        val profileName: String = "",
        val accountName: String = "",
        val phase: OrchestrationPhase = OrchestrationPhase.CHECKING,
    ) : OrchestrationRunState
}

/**
 * 顺序编排执行器：依次切换配置档并跑完整条任务链。
 * 规则：档没填账号 / 客户端不支持切号 / 与上一档客户端不同 / 启动被拒 / 执行中任何出错，
 * 都只记一行日志并跳过该档，继续下一档；整条编排不被视为失败。
 */
class OrchestrationRunner(
    private val context: Context,
    private val store: OrchestrationStore,
    private val chainState: TaskChainState,
    private val startUseCase: StartTaskChainUseCase,
    private val composition: MaaCompositionService,
    private val sessionLogger: MaaSessionLogger,
    private val taskEndRegistry: TaskEndRegistry,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<OrchestrationRunState>(OrchestrationRunState.Idle)
    val state: StateFlow<OrchestrationRunState> = _state.asStateFlow()

    private val _events = MutableStateFlow<List<String>>(emptyList())
    val events: StateFlow<List<String>> = _events.asStateFlow()

    @Volatile
    private var job: Job? = null

    @Volatile
    private var stopRequested = false

    /** 手动与定时共用同一把准入锁，保证同一时间只有一条编排在改共享状态 */
    private val executionMutex = Mutex()

    /** 手动 start 与定时接管的入口互斥；定时方等待接管期间不再放行新的手动编排 */
    private val admissionLock = Any()
    private var scheduledAdmissionPending = false

    /** 当前步骤是否由本运行器成功启动并仍拥有在途 Core；停止/超时只允许动自己启动的任务 */
    @Volatile
    private var ownsCore = false

    val isRunning: Boolean
        get() = executionMutex.isLocked || job?.isActive == true || _state.value != OrchestrationRunState.Idle

    fun start(orchestrationId: String) {
        synchronized(admissionLock) {
            if (scheduledAdmissionPending || !executionMutex.tryLock()) return
            stopRequested = false
            _events.value = emptyList()
            val newJob = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    runOrchestration(orchestrationId)
                } finally {
                    job = null
                    executionMutex.unlock()
                }
            }
            job = newJob
            newJob.start()
        }
    }

    fun stop() {
        if (!isRunning) return
        stopRequested = true
        log("⏹ 已请求停止编排")
        // 还在等待/校验/启动准备阶段时尚未拥有 Core；此时只置停止标记，
        // 不能停掉用户或其他流程正在运行的任务。
        if (!ownsCore) return
        scope.launch {
            runCatching {
                if (ownsCore && !composition.state.value.isIdle) {
                    composition.stop(MaaCompositionService.StopOrigin.USER)
                }
            }.onFailure { Timber.w(it, "OrchestrationRunner: stop failed") }
        }
    }

    private fun log(line: String) {
        val text = "${SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())}  $line"
        _events.value = (_events.value + text).takeLast(MAX_EVENTS)
        runCatching { Timber.i("Orchestration: %s", line) }
    }

    private fun appendRunLog(line: String, isError: Boolean = false) {
        runCatching {
            sessionLogger.append(line, if (isError) LogLevel.ERROR else LogLevel.INFO)
        }
    }

    private suspend fun runOrchestration(orchestrationId: String) {
        val config = store.orchestrations.value.firstOrNull { it.id == orchestrationId }
        if (config == null) {
            log("编排不存在或已删除")
            return
        }
        executeOrchestration(config, scheduledContext = null, scheduleLabel = null)
    }

    /**
     * 定时/外部调度入口：在调用方协程内按顺序执行整条编排并等待完成。
     * [startContext] 由 LaunchPipeline 构造，第一档 Core 启动携带唤醒/解锁信息，后续档不再重复。
     * 编排不存在返回 null；取消时抛出 CancellationException，由流水线按取消收尾。
     */
    suspend fun runScheduled(
        orchestrationId: String,
        startContext: TaskStartContext,
        scheduleLabel: String,
    ): OrchestrationRunSummary? {
        // 定时（含强制接管）优先于仍在跑的手动编排：先取消并等待旧运行退出，
        // 再通过共享准入锁独占执行，避免两轮同时切换配置档、改写共享状态。
        synchronized(admissionLock) { scheduledAdmissionPending = true }
        try {
            cancelManualExecution()
            return executionMutex.withLock {
                synchronized(admissionLock) { scheduledAdmissionPending = false }
                val config = store.orchestrations.value.firstOrNull { it.id == orchestrationId }
                    ?: return@withLock null
                stopRequested = false
                _events.value = emptyList()
                executeOrchestration(config, startContext, scheduleLabel)
            }
        } finally {
            synchronized(admissionLock) { scheduledAdmissionPending = false }
        }
    }

    private suspend fun cancelManualExecution() {
        while (true) {
            val current = job ?: return
            if (!current.isActive) return
            current.cancel(CancellationException("OrchestrationRunner: superseded by scheduled orchestration"))
            current.join()
            if (job == null) return
        }
    }

    /**
     * 停止本运行器拥有的 Core 并等它真正空闲。
     * 只处理 STARTING/RUNNING；已经在 STOPPING 时等待收尾，不重复发起停止。
     */
    private suspend fun stopOwnedCoreAndWait(origin: MaaCompositionService.StopOrigin) {
        if (!ownsCore) return
        try {
            val state = composition.state.value
            if (state == MaaExecutionState.STARTING || state == MaaExecutionState.RUNNING) {
                composition.stop(origin)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "OrchestrationRunner: stop owned core failed")
        }
        val idle = withTimeoutOrNull(WAIT_IDLE_TIMEOUT_MS) { composition.state.first { it.isIdle } }
        if (idle == null) {
            Timber.w("OrchestrationRunner: core did not become idle after stop, origin=%s", origin)
        }
        ownsCore = false
    }

    private suspend fun executeOrchestration(
        config: Orchestration,
        scheduledContext: TaskStartContext?,
        scheduleLabel: String?,
    ): OrchestrationRunSummary {
        taskEndRegistry.beginOrchestrationHold()
        OrchestrationExecution.isActive = true
        OrchestrationExecution.resetStep()
        lastClientTypeValue = null
        var completed = 0
        var skipped = 0
        var failed = 0
        var startedAny = false
        var firstCoreStarted = false
        var lastStartFailure: ExecutionResult? = null

        try {
            // 配置档列表尚未加载完成时读到的空列表不代表用户删光了配置档
            chainState.isLoaded.first { it }
            log("开始编排「${config.name}」：共 ${config.steps.size} 档")
            if (config.steps.isEmpty()) {
                log("编排里还没有配置档，跳过全部")
            }
            for (index in config.steps.indices) {
                if (stopRequested) break
                val step = config.steps[index]
                val profile = chainState.profiles.value.firstOrNull { it.id == step.profileId }
                val ordinal = index + 1
                if (profile == null) {
                    skipped++
                    log("[$ordinal/${config.steps.size}] 配置档已被删除，跳过")
                    continue
                }
                val wake = OrchestrationExecution.effectiveWakeUp(profile.chain)
                val account = wake?.accountName?.trim().orEmpty()
                _state.value = OrchestrationRunState.Running(
                    orchestrationId = config.id,
                    orchestrationName = config.name,
                    index = index,
                    total = config.steps.size,
                    profileName = profile.name,
                    accountName = account,
                    phase = OrchestrationPhase.CHECKING,
                )

                // 1. 没填账号 → 当跳过处理
                if (wake == null || account.isEmpty()) {
                    skipped++
                    log("[$ordinal/${config.steps.size}] 「${profile.name}」未填写账号，跳过")
                    continue
                }
                // 2. 客户端不支持自动切号
                if (wake.clientType !in WakeUpConfig.ACCOUNT_SWITCH_CLIENT_TYPES) {
                    skipped++
                    log("[$ordinal/${config.steps.size}] 「${profile.name}」客户端 ${wake.clientType} 不支持自动切换账号，跳过")
                    continue
                }
                // 3. 同一编排里客户端必须一致（切换客户端要重启游戏 / ADB 包名变更，视为无法切号）
                // 第一档不与“当前活动配置档”比较：首档本来就要切到自己的客户端；只与前面实际启动过的档比较
                val lastClientType = lastClientType()
                if (lastClientType != null && lastClientType != wake.clientType) {
                    skipped++
                    log("[$ordinal/${config.steps.size}] 「${profile.name}」客户端 ${wake.clientType} 与上一档 $lastClientType 不同，无法自动切换账号，跳过")
                    continue
                }

                // 4. 等上一档完全空闲
                _state.value = (_state.value as OrchestrationRunState.Running).copy(phase = OrchestrationPhase.WAITING_IDLE)
                val idle = withTimeoutOrNull(WAIT_IDLE_TIMEOUT_MS) {
                    while (true) {
                        if (stopRequested) return@withTimeoutOrNull false
                        if (composition.state.value.isIdle) return@withTimeoutOrNull true
                        delay(100L)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    true
                }
                if (stopRequested) break
                if (idle != true) {
                    skipped++
                    log("[$ordinal/${config.steps.size}] 等待空闲超时，跳过「${profile.name}」")
                    continue
                }

                // 5. 切到该配置档（任务列表、回调归属、子任务都按当前档走），再启动
                val switched = try {
                    chainState.switchProfile(profile.id)
                    chainState.profileId.value == profile.id
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "OrchestrationRunner: switchProfile failed")
                    false
                }
                if (!switched) {
                    skipped++
                    log("[$ordinal/${config.steps.size}] 「${profile.name}」切换配置档失败（可能已被删除），跳过")
                    continue
                }
                if (stopRequested) break
                OrchestrationExecution.resetStep()

                _state.value = (_state.value as OrchestrationRunState.Running).copy(phase = OrchestrationPhase.STARTING)
                log("[$ordinal/${config.steps.size}] 「${profile.name}」账号 ${maskAccount(account)} 开始执行")
                appendRunLog("编排「${config.name}」：开始执行配置档「${profile.name}」（账号 ${maskAccount(account)}）")

                val context = if (scheduledContext != null) {
                    if (firstCoreStarted) {
                        scheduledContext.copy(profileId = profile.id, coldWake = null, trigger = null)
                    } else {
                        scheduledContext.copy(profileId = profile.id)
                    }
                } else {
                    TaskStartContext(
                        mode = TaskStartMode.MANUAL,
                        profileId = profile.id,
                    )
                }
                val result = try {
                    startUseCase(
                        chain = profile.chain,
                        profileRunDurationLimitMinutes = profile.runDurationLimitMinutes,
                        context = context,
                        scheduleLabel = scheduleLabel ?: config.name,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "OrchestrationRunner: start threw")
                    null
                }

                when (result) {
                    null -> {
                        skipped++
                        log("[$ordinal/${config.steps.size}] 「${profile.name}」启动异常，跳过")
                    }

                    is StartTaskChainUseCase.Result.Failed -> {
                        skipped++
                        lastStartFailure = result.executionResult
                        log("[$ordinal/${config.steps.size}] 「${profile.name}」启动被拒（${result.executionResult}），跳过")
                    }

                    is StartTaskChainUseCase.Result.SuccessWithoutCore -> {
                        completed++
                        startedAny = true
                        log("[$ordinal/${config.steps.size}] 「${profile.name}」无核心任务，仅旁路任务完成")
                    }

                    StartTaskChainUseCase.Result.Success -> {
                        ownsCore = true
                        startedAny = true
                        firstCoreStarted = true
                        lastClientTypeValue = wake.clientType
                        runCatching { chainState.saveLastUsedClientType(wake.clientType) }
                        runCatching { chainState.flush() }
                        _state.value = (_state.value as OrchestrationRunState.Running).copy(phase = OrchestrationPhase.RUNNING)

                        // 启动准备期间（可能还在等热更新/元数据）用户按了停止：
                        // 此时 ownsCore 已置位，立即停掉刚启动的 Core，不再进入正常的等待计时。
                        if (stopRequested) {
                            log("[$ordinal/${config.steps.size}] 「${profile.name}」已手动停止")
                            stopOwnedCoreAndWait(MaaCompositionService.StopOrigin.USER)
                            break
                        }

                        val terminal = awaitStepEnd(timeoutMs = MAX_STEP_MS)
                        if (stopRequested || OrchestrationExecution.currentStepEndedByUser) {
                            log("[$ordinal/${config.steps.size}] 「${profile.name}」已手动停止")
                            stopOwnedCoreAndWait(MaaCompositionService.StopOrigin.USER)
                        } else if (terminal == StepWaitResult.SkipRequested) {
                            failed++
                            val tasks = OrchestrationExecution.errorTasks().joinToString("、").ifEmpty { "切号失败" }
                            log("[$ordinal/${config.steps.size}] 「${profile.name}」$tasks，跳过该档，继续下一档")
                            stopOwnedCoreAndWait(MaaCompositionService.StopOrigin.ORCHESTRATION_ABORT)
                        } else if (terminal == StepWaitResult.Timeout) {
                            skipped++
                            log("[$ordinal/${config.steps.size}] 「${profile.name}」执行超时，已停止该档，继续下一档")
                            stopOwnedCoreAndWait(MaaCompositionService.StopOrigin.ORCHESTRATION_ABORT)
                        } else if (OrchestrationExecution.currentStepHadError) {
                            failed++
                            val tasks = OrchestrationExecution.errorTasks().joinToString("、")
                            log("[$ordinal/${config.steps.size}] 「${profile.name}」执行中出错（${tasks.ifEmpty { "未知任务" }}），跳过该档，继续下一档")
                            ownsCore = false
                        } else {
                            completed++
                            log("[$ordinal/${config.steps.size}] 「${profile.name}」执行完成")
                            ownsCore = false
                        }
                    }
                }
                if (stopRequested) break
            }
        } catch (e: CancellationException) {
            // 两轮编排互斥接管：被取消的一方若已拥有 Core，必须停掉并等空闲后再退出，
            // 否则新一轮切档时旧 Core 还在写共享状态。
            if (ownsCore) {
                withContext(NonCancellable) {
                    stopOwnedCoreAndWait(MaaCompositionService.StopOrigin.PREEMPTED)
                }
            }
            throw e
        } catch (e: Exception) {
            Timber.w(e, "OrchestrationRunner: unexpected")
            log("编排执行出现异常：${e.message}")
        } finally {
            ownsCore = false
            OrchestrationExecution.isActive = false
            OrchestrationExecution.resetStep()
            _state.value = OrchestrationRunState.Idle
            log("编排「${config.name}」结束：完成 $completed，跳过 $skipped，出错 $failed")
            // 没有在途 Core 启动失败时也尝试释放，避免一次异常把后续所有结束事件永久扣住
            taskEndRegistry.endOrchestrationHold()
        }
        return OrchestrationRunSummary(
            completed = completed,
            skipped = skipped,
            failed = failed,
            startedAny = startedAny,
            lastStartFailure = lastStartFailure,
        )
    }

    private sealed interface StepWaitResult {
        data object Ended : StepWaitResult
        data object Timeout : StepWaitResult
        data object SkipRequested : StepWaitResult
    }

    /** 等本档结束（回到空闲）、需要跳过或超时；忽略中途 STATE 抖动（STARTING→RUNNING） */
    private suspend fun awaitStepEnd(timeoutMs: Long): StepWaitResult {
        // 先给状态机一点时间离开空闲（正常 Success 后已进入 STARTING/RUNNING）
        withTimeoutOrNull(LEAVE_IDLE_TIMEOUT_MS) { composition.state.first { !it.isIdle } }
        val result = withTimeoutOrNull(timeoutMs) {
            while (true) {
                if (OrchestrationExecution.skipRequested) return@withTimeoutOrNull StepWaitResult.SkipRequested
                if (composition.state.value.isIdle) return@withTimeoutOrNull StepWaitResult.Ended
                delay(200L)
            }
            @Suppress("UNREACHABLE_CODE")
            StepWaitResult.Ended
        }
        return result ?: StepWaitResult.Timeout
    }

    @Volatile
    private var lastClientTypeValue: String? = null

    private fun lastClientType(): String? {
        // 只以本编排中前面实际启动成功的档为准；首档不继承系统最近使用客户端
        return lastClientTypeValue
    }

    private fun markClientTypeUsed(clientType: String) {
        lastClientTypeValue = clientType
    }

    private fun maskAccount(account: String): String {
        if (account.length <= 2) return account
        return account.take(2) + "***"
    }

    companion object {
        private const val MAX_EVENTS = 40
        private const val WAIT_IDLE_TIMEOUT_MS = 90_000L
        private const val LEAVE_IDLE_TIMEOUT_MS = 30_000L
        private const val MAX_STEP_MS = 6 * 60 * 60 * 1000L
    }
}
