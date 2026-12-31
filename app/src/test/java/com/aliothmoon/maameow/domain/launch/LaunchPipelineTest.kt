package com.aliothmoon.maameow.domain.launch

import android.content.Intent
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.TaskChainNode
import com.aliothmoon.maameow.data.model.TaskProfile
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.Orchestration
import com.aliothmoon.maameow.data.preferences.OrchestrationStep
import com.aliothmoon.maameow.data.preferences.OrchestrationStore
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.models.RunMode
import com.aliothmoon.maameow.domain.models.UnlockCredential
import com.aliothmoon.maameow.domain.orchestration.OrchestrationRunSummary
import com.aliothmoon.maameow.domain.orchestration.OrchestrationRunner
import com.aliothmoon.maameow.domain.service.DeviceShutdown
import com.aliothmoon.maameow.domain.service.MaaCompositionService
import com.aliothmoon.maameow.domain.service.MaaNotificationCenter
import com.aliothmoon.maameow.domain.service.RunLaunchSource
import com.aliothmoon.maameow.domain.service.ScreenPowerController
import com.aliothmoon.maameow.domain.service.ScreenSaverController
import com.aliothmoon.maameow.domain.service.TaskEndRegistry
import com.aliothmoon.maameow.domain.service.RunTrigger
import com.aliothmoon.maameow.domain.service.RunTriggerSource
import com.aliothmoon.maameow.domain.service.UnlockAttempt
import com.aliothmoon.maameow.domain.service.UnlockGestureReader
import com.aliothmoon.maameow.domain.service.WakeCredentialSource
import com.aliothmoon.maameow.domain.service.WakeUnlockEngine
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.domain.usecase.TaskStartContext
import com.aliothmoon.maameow.domain.usecase.TaskStartMode
import com.aliothmoon.maameow.schedule.data.ScheduleStrategyRepository
import com.aliothmoon.maameow.schedule.model.ExecutionResult
import com.aliothmoon.maameow.schedule.service.ScheduleTriggerLogger
import com.aliothmoon.maameow.utils.i18n.UiText
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 驱动真实 [LaunchPipeline] 入口，验证互斥 / 模式 / keyguard / 幂等 / force。
 */
class LaunchPipelineTest {

    private lateinit var scope: CoroutineScope
    private lateinit var mutex: LaunchMutex
    private lateinit var settings: AppSettingsManager
    private lateinit var wake: WakeUnlockEngine
    private lateinit var gestures: UnlockGestureReader
    private lateinit var chainState: TaskChainState
    private lateinit var composition: MaaCompositionService
    private lateinit var logger: ScheduleTriggerLogger
    private lateinit var logSession: ScheduleTriggerLogger.Session
    private lateinit var repository: ScheduleStrategyRepository
    private lateinit var startTaskChain: StartTaskChainUseCase
    private lateinit var orchestrationStore: OrchestrationStore
    private lateinit var orchestrationRunner: OrchestrationRunner
    private lateinit var screenSaver: ScreenSaverController
    private lateinit var taskEndRegistry: TaskEndRegistry
    private lateinit var deviceShutdown: DeviceShutdown
    private lateinit var notificationCenter: MaaNotificationCenter

    private val keyguardLocked = java.util.concurrent.atomic.AtomicBoolean(false)
    private val deviceLocked = java.util.concurrent.atomic.AtomicBoolean(false)
    private val screenInteractive = java.util.concurrent.atomic.AtomicBoolean(true)
    private val startCalls = AtomicInteger(0)
    private val recorded = CopyOnWriteArrayList<ExecutionResult>()
    private val stopCalls = AtomicInteger(0)
    private val uiLaunches = AtomicInteger(0)
    private val powerOffCalls = CopyOnWriteArrayList<ScreenPowerController.Origin>()
    private val endSteps = CopyOnWriteArrayList<String>()

    @Volatile
    private var powerOffSucceeds = true

    /** 同真实实现：系统没醒着标记即作废 */
    private val screenPower = object : ScreenPowerController {
        @Volatile
        var mark: ScreenPowerController.Origin? = null

        override val poweredOff get() = mark?.takeIf { screenInteractive.get() }

        override fun powerOff(origin: ScreenPowerController.Origin): Boolean {
            powerOffCalls.add(origin)
            if (powerOffSucceeds) mark = origin
            return powerOffSucceeds
        }
    }

    @Volatile
    private var remoteBlocker: BackendBlock? = null

    private val blacklist = MutableStateFlow<Set<String>>(emptySet())
    private val foregroundProbes = AtomicInteger(0)

    @Volatile
    private var foregroundPkgs: List<String>? = null

    @Volatile
    private var probeTimesOut = false

    @Volatile
    private var lastPresentation: LaunchPresentation? = null

    private var current: LaunchPipeline? = null

    private val runMode = MutableStateFlow(RunMode.BACKGROUND)
    private val unlockType = MutableStateFlow("swipe")
    private val wakeCred = MutableStateFlow("")
    private val compositionState = MutableStateFlow(MaaExecutionState.IDLE)
    private val closeAppOnTaskEnd = MutableStateFlow(false)
    private val orchestrationLoaded = MutableStateFlow(true)
    private val orchestrationList = MutableStateFlow(emptyList<Orchestration>())

    @Volatile
    private var shutdownArmed = false
    @Volatile
    private var stopOrigin = MaaCompositionService.StopOrigin.USER
    private val profileId = MutableStateFlow("profile-1")
    private val isLoaded = MutableStateFlow(true)
    private val chain = MutableStateFlow(
        listOf(
            mockk<TaskChainNode>(relaxed = true) {
                every { enabled } returns true
            },
        ),
    )

    private fun instantCountdown(): CountdownUI = object : CountdownUI {
        override suspend fun await(
            request: LaunchRequest,
            onTick: (remainingSeconds: Int) -> Unit,
            shouldAbort: () -> Boolean,
        ): Boolean {
            onTick(1)
            lastPresentation = (current?.session?.value as? LaunchSession.InFlight)?.presentation
            return false
        }
    }

    /** 与真实倒计时一样响应取消/立即开始；[release] 模拟自然到期 */
    private fun gatedCountdown(entered: CompletableDeferred<Unit>, release: CompletableDeferred<Unit>) =
        object : CountdownUI {
            override suspend fun await(
                request: LaunchRequest,
                onTick: (remainingSeconds: Int) -> Unit,
                shouldAbort: () -> Boolean,
            ): Boolean {
                onTick(1)
                entered.complete(Unit)
                while (!release.isCompleted && !shouldAbort()) delay(10)
                return false
            }
        }

    // 虚拟时钟：driveTaskToEnd 等给 StateFlow 留的窗口、负向等待都不再真睡
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + dispatcher)
        mutex = LaunchMutex()
        startCalls.set(0)
        stopCalls.set(0)
        uiLaunches.set(0)
        screenPower.mark = null
        powerOffCalls.clear()
        powerOffSucceeds = true
        remoteBlocker = null
        blacklist.value = emptySet()
        foregroundPkgs = null
        foregroundProbes.set(0)
        probeTimesOut = false
        lastPresentation = null
        recorded.clear()
        keyguardLocked.set(false)
        deviceLocked.set(false)
        screenInteractive.set(true)
        unlockType.value = "swipe"
        runMode.value = RunMode.BACKGROUND
        compositionState.value = MaaExecutionState.IDLE
        closeAppOnTaskEnd.value = false
        stopOrigin = MaaCompositionService.StopOrigin.USER

        settings = mockk(relaxed = true) {
            every { runMode } returns this@LaunchPipelineTest.runMode
            every { closeAppOnTaskEnd } returns this@LaunchPipelineTest.closeAppOnTaskEnd
            every { wakeCredential } returns wakeCred
            every { wakeUnlockType } returns unlockType
            every { scheduleAppBlacklist } returns blacklist
        }
        wake = mockk(relaxed = true)
        givenWakeResult(WakeUnlockEngine.WakeResult.OK)
        coEvery { wake.lockAndSleep() } returns WakeUnlockEngine.WakeResult.OK

        gestures = mockk(relaxed = true)
        coEvery { gestures.readJson() } returns ""

        screenSaver = mockk(relaxed = true)
        // relaxed 的 Boolean 默认为 false
        every { screenSaver.isShowing() } returns false
        coEvery { screenSaver.show() } returns true

        chainState = mockk(relaxed = true) {
            every { isLoaded } returns this@LaunchPipelineTest.isLoaded
            every { profileId } returns this@LaunchPipelineTest.profileId
            every { chain } returns this@LaunchPipelineTest.chain
            every { profiles } returns MutableStateFlow(emptyList())
            coEvery { switchProfile(any()) } just runs
        }
        composition = mockk(relaxed = true) {
            every { state } returns compositionState
            every { lastStopOrigin } answers { stopOrigin }
            coEvery { stop(any()) } coAnswers {
                stopCalls.incrementAndGet()
                stopOrigin = firstArg()
                // STOPPING → IDLE 须留窗口，否则 StateFlow 合并
                compositionState.value = MaaExecutionState.STOPPING
                delay(100)
                compositionState.value = MaaExecutionState.IDLE
                delay(100)
                mockk(relaxed = true)
            }
            coEvery { stopVirtualDisplay() } just runs
        }
        taskEndRegistry = TaskEndRegistry(composition, scope).apply { start() }
        shutdownArmed = false
        deviceShutdown = mockk {
            every { armedFor(any()) } answers {
                shutdownArmed && firstArg<TaskEndRegistry.Reason>() != TaskEndRegistry.Reason.MANUAL
            }
        }
        logSession = mockk(relaxed = true) {
            every { append(any()) } just runs
            every { end(any(), any(), any()) } just runs
        }
        logger = mockk(relaxed = true) {
            every { open(any(), any(), any(), any()) } returns logSession
            every {
                writeClosed(
                    strategyId = any(),
                    strategyName = any(),
                    scheduledTimeMs = any(),
                    result = any(),
                    message = any(),
                    runMode = any(),
                )
            } just runs
            every { resolveMessage(any()) } answers { firstArg<UiText?>()?.toString() }
        }
        repository = mockk(relaxed = true)
        notificationCenter = mockk(relaxed = true)
        // B1: 真正挂起，确保 cancel 后仍能在 NonCancellable 下完成落库
        coEvery {
            repository.recordExecutionResult(any(), any(), any(), any())
        } coAnswers {
            yield()
            recorded.add(secondArg())
        }

        orchestrationStore = mockk {
            every { isLoaded } returns orchestrationLoaded
            every { orchestrations } returns orchestrationList
        }
        orchestrationRunner = mockk(relaxed = true)

        startTaskChain = mockk(relaxed = true)
        coEvery {
            startTaskChain.invoke(
                chain = any(),
                profileRunDurationLimitMinutes = any(),
                context = any(),
                scheduleLabel = any(),
            )
        } coAnswers {
            startCalls.incrementAndGet()
            compositionState.value = MaaExecutionState.RUNNING
            StartTaskChainUseCase.Result.Success
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    /** 被测协程与测试共用虚拟时钟：等一段让排着的状态响应都跑完，代替真实 sleep */
    private suspend fun settle() = delay(SETTLE_MS)

    private fun waker() = ScheduleWaker(
        engine = wake,
        credentials = WakeCredentialSource(settings, gestures),
        screenSaver = screenSaver,
        keyguardLocked = { keyguardLocked.get() },
        deviceLocked = { deviceLocked.get() },
        showIntent = { mockk(relaxed = true) },
    )

    private fun pipeline(
        countdown: CountdownUI = instantCountdown(),
    ) = LaunchPipeline(
        scope = scope,
        mutex = mutex,
        appSettingsManager = settings,
        wakeUnlockEngine = wake,
        waker = waker(),
        chainState = chainState,
        compositionService = composition,
        triggerLogger = logger,
        scheduleRepository = repository,
        startTaskChain = startTaskChain,
        orchestrationStore = orchestrationStore,
        orchestrationRunner = orchestrationRunner,
        countdownUI = countdown,
        screenSaver = screenSaver,
        screenPower = screenPower,
        taskEndRegistry = taskEndRegistry,
        deviceShutdown = deviceShutdown,
        notificationCenter = notificationCenter,
        keyguardLocked = { keyguardLocked.get() },
        screenInteractive = { screenInteractive.get() },
        remoteAccessBlocker = { remoteBlocker },
        foregroundPackages = {
            foregroundProbes.incrementAndGet()
            if (probeTimesOut) withTimeout(1) { delay(1_000) }
            foregroundPkgs
        },
        appLabel = { "label:$it" },
        terminateApp = { sleep -> endSteps.add("exit:$sleep") },
    ).also { current = it }

    private fun givenWakeGate(
        interactive: Boolean = true,
        keyguard: Boolean = false,
        locked: Boolean = false,
        saverShowing: Boolean = false,
        type: String = "swipe",
        pin: String = "",
        gestureJson: String = "",
    ) {
        screenInteractive.set(interactive)
        keyguardLocked.set(keyguard)
        deviceLocked.set(locked)
        every { screenSaver.isShowing() } returns saverShowing
        unlockType.value = type
        wakeCred.value = pin
        coEvery { gestures.readJson() } returns gestureJson
    }

    private fun scheduleRequest(
        id: String = "req-1",
        force: Boolean = false,
        autoSleep: Boolean = false,
        skipIfAwake: Boolean = false,
        autoScreenSaver: Boolean = false,
        hardwareScreenOff: Boolean = false,
        closeGame: Boolean = false,
        silent: Boolean = false,
        exitApp: Boolean = false,
        trigger: RunTrigger? = null,
        orchestrationId: String = "",
    ) = LaunchRequest(
        requestId = id,
        source = LaunchSource.Schedule,
        profileId = if (orchestrationId.isEmpty()) "profile-1" else "",
        orchestrationId = orchestrationId,
        displayName = "Test",
        scheduledTimeMs = 1_000L,
        forceStart = force,
        autoScreenSaver = autoScreenSaver,
        hardwareScreenOff = hardwareScreenOff,
        silentStartWhenInUse = silent,
        closeGameAfterTask = closeGame,
        exitAppAfterTask = exitApp,
        autoSleepAfterTask = autoSleep,
        skipAutoSleepIfAwake = skipIfAwake,
        strategyId = "strat-1",
        countdownSeconds = 1,
        trigger = trigger,
    )

    /** 同提权侧：解锁成了或锁屏已不在才拉界面 */
    private fun givenWakeResult(result: WakeUnlockEngine.WakeResult, onWake: () -> Unit = {}) {
        coEvery { wake.wakeAndLaunch(any(), any()) } coAnswers {
            onWake()
            val launched = secondArg<Intent?>() != null && (result.isSuccess || !keyguardLocked.get())
            if (launched) uiLaunches.incrementAndGet()
            WakeUnlockEngine.WakeLaunch(result, launched)
        }
    }

    private fun givenIdleThenWakes() {
        screenInteractive.set(false)
        givenWakeResult(WakeUnlockEngine.WakeResult.OK) { screenInteractive.set(true) }
    }

    /** StateFlow 合并，赋值间须留窗口 */
    private suspend fun driveTaskToEnd() {
        delay(200)
        compositionState.value = MaaExecutionState.RUNNING
        delay(200)
        compositionState.value = MaaExecutionState.IDLE
    }

    /** 模拟停止：STOPPING → IDLE，来源由 [origin] 决定 */
    private suspend fun driveTaskToStop(origin: MaaCompositionService.StopOrigin) {
        delay(200)
        compositionState.value = MaaExecutionState.RUNNING
        delay(200)
        stopOrigin = origin
        compositionState.value = MaaExecutionState.STOPPING
        delay(200)
        compositionState.value = MaaExecutionState.IDLE
    }

    // Shizuku 没起来时解锁注入必失败，以前被报成锁屏 / 拉起界面失败
    @Test
    fun remoteUnavailable_failsStartBeforeUnlock() = runTest(dispatcher) {
        val reason = uiTextOf(R.string.runlog_backend_unavailable, "Shizuku")
        remoteBlocker = BackendBlock(reason)
        givenWakeGate(interactive = false, keyguard = true, locked = true)

        pipeline().execute(scheduleRequest()).join()

        assertEquals(listOf(ExecutionResult.FAILED_START), recorded.toList())
        verify { logSession.end(ExecutionResult.FAILED_START, reason) }
        coVerify(exactly = 0) { wake.wakeAndLaunch(any(), any()) }
        assertEquals(0, uiLaunches.get())
        assertEquals(0, startCalls.get())
        // 界面没拉起来，toast 没人看得到
        verify(exactly = 1) {
            notificationCenter.notifyLaunchNotStarted("Test", ExecutionResult.FAILED_START, reason)
        }
    }

    // 技术原因只进触发日志，通知里不放英文串
    @Test
    fun connectFailure_detailOnlyInTriggerLog() = runTest(dispatcher) {
        val reason = uiTextOf(R.string.runlog_backend_connect_failed, "Shizuku")
        remoteBlocker = BackendBlock(reason, detail = "launcher exited early code=1")

        pipeline().execute(scheduleRequest()).join()

        verify { logSession.append(uiTextOf(R.string.schedule_log_backend_connect_cause, "launcher exited early code=1")) }
        verify { logSession.end(ExecutionResult.FAILED_START, reason) }
        verify(exactly = 1) {
            notificationCenter.notifyLaunchNotStarted("Test", ExecutionResult.FAILED_START, reason)
        }
    }

    // 强制启动若先停在跑的再查后端，后端挂了就两头落空
    @Test
    fun forceStart_remoteUnavailable_keepsRunningTask() = runTest(dispatcher) {
        compositionState.value = MaaExecutionState.RUNNING
        remoteBlocker = BackendBlock(uiTextOf(R.string.runlog_backend_unavailable, "Shizuku"))

        pipeline().execute(scheduleRequest(force = true)).join()

        assertEquals(listOf(ExecutionResult.FAILED_START), recorded.toList())
        assertEquals(0, stopCalls.get())
        assertEquals(MaaExecutionState.RUNNING, compositionState.value)
    }

    @Test
    fun forcePreempt_remoteUnavailable_keepsInFlightLaunch() = runTest(dispatcher) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val p = pipeline(countdown = gatedCountdown(entered, release))
        val first = p.execute(scheduleRequest("a"))
        withTimeout(5_000) { entered.await() }

        remoteBlocker = BackendBlock(uiTextOf(R.string.runlog_backend_unavailable, "Shizuku"))
        p.execute(scheduleRequest("b", force = true)).join()
        assertEquals(listOf(ExecutionResult.FAILED_START), recorded.toList())

        // 第一个没被抢占，照常跑完
        remoteBlocker = null
        release.complete(Unit)
        first.join()
        assertEquals(listOf(ExecutionResult.FAILED_START, ExecutionResult.STARTED), recorded.toList())
    }

    // Core 启动阶段已发过不带策略名的「任务出错」，只留带策略名的这条
    @Test
    fun coreStartFailure_replacesStartFailureNotification() = runTest(dispatcher) {
        val reason = uiTextOf(R.string.task_start_error_start_failed)
        coEvery {
            startTaskChain.invoke(
                chain = any(),
                profileRunDurationLimitMinutes = any(),
                context = any(),
                scheduleLabel = any(),
            )
        } returns StartTaskChainUseCase.Result.Failed(
            executionResult = ExecutionResult.FAILED_START,
            message = reason,
            startFailureNotified = true,
        )

        pipeline().execute(scheduleRequest()).join()

        verify(exactly = 1) {
            notificationCenter.notifyLaunchNotStarted(
                "Test", ExecutionResult.FAILED_START, reason, replacesStartFailure = true,
            )
        }
    }

    @Test
    fun remoteAvailable_launchesUiAndStarts() = runTest(dispatcher) {
        pipeline().execute(scheduleRequest()).join()

        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        assertEquals(1, uiLaunches.get())
        assertEquals(1, startCalls.get())
        verify(exactly = 0) { notificationCenter.notifyLaunchNotStarted(any(), any(), any()) }
    }

    @Test
    fun switchProfile_logsProfileName() = runTest(dispatcher) {
        profileId.value = "profile-0"
        every { chainState.profiles } returns MutableStateFlow(
            listOf(TaskProfile(id = "profile-1", name = "Daily", chain = emptyList())),
        )
        pipeline().execute(scheduleRequest()).join()
        verify { logSession.append(uiTextOf(R.string.schedule_log_switch_profile, "Daily")) }
    }

    /** 目标配置已删时退回 ID */
    @Test
    fun switchProfile_missingProfile_logsProfileId() = runTest(dispatcher) {
        profileId.value = "profile-0"
        pipeline().execute(scheduleRequest()).join()
        verify { logSession.append(uiTextOf(R.string.schedule_log_switch_profile, "profile-1")) }
    }

    @Test
    fun closeGame_naturalEnd_stopsVirtualDisplay() = runTest(dispatcher) {
        pipeline().execute(scheduleRequest(closeGame = true)).join()
        driveTaskToEnd()
        settle()
        coVerify(exactly = 1) { composition.stopVirtualDisplay() }
    }

    /** 掉线等回调侧中止视同结束，须关游戏 */
    @Test
    fun closeGame_callbackAbort_stopsVirtualDisplay() = runTest(dispatcher) {
        pipeline().execute(scheduleRequest(closeGame = true)).join()
        driveTaskToStop(MaaCompositionService.StopOrigin.CALLBACK)
        settle()
        coVerify(exactly = 1) { composition.stopVirtualDisplay() }
    }

    /** 用户手动停止保留游戏 */
    @Test
    fun closeGame_manualStop_keepsGame() = runTest(dispatcher) {
        pipeline().execute(scheduleRequest(closeGame = true)).join()
        driveTaskToStop(MaaCompositionService.StopOrigin.USER)
        delay(500)
        coVerify(exactly = 0) { composition.stopVirtualDisplay() }
    }

    /** 全局开关开启时由后台任务页负责，这里不重复关 */
    @Test
    fun closeGame_globalSettingOn_leftToTaskEndRegistry() = runTest(dispatcher) {
        closeAppOnTaskEnd.value = true
        pipeline().execute(scheduleRequest(closeGame = true)).join()
        driveTaskToEnd()
        delay(500)
        coVerify(exactly = 0) { composition.stopVirtualDisplay() }
    }

    /** 熄屏要用 RemoteService，交给退出排在关服务前，管线自己不再熄屏 */
    @Test
    fun exitApp_withAutoSleep_handsSleepToExit() = runTest(dispatcher) {
        pipeline().execute(scheduleRequest(autoSleep = true, exitApp = true)).join()
        driveTaskToEnd()
        withTimeout(5_000) { while (endSteps.isEmpty()) delay(20) }
        delay(200)
        assertEquals(listOf("exit:true"), endSteps.toList())
        coVerify(exactly = 0) { wake.lockAndSleep() }
    }

    /** 只开退出也要登记收尾；掉线中止视同结束 */
    @Test
    fun exitApp_callbackAbort_exits() = runTest(dispatcher) {
        pipeline().execute(scheduleRequest(exitApp = true)).join()
        driveTaskToStop(MaaCompositionService.StopOrigin.CALLBACK)
        withTimeout(5_000) { while (endSteps.isEmpty()) delay(20) }
        assertEquals(listOf("exit:false"), endSteps.toList())
    }

    @Test
    fun exitApp_shutdownArmed_skipsExitButSleeps() = runTest(dispatcher) {
        shutdownArmed = true
        pipeline().execute(scheduleRequest(autoSleep = true, exitApp = true)).join()
        driveTaskToEnd()
        settle()
        assertTrue(endSteps.isEmpty())
        coVerify { wake.lockAndSleep() }
    }

    @Test
    fun exitApp_manualStop_staysAlive() = runTest(dispatcher) {
        pipeline().execute(scheduleRequest(exitApp = true)).join()
        driveTaskToStop(MaaCompositionService.StopOrigin.USER)
        delay(500)
        assertTrue(endSteps.isEmpty())
    }

    @Test
    fun autoSleepWithoutSkipOption_sleepsEvenWhenAwake() = runTest(dispatcher) {
        screenInteractive.set(true)
        keyguardLocked.set(false)
        pipeline().execute(scheduleRequest(autoSleep = true)).join()
        driveTaskToEnd()
        settle()
        coVerify { wake.lockAndSleep() }
    }

    @Test
    fun autoSleepSkipIfAwake_awakeAndUnlocked_skipsSleep() = runTest(dispatcher) {
        screenInteractive.set(true)
        keyguardLocked.set(false)
        pipeline().execute(scheduleRequest(autoSleep = true, skipIfAwake = true)).join()
        driveTaskToEnd()
        delay(500)
        assertEquals(1, startCalls.get())
        coVerify(exactly = 0) { wake.lockAndSleep() }
    }

    @Test
    fun autoSleepSkipIfAwake_screenOff_stillSleeps() = runTest(dispatcher) {
        screenInteractive.set(false)
        keyguardLocked.set(false)
        pipeline().execute(scheduleRequest(autoSleep = true, skipIfAwake = true)).join()
        driveTaskToEnd()
        settle()
        coVerify { wake.lockAndSleep() }
    }

    @Test
    fun autoSleepSkipIfAwake_awakeButLocked_stillSleeps() = runTest(dispatcher) {
        screenInteractive.set(true)
        keyguardLocked.set(true)
        pipeline().execute(scheduleRequest(autoSleep = true, skipIfAwake = true)).join()
        driveTaskToEnd()
        settle()
        coVerify { wake.lockAndSleep() }
    }

    @Test
    fun autoSleepSkipIfAwake_screenOffAndLocked_stillSleeps() = runTest(dispatcher) {
        screenInteractive.set(false)
        keyguardLocked.set(true)
        pipeline().execute(scheduleRequest(autoSleep = true, skipIfAwake = true)).join()
        driveTaskToEnd()
        settle()
        coVerify { wake.lockAndSleep() }
    }

    @Test
    fun autoScreenSaver_idleDevice_showsThenHides() = runTest(dispatcher) {
        screenInteractive.set(false)
        pipeline().execute(scheduleRequest(autoScreenSaver = true)).join()
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        coVerify(exactly = 1) { screenSaver.show() }
        driveTaskToEnd()
        settle()
        coVerify(exactly = 1) { screenSaver.hide() }
    }

    @Test
    fun autoScreenSaver_foreground_neverShows() = runTest(dispatcher) {
        runMode.value = RunMode.FOREGROUND
        screenInteractive.set(false)
        pipeline().execute(scheduleRequest(autoScreenSaver = true)).join()
        assertEquals(1, startCalls.get())
        coVerify(exactly = 0) { screenSaver.show() }
    }

    @Test
    fun autoScreenSaver_awakeAndUnlocked_neverShows() = runTest(dispatcher) {
        screenInteractive.set(true)
        keyguardLocked.set(false)
        pipeline().execute(scheduleRequest(autoScreenSaver = true)).join()
        assertEquals(1, startCalls.get())
        coVerify(exactly = 0) { screenSaver.show() }
    }

    @Test
    fun autoScreenSaver_startFails_hidesImmediately() = runTest(dispatcher) {
        screenInteractive.set(false)
        coEvery {
            startTaskChain.invoke(
                chain = any(),
                profileRunDurationLimitMinutes = any(),
                context = any(),
                scheduleLabel = any(),
            )
        } returns StartTaskChainUseCase.Result.Failed(
            executionResult = ExecutionResult.FAILED_START,
            message = mockk(relaxed = true),
        )
        pipeline().execute(scheduleRequest(autoScreenSaver = true)).join()
        assertEquals(listOf(ExecutionResult.FAILED_START), recorded.toList())
        coVerify(exactly = 1) { screenSaver.show() }
        coVerify(exactly = 1) { screenSaver.hide() }
    }

    @Test
    fun autoScreenSaver_withAutoSleep_hidesBeforeSleeping() = runTest(dispatcher) {
        screenInteractive.set(false)
        pipeline().execute(scheduleRequest(autoScreenSaver = true, autoSleep = true)).join()
        driveTaskToEnd()
        settle()
        coVerify { wake.lockAndSleep() }
        coVerifyOrder {
            screenSaver.hide()
            wake.lockAndSleep()
        }
    }

    @Test
    fun autoScreenSaver_withAutoSleep_waitsForHideSuspensionBeforeSleeping() = runTest(dispatcher) {
        screenInteractive.set(false)
        val hideEntered = CompletableDeferred<Unit>()
        val hideRelease = CompletableDeferred<Unit>()
        coEvery { screenSaver.hide() } coAnswers {
            hideEntered.complete(Unit)
            hideRelease.await()
        }

        pipeline().execute(scheduleRequest(autoScreenSaver = true, autoSleep = true)).join()
        driveTaskToEnd()
        settle()

        assertTrue(hideEntered.isCompleted)
        coVerify(exactly = 0) { wake.lockAndSleep() }

        hideRelease.complete(Unit)
        settle()
        coVerify(exactly = 1) { wake.lockAndSleep() }
    }

    @Test
    fun autoScreenSaverDisabled_neverShows() = runTest(dispatcher) {
        screenInteractive.set(false)
        pipeline().execute(scheduleRequest()).join()
        assertEquals(1, startCalls.get())
        coVerify(exactly = 0) { screenSaver.show() }
    }

    @Test
    fun autoScreenSaver_showFails_doesNotArmRelease() = runTest(dispatcher) {
        screenInteractive.set(false)
        coEvery { screenSaver.show() } returns false
        pipeline().execute(scheduleRequest(autoScreenSaver = true)).join()
        driveTaskToEnd()
        delay(500)
        coVerify(exactly = 0) { screenSaver.hide() }
    }

    @Test
    fun hardwareScreenOff_powersOffAfterCountdown() = runTest(dispatcher) {
        givenIdleThenWakes()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val p = pipeline(gatedCountdown(entered, release))
        coEvery {
            startTaskChain.invoke(
                chain = any(),
                profileRunDurationLimitMinutes = any(),
                context = any(),
                scheduleLabel = any(),
            )
        } coAnswers {
            assertEquals(listOf(ScreenPowerController.Origin.SCHEDULE), powerOffCalls.toList())
            startCalls.incrementAndGet()
            compositionState.value = MaaExecutionState.RUNNING
            StartTaskChainUseCase.Result.Success
        }
        val job = p.execute(scheduleRequest(autoScreenSaver = true, hardwareScreenOff = true))
        withTimeout(5_000) { entered.await() }
        assertEquals(1, uiLaunches.get())
        assertTrue(powerOffCalls.isEmpty())
        release.complete(Unit)
        job.join()
        assertEquals(1, startCalls.get())
        coVerify(exactly = 0) { screenSaver.show() }
    }

    @Test
    fun hardwareScreenOff_cancelDuringCountdown_neverPowersOff() = runTest(dispatcher) {
        givenIdleThenWakes()
        val entered = CompletableDeferred<Unit>()
        val p = pipeline(gatedCountdown(entered, CompletableDeferred()))
        val job = p.execute(scheduleRequest(autoScreenSaver = true, hardwareScreenOff = true))
        withTimeout(5_000) { entered.await() }
        p.submit(LaunchUserEvent.Cancel)
        withTimeout(5_000) { job.join() }
        assertEquals(listOf(ExecutionResult.CANCELLED), recorded.toList())
        assertTrue(powerOffCalls.isEmpty())
        assertEquals(0, startCalls.get())
    }

    @Test
    fun hardwareScreenOff_startNow_powersOffBeforeStart() = runTest(dispatcher) {
        givenIdleThenWakes()
        val entered = CompletableDeferred<Unit>()
        val p = pipeline(gatedCountdown(entered, CompletableDeferred()))
        val job = p.execute(scheduleRequest(autoScreenSaver = true, hardwareScreenOff = true))
        withTimeout(5_000) { entered.await() }
        p.submit(LaunchUserEvent.StartNow)
        withTimeout(5_000) { job.join() }
        assertEquals(listOf(ScreenPowerController.Origin.SCHEDULE), powerOffCalls.toList())
        assertEquals(1, startCalls.get())
    }

    @Test
    fun hardwareScreenOff_needsScreenOffSwitch() = runTest(dispatcher) {
        givenIdleThenWakes()
        pipeline().execute(scheduleRequest(hardwareScreenOff = true)).join()
        assertTrue(powerOffCalls.isEmpty())
        coVerify(exactly = 0) { screenSaver.show() }
    }

    @Test
    fun hardwareScreenOff_inUseOrForeground_neverPowersOff() = runTest(dispatcher) {
        val p = pipeline()
        p.execute(scheduleRequest("in-use", autoScreenSaver = true, hardwareScreenOff = true)).join()
        compositionState.value = MaaExecutionState.IDLE
        screenInteractive.set(false)
        runMode.value = RunMode.FOREGROUND
        p.execute(scheduleRequest("foreground", autoScreenSaver = true, hardwareScreenOff = true)).join()
        assertEquals(2, startCalls.get())
        assertTrue(powerOffCalls.isEmpty())
        coVerify(exactly = 0) { screenSaver.show() }
    }

    @Test
    fun hardwareScreenOff_sendFails_taskStillStarts() = runTest(dispatcher) {
        givenIdleThenWakes()
        powerOffSucceeds = false
        pipeline().execute(scheduleRequest(autoScreenSaver = true, hardwareScreenOff = true)).join()
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        verify { logSession.append(uiTextOf(R.string.schedule_log_hardware_screen_off_failed)) }
    }

    @Test
    fun hardwareScreenOff_systemSleptDuringCountdown_skipsPowerOff() = runTest(dispatcher) {
        screenInteractive.set(false)
        pipeline().execute(scheduleRequest(autoScreenSaver = true, hardwareScreenOff = true)).join()
        assertTrue(powerOffCalls.isEmpty())
        assertEquals(1, startCalls.get())
    }

    @Test
    fun hardwareScreenOff_withAutoSleep_sleepsWithoutRestore() = runTest(dispatcher) {
        givenIdleThenWakes()
        pipeline().execute(
            scheduleRequest(autoScreenSaver = true, hardwareScreenOff = true, autoSleep = true),
        ).join()
        driveTaskToEnd()
        settle()
        coVerify { wake.lockAndSleep() }
        assertEquals(listOf(ScreenPowerController.Origin.SCHEDULE), powerOffCalls.toList())
    }

    @Test
    fun manualScreenOff_countsAsIdle_andKeepsHang() = runTest(dispatcher) {
        screenPower.mark = ScreenPowerController.Origin.MANUAL
        blacklist.value = setOf("com.other")
        pipeline().execute(
            scheduleRequest(
                autoScreenSaver = true,
                hardwareScreenOff = true,
                autoSleep = true,
                skipIfAwake = true,
                silent = true,
            ),
        ).join()
        assertEquals(LaunchPresentation.DIALOG, lastPresentation)
        assertEquals(0, foregroundProbes.get())
        verify { logSession.append(uiTextOf(R.string.schedule_log_screen_off_kept)) }
        assertTrue(powerOffCalls.isEmpty())
        coVerify(exactly = 0) { screenSaver.show() }
        driveTaskToEnd()
        delay(300)
        coVerify(exactly = 0) { wake.lockAndSleep() }
    }

    /** 上一轮定时留下的黑屏不算用户挂机，本轮的自动熄屏照做 */
    @Test
    fun leftoverScheduleScreenOff_isTakenOver() = runTest(dispatcher) {
        screenPower.mark = ScreenPowerController.Origin.SCHEDULE
        pipeline().execute(
            scheduleRequest(autoScreenSaver = true, autoSleep = true, skipIfAwake = true),
        ).join()
        coVerify(exactly = 0) { screenSaver.show() }
        assertTrue(powerOffCalls.isEmpty())
        driveTaskToEnd()
        settle()
        coVerify { wake.lockAndSleep() }
    }

    @Test
    fun hardwareScreenOff_existingUserScreenSaver_isKept() = runTest(dispatcher) {
        givenWakeGate(interactive = false, saverShowing = true)
        pipeline().execute(scheduleRequest(autoScreenSaver = true, hardwareScreenOff = true)).join()
        driveTaskToEnd()
        delay(100)
        assertTrue(powerOffCalls.isEmpty())
        coVerify(exactly = 0) { screenSaver.hide() }
    }

    /** force 须先 disarm，否则旧 autoSleep 会落在新一轮 */
    @Test
    fun forceStart_dropsPreviousRunPostActions() = runTest(dispatcher) {
        screenInteractive.set(false)
        val p = pipeline()
        p.execute(scheduleRequest("a", autoSleep = true, autoScreenSaver = true)).join()
        assertEquals(1, startCalls.get())
        delay(200)

        p.execute(scheduleRequest("b", force = true)).join()
        delay(500)
        assertEquals(2, startCalls.get())
        coVerify(exactly = 0) { wake.lockAndSleep() }
    }

    /** arm 前任务已结束须补跑收尾 */
    @Test
    fun taskEndsBeforeArming_stillRunsPostActions() = runTest(dispatcher) {
        screenInteractive.set(false)
        coEvery {
            startTaskChain.invoke(
                chain = any(),
                profileRunDurationLimitMinutes = any(),
                context = any(),
                scheduleLabel = any(),
            )
        } coAnswers {
            startCalls.incrementAndGet()
            compositionState.value = MaaExecutionState.RUNNING
            delay(100)
            compositionState.value = MaaExecutionState.IDLE
            delay(100)
            StartTaskChainUseCase.Result.Success
        }
        pipeline().execute(scheduleRequest(autoScreenSaver = true)).join()
        settle()
        coVerify(exactly = 1) { screenSaver.hide() }
    }

    private fun externalRequest(id: String = "ext-1") = LaunchRequest(
        requestId = id,
        source = LaunchSource.External,
        profileId = "profile-1",
        displayName = "External",
        scheduledTimeMs = 1_000L,
        strategyId = "strat-ext",
        countdownSeconds = 1,
    )

    @Test
    fun concurrentWithoutForce_secondIsSkippedBusy() = runTest(dispatcher) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val p = pipeline(countdown = gatedCountdown(entered, release))
        val first = p.execute(scheduleRequest("a"))
        withTimeout(5_000) { entered.await() }
        p.execute(scheduleRequest("b")).join()
        assertEquals(listOf(ExecutionResult.SKIPPED_BUSY), recorded.toList())
        // busy：writeClosed 独立文件；in-flight 用 open 一次
        io.mockk.verify(exactly = 1) { logger.open(any(), any(), any(), any()) }
        io.mockk.verify(exactly = 1) {
            logger.writeClosed(
                strategyId = any(),
                strategyName = any(),
                scheduledTimeMs = any(),
                result = ExecutionResult.SKIPPED_BUSY,
                message = any(),
                runMode = any(),
            )
        }
        release.complete(Unit)
        first.join()
        io.mockk.verify(exactly = 1) { logger.open(any(), any(), any(), any()) }
    }

    // --- 三种常见用法 ---

    @Test
    fun usageHangSaver_multiRound_doesNotHideOrUnlock() = runTest(dispatcher) {
        // 手动开熄屏挂机后连跑：不解系统锁、不收屏保
        givenWakeGate(keyguard = true, locked = true, saverShowing = true, type = "swipe")
        val p = pipeline()
        p.execute(scheduleRequest("r1")).join()
        compositionState.value = MaaExecutionState.IDLE
        p.execute(scheduleRequest("r2")).join()
        assertEquals(
            listOf(ExecutionResult.STARTED, ExecutionResult.STARTED),
            recorded.toList(),
        )
        // 只拉界面，不碰锁屏
        io.mockk.coVerify(exactly = 0) { wake.wakeAndLaunch(isNull(inverse = true), any()) }
        io.mockk.coVerify(exactly = 0) { screenSaver.hide() }
    }

    @Test
    fun usageHangSaver_strategyAutoSaver_keepsUserSaver() = runTest(dispatcher) {
        givenWakeGate(interactive = false, keyguard = true, locked = true, saverShowing = true)
        pipeline().execute(scheduleRequest(autoScreenSaver = true)).join()
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        io.mockk.coVerify(exactly = 0) { screenSaver.show() }
        driveTaskToEnd()
        delay(500)
        io.mockk.coVerify(exactly = 0) { screenSaver.hide() }
    }

    @Test
    fun usageHangSaver_skipsAutoSleepSoLaterRoundsKeepHang() = runTest(dispatcher) {
        givenWakeGate(keyguard = true, locked = true, saverShowing = true)
        pipeline().execute(scheduleRequest(autoSleep = true)).join()
        driveTaskToEnd()
        delay(500)
        io.mockk.coVerify(exactly = 0) { wake.lockAndSleep() }
        io.mockk.coVerify(exactly = 0) { screenSaver.hide() }
    }

    @Test
    fun usageSwipeLock_unlocksEmptyAndStarts() = runTest(dispatcher) {
        givenWakeGate(keyguard = true, locked = false, type = "swipe")
        pipeline().execute(scheduleRequest()).join()
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        io.mockk.coVerify { wake.wakeAndLaunch(UnlockCredential.Swipe, any()) }
    }

    @Test
    fun usageSwipeLock_screenOff_unlocksAndStarts() = runTest(dispatcher) {
        givenWakeGate(interactive = false, locked = false, type = "swipe")
        pipeline().execute(scheduleRequest()).join()
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        io.mockk.coVerify { wake.wakeAndLaunch(UnlockCredential.Swipe, any()) }
    }

    @Test
    fun usagePinLock_injectsPinAndStarts() = runTest(dispatcher) {
        givenWakeGate(keyguard = true, locked = true, type = "pin", pin = "2580")
        pipeline().execute(scheduleRequest()).join()
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        io.mockk.coVerify { wake.wakeAndLaunch(UnlockCredential.Pin("2580"), any()) }
    }

    @Test
    fun usageGestureLock_replaysRecordedGestureAndStarts() = runTest(dispatcher) {
        givenWakeGate(keyguard = true, locked = true, type = "gesture", gestureJson = GESTURE_JSON)
        pipeline().execute(scheduleRequest()).join()
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        io.mockk.coVerify { wake.wakeAndLaunch(UnlockCredential.Gesture(GESTURE_JSON), any()) }
    }

    @Test
    fun usageGestureLock_withoutRecording_fallsBackToPlainUnlock() = runTest(dispatcher) {
        // 没录成也得把屏点亮，否则无锁屏的机器反而跑不起来
        givenWakeGate(keyguard = true, locked = false, type = "gesture", gestureJson = "")
        pipeline().execute(scheduleRequest()).join()
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        io.mockk.coVerify { wake.wakeAndLaunch(UnlockCredential.Swipe, any()) }
    }

    @Test
    fun usageGestureLock_replayRejected_skipsAsLocked() = runTest(dispatcher) {
        givenWakeGate(keyguard = true, locked = true, type = "gesture", gestureJson = GESTURE_JSON)
        givenWakeResult(WakeUnlockEngine.WakeResult.CREDENTIAL_REJECTED)
        pipeline().execute(scheduleRequest()).join()
        assertEquals(listOf(ExecutionResult.SKIPPED_LOCKED), recorded.toList())
        assertEquals(0, startCalls.get())
    }

    @Test
    fun unlockFailed_logsSetupAndTrace_andHandsAttemptToTelemetry() = runTest(dispatcher) {
        givenWakeGate(interactive = false, keyguard = true, locked = true, type = "gesture", gestureJson = GESTURE_JSON)
        givenWakeResult(WakeUnlockEngine.WakeResult.CREDENTIAL_REJECTED)
        coEvery { wake.lastTrace() } returns "+0ms unlock, gesture"
        coEvery { gestures.recordedAtMs() } returns null
        pipeline().execute(scheduleRequest()).join()
        verify {
            logSession.append(
                wakeConfigText(
                    unlockType = "gesture",
                    credential = UnlockCredential.Gesture(GESTURE_JSON),
                    gestureRecordedAtMs = null,
                    passwordRequired = true,
                    before = WakeSnapshot(screenOn = false, keyguardLocked = true),
                ),
            )
        }
        verify { logSession.append(uiTextOf(R.string.schedule_log_wake_trace, "+0ms unlock, gesture")) }
        verify {
            logSession.end(
                ExecutionResult.SKIPPED_LOCKED,
                any(),
                UnlockAttempt(type = "gesture", ready = true, result = "credential_rejected", coldWake = true),
            )
        }
    }

    @Test
    fun unlockDiagnosticsThrowing_keepsSkippedLocked() = runTest(dispatcher) {
        givenWakeGate(keyguard = true, locked = true, type = "pin", pin = "1234")
        givenWakeResult(WakeUnlockEngine.WakeResult.CREDENTIAL_REJECTED)
        coEvery { wake.lastTrace() } throws IllegalStateException("binder gone")
        pipeline().execute(scheduleRequest()).join()
        assertEquals(listOf(ExecutionResult.SKIPPED_LOCKED), recorded.toList())
        verify {
            logSession.end(
                ExecutionResult.SKIPPED_LOCKED,
                any(),
                UnlockAttempt(type = "pin", ready = true, result = "credential_rejected", coldWake = false),
            )
        }
    }

    @Test
    fun unlockSucceeded_keepsLaunchOutcomeClean_andTagsRunWithInjectionTiming() = runTest(dispatcher) {
        val captured = slot<TaskStartContext>()
        coEvery {
            startTaskChain.invoke(
                chain = any(),
                profileRunDurationLimitMinutes = any(),
                context = capture(captured),
                scheduleLabel = any(),
            )
        } coAnswers {
            compositionState.value = MaaExecutionState.RUNNING
            StartTaskChainUseCase.Result.Success
        }
        givenWakeGate(keyguard = true, locked = true, type = "pin", pin = "1234")
        coEvery { wake.lastTrace() } returns "+60ms screen on in 9ms, wasOn=false, display=OFF->ON (+51ms)\n" +
            "+2500ms injecting PIN after 2150ms settle (wake 70ms, cold=true), startScreen=on\n" +
            "+3500ms PIN injected, endScreen=on, delivery=all\n" +
            "+4100ms unlocked (PIN accepted) after 600ms\n" +
            "+4150ms credential checks: verify=1, bio=true"
        val trigger = RunTrigger(RunTriggerSource.ALARM, 1_000L)
        every { logger.open(any(), any(), any(), any(), any()) } returns logSession

        pipeline().execute(scheduleRequest(trigger = trigger)).join()

        verify { logSession.end(ExecutionResult.STARTED, any(), null) }
        coVerify(exactly = 1) { wake.lastTrace() }
        assertEquals(
            trigger.copy(
                unlock = UnlockAttempt(
                    type = "pin",
                    ready = true,
                    result = "ok",
                    coldWake = true,
                    startScreen = "on",
                    endScreen = "on",
                    initDisplay = "off_to_on",
                    delivery = "all",
                    verify = 1,
                    biometrics = true,
                    injectAtMs = 2_500L,
                    acceptMs = 600L,
                ),
            ),
            captured.captured.trigger,
        )
    }

    @Test
    fun keyguardAlreadyGone_tagsRunWithoutUnlock() = runTest(dispatcher) {
        val captured = slot<TaskStartContext>()
        coEvery {
            startTaskChain.invoke(
                chain = any(),
                profileRunDurationLimitMinutes = any(),
                context = capture(captured),
                scheduleLabel = any(),
            )
        } returns StartTaskChainUseCase.Result.Success
        givenWakeGate(keyguard = true, locked = true, type = "pin", pin = "1234")
        coEvery { wake.lastTrace() } returns "+60ms screen on in 9ms, wasOn=false\n+70ms keyguard not showing, nothing to do"
        val trigger = RunTrigger(RunTriggerSource.ALARM, 1_000L)

        pipeline().execute(scheduleRequest(trigger = trigger)).join()

        assertEquals(trigger, captured.captured.trigger)
    }

    @Test
    fun schedulePasswordLock_swipeSetting_triesUnlockThenSkips() = runTest(dispatcher) {
        givenWakeGate(keyguard = true, locked = true, type = "swipe")
        givenWakeResult(WakeUnlockEngine.WakeResult.CREDENTIAL_REQUIRED)
        pipeline().execute(scheduleRequest()).join()
        assertEquals(listOf(ExecutionResult.SKIPPED_LOCKED), recorded.toList())
        io.mockk.coVerify { wake.wakeAndLaunch(UnlockCredential.Swipe, any()) }
    }

    @Test
    fun scheduleDeviceLocked_pinTypeButBlank_triesUnlockThenSkips() = runTest(dispatcher) {
        givenWakeGate(keyguard = true, locked = true, type = "pin", pin = "")
        givenWakeResult(WakeUnlockEngine.WakeResult.CREDENTIAL_REQUIRED)
        pipeline().execute(scheduleRequest()).join()
        assertEquals(listOf(ExecutionResult.SKIPPED_LOCKED), recorded.toList())
        // 空 PIN 照样试一把（注入空串），但不算备好凭证
        io.mockk.coVerify { wake.wakeAndLaunch(UnlockCredential.Pin(""), any()) }
    }

    @Test
    fun scheduleScreenOff_passwordLockWithoutPin_triesUnlockThenSkips() = runTest(dispatcher) {
        givenWakeGate(interactive = false, keyguard = true, locked = true, type = "swipe")
        givenWakeResult(WakeUnlockEngine.WakeResult.CREDENTIAL_REQUIRED)
        pipeline().execute(scheduleRequest()).join()
        assertEquals(listOf(ExecutionResult.SKIPPED_LOCKED), recorded.toList())
        io.mockk.coVerify { wake.wakeAndLaunch(UnlockCredential.Swipe, any()) }
    }

    @Test
    fun scheduleForeground_passwordLockWithoutPin_triesUnlockThenSkips() = runTest(dispatcher) {
        runMode.value = RunMode.FOREGROUND
        givenWakeGate(keyguard = true, locked = true, type = "swipe")
        givenWakeResult(WakeUnlockEngine.WakeResult.CREDENTIAL_REQUIRED)
        pipeline().execute(scheduleRequest()).join()
        assertEquals(listOf(ExecutionResult.SKIPPED_LOCKED), recorded.toList())
        assertEquals(0, startCalls.get())
    }

    @Test
    fun scheduleWakeFailed_stillLocked_skips() = runTest(dispatcher) {
        givenWakeGate(keyguard = true, locked = false, type = "swipe")
        givenWakeResult(WakeUnlockEngine.WakeResult.CREDENTIAL_REQUIRED)
        pipeline().execute(scheduleRequest()).join()
        assertEquals(listOf(ExecutionResult.SKIPPED_LOCKED), recorded.toList())
        assertEquals(0, startCalls.get())
    }

    @Test
    fun scheduleWakeFailed_keyguardGone_starts() = runTest(dispatcher) {
        givenWakeGate(keyguard = false, locked = false, type = "swipe")
        givenWakeResult(WakeUnlockEngine.WakeResult.WAKE_FAILED)
        pipeline().execute(scheduleRequest()).join()
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        assertEquals(1, startCalls.get())
    }

    @Test
    fun scheduleWakeFailed_stillLocked_skipsAsLocked() = runTest(dispatcher) {
        givenWakeGate(interactive = false, keyguard = true, locked = true, type = "pin", pin = "1234")
        givenWakeResult(WakeUnlockEngine.WakeResult.WAKE_FAILED)
        pipeline().execute(scheduleRequest()).join()
        assertEquals(listOf(ExecutionResult.SKIPPED_LOCKED), recorded.toList())
        assertEquals(0, startCalls.get())
        io.mockk.coVerify { wake.wakeAndLaunch(UnlockCredential.Pin("1234"), any()) }
    }

    @Test
    fun scheduleAutoScreenSaverNotShowing_passwordLock_skipsBeforeShow() = runTest(dispatcher) {
        givenWakeGate(keyguard = true, locked = true, type = "swipe", saverShowing = false)
        givenWakeResult(WakeUnlockEngine.WakeResult.CREDENTIAL_REQUIRED)
        pipeline().execute(scheduleRequest(autoScreenSaver = true)).join()
        assertEquals(listOf(ExecutionResult.SKIPPED_LOCKED), recorded.toList())
        io.mockk.coVerify(exactly = 0) { screenSaver.show() }
    }

    @Test
    fun scheduleUnlocked_swipe_startsAndUnlocks() = runTest(dispatcher) {
        givenWakeGate(type = "swipe")
        pipeline().execute(scheduleRequest()).join()
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        io.mockk.coVerify { wake.wakeAndLaunch(UnlockCredential.Swipe, any()) }
    }

    @Test
    fun externalKeyguardLocked_doesNotSkip() = runTest(dispatcher) {
        keyguardLocked.set(true)
        pipeline().execute(externalRequest()).join()
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        assertEquals(1, startCalls.get())
    }

    @Test
    fun foregroundSchedule_isAllowed() = runTest(dispatcher) {
        runMode.value = RunMode.FOREGROUND
        pipeline().execute(scheduleRequest()).join()
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        assertEquals(1, startCalls.get())
    }

    @Test
    fun sameRequestId_isIdempotent() = runTest(dispatcher) {
        val p = pipeline()
        p.execute(scheduleRequest("same")).join()
        p.execute(scheduleRequest("same")).join()
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        assertEquals(1, startCalls.get())
    }

    @Test
    fun cancelDuringCountdown_endsCancelled() = runTest(dispatcher) {
        val entered = CompletableDeferred<Unit>()
        val p = pipeline(countdown = object : CountdownUI {
            override suspend fun await(
                request: LaunchRequest,
                onTick: (remainingSeconds: Int) -> Unit,
                shouldAbort: () -> Boolean,
            ): Boolean {
                onTick(2)
                entered.complete(Unit)
                withTimeout(5_000) {
                    while (!shouldAbort()) {
                        kotlinx.coroutines.delay(10)
                    }
                }
                return false
            }
        })
        val job = p.execute(scheduleRequest())
        withTimeout(5_000) { entered.await() }
        p.submit(LaunchUserEvent.Cancel)
        job.join()
        assertEquals(listOf(ExecutionResult.CANCELLED), recorded.toList())
    }

    @Test
    fun forceStartStopsRunningTask() = runTest(dispatcher) {
        compositionState.value = MaaExecutionState.RUNNING
        pipeline().execute(scheduleRequest(force = true)).join()
        assertTrue(stopCalls.get() >= 1)
        coVerify { composition.stopVirtualDisplay() }
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
    }

    @Test
    fun runningWithoutForce_skippedBusy() = runTest(dispatcher) {
        compositionState.value = MaaExecutionState.RUNNING
        pipeline().execute(scheduleRequest(force = false)).join()
        assertEquals(listOf(ExecutionResult.SKIPPED_BUSY), recorded.toList())
        assertEquals(0, startCalls.get())
        // 已拿到 mutex 并 open 后发现 composition 忙：本 Session end（非 writeClosed）
        io.mockk.verify(exactly = 1) { logger.open(any(), any(), any(), any()) }
        io.mockk.verify(exactly = 0) {
            logger.writeClosed(
                strategyId = any(),
                strategyName = any(),
                scheduledTimeMs = any(),
                result = any(),
                message = any(),
                runMode = any(),
            )
        }
    }

    /** 前台无倒计时，直接启动 */
    @Test
    fun foreground_skipsCountdownAndStarts() = runTest(dispatcher) {
        runMode.value = RunMode.FOREGROUND
        var countdownCalled = false
        val p = pipeline(countdown = object : CountdownUI {
            override suspend fun await(
                request: LaunchRequest,
                onTick: (remainingSeconds: Int) -> Unit,
                shouldAbort: () -> Boolean,
            ): Boolean {
                countdownCalled = true
                return false
            }
        })
        p.execute(scheduleRequest("fg-1")).join()
        assertTrue(!countdownCalled)
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        assertEquals(1, startCalls.get())
    }

    /** LAUNCH_PROFILE 前台同样跳过倒计时。 */
    @Test
    fun foregroundExternal_alsoSkipsCountdown() = runTest(dispatcher) {
        runMode.value = RunMode.FOREGROUND
        var countdownCalled = false
        val p = pipeline(countdown = object : CountdownUI {
            override suspend fun await(
                request: LaunchRequest,
                onTick: (remainingSeconds: Int) -> Unit,
                shouldAbort: () -> Boolean,
            ): Boolean {
                countdownCalled = true
                return false
            }
        })
        p.execute(externalRequest("ext-fg")).join()
        assertTrue(!countdownCalled)
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
    }

    /** 后台无论 Schedule/External 都有 Dialog 倒计时 */
    @Test
    fun background_alwaysPresentUiCountdown() = runTest(dispatcher) {
        runMode.value = RunMode.BACKGROUND
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val p = pipeline(countdown = gatedCountdown(entered, release))
        val job = p.execute(scheduleRequest("bg-1"))
        withTimeout(5_000) { entered.await() }
        val session = p.session.value
        assertTrue(session is LaunchSession.InFlight && session.presentation == LaunchPresentation.DIALOG)
        release.complete(Unit)
        job.join()
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
    }

    @Test
    fun mutexReleasedAfterStart() = runTest(dispatcher) {
        val p = pipeline()
        p.execute(scheduleRequest()).join()
        assertNull(mutex.current)
        // 第一轮任务得先跑完，否则第二轮会被 busy 挡掉，测不到 mutex
        compositionState.value = MaaExecutionState.IDLE
        p.execute(scheduleRequest("req-2")).join()
        assertEquals(2, startCalls.get())
        assertEquals(
            listOf(ExecutionResult.STARTED, ExecutionResult.STARTED),
            recorded.toList(),
        )
    }

    @Test
    fun startNowDuringCountdown_stillStarts() = runTest(dispatcher) {
        val entered = CompletableDeferred<Unit>()
        val p = pipeline(countdown = object : CountdownUI {
            override suspend fun await(
                request: LaunchRequest,
                onTick: (remainingSeconds: Int) -> Unit,
                shouldAbort: () -> Boolean,
            ): Boolean {
                onTick(3)
                entered.complete(Unit)
                withTimeout(5_000) {
                    while (!shouldAbort()) {
                        kotlinx.coroutines.delay(10)
                    }
                }
                return true
            }
        })
        val job = p.execute(scheduleRequest())
        withTimeout(5_000) { entered.await() }
        p.submit(LaunchUserEvent.StartNow)
        job.join()
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        assertEquals(1, startCalls.get())
    }

    /**
     * 准则 2：倒计时中途 forceStart 必须抢占旧流并启动新流；
     * 旧 finally 不得擦掉新 session / 关掉新 journal（由 join + journal CAS 保证）。
     */
    @Test
    fun forceStartWhileCountdown_preemptsPriorAndStartsNew() = runTest(dispatcher) {
        val firstEntered = CompletableDeferred<Unit>()
        val p = pipeline(
            countdown = object : CountdownUI {
                override suspend fun await(
                    request: LaunchRequest,
                    onTick: (remainingSeconds: Int) -> Unit,
                    shouldAbort: () -> Boolean,
                ): Boolean {
                    onTick(5)
                    if (request.requestId == "a") {
                        firstEntered.complete(Unit)
                        // 被 cancel 时 shouldAbort 或 Job 取消
                        withTimeout(10_000) {
                            while (!shouldAbort()) {
                                kotlinx.coroutines.delay(10)
                            }
                        }
                    }
                    return false
                }
            },
        )
        val first = p.execute(scheduleRequest("a", force = false))
        withTimeout(5_000) { firstEntered.await() }
        // 旧流仍持 mutex + InFlight Counting
        assertTrue(mutex.current?.requestId == "a")
        assertTrue(p.session.value is LaunchSession.InFlight)

        p.execute(scheduleRequest("b", force = true)).join()
        first.join()

        // 新流应成功启动；旧流 CANCELLED；session 最终 Idle；mutex 释放
        assertEquals(1, startCalls.get())
        assertTrue(recorded.contains(ExecutionResult.STARTED))
        assertTrue(
            recorded.contains(ExecutionResult.CANCELLED)
                || recorded.count { it == ExecutionResult.STARTED } == 1,
        )
        // STARTED 必须是最后一次成功记录之一；至少有两次 record（旧取消 + 新启动）
        assertTrue(recorded.size >= 2)
        assertEquals(ExecutionResult.STARTED, recorded.last())
        assertNull(mutex.current)
        assertTrue(p.session.value is LaunchSession.Idle)
    }

    @Test
    fun blacklistHit_inUse_skipsBeforeUnlockAndUi() = runTest(dispatcher) {
        blacklist.value = setOf("com.game")
        foregroundPkgs = listOf("com.game")

        pipeline().execute(scheduleRequest()).join()

        val reason = uiTextOf(R.string.schedule_log_blacklist_hit, "label:com.game")
        assertEquals(listOf(ExecutionResult.SKIPPED_BLACKLIST), recorded.toList())
        verify { logSession.end(ExecutionResult.SKIPPED_BLACKLIST, reason) }
        verify(exactly = 1) {
            notificationCenter.notifyLaunchNotStarted("Test", ExecutionResult.SKIPPED_BLACKLIST, reason, any())
        }
        coVerify(exactly = 0) { wake.wakeAndLaunch(any(), any()) }
        assertEquals(0, uiLaunches.get())
        assertEquals(0, startCalls.get())
    }

    @Test
    fun blacklistMiss_inUse_starts() = runTest(dispatcher) {
        blacklist.value = setOf("com.game")
        foregroundPkgs = listOf("com.other")

        pipeline().execute(scheduleRequest()).join()

        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        // 倒计时前后各探一次
        assertEquals(2, foregroundProbes.get())
        verify { logSession.append(uiTextOf(R.string.schedule_log_foreground_apps, "com.other")) }
        assertEquals(1, uiLaunches.get())
    }

    // 小窗拿着焦点，压在下面的全屏游戏仍可见
    @Test
    fun blacklistHit_visibleBehindFocusedWindow_skips() = runTest(dispatcher) {
        blacklist.value = setOf("com.game")
        foregroundPkgs = listOf("com.chat", "com.game")

        pipeline().execute(scheduleRequest()).join()

        val reason = uiTextOf(R.string.schedule_log_blacklist_hit, "label:com.game")
        assertEquals(listOf(ExecutionResult.SKIPPED_BLACKLIST), recorded.toList())
        verify { logSession.append(uiTextOf(R.string.schedule_log_foreground_apps, "com.chat, com.game")) }
        verify { logSession.end(ExecutionResult.SKIPPED_BLACKLIST, reason) }
        assertEquals(0, startCalls.get())
    }

    /** 倒计时里切进名单内的游戏 */
    private fun enterGameDuringCountdown(startNow: Boolean = false, screenOff: Boolean = false) =
        object : CountdownUI {
            override suspend fun await(
                request: LaunchRequest,
                onTick: (remainingSeconds: Int) -> Unit,
                shouldAbort: () -> Boolean,
            ): Boolean {
                foregroundPkgs = listOf("com.game")
                if (screenOff) screenInteractive.set(false)
                return startNow
            }
        }

    @Test
    fun blacklistHit_duringCountdown_skipsStart() = runTest(dispatcher) {
        blacklist.value = setOf("com.game")
        foregroundPkgs = listOf("com.other")
        val p = pipeline(countdown = enterGameDuringCountdown())

        p.execute(scheduleRequest(silent = true)).join()

        assertEquals(listOf(ExecutionResult.SKIPPED_BLACKLIST), recorded.toList())
        assertEquals(2, foregroundProbes.get())
        assertEquals(0, startCalls.get())
        assertTrue(p.session.value is LaunchSession.Idle)
    }

    // 用户点了立即开始就不再拦
    @Test
    fun blacklist_startNow_notRechecked() = runTest(dispatcher) {
        blacklist.value = setOf("com.game")
        foregroundPkgs = listOf("com.other")

        pipeline(countdown = enterGameDuringCountdown(startNow = true)).execute(scheduleRequest(silent = true)).join()

        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        assertEquals(1, foregroundProbes.get())
    }

    // 倒计时里熄了屏，同首查一样不算在用
    @Test
    fun blacklist_idleAfterCountdown_notRechecked() = runTest(dispatcher) {
        blacklist.value = setOf("com.game")
        foregroundPkgs = listOf("com.other")

        pipeline(countdown = enterGameDuringCountdown(screenOff = true)).execute(scheduleRequest(silent = true)).join()

        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        assertEquals(1, foregroundProbes.get())
    }

    /** 名单命中前台应用，但这些场景不该去探测 */
    private suspend fun assertStartsWithoutProbe(request: LaunchRequest) {
        blacklist.value = setOf("com.game")
        foregroundPkgs = listOf("com.game")
        pipeline().execute(request).join()
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        assertEquals(0, foregroundProbes.get())
    }

    // 待机时顶层是熄屏前留下的应用，不代表在用
    @Test
    fun blacklist_idleDevice_notChecked() = runTest(dispatcher) {
        givenWakeGate(interactive = false)
        assertStartsWithoutProbe(scheduleRequest())
    }

    @Test
    fun blacklist_lockedDevice_notChecked() = runTest(dispatcher) {
        givenWakeGate(keyguard = true)
        assertStartsWithoutProbe(scheduleRequest())
    }

    @Test
    fun blacklist_foregroundMode_notChecked() = runTest(dispatcher) {
        runMode.value = RunMode.FOREGROUND
        assertStartsWithoutProbe(scheduleRequest())
    }

    @Test
    fun blacklist_externalLaunch_notChecked() = runTest(dispatcher) {
        assertStartsWithoutProbe(externalRequest())
    }

    @Test
    fun blacklistEmpty_skipsProbe() = runTest(dispatcher) {
        foregroundPkgs = listOf("com.game")

        pipeline().execute(scheduleRequest()).join()

        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        assertEquals(0, foregroundProbes.get())
    }

    @Test
    fun blacklist_foregroundUnknown_startsAndLogs() = runTest(dispatcher) {
        blacklist.value = setOf("com.game")
        foregroundPkgs = null

        pipeline().execute(scheduleRequest()).join()

        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        verify { logSession.append(uiTextOf(R.string.schedule_log_blacklist_unknown)) }
    }

    // 探测超时也是 CancellationException，不能被当成被抢占
    @Test
    fun blacklist_probeTimeout_treatedAsUnknown() = runTest(dispatcher) {
        blacklist.value = setOf("com.game")
        probeTimesOut = true

        pipeline().execute(scheduleRequest()).join()

        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        verify { logSession.append(uiTextOf(R.string.schedule_log_blacklist_unknown)) }
    }

    // 命中就别把在跑的任务停了
    @Test
    fun blacklistHit_forceStart_keepsRunningTask() = runTest(dispatcher) {
        compositionState.value = MaaExecutionState.RUNNING
        blacklist.value = setOf("com.game")
        foregroundPkgs = listOf("com.game")

        pipeline().execute(scheduleRequest(force = true)).join()

        assertEquals(listOf(ExecutionResult.SKIPPED_BLACKLIST), recorded.toList())
        assertEquals(0, stopCalls.get())
        coVerify(exactly = 0) { composition.stopVirtualDisplay() }
    }

    // 也别抢占在途的启动
    @Test
    fun blacklistHit_forcePreempt_keepsInFlightLaunch() = runTest(dispatcher) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val p = pipeline(countdown = gatedCountdown(entered, release))
        val first = p.execute(scheduleRequest("a"))
        withTimeout(5_000) { entered.await() }

        blacklist.value = setOf("com.game")
        foregroundPkgs = listOf("com.game")
        p.execute(scheduleRequest("b", force = true)).join()
        assertEquals(listOf(ExecutionResult.SKIPPED_BLACKLIST), recorded.toList())
        assertEquals(0, stopCalls.get())

        // 已切走，a 倒计时后复查放行
        foregroundPkgs = listOf("com.other")
        release.complete(Unit)
        first.join()
        assertEquals(listOf(ExecutionResult.SKIPPED_BLACKLIST, ExecutionResult.STARTED), recorded.toList())
    }

    @Test
    fun silent_inUse_noUiCountdownViaNotification() = runTest(dispatcher) {
        pipeline().execute(scheduleRequest(silent = true)).join()

        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        assertEquals(0, uiLaunches.get())
        assertEquals(LaunchPresentation.NOTIFICATION, lastPresentation)
        verify { logSession.append(uiTextOf(R.string.schedule_log_silent_start)) }
    }

    // 待机时要靠拉起的界面保持亮屏
    @Test
    fun silent_idleDevice_stillLaunchesUi() = runTest(dispatcher) {
        givenWakeGate(interactive = false)

        pipeline().execute(scheduleRequest(silent = true)).join()

        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        assertEquals(1, uiLaunches.get())
        assertEquals(LaunchPresentation.DIALOG, lastPresentation)
    }

    @Test
    fun silentOff_inUse_launchesUi() = runTest(dispatcher) {
        pipeline().execute(scheduleRequest()).join()

        assertEquals(1, uiLaunches.get())
        assertEquals(LaunchPresentation.DIALOG, lastPresentation)
    }

    // 通知里的旧按钮不能误伤别的请求
    @Test
    fun notificationCancel_staleRequestIgnored() = runTest(dispatcher) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val p = pipeline(countdown = gatedCountdown(entered, release))
        val job = p.execute(scheduleRequest(silent = true))
        withTimeout(5_000) { entered.await() }
        p.submit(LaunchUserEvent.Cancel, "stale")
        release.complete(Unit)
        job.join()
        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
    }

    @Test
    fun notificationCancel_matchingRequestCancels() = runTest(dispatcher) {
        val entered = CompletableDeferred<Unit>()
        val p = pipeline(countdown = object : CountdownUI {
            override suspend fun await(
                request: LaunchRequest,
                onTick: (remainingSeconds: Int) -> Unit,
                shouldAbort: () -> Boolean,
            ): Boolean {
                entered.complete(Unit)
                withTimeout(5_000) {
                    while (!shouldAbort()) delay(10)
                }
                return false
            }
        })
        val job = p.execute(scheduleRequest("req-silent", silent = true))
        withTimeout(5_000) { entered.await() }
        p.submit(LaunchUserEvent.Cancel, "req-silent")
        job.join()
        assertEquals(listOf(ExecutionResult.CANCELLED), recorded.toList())
        assertEquals(0, startCalls.get())
    }

    @Test
    fun saverShowing_launchesUiWithoutUnlock() = runTest(dispatcher) {
        givenWakeGate(keyguard = true, locked = true, saverShowing = true)

        pipeline().execute(scheduleRequest()).join()

        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        coVerify(exactly = 1) { wake.wakeAndLaunch(isNull(), isNull(inverse = true)) }
        verify { logSession.append(uiTextOf(R.string.schedule_log_launch_ui)) }
        assertEquals(1, uiLaunches.get())
    }

    @Test
    fun saverShowing_uiLaunchFailed_logsTraceAndEndsFailedUiLaunch() = runTest(dispatcher) {
        every { screenSaver.isShowing() } returns true
        coEvery { wake.wakeAndLaunch(any(), any()) } returns
            WakeUnlockEngine.WakeLaunch(WakeUnlockEngine.WakeResult.OK, uiLaunched = false)
        coEvery { wake.lastTrace() } returns "+0ms unlock, skipped\n+4500ms ui launch failed"

        pipeline().execute(scheduleRequest()).join()

        val reason = uiTextOf(R.string.schedule_log_ui_launch_failed)
        assertEquals(listOf(ExecutionResult.FAILED_UI_LAUNCH), recorded.toList())
        assertEquals(0, startCalls.get())
        verify { logSession.append(uiTextOf(R.string.schedule_log_wake_trace, "+0ms unlock, skipped\n+4500ms ui launch failed")) }
        verify { logSession.end(ExecutionResult.FAILED_UI_LAUNCH, reason) }
        verify(exactly = 1) {
            notificationCenter.notifyLaunchNotStarted("Test", ExecutionResult.FAILED_UI_LAUNCH, reason, any())
        }
    }

    @Test
    fun wakeAndLaunch_uiLaunchFailed_logsTraceAndEndsFailedUiLaunch() = runTest(dispatcher) {
        coEvery { wake.wakeAndLaunch(any(), any()) } returns
            WakeUnlockEngine.WakeLaunch(WakeUnlockEngine.WakeResult.OK, uiLaunched = false)
        coEvery { wake.lastTrace() } returns "+0ms unlock, PIN\n+2500ms ui launch failed"

        pipeline().execute(scheduleRequest()).join()

        val reason = uiTextOf(R.string.schedule_log_ui_launch_failed)
        assertEquals(listOf(ExecutionResult.FAILED_UI_LAUNCH), recorded.toList())
        assertEquals(0, startCalls.get())
        verify { logSession.append(uiTextOf(R.string.schedule_log_wake_ok)) }
        // 解锁成功说明提权侧拉过了，不再补拉
        coVerify(exactly = 1) { wake.wakeAndLaunch(any(), any()) }
        verify { logSession.append(uiTextOf(R.string.schedule_log_wake_trace, "+0ms unlock, PIN\n+2500ms ui launch failed")) }
        verify { logSession.end(ExecutionResult.FAILED_UI_LAUNCH, reason) }
    }

    @Test
    fun unlockFailed_keyguardGone_uiLaunchedByRemote_starts() = runTest(dispatcher) {
        givenWakeGate(keyguard = false, locked = false, type = "pin", pin = "1234")
        givenWakeResult(WakeUnlockEngine.WakeResult.CREDENTIAL_REJECTED)

        pipeline().execute(scheduleRequest()).join()

        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        assertEquals(1, uiLaunches.get())
        verify {
            logSession.end(
                ExecutionResult.STARTED,
                any(),
                UnlockAttempt(type = "pin", ready = true, result = "credential_rejected", coldWake = false),
            )
        }
    }

    // 提权侧判不出锁屏（反射失败）时不会拉，主进程确认锁屏不在后补拉一次
    @Test
    fun unlockFailed_keyguardGone_remoteSkippedLaunch_relaunches() = runTest(dispatcher) {
        givenWakeGate(keyguard = false, locked = false)
        coEvery { wake.wakeAndLaunch(isNull(inverse = true), any()) } returns
            WakeUnlockEngine.WakeLaunch(WakeUnlockEngine.WakeResult.UNSUPPORTED, uiLaunched = false)
        coEvery { wake.wakeAndLaunch(isNull(), any()) } returns
            WakeUnlockEngine.WakeLaunch(WakeUnlockEngine.WakeResult.OK, uiLaunched = true)

        pipeline().execute(scheduleRequest()).join()

        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        coVerify(exactly = 1) { wake.wakeAndLaunch(isNull(), isNull(inverse = true)) }
        verify {
            logSession.end(
                ExecutionResult.STARTED,
                any(),
                UnlockAttempt(type = "swipe", ready = false, result = "unsupported", coldWake = false),
            )
        }
    }

    @Test
    fun unlockFailed_keyguardGone_uiNotLaunched_endsFailedUiLaunch() = runTest(dispatcher) {
        givenWakeGate(keyguard = false, locked = false)
        coEvery { wake.wakeAndLaunch(any(), any()) } returns
            WakeUnlockEngine.WakeLaunch(WakeUnlockEngine.WakeResult.UNSUPPORTED, uiLaunched = false)

        pipeline().execute(scheduleRequest()).join()

        assertEquals(listOf(ExecutionResult.FAILED_UI_LAUNCH), recorded.toList())
        coVerify(exactly = 1) { wake.wakeAndLaunch(isNull(), isNull(inverse = true)) }
        verify {
            logSession.end(
                ExecutionResult.FAILED_UI_LAUNCH,
                uiTextOf(R.string.schedule_log_ui_launch_failed),
                UnlockAttempt(type = "swipe", ready = false, result = "unsupported", coldWake = false),
            )
        }
    }

    @Test
    fun wakeAndLaunch_slowSuccess_logsWakeTrace() = runTest(dispatcher) {
        coEvery { wake.wakeAndLaunch(any(), any()) } returns
            WakeUnlockEngine.WakeLaunch(WakeUnlockEngine.WakeResult.OK, uiLaunched = true, elapsedMs = 6_000L)
        coEvery { wake.lastTrace() } returns "+0ms unlock, PIN\n+2300ms ui foreground confirmed"

        pipeline().execute(scheduleRequest()).join()

        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        verify { logSession.append(uiTextOf(R.string.schedule_log_wake_trace, "+0ms unlock, PIN\n+2300ms ui foreground confirmed")) }
    }

    @Test
    fun unlockFailed_parsesWakeTraceSummary_andFetchesTraceOnce() = runTest(dispatcher) {
        givenWakeGate(interactive = true, keyguard = true, locked = true, type = "pin", pin = "1234")
        givenWakeResult(WakeUnlockEngine.WakeResult.CREDENTIAL_REJECTED)
        val trace = "+10ms screen on in 90ms, wasOn=false, display=OFF->ON (+20ms)\n" +
            "+2500ms PIN injected, endScreen=on, delivery=all\n" +
            "+3800ms snapshot: screenOn=true, display=ON, dismiss=cancelled, focus=ScreenOnProximitySensorGuide, screenState=SCREEN_STATE_ON"
        coEvery { wake.lastTrace() } returns trace

        pipeline().execute(scheduleRequest()).join()

        coVerify(exactly = 1) { wake.lastTrace() }
        verify {
            logSession.end(
                ExecutionResult.SKIPPED_LOCKED,
                any(),
                UnlockAttempt(
                    type = "pin",
                    ready = true,
                    result = "credential_rejected",
                    coldWake = true,
                    focusKind = "proximity_guide",
                    postScreen = "on",
                    dismissCb = "cancelled",
                    endScreen = "on",
                    initDisplay = "off_to_on",
                    delivery = "all",
                ),
            )
        }
    }

    @Test
    fun startTaskChain_receivesLaunchSourceAndColdWake() = runTest(dispatcher) {
        val captured = slot<TaskStartContext>()
        coEvery {
            startTaskChain.invoke(
                chain = any(),
                profileRunDurationLimitMinutes = any(),
                context = capture(captured),
                scheduleLabel = any(),
            )
        } returns StartTaskChainUseCase.Result.Success

        // 定时冷唤醒
        givenWakeGate(interactive = false, keyguard = true, locked = false)
        pipeline().execute(scheduleRequest(id = "cold-1")).join()
        assertEquals(RunLaunchSource.SCHEDULE, captured.captured.launchSource)
        assertEquals(true, captured.captured.coldWake)

        // 定时亮屏启动
        givenWakeGate(interactive = true, keyguard = false, locked = false)
        pipeline().execute(scheduleRequest(id = "warm-1")).join()
        assertEquals(RunLaunchSource.SCHEDULE, captured.captured.launchSource)
        assertEquals(false, captured.captured.coldWake)

        // 外部触发不经过唤醒，coldWake 为 null
        givenWakeGate(interactive = false, keyguard = false, locked = false)
        pipeline().execute(externalRequest(id = "ext-src")).join()
        assertEquals(RunLaunchSource.EXTERNAL, captured.captured.launchSource)
        assertNull(captured.captured.coldWake)
    }

    @Test
    fun wakeIpcFailed_whenKeyguardUnlockedAndRetryAlsoIpcFailed_endsWithFailedStart() = runTest(dispatcher) {
        givenWakeGate(interactive = true, keyguard = false, locked = false)
        coEvery { wake.wakeAndLaunch(any(), any()) } returns WakeUnlockEngine.WakeLaunch(
            result = WakeUnlockEngine.WakeResult.IPC_FAILED,
            uiLaunched = false,
        )

        pipeline().execute(scheduleRequest(id = "ipc-lost")).join()

        verify {
            logSession.end(
                ExecutionResult.FAILED_START,
                match { it is UiText.Resource && it.resId == R.string.schedule_log_backend_ipc_failed },
                match { it.result == "ipc_failed" },
            )
        }
    }

    @Test
    fun wakeIpcFailed_whenKeyguardLocked_endsWithFailedStartNotSkippedLocked() = runTest(dispatcher) {
        givenWakeGate(interactive = false, keyguard = true, locked = true, type = "pin", pin = "1234")
        coEvery { wake.wakeAndLaunch(any(), any()) } returns WakeUnlockEngine.WakeLaunch(
            result = WakeUnlockEngine.WakeResult.IPC_FAILED,
            uiLaunched = false,
        )

        pipeline().execute(scheduleRequest(id = "ipc-lost-locked")).join()

        assertEquals(listOf(ExecutionResult.FAILED_START), recorded.toList())
        verify {
            logSession.end(
                ExecutionResult.FAILED_START,
                match { it is UiText.Resource && it.resId == R.string.schedule_log_backend_ipc_failed },
                match { it.result == "ipc_failed" },
            )
        }
    }

    private companion object {
        const val SETTLE_MS = 5_000L
        const val GESTURE_JSON = """{"screenWidth":1080,"screenHeight":2220,"rotation":0,"steps":[]}"""
    }

    @Test
    fun scheduleOrchestration_runsRunnerInsteadOfSingleProfile() = runTest(dispatcher) {
        orchestrationList.value = listOf(
            Orchestration(
                id = "orch-1",
                name = "Routine",
                steps = listOf(OrchestrationStep(profileId = "profile-1")),
            ),
        )
        val contextSlot = slot<TaskStartContext>()
        coEvery {
            orchestrationRunner.runScheduled(
                orchestrationId = "orch-1",
                startContext = capture(contextSlot),
                scheduleLabel = "Test",
            )
        } returns OrchestrationRunSummary(completed = 2, skipped = 0, failed = 0, startedAny = true)

        pipeline().execute(scheduleRequest(orchestrationId = "orch-1")).join()

        assertEquals(listOf(ExecutionResult.STARTED), recorded.toList())
        assertEquals(0, startCalls.get())
        assertEquals(TaskStartMode.SCHEDULED, contextSlot.captured.mode)
        assertEquals("", contextSlot.captured.profileId)
        assertEquals(RunLaunchSource.SCHEDULE, contextSlot.captured.launchSource)
        verify { logSession.append(uiTextOf(R.string.schedule_log_orchestration_summary, 2, 0, 0)) }
    }

    @Test
    fun scheduleOrchestration_noStepStarted_reportsStartFailure() = runTest(dispatcher) {
        orchestrationList.value = listOf(
            Orchestration(
                id = "orch-1",
                name = "Routine",
                steps = listOf(OrchestrationStep(profileId = "profile-1")),
            ),
        )
        coEvery {
            orchestrationRunner.runScheduled(
                orchestrationId = any(),
                startContext = any(),
                scheduleLabel = any(),
            )
        } returns OrchestrationRunSummary(
            completed = 0,
            skipped = 1,
            failed = 1,
            startedAny = false,
            lastStartFailure = ExecutionResult.FAILED_START,
        )

        pipeline().execute(scheduleRequest(orchestrationId = "orch-1")).join()

        assertEquals(listOf(ExecutionResult.FAILED_START), recorded.toList())
        assertEquals(0, startCalls.get())
        verify(exactly = 1) {
            notificationCenter.notifyLaunchNotStarted("Test", ExecutionResult.FAILED_START, any())
        }
    }

    @Test
    fun scheduleOrchestration_missing_doesNotRun() = runTest(dispatcher) {
        pipeline().execute(scheduleRequest(orchestrationId = "missing")).join()

        assertEquals(listOf(ExecutionResult.FAILED_VALIDATION), recorded.toList())
        coVerify(exactly = 0) { orchestrationRunner.runScheduled(any(), any(), any()) }
        assertEquals(0, startCalls.get())
    }
}
