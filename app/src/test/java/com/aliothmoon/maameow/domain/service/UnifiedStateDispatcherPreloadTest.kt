package com.aliothmoon.maameow.domain.service

import com.aliothmoon.maameow.coVerifyEventually
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.domain.service.CoreSession
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.models.RemoteBackend
import com.aliothmoon.maameow.domain.models.WorkerExit
import com.aliothmoon.maameow.domain.models.WorkerStartException
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.manager.RemoteAccessCoordinator
import com.aliothmoon.maameow.manager.RemoteAccessState
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.manager.RootManager
import com.aliothmoon.maameow.manager.ShizukuManager
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.AfterClass
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

class UnifiedStateDispatcherPreloadTest {

    private val processOwner = object : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }
    private val serviceState = MutableStateFlow<RemoteServiceManager.ServiceState>(
        RemoteServiceManager.ServiceState.Disconnected
    )
    private val loaderState = MutableStateFlow<MaaResourceLoader.State>(MaaResourceLoader.State.NotLoaded)
    private val resourceLoader = mockk<MaaResourceLoader>(relaxed = true) {
        every { state } returns loaderState
        every { resetIfStale(any()) } returns false
        coEvery { ensureLoaded(any()) } returns Result.success(Unit)
    }

    @Before
    fun setUp() {
        processOwner.registry.currentState = Lifecycle.State.CREATED
        clearMocks(ProcessLifecycleOwner.Companion, RemoteServiceManager)
        every { ProcessLifecycleOwner.get() } returns processOwner
        every { RemoteServiceManager.state } returns serviceState
        every { RemoteServiceManager.getInstanceOrNull() } answers {
            (serviceState.value as? RemoteServiceManager.ServiceState.Connected)?.service
        }

        val composition = mockk<MaaCompositionService> {
            every { state } returns MutableStateFlow(MaaExecutionState.IDLE)
            coEvery { whenIdle(any<suspend () -> Unit>()) } coAnswers { firstArg<suspend () -> Unit>().invoke() }
        }
        startKoin { modules(module { single { composition } }) }
    }

    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun backgroundConnect_defersLoad_untilAppVisible() {
        serviceState.value = RemoteServiceManager.ServiceState.Connected(mockk<RemoteService>(relaxed = true))
        newDispatcher().start()

        Thread.sleep(SETTLE_MS)
        coVerify(exactly = 0) { resourceLoader.ensureLoaded(any()) }

        processOwner.registry.currentState = Lifecycle.State.STARTED
        coVerifyEventually(exactly = 1, timeoutMs = TIMEOUT_MS) { resourceLoader.ensureLoaded(any()) }
    }

    @Test
    fun connecting_doesNotLoad_beforeElevatedServiceIsUp() {
        processOwner.registry.currentState = Lifecycle.State.STARTED
        serviceState.value = RemoteServiceManager.ServiceState.Connecting
        newDispatcher().start()

        Thread.sleep(SETTLE_MS)
        coVerify(exactly = 0) { resourceLoader.ensureLoaded(any()) }
    }

    @Test
    fun appVisible_doesNotRetryFailedLoad() {
        loaderState.value = MaaResourceLoader.State.Failed("boom")
        serviceState.value = RemoteServiceManager.ServiceState.Connected(mockk<RemoteService>(relaxed = true))
        newDispatcher().start()
        Thread.sleep(SETTLE_MS)

        processOwner.registry.currentState = Lifecycle.State.STARTED
        Thread.sleep(SETTLE_MS)
        coVerify(exactly = 0) { resourceLoader.ensureLoaded(any()) }
    }

    @Test
    fun foregroundColdStart_connected_loadsOnlyOnce() {
        coEvery { resourceLoader.ensureLoaded(any()) } coAnswers {
            delay(100)
            Result.success(Unit)
        }
        processOwner.registry.currentState = Lifecycle.State.STARTED
        serviceState.value = RemoteServiceManager.ServiceState.Connected(mockk<RemoteService>(relaxed = true))
        newDispatcher().start()

        coVerifyEventually(exactly = 1, timeoutMs = TIMEOUT_MS) { resourceLoader.ensureLoaded(any()) }
        Thread.sleep(SETTLE_MS)
        coVerify(exactly = 1) { resourceLoader.ensureLoaded(any()) }
    }

    @Test
    fun foregroundBounceDuringInFlightPreload_doesNotDuplicateLoad() {
        val gate = CompletableDeferred<Unit>()
        coEvery { resourceLoader.ensureLoaded(any()) } coAnswers {
            gate.await()
            Result.success(Unit)
        }
        processOwner.registry.currentState = Lifecycle.State.STARTED
        serviceState.value = RemoteServiceManager.ServiceState.Connected(mockk<RemoteService>(relaxed = true))
        newDispatcher().start()

        coVerifyEventually(exactly = 1, timeoutMs = TIMEOUT_MS) { resourceLoader.ensureLoaded(any()) }
        processOwner.registry.currentState = Lifecycle.State.CREATED
        Thread.sleep(50)
        processOwner.registry.currentState = Lifecycle.State.STARTED
        Thread.sleep(SETTLE_MS)
        gate.complete(Unit)
        Thread.sleep(SETTLE_MS)
        coVerify(exactly = 1) { resourceLoader.ensureLoaded(any()) }
    }

    @Test
    fun preloadEnvironmentUnsupported_reportsItsOwnCode() {
        val unsupported = WorkerStartException(WorkerExit(false, WorkerExit.EXIT_HOOK_UNSUPPORTED, 0), "hooks")
        coEvery { resourceLoader.ensureLoaded(any()) } returns Result.failure(unsupported)
        // RemoteAccessCoordinator 初始化就会取快照，两个后端得先于它桩掉
        mockkObject(ShizukuManager, RootManager)
        every { ShizukuManager.isAvailable() } returns true
        every { ShizukuManager.isGranted() } returns true
        every { RootManager.isAvailable() } returns false
        every { RootManager.isGranted() } returns false
        mockkObject(RemoteAccessCoordinator)
        try {
            every { RemoteAccessCoordinator.refresh() } returns RemoteAccessState(
                shizukuAvailable = true, shizukuGranted = true, configuredBackend = RemoteBackend.SHIZUKU,
            )
            val telemetry = mockk<RunTelemetry>(relaxed = true)
            processOwner.registry.currentState = Lifecycle.State.STARTED
            serviceState.value = RemoteServiceManager.ServiceState.Connected(mockk<RemoteService>(relaxed = true))
            newDispatcher(telemetry).start()

            coVerifyEventually(exactly = 1, timeoutMs = TIMEOUT_MS) {
                telemetry.onPreloadFailed("ENVIRONMENT_UNSUPPORTED", unsupported)
            }
            coVerify(exactly = 0) { telemetry.onPreloadFailed("PRELOAD_RESOURCE_ERROR", any()) }
        } finally {
            unmockkObject(RemoteAccessCoordinator, ShizukuManager, RootManager)
        }
    }

    private fun newDispatcher(telemetry: RunTelemetry = mockk(relaxed = true)) = UnifiedStateDispatcher(
        appSettingsManager = mockk(relaxed = true),
        resourceLoader = resourceLoader,
        permissionManager = mockk(relaxed = true),
        chainState = mockk<TaskChainState> {
            every { clientType } returns "Official"
            every { clientTypeFlow } returns MutableStateFlow("Official")
        },
        coreSession = mockk<CoreSession> {
            every { unexpectedDeath } returns MutableSharedFlow()
        },
        processExitJournal = mockk(relaxed = true),
        crashRecovery = mockk(relaxed = true),
        upgradeMigrations = mockk(relaxed = true),
        hotUpdate = mockk(relaxed = true),
        telemetry = telemetry,
    )

    companion object {
        private const val SETTLE_MS = 100L
        private const val TIMEOUT_MS = 3_000L

        @JvmStatic
        @BeforeClass
        fun mockObjects() = mockkObject(ProcessLifecycleOwner.Companion, RemoteServiceManager)

        @JvmStatic
        @AfterClass
        fun unmockObjects() = unmockkObject(ProcessLifecycleOwner.Companion, RemoteServiceManager)
    }
}
