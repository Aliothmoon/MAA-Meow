package com.aliothmoon.maameow.domain.service

import android.content.Context
import android.os.DeadObjectException
import android.os.IBinder
import android.os.SystemClock
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.MaaCoreService
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.maa.AsstMsg
import com.aliothmoon.maameow.maa.callback.MaaCallbackDispatcher
import com.aliothmoon.maameow.constant.DefaultDisplayConfig
import com.aliothmoon.maameow.data.model.LogLevel
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.models.RemoteBackend
import com.aliothmoon.maameow.domain.models.RunMode
import com.aliothmoon.maameow.domain.models.VirtualDisplayBackend
import com.aliothmoon.maameow.domain.models.WorkerExit
import com.aliothmoon.maameow.domain.models.WorkerStartException
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.manager.RemoteAccessCoordinator
import com.aliothmoon.maameow.manager.RemoteAccessState
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.manager.RootManager
import com.aliothmoon.maameow.manager.ShizukuManager
import com.aliothmoon.maameow.utils.device.ColorOsPermissionMonitor
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class MaaCompositionServiceTest {

    private val calls = mutableListOf<String>()

    @Before
    fun setUp() {
        clearMocks(RemoteServiceManager, ShizukuManager, RootManager, RemoteAccessCoordinator)
        stubBackends()
        every { RemoteAccessCoordinator.refresh() } returns RemoteAccessState(
            shizukuAvailable = true,
            shizukuGranted = true,
            configuredBackend = RemoteBackend.SHIZUKU,
        )
    }

    @After
    fun tearDown() {
        stopKoin()
    }

    /** 未指定的依赖一律 relaxed */
    private fun createService(
        context: Context = mockk(relaxed = true) {
            every { applicationContext } returns mockk(relaxed = true)
        },
        resourceLoader: MaaResourceLoader = mockk(relaxed = true),
        appSettings: AppSettingsManager = mockk(relaxed = true),
        gameMuteCoordinator: GameMuteCoordinator = mockk(relaxed = true),
        serviceDiedEvent: MutableSharedFlow<ServiceDeathInfo> = MutableSharedFlow(),
        sessionLogger: MaaSessionLogger = mockk(relaxed = true),
        taskChainState: TaskChainState = mockk(relaxed = true),
        coreSession: CoreSession = mockk(relaxed = true),
        hotUpdate: HotUpdateGate = mockk(relaxed = true),
        telemetry: RunTelemetry = mockk(relaxed = true),
    ) = MaaCompositionService(
        context = context,
        resourceLoader = resourceLoader,
        appSettings = appSettings,
        gameMuteCoordinator = gameMuteCoordinator,
        unifiedStateDispatcher = mockk<UnifiedStateDispatcher>(relaxed = true) {
            every { this@mockk.serviceDiedEvent } returns serviceDiedEvent
        },
        sessionLogger = sessionLogger,
        appWatchdog = mockk<AppWatchdog>(relaxed = true) {
            every { appDiedEvent } returns MutableSharedFlow()
            every { displayDriftEvent } returns MutableSharedFlow()
        },
        gameFpsWatcher = mockk(relaxed = true),
        taskChainState = taskChainState,
        subTaskHandler = mockk(relaxed = true),
        taskChainStatusTracker = mockk(relaxed = true),
        notificationCenter = mockk(relaxed = true),
        liveCoordinator = mockk(relaxed = true),
        dropsRefresher = mockk(relaxed = true),
        setParamsErrors = mockk(relaxed = true),
        toolboxResultCollector = mockk(relaxed = true),
        coreSession = coreSession,
        mountPlanner = mockk(relaxed = true),
        telemetry = telemetry,
        screenGate = mockk(relaxed = true),
        processExitJournal = mockk(relaxed = true),
        hotUpdate = hotUpdate,
    )

    // ==================== 关游戏与启动游戏 ====================

    private data class Env(
        val service: MaaCompositionService,
        val appSettings: AppSettingsManager,
    )

    private fun createEnv(
        initiallyConnected: Boolean = true,
        forceStopError: Throwable? = null,
        muted: Boolean = false,
    ): Env {
        val remote = mockk<RemoteService> {
            every { asBinder() } returns mockk<IBinder>()
            every { stopVirtualDisplay() } answers {
                calls += "stopVirtualDisplay"
            }
            every { forceStopGame(any()) } answers {
                calls += "forceStopGame:${firstArg<String>()}"
                forceStopError?.let { throw it }
            }
        }

        val serviceState = MutableStateFlow<RemoteServiceManager.ServiceState>(
            if (initiallyConnected) RemoteServiceManager.ServiceState.Connected(remote)
            else RemoteServiceManager.ServiceState.Disconnected
        )

        every { RemoteServiceManager.state } returns serviceState
        every { RemoteServiceManager.getInstanceOrNull() } answers {
            (serviceState.value as? RemoteServiceManager.ServiceState.Connected)?.service
        }
        coEvery { RemoteServiceManager.useRemoteService<Any?>(any(), any(), any()) } coAnswers {
            serviceState.value = RemoteServiceManager.ServiceState.Connected(remote)
            thirdArg<suspend (RemoteService) -> Any?>().invoke(remote)
        }
        coEvery {
            RemoteServiceManager.callOrRestart<Any?>(any(), any(), any(), any(), any())
        } coAnswers {
            val svc = firstArg<RemoteService>()
            val block = arg<(RemoteService) -> Any?>(4)
            block(svc)
        }

        val gameMuteCoordinator = mockk<GameMuteCoordinator>(relaxed = true) {
            every { isMuted } returns MutableStateFlow(muted)
            coEvery { unmute() } coAnswers {
                calls += "unmute"
                true
            }
            coEvery { mute(any()) } coAnswers {
                calls += "mute:${firstArg<String?>()}"
                true
            }
        }

        val appSettings = mockk<AppSettingsManager>(relaxed = true)
        val service = createService(appSettings = appSettings, gameMuteCoordinator = gameMuteCoordinator)
        return Env(service, appSettings)
    }

    private fun stubBackgroundLaunch(env: Env, backendResults: List<Boolean>) {
        val remote = RemoteServiceManager.getInstanceOrNull()!!
        every { env.appSettings.runMode } returns MutableStateFlow(RunMode.BACKGROUND)
        every { env.appSettings.virtualDisplayBackend } returns MutableStateFlow(VirtualDisplayBackend.LEGACY)
        every { env.appSettings.backgroundResolution } returns MutableStateFlow(DefaultDisplayConfig.ResolutionPreference.P720)
        val results = ArrayDeque(backendResults)
        every { remote.setVirtualDisplayBackend(any()) } answers {
            calls += "setVirtualDisplayBackend"
            results.removeFirst()
        }
        every { remote.setVirtualDisplayMode(any()) } answers {
            calls += "setVirtualDisplayMode"
            true
        }
        every { remote.setVirtualDisplayResolution(any(), any(), any()) } answers {
            calls += "setVirtualDisplayResolution"
        }
        every { remote.startVirtualDisplay() } answers {
            calls += "startVirtualDisplay"
            201
        }
        every { remote.launchGame(any()) } answers {
            calls += "launchGame:${firstArg<String>()}"
            true
        }
    }

    @Test
    fun closeGame_stopsVirtualDisplayBeforeForceStop() = runBlocking {
        val env = createEnv()

        val closed = env.service.closeGame(GAME_PKG)

        assertTrue(closed)
        assertEquals(
            listOf("stopVirtualDisplay", "unmute", "forceStopGame:$GAME_PKG"),
            calls,
        )
    }

    @Test
    fun closeGame_forceStopFailureStillStopsVirtualDisplayFirst() = runBlocking {
        val env = createEnv(forceStopError = IllegalStateException("force stop failed"))

        val closed = env.service.closeGame(GAME_PKG)

        assertFalse(closed)
        assertEquals(
            listOf("stopVirtualDisplay", "unmute", "forceStopGame:$GAME_PKG"),
            calls,
        )
    }

    @Test
    fun closeGame_disconnectedAtStopStillConnectsToForceStop() = runBlocking {
        val env = createEnv(initiallyConnected = false)

        val closed = env.service.closeGame(GAME_PKG)

        assertTrue(closed)
        assertEquals(
            listOf("unmute", "forceStopGame:$GAME_PKG"),
            calls,
        )
    }

    @Test
    fun closeGame_rethrowsCancellationException() = runBlocking {
        val env = createEnv(forceStopError = CancellationException("cancelled"))

        try {
            env.service.closeGame(GAME_PKG)
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }
        assertEquals(
            listOf("stopVirtualDisplay", "unmute", "forceStopGame:$GAME_PKG"),
            calls,
        )
    }

    @Test
    fun launchGame_closesLeftoverDisplayAndRetries_whenBackendSwitchRefused() = runBlocking {
        val env = createEnv()
        stubBackgroundLaunch(env, backendResults = listOf(false, true))

        val launched = env.service.launchGame("Official")

        assertTrue(launched)
        assertEquals(201, env.service.backgroundDisplayId.value)
        assertEquals(
            listOf(
                "setVirtualDisplayBackend",
                "stopVirtualDisplay",
                "unmute",
                "setVirtualDisplayBackend",
                "setVirtualDisplayMode",
                "setVirtualDisplayResolution",
                "startVirtualDisplay",
                "launchGame:$GAME_PKG",
            ),
            calls,
        )
    }

    @Test
    fun launchGame_remutesAfterClosingLeftoverDisplay_whenMutedBeforeStart() = runBlocking {
        val env = createEnv(muted = true)
        stubBackgroundLaunch(env, backendResults = listOf(false, true))

        val launched = env.service.launchGame("Official")

        assertTrue(launched)
        assertEquals(
            listOf(
                "setVirtualDisplayBackend",
                "stopVirtualDisplay",
                "unmute",
                "setVirtualDisplayBackend",
                "mute:Official",
                "setVirtualDisplayMode",
                "setVirtualDisplayResolution",
                "startVirtualDisplay",
                "launchGame:$GAME_PKG",
            ),
            calls,
        )
    }

    @Test
    fun launchGame_failsAfterSingleRetry_whenBackendSwitchStillRefused() = runBlocking {
        val env = createEnv(muted = true)
        stubBackgroundLaunch(env, backendResults = listOf(false, false))

        val launched = env.service.launchGame("Official")

        assertFalse(launched)
        assertEquals(
            listOf("setVirtualDisplayBackend", "stopVirtualDisplay", "unmute", "setVirtualDisplayBackend"),
            calls,
        )
    }

    // ==================== Core 死亡 ====================

    @Test
    fun workerDeath_logsExitAndNoKeepAliveHint() = runBlocking {
        val deaths = MutableSharedFlow<ServiceDeathInfo>(replay = 1)
        val sessionLogger = mockk<MaaSessionLogger>(relaxed = true)
        val context = mockk<Context>(relaxed = true) {
            every { applicationContext } returns mockk(relaxed = true)
            every { getString(R.string.runlog_core_terminated) } returns "TERMINATED"
            every { getString(R.string.runlog_core_exit_worker, *anyVararg()) } answers {
                "EXIT:${(args[1] as Array<*>)[0]}"
            }
        }
        createService(context = context, serviceDiedEvent = deaths, sessionLogger = sessionLogger)

        deaths.emit(ServiceDeathInfo(ServiceDeathInfo.Cause.CORE_DIED, pid = 42, exit = WorkerExit(signaled = true, value = 11, reason = 0)))

        coVerify(timeout = 3_000) { sessionLogger.completeSessionAndWait("SERVICE_DIED") }
        coVerify { sessionLogger.appendAndWait("TERMINATED", LogLevel.ERROR) }
        coVerify { sessionLogger.appendAndWait("EXIT:terminated by signal 11 (SIGSEGV)", LogLevel.WARNING) }
        coVerify(exactly = 1) { sessionLogger.appendAndWait(any(), LogLevel.WARNING) }
    }

    @Test
    fun deathDuringStart_failureAfterwardKeepsErrorAndIsNotReportedAgain() = runBlocking {
        // 收集方在 IO 线程上订阅，发出时可能还没订上
        val deaths = MutableSharedFlow<ServiceDeathInfo>(replay = 1)
        val telemetry = mockk<RunTelemetry>(relaxed = true)
        val service = createService(
            appSettings = mockk(relaxed = true) {
                every { runMode } returns MutableStateFlow(RunMode.BACKGROUND)
                every { runDurationLimitEnabled } returns MutableStateFlow(false)
                every { runDurationLimitMinutes } returns MutableStateFlow(0)
                every { virtualDisplayBackend } returns MutableStateFlow(VirtualDisplayBackend.LEGACY)
            },
            resourceLoader = mockk(relaxed = true) {
                coEvery { ensureLoaded(any()) } returns Result.success(Unit)
            },
            taskChainState = mockk(relaxed = true) { every { profileId } returns MutableStateFlow("") },
            serviceDiedEvent = deaths,
            telemetry = telemetry,
        )
        // 启动中进程死了：死亡处理先置 ERROR，随后调用方拿到 DeadObjectException
        coEvery { RemoteServiceManager.useRemoteService<MaaCompositionService.StartResult>(any(), any(), any()) } coAnswers {
            deaths.emit(ServiceDeathInfo(ServiceDeathInfo.Cause.CORE_DIED, pid = 42))
            withTimeout(3_000) { service.state.first { it == MaaExecutionState.ERROR } }
            throw DeadObjectException()
        }

        service.start(emptyList(), CLIENT, null)

        assertEquals(MaaExecutionState.ERROR, service.state.value)
        coVerify(exactly = 0) { telemetry.onStartFailed(any(), any()) }

        // 下一轮在前置检查就被拒：上一轮的死亡标记不能吞掉这次上报
        every { RemoteAccessCoordinator.refresh() } returns RemoteAccessState(configuredBackend = RemoteBackend.SHIZUKU)
        service.start(emptyList(), CLIENT, null)

        coVerify(exactly = 1) { telemetry.onStartFailed("BACKEND_UNAVAILABLE", any()) }
    }

    @Test
    fun environmentUnsupported_rejectsWithItsOwnResultAndCode() = runBlocking {
        val unsupported = WorkerStartException(WorkerExit(false, WorkerExit.EXIT_HOOK_UNSUPPORTED, 0), "hooks")
        val telemetry = mockk<RunTelemetry>(relaxed = true)
        val service = createService(
            appSettings = mockk(relaxed = true) {
                every { runMode } returns MutableStateFlow(RunMode.BACKGROUND)
                every { runDurationLimitEnabled } returns MutableStateFlow(false)
                every { runDurationLimitMinutes } returns MutableStateFlow(0)
                every { virtualDisplayBackend } returns MutableStateFlow(VirtualDisplayBackend.LEGACY)
            },
            resourceLoader = mockk(relaxed = true) {
                coEvery { ensureLoaded(any()) } returns Result.failure(unsupported)
            },
            taskChainState = mockk(relaxed = true) { every { profileId } returns MutableStateFlow("") },
            telemetry = telemetry,
        )

        val result = service.start(emptyList(), CLIENT, null)

        assertEquals(MaaCompositionService.StartResult.EnvironmentUnsupported, result)
        coVerify(exactly = 1) { telemetry.onStartFailed("ENVIRONMENT_UNSUPPORTED", any()) }
    }

    private data class Broken(
        val result: MaaCompositionService.StartResult,
        val state: MaaExecutionState,
        val sessionLogger: MaaSessionLogger,
    )

    /** 资源已加载，worker 在 useRemoteService 里才没了 */
    private fun startAndBreak(
        unbind: Boolean,
        telemetry: RunTelemetry,
        inside: () -> Unit = {},
    ): Broken = runBlocking {
        var unbinds = 0
        every { RemoteServiceManager.explicitUnbindCount } answers { unbinds }
        val remote = mockk<RemoteService>(relaxed = true)
        coEvery { RemoteServiceManager.useRemoteService<MaaCompositionService.StartResult>(any(), any(), any()) } coAnswers {
            if (unbind) unbinds++
            inside()
            thirdArg<suspend (RemoteService) -> MaaCompositionService.StartResult>().invoke(remote)
        }
        val sessionLogger = mockk<MaaSessionLogger>(relaxed = true)
        val service = createService(
            appSettings = mockk(relaxed = true) {
                every { runMode } returns MutableStateFlow(RunMode.BACKGROUND)
                every { runDurationLimitEnabled } returns MutableStateFlow(false)
                every { runDurationLimitMinutes } returns MutableStateFlow(0)
                every { virtualDisplayBackend } returns MutableStateFlow(VirtualDisplayBackend.LEGACY)
            },
            resourceLoader = mockk(relaxed = true) {
                coEvery { ensureLoaded(any()) } returns Result.success(Unit)
                every { loadedCoreOrNull() } returns null
            },
            taskChainState = mockk(relaxed = true) { every { profileId } returns MutableStateFlow("") },
            sessionLogger = sessionLogger,
            telemetry = telemetry,
        )
        val result = service.start(emptyList(), CLIENT, null)
        Broken(result, service.state.value, sessionLogger)
    }

    @Test
    fun coreGoneAfterUnbind_failsAsServiceUnboundNotCoreNotLoaded() {
        val telemetry = mockk<RunTelemetry>(relaxed = true)

        val broken = startAndBreak(unbind = true, telemetry = telemetry)

        assertEquals(MaaCompositionService.StartResult.ServiceUnbound, broken.result)
        // 人为断开不算出错，和异常路径一样回 IDLE
        assertEquals(MaaExecutionState.IDLE, broken.state)
        coVerify(exactly = 1) { telemetry.onStartFailed("REMOTE_UNBOUND", any()) }
        coVerify(exactly = 0) { telemetry.onStartFailed("CORE_NOT_LOADED", any()) }
        verify { broken.sessionLogger.appendToFileOnly(match { it.startsWith("[Unbound] CORE_NOT_LOADED") }, LogLevel.WARNING) }
    }

    @Test
    fun coreGoneWithoutUnbind_staysCoreNotLoaded() {
        val telemetry = mockk<RunTelemetry>(relaxed = true)

        val broken = startAndBreak(unbind = false, telemetry = telemetry)

        assertTrue(broken.result is MaaCompositionService.StartResult.ResourceError)
        assertEquals(MaaExecutionState.ERROR, broken.state)
        coVerify(exactly = 1) { telemetry.onStartFailed("CORE_NOT_LOADED", any()) }
    }

    @Test
    fun deadBinderAfterUnbind_failsAsServiceUnboundNotRemoteAccessUnavailable() {
        val telemetry = mockk<RunTelemetry>(relaxed = true)

        val broken = startAndBreak(unbind = true, telemetry = telemetry) { throw DeadObjectException() }

        assertEquals(MaaCompositionService.StartResult.ServiceUnbound, broken.result)
        assertEquals(MaaExecutionState.IDLE, broken.state)
        coVerify(exactly = 1) { telemetry.onStartFailed("REMOTE_UNBOUND", any()) }
        coVerify(exactly = 0) { telemetry.onStartFailed("REMOTE_ACCESS_UNAVAILABLE", any()) }
    }

    // ==================== 预加载资源 ====================

    private var currentClient = CLIENT

    /** 热更落盘与 prepareResources 共用 startMutex，awaitFresh 里模拟一次落盘 */
    private inner class CommittingGate : HotUpdateGate {
        lateinit var service: MaaCompositionService
        var afterCommit: () -> Unit = {}
        override val coreRevision = MutableStateFlow(0)

        override suspend fun awaitFresh(clientType: String, budget: Duration) {
            calls += "awaitFresh:$clientType"
            // 锁内调用会互等到超时
            withTimeout(1.seconds) { service.whenIdle { calls += "commit" } }
            afterCommit()
        }
    }

    private val gate = CommittingGate()

    private fun preparingService(): MaaCompositionService {
        val resourceLoader = mockk<MaaResourceLoader>(relaxed = true) {
            coEvery { ensureLoaded(any()) } coAnswers {
                calls += "ensureLoaded:${firstArg<String>()}"
                Result.success(Unit)
            }
        }
        val taskChainState = mockk<TaskChainState>(relaxed = true) {
            every { clientType } answers { currentClient }
        }
        return createService(resourceLoader = resourceLoader, taskChainState = taskChainState, hotUpdate = gate)
            .also { gate.service = it }
    }

    private fun setState(service: MaaCompositionService, state: MaaExecutionState) {
        val field = MaaCompositionService::class.java.getDeclaredField("_state").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(service) as MutableStateFlow<MaaExecutionState>).value = state
    }

    @Test
    fun awaitsHotUpdateOutsideLock_beforeLoading() = runBlocking {
        preparingService().prepareResources(CLIENT)

        assertEquals(listOf("awaitFresh:$CLIENT", "commit", "ensureLoaded:$CLIENT"), calls)
    }

    @Test
    fun busy_skipsHotUpdateWaitAndLoad() = runBlocking {
        val service = preparingService()
        setState(service, MaaExecutionState.RUNNING)

        service.prepareResources(CLIENT)

        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun clientSwitchedDuringWait_skipsStaleLoad() = runBlocking {
        val service = preparingService()
        gate.afterCommit = { currentClient = "YoStarJP" }

        service.prepareResources(CLIENT)

        assertEquals(listOf("awaitFresh:$CLIENT", "commit"), calls)
    }

    @Test
    fun alreadyAwaited_skipsHotUpdateWait() = runBlocking {
        preparingService().prepareResources(CLIENT, awaitHotUpdate = false)

        assertEquals(listOf("ensureLoaded:$CLIENT"), calls)
    }

    @Test
    fun colorOsMonitor_shouldRemindAndMuted_logsWarningEvenWhenPopupSkipped() = runBlocking {
        val sessionLogger = mockk<MaaSessionLogger>(relaxed = true)
        val context = mockk<Context>(relaxed = true) {
            every { applicationContext } returns mockk(relaxed = true)
            every { getString(R.string.task_start_coloros_permission_monitor_warning_log) } returns "coloros-warn"
        }
        val appSettings = mockk<AppSettingsManager>(relaxed = true) {
            every { skipColorOsPermissionMonitorWarning } returns MutableStateFlow(true)
        }
        val muteCoordinator = mockk<GameMuteCoordinator>(relaxed = true) {
            every { isMuted } returns MutableStateFlow(true)
        }
        val service = createService(
            context = context,
            appSettings = appSettings,
            gameMuteCoordinator = muteCoordinator,
            sessionLogger = sessionLogger,
        )

        service.logColorOsPermissionMonitorStatus(
            ColorOsPermissionMonitor.DetectionResult(
                isRestricted = true,
                source = ColorOsPermissionMonitor.Source.PROP,
                rawProp = "true",
                shouldRemind = true,
            )
        )

        coVerify(exactly = 1) {
            sessionLogger.appendToFileOnly(
                "[Env] coloros_permission_monitor restricted=true remind=true skipped=true muted=true source=PROP prop=true"
            )
        }
        coVerify(exactly = 1) {
            sessionLogger.appendAndWait("coloros-warn", LogLevel.WARNING)
        }
    }

    @Test
    fun colorOsMonitor_shouldRemindWithoutMute_onlyLogsEnvNoUiWarning() = runBlocking {
        val sessionLogger = mockk<MaaSessionLogger>(relaxed = true)
        val appSettings = mockk<AppSettingsManager>(relaxed = true) {
            every { skipColorOsPermissionMonitorWarning } returns MutableStateFlow(false)
        }
        val muteCoordinator = mockk<GameMuteCoordinator>(relaxed = true) {
            every { isMuted } returns MutableStateFlow(false)
        }
        val service = createService(
            appSettings = appSettings,
            gameMuteCoordinator = muteCoordinator,
            sessionLogger = sessionLogger,
        )

        service.logColorOsPermissionMonitorStatus(
            ColorOsPermissionMonitor.DetectionResult(
                isRestricted = true,
                source = ColorOsPermissionMonitor.Source.PROP,
                rawProp = "true",
                shouldRemind = true,
            )
        )

        coVerify(exactly = 1) {
            sessionLogger.appendToFileOnly(
                "[Env] coloros_permission_monitor restricted=true remind=true skipped=false muted=false source=PROP prop=true"
            )
        }
        coVerify(exactly = 0) {
            sessionLogger.appendAndWait(any(), any())
        }
    }

    @Test
    fun colorOsMonitor_restrictedBelow16WithMute_onlyLogsEnvNoUiWarning() = runBlocking {
        val sessionLogger = mockk<MaaSessionLogger>(relaxed = true)
        val appSettings = mockk<AppSettingsManager>(relaxed = true) {
            every { skipColorOsPermissionMonitorWarning } returns MutableStateFlow(false)
        }
        val muteCoordinator = mockk<GameMuteCoordinator>(relaxed = true) {
            every { isMuted } returns MutableStateFlow(true)
        }
        val service = createService(
            appSettings = appSettings,
            gameMuteCoordinator = muteCoordinator,
            sessionLogger = sessionLogger,
        )

        service.logColorOsPermissionMonitorStatus(
            ColorOsPermissionMonitor.DetectionResult(
                isRestricted = true,
                source = ColorOsPermissionMonitor.Source.PROP,
                rawProp = "true",
                shouldRemind = false,
            )
        )

        coVerify(exactly = 1) {
            sessionLogger.appendToFileOnly(
                "[Env] coloros_permission_monitor restricted=true remind=false skipped=false muted=true source=PROP prop=true"
            )
        }
        coVerify(exactly = 0) {
            sessionLogger.appendAndWait(any(), any())
        }
    }

    @Test
    fun colorOsMonitor_nonColorOs_logsNothing() = runBlocking {
        val sessionLogger = mockk<MaaSessionLogger>(relaxed = true)
        val muteCoordinator = mockk<GameMuteCoordinator>(relaxed = true) {
            every { isMuted } returns MutableStateFlow(true)
        }
        val service = createService(
            gameMuteCoordinator = muteCoordinator,
            sessionLogger = sessionLogger,
        )

        service.logColorOsPermissionMonitorStatus(
            ColorOsPermissionMonitor.DetectionResult(
                isRestricted = false,
                source = ColorOsPermissionMonitor.Source.NON_COLOROS,
                rawProp = "",
                shouldRemind = false,
            )
        )

        coVerify(exactly = 0) { sessionLogger.appendToFileOnly(any()) }
        coVerify(exactly = 0) { sessionLogger.appendAndWait(any(), any()) }
    }

    // ==================== 连接重连与空闲等待 ====================

    private fun stubCallbackDispatcher(forward: (Int) -> Unit) {
        val dispatcher = mockk<MaaCallbackDispatcher> {
            every { onEvent(any(), any()) } answers { forward(firstArg()) }
        }
        startKoin { modules(module { single { dispatcher } }) }
    }

    @Test
    fun ensureMaaInstance_existingInstanceStillBindsCallback() = runBlocking {
        val coreSession = mockk<CoreSession>(relaxed = true)
        val maa = mockk<MaaCoreService>(relaxed = true) {
            every { hasInstance() } returns true
        }
        val service = createService(coreSession = coreSession)

        val err = service.ensureMaaInstance(maa)

        assertEquals(null, err)
        verify(exactly = 1) { coreSession.setCallback(service.callback) }
        verify(exactly = 0) { maa.CreateInstance() }
    }

    @Test
    fun asyncConnect_waitsForCoreIdleBeforeConnectingWithoutStopping() = runTest {
        var polls = 0
        var connectedWhileRunning = false
        val maa = mockk<MaaCoreService>(relaxed = true) {
            every { Running() } answers { ++polls <= 2 }
        }
        val service = createService()
        every { maa.AsyncConnect(any(), any(), any(), any()) } answers {
            connectedWhileRunning = polls <= 2
            // 回调先于 AsyncConnect 返回（早到），仍应按 callId 命中
            service.callback.onCallback(
                AsstMsg.AsyncCallInfo.value,
                """{"async_call_id":7,"what":"Connect","details":{"ret":true}}""",
            )
            7
        }

        val err = service.asyncConnect(maa, "{}")

        assertEquals(null, err)
        assertEquals(false, connectedWhileRunning)
        verify(exactly = 0) { maa.Stop() }
        verify(exactly = 1) { maa.AsyncConnect("", "Android", "{}", false) }
    }

    @Test
    fun asyncConnect_coreStuckAfterStop_invalidatesLoaderAndSkipsConnect() = runTest {
        val resourceLoader = mockk<MaaResourceLoader>(relaxed = true)
        val maa = mockk<MaaCoreService>(relaxed = true) {
            every { Running() } returns true
            every { Stop() } returns true
        }
        val service = createService(resourceLoader = resourceLoader)

        val err = service.asyncConnect(maa, "{}")

        assertTrue(err is MaaCompositionService.StartResult.ConnectionError)
        verify(exactly = 1) { resourceLoader.invalidate() }
        verify(exactly = 0) { maa.AsyncConnect(any(), any(), any(), any()) }
    }

    @Test
    fun asyncConnect_idleCore_keepsLoadedWorker() = runTest {
        val resourceLoader = mockk<MaaResourceLoader>(relaxed = true)
        val maa = mockk<MaaCoreService>(relaxed = true) {
            every { Running() } returns false
            every { AsyncConnect(any(), any(), any(), any()) } returns 0
        }
        val service = createService(resourceLoader = resourceLoader)

        service.asyncConnect(maa, "{}")

        verify(exactly = 0) { resourceLoader.invalidate() }
    }

    @Test
    fun stop_stopRejectedWhileRunning_invalidatesLoader() = runBlocking {
        val resourceLoader = mockk<MaaResourceLoader>(relaxed = true)
        val maa = mockk<MaaCoreService>(relaxed = true) {
            every { Running() } returns true
            every { Stop() } returns false
        }
        val coreSession = mockk<CoreSession>(relaxed = true) {
            every { getOrNull() } returns maa
        }
        val service = createService(resourceLoader = resourceLoader, coreSession = coreSession)
        every { RemoteServiceManager.getInstanceOrNull() } returns mockk(relaxed = true)

        val result = service.stop()

        assertEquals(MaaCompositionService.StopResult.Failed, result)
        verify(exactly = 1) { resourceLoader.invalidate() }
        assertEquals(MaaExecutionState.IDLE, service.state.value)
        coVerify(timeout = 2_000) { resourceLoader.ensureLoaded(any()) }
    }

    @Test
    fun stop_stuckCoreWithServiceDisconnected_doesNotReconnect() = runBlocking {
        val resourceLoader = mockk<MaaResourceLoader>(relaxed = true)
        val maa = mockk<MaaCoreService>(relaxed = true) {
            every { Running() } returns true
            every { Stop() } returns false
        }
        val coreSession = mockk<CoreSession>(relaxed = true) {
            every { getOrNull() } returns maa
        }
        val service = createService(resourceLoader = resourceLoader, coreSession = coreSession)
        every { RemoteServiceManager.getInstanceOrNull() } returns null

        service.stop()
        delay(300)

        verify(exactly = 1) { resourceLoader.invalidate() }
        coVerify(exactly = 0) { resourceLoader.ensureLoaded(any()) }
    }

    @Test
    fun asyncConnect_recoversLostPushCallbackViaSyncEvents() = runTest {
        var syncCalls = 0
        val coreSession = mockk<CoreSession>(relaxed = true)
        val maa = mockk<MaaCoreService>(relaxed = true) {
            every { Running() } returns false
            every { AsyncConnect(any(), any(), any(), any()) } returns 5
        }
        val service = createService(coreSession = coreSession)
        coEvery { coreSession.syncEvents() } coAnswers {
            syncCalls++
            if (syncCalls == 1) {
                // 连接前排空：旧的失败 AsyncCallInfo 不得干扰本次连接
                service.callback.onCallback(
                    AsstMsg.AsyncCallInfo.value,
                    """{"async_call_id":4,"what":"Connect","details":{"ret":false}}""",
                )
            } else {
                // 1.5s 推送未到时主动补拉到本次成功结果
                service.callback.onCallback(
                    AsstMsg.AsyncCallInfo.value,
                    """{"async_call_id":5,"what":"Connect","details":{"ret":true}}""",
                )
            }
        }

        val err = service.asyncConnect(maa, "{}")

        assertEquals(null, err)
        assertEquals(2, syncCalls)
    }

    @Test
    fun asyncConnect_slowConnectStillSucceeds() = runTest {
        val maa = mockk<MaaCoreService>(relaxed = true) {
            every { Running() } returns false
            every { AsyncConnect(any(), any(), any(), any()) } returns 5
        }
        val service = createService()
        launch {
            delay(4_000)
            service.callback.onCallback(
                AsstMsg.AsyncCallInfo.value,
                """{"async_call_id":5,"what":"Connect","details":{"ret":true}}""",
            )
        }

        assertEquals(null, service.asyncConnect(maa, "{}"))
        assertEquals(4_000L, testScheduler.currentTime)
    }

    @Test
    fun asyncConnect_noResult_failsWithinTenSeconds() = runTest {
        val telemetry = mockk<RunTelemetry>(relaxed = true)
        val maa = mockk<MaaCoreService>(relaxed = true) {
            every { Running() } returns false
            every { AsyncConnect(any(), any(), any(), any()) } returns 5
        }
        val service = createService(telemetry = telemetry)

        val err = service.asyncConnect(maa, "{}")

        assertTrue(err is MaaCompositionService.StartResult.ConnectionError)
        assertTrue(testScheduler.currentTime in 9_000L..10_000L)
        coVerify(exactly = 1) { telemetry.onStartFailed("MAA_CONNECT_ERROR", any()) }
    }

    @Test
    fun asyncConnect_stoppedWhileConnecting_endsEarlyWithoutReportingFailure() = runTest {
        val telemetry = mockk<RunTelemetry>(relaxed = true)
        val maa = mockk<MaaCoreService>(relaxed = true) {
            every { Running() } returns false
            every { AsyncConnect(any(), any(), any(), any()) } returns 5
        }
        val service = createService(telemetry = telemetry)
        setState(service, MaaExecutionState.STARTING)
        launch {
            delay(1_000)
            setState(service, MaaExecutionState.IDLE)
        }

        val result = service.asyncConnect(maa, "{}")

        assertTrue(result is MaaCompositionService.StartResult.Success)
        assertEquals(MaaExecutionState.IDLE, service.state.value)
        assertTrue(testScheduler.currentTime < 2_000L)
        coVerify(exactly = 0) { telemetry.onStartFailed(any(), any()) }
    }

    @Test
    fun asyncConnect_ignoresMismatchedCallIdAndNonConnectCallbacks() = runTest {
        var syncCalls = 0
        val coreSession = mockk<CoreSession>(relaxed = true)
        val maa = mockk<MaaCoreService>(relaxed = true) {
            every { Running() } returns false
        }
        val service = createService(coreSession = coreSession)
        every { maa.AsyncConnect(any(), any(), any(), any()) } answers {
            // 提前到达一条旧 Connect 失败与一条同 ID 的非 Connect 回调，均应被忽略
            service.callback.onCallback(
                AsstMsg.AsyncCallInfo.value,
                """{"async_call_id":8,"what":"Connect","details":{"ret":false}}""",
            )
            service.callback.onCallback(
                AsstMsg.AsyncCallInfo.value,
                """{"async_call_id":9,"what":"Click","details":{"ret":false}}""",
            )
            9
        }
        coEvery { coreSession.syncEvents() } coAnswers {
            syncCalls++
            if (syncCalls == 2) {
                // 等待期间又来一条旧 callId=8 的失败回调，同样忽略，直到 callId=9 到达
                service.callback.onCallback(
                    AsstMsg.AsyncCallInfo.value,
                    """{"async_call_id":8,"what":"Connect","details":{"ret":false}}""",
                )
                service.callback.onCallback(
                    AsstMsg.AsyncCallInfo.value,
                    """{"async_call_id":9,"what":"Connect","details":{"ret":true}}""",
                )
            }
        }

        val err = service.asyncConnect(maa, "{}")

        assertEquals(null, err)
        assertEquals(2, syncCalls)
    }

    @Test
    fun asyncConnect_invalidCallIdFailsImmediately() = runTest {
        val coreSession = mockk<CoreSession>(relaxed = true)
        val maa = mockk<MaaCoreService>(relaxed = true) {
            every { Running() } returns false
            every { AsyncConnect(any(), any(), any(), any()) } returns 0
        }
        val service = createService(coreSession = coreSession)

        val err = service.asyncConnect(maa, "{}")

        assertTrue(err is MaaCompositionService.StartResult.ConnectionError)
        assertEquals(
            MaaCompositionService.StartResult.ConnectionError.ConnectPhase.MAA_CONNECT,
            (err as MaaCompositionService.StartResult.ConnectionError).phase,
        )
        // 无效 callId 不应走 1.5s 超时补拉
        coVerify(exactly = 1) { coreSession.syncEvents() }
    }

    @Test
    fun asyncConnect_dropsStaleTerminalCallbacksDuringDrainAndCatchUp() = runTest {
        var syncCalls = 0
        val forwarded = mutableListOf<Int>()
        val coreSession = mockk<CoreSession>(relaxed = true)
        val maa = mockk<MaaCoreService>(relaxed = true) {
            every { Running() } returns false
        }
        val service = createService(coreSession = coreSession)
        stubCallbackDispatcher { msg ->
            forwarded += msg
            if (msg == AsstMsg.AllTasksCompleted.value ||
                msg == AsstMsg.TaskChainStopped.value ||
                msg == AsstMsg.InitFailed.value ||
                msg == AsstMsg.Destroyed.value
            ) {
                service.reportRunState(MaaExecutionState.IDLE)
            }
        }
        service.reportRunState(MaaExecutionState.STARTING)

        every { maa.AsyncConnect(any(), any(), any(), any()) } answers {
            // 连接阶段放行本次 ConnectionInfo，屏蔽旧终态回调
            service.callback.onCallback(AsstMsg.ConnectionInfo.value, """{"what":"Connected"}""")
            service.callback.onCallback(AsstMsg.AllTasksCompleted.value, "{}")
            5
        }
        coEvery { coreSession.syncEvents() } coAnswers {
            syncCalls++
            if (syncCalls == 1) {
                // 连接前排空：旧会话终态、初始化失败与旧连接日志全部丢弃
                service.callback.onCallback(AsstMsg.AllTasksCompleted.value, "{}")
                service.callback.onCallback(AsstMsg.TaskChainStopped.value, "{}")
                service.callback.onCallback(AsstMsg.InitFailed.value, """{"what":"old"}""")
                service.callback.onCallback(AsstMsg.Destroyed.value, "{}")
                service.callback.onCallback(AsstMsg.ConnectionInfo.value, """{"what":"Disconnect"}""")
                service.callback.onCallback(
                    AsstMsg.AsyncCallInfo.value,
                    """{"async_call_id":4,"what":"Connect","details":{"ret":false}}""",
                )
            } else {
                // 补拉期间仍屏蔽旧终态，仅让本次 callId=5 完成连接
                service.callback.onCallback(AsstMsg.TaskChainStopped.value, "{}")
                service.callback.onCallback(
                    AsstMsg.AsyncCallInfo.value,
                    """{"async_call_id":5,"what":"Connect","details":{"ret":true}}""",
                )
            }
        }

        val err = service.asyncConnect(maa, "{}")

        assertEquals(null, err)
        assertEquals(2, syncCalls)
        assertEquals(MaaExecutionState.STARTING, service.state.value)
        assertEquals(listOf(AsstMsg.ConnectionInfo.value), forwarded)

        // 连接返回后门控恢复 NORMAL，后续正常回调可送达
        service.callback.onCallback(AsstMsg.AllTasksCompleted.value, "{}")
        assertEquals(MaaExecutionState.IDLE, service.state.value)
        assertEquals(listOf(AsstMsg.ConnectionInfo.value, AsstMsg.AllTasksCompleted.value), forwarded)
    }

    @Test
    fun asyncConnect_failsWithoutConnectingWhenStopReturnsFalse() = runTest {
        val coreSession = mockk<CoreSession>(relaxed = true)
        val maa = mockk<MaaCoreService>(relaxed = true) {
            every { Running() } returns true
            every { Stop() } returns false
        }
        val service = createService(coreSession = coreSession)

        val err = service.asyncConnect(maa, "{}")

        assertTrue(err is MaaCompositionService.StartResult.ConnectionError)
        assertEquals(
            MaaCompositionService.StartResult.ConnectionError.ConnectPhase.MAA_CONNECT,
            (err as MaaCompositionService.StartResult.ConnectionError).phase,
        )
        verify(exactly = 1) { maa.Stop() }
        verify(exactly = 0) { maa.AsyncConnect(any(), any(), any(), any()) }
        coVerify(exactly = 0) { coreSession.syncEvents() }
    }

    @Test
    fun asyncConnect_failsWithoutConnectingWhenCoreStaysRunningAfterStop() = runTest {
        val coreSession = mockk<CoreSession>(relaxed = true)
        val maa = mockk<MaaCoreService>(relaxed = true) {
            every { Running() } returns true
            every { Stop() } returns true
        }
        val service = createService(coreSession = coreSession)

        val err = service.asyncConnect(maa, "{}")

        assertTrue(err is MaaCompositionService.StartResult.ConnectionError)
        assertEquals(
            MaaCompositionService.StartResult.ConnectionError.ConnectPhase.MAA_CONNECT,
            (err as MaaCompositionService.StartResult.ConnectionError).phase,
        )
        verify(exactly = 1) { maa.Stop() }
        verify(exactly = 0) { maa.AsyncConnect(any(), any(), any(), any()) }
        coVerify(exactly = 0) { coreSession.syncEvents() }
    }

    @Test
    fun asyncConnect_stopsStuckCoreThenDrainsAndConnects() = runTest {
        var stopped = false
        val forwarded = mutableListOf<Int>()
        val coreSession = mockk<CoreSession>(relaxed = true)
        val maa = mockk<MaaCoreService>(relaxed = true) {
            every { Running() } answers { !stopped }
            every { Stop() } answers {
                stopped = true
                true
            }
        }
        val service = createService(coreSession = coreSession)
        stubCallbackDispatcher { forwarded += it }
        coEvery { coreSession.syncEvents() } coAnswers {
            // Stop() 产生的 TaskChainStopped 在排空阶段应被吞掉，不伤及新会话
            service.callback.onCallback(AsstMsg.TaskChainStopped.value, "{}")
        }
        every { maa.AsyncConnect(any(), any(), any(), any()) } answers {
            service.callback.onCallback(
                AsstMsg.AsyncCallInfo.value,
                """{"async_call_id":11,"what":"Connect","details":{"ret":true}}""",
            )
            11
        }

        val err = service.asyncConnect(maa, "{}")

        assertEquals(null, err)
        assertTrue(forwarded.isEmpty())
        verify(exactly = 1) { maa.Stop() }
        verify(exactly = 1) { maa.AsyncConnect("", "Android", "{}", false) }
    }

    companion object {
        private const val GAME_PKG = "com.hypergryph.arknights"
        private const val CLIENT = "YoStarEN"

        private fun stubBackends() {
            every { ShizukuManager.isAvailable() } returns true
            every { ShizukuManager.isGranted() } returns true
            every { RootManager.isAvailable() } returns false
            every { RootManager.isGranted() } returns false
        }

        // 整类只挂一次，setUp 里清桩
        @JvmStatic
        @BeforeClass
        fun mockObjects() {
            mockkObject(RemoteServiceManager)
            // RemoteAccessCoordinator 初始化就会取快照，两个后端得先于它桩掉
            mockkObject(ShizukuManager, RootManager)
            stubBackends()
            mockkObject(RemoteAccessCoordinator)
            // 进 STARTING 会拿运行唤醒锁
            mockkStatic(SystemClock::class)
            every { SystemClock.elapsedRealtime() } returns 0L
        }

        @JvmStatic
        @AfterClass
        fun unmockObjects() =
            unmockkObject(RemoteAccessCoordinator, ShizukuManager, RootManager, RemoteServiceManager).also {
                unmockkStatic(SystemClock::class)
            }
    }
}
