package com.aliothmoon.maameow.domain.service

import android.content.Context
import com.aliothmoon.maameow.domain.service.CoreSession
import com.aliothmoon.maameow.data.core.CoreMountPlanner
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.models.RemoteBackend
import com.aliothmoon.maameow.domain.notification.LiveSessionCoordinator
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.maa.callback.SetParamsErrorSignal
import com.aliothmoon.maameow.maa.callback.SubTaskHandler
import com.aliothmoon.maameow.maa.callback.TaskChainStatusTracker
import com.aliothmoon.maameow.maa.callback.ToolboxResultCollector
import com.aliothmoon.maameow.manager.RemoteAccessCoordinator
import com.aliothmoon.maameow.manager.RemoteAccessState
import com.aliothmoon.maameow.manager.RootManager
import com.aliothmoon.maameow.manager.ShizukuManager
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class MaaCompositionServicePrepareResourcesTest {

    private val calls = mutableListOf<String>()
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

    @Before
    fun setUp() {
        clearMocks(ShizukuManager, RootManager, RemoteAccessCoordinator)
        stubBackends()
        every { RemoteAccessCoordinator.refresh() } returns RemoteAccessState(
            shizukuAvailable = true,
            shizukuGranted = true,
            configuredBackend = RemoteBackend.SHIZUKU,
        )
        gate.service = createService()
    }

    @Test
    fun awaitsHotUpdateOutsideLock_beforeLoading() = runBlocking {
        gate.service.prepareResources(CLIENT)

        assertEquals(listOf("awaitFresh:$CLIENT", "commit", "ensureLoaded:$CLIENT"), calls)
    }

    @Test
    fun busy_skipsHotUpdateWaitAndLoad() = runBlocking {
        setState(gate.service, MaaExecutionState.RUNNING)

        gate.service.prepareResources(CLIENT)

        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun clientSwitchedDuringWait_skipsStaleLoad() = runBlocking {
        gate.afterCommit = { currentClient = "YoStarJP" }

        gate.service.prepareResources(CLIENT)

        assertEquals(listOf("awaitFresh:$CLIENT", "commit"), calls)
    }

    @Test
    fun alreadyAwaited_skipsHotUpdateWait() = runBlocking {
        gate.service.prepareResources(CLIENT, awaitHotUpdate = false)

        assertEquals(listOf("ensureLoaded:$CLIENT"), calls)
    }

    private fun setState(service: MaaCompositionService, state: MaaExecutionState) {
        val field = MaaCompositionService::class.java.getDeclaredField("_state").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(service) as MutableStateFlow<MaaExecutionState>).value = state
    }

    private fun createService(): MaaCompositionService {
        val resourceLoader = mockk<MaaResourceLoader>(relaxed = true) {
            coEvery { ensureLoaded(any()) } coAnswers {
                calls += "ensureLoaded:${firstArg<String>()}"
                Result.success(Unit)
            }
        }
        val taskChainState = mockk<TaskChainState>(relaxed = true) {
            every { clientType } answers { currentClient }
        }
        val appContext = mockk<Context>(relaxed = true)
        val context = mockk<Context>(relaxed = true) {
            every { applicationContext } returns appContext
        }
        val unifiedStateDispatcher = mockk<UnifiedStateDispatcher>(relaxed = true) {
            every { serviceDiedEvent } returns MutableSharedFlow()
        }
        val appWatchdog = mockk<AppWatchdog>(relaxed = true) {
            every { appDiedEvent } returns MutableSharedFlow()
            every { displayDriftEvent } returns MutableSharedFlow()
        }
        return MaaCompositionService(
            context = context,
            resourceLoader = resourceLoader,
            appSettings = mockk<AppSettingsManager>(relaxed = true),
            gameMuteCoordinator = mockk<GameMuteCoordinator>(relaxed = true),
            unifiedStateDispatcher = unifiedStateDispatcher,
            sessionLogger = mockk<MaaSessionLogger>(relaxed = true),
            appWatchdog = appWatchdog,
            gameFpsWatcher = mockk<GameFpsWatcher>(relaxed = true),
            taskChainState = taskChainState,
            subTaskHandler = mockk<SubTaskHandler>(relaxed = true),
            taskChainStatusTracker = mockk<TaskChainStatusTracker>(relaxed = true),
            notificationCenter = mockk<MaaNotificationCenter>(relaxed = true),
            liveCoordinator = mockk<LiveSessionCoordinator>(relaxed = true),
            dropsRefresher = mockk<FightDropsRefresher>(relaxed = true),
            setParamsErrors = mockk<SetParamsErrorSignal>(relaxed = true),
            toolboxResultCollector = mockk<ToolboxResultCollector>(relaxed = true),
            coreSession = mockk<CoreSession>(relaxed = true),
            mountPlanner = mockk<CoreMountPlanner>(relaxed = true),
            telemetry = mockk<RunTelemetry>(relaxed = true),
            screenGate = mockk<ForegroundScreenGate>(relaxed = true),
            processExitJournal = mockk<ProcessExitJournal>(relaxed = true),
            hotUpdate = gate,
        )
    }

    companion object {
        private const val CLIENT = "YoStarEN"

        private fun stubBackends() {
            every { ShizukuManager.isAvailable() } returns true
            every { ShizukuManager.isGranted() } returns true
            every { RootManager.isAvailable() } returns false
            every { RootManager.isGranted() } returns false
        }

        @JvmStatic
        @BeforeClass
        fun mockObjects() {
            // RemoteAccessCoordinator 初始化就会取快照，两个后端得先于它桩掉
            mockkObject(ShizukuManager, RootManager)
            stubBackends()
            mockkObject(RemoteAccessCoordinator)
        }

        @JvmStatic
        @AfterClass
        fun unmockObjects() = unmockkObject(RemoteAccessCoordinator, ShizukuManager, RootManager)
    }
}
