package com.aliothmoon.maameow.domain.service

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.core.MaaCoreProcessManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.manager.RemoteServiceManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Before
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
        mockkObject(ProcessLifecycleOwner.Companion)
        every { ProcessLifecycleOwner.get() } returns processOwner
        mockkObject(RemoteServiceManager)
        every { RemoteServiceManager.state } returns serviceState

        val composition = mockk<MaaCompositionService> {
            every { state } returns MutableStateFlow(MaaExecutionState.IDLE)
            coEvery { whenIdle(any<suspend () -> Unit>()) } coAnswers { firstArg<suspend () -> Unit>().invoke() }
        }
        startKoin { modules(module { single { composition } }) }
    }

    @After
    fun tearDown() {
        stopKoin()
        unmockkAll()
    }

    @Test
    fun backgroundConnect_defersLoad_untilAppVisible() {
        serviceState.value = RemoteServiceManager.ServiceState.Connected(mockk<RemoteService>(relaxed = true))
        newDispatcher().start()

        Thread.sleep(SETTLE_MS)
        coVerify(exactly = 0) { resourceLoader.ensureLoaded(any()) }

        processOwner.registry.currentState = Lifecycle.State.STARTED
        coVerify(timeout = TIMEOUT_MS, exactly = 1) { resourceLoader.ensureLoaded(any()) }
    }

    @Test
    fun backgroundConnecting_defersPrewarm_untilAppVisible() {
        serviceState.value = RemoteServiceManager.ServiceState.Connecting
        newDispatcher().start()

        Thread.sleep(SETTLE_MS)
        coVerify(exactly = 0) { resourceLoader.prewarmCore(any()) }

        processOwner.registry.currentState = Lifecycle.State.STARTED
        coVerify(timeout = TIMEOUT_MS, exactly = 1) { resourceLoader.prewarmCore(any()) }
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

        coVerify(timeout = TIMEOUT_MS, exactly = 1) { resourceLoader.ensureLoaded(any()) }
        Thread.sleep(SETTLE_MS)
        coVerify(exactly = 1) { resourceLoader.ensureLoaded(any()) }
    }

    @Test
    fun foregroundColdStart_connecting_prewarmsOnlyOnce() {
        coEvery { resourceLoader.prewarmCore(any()) } coAnswers {
            delay(100)
        }
        processOwner.registry.currentState = Lifecycle.State.STARTED
        serviceState.value = RemoteServiceManager.ServiceState.Connecting
        newDispatcher().start()

        coVerify(timeout = TIMEOUT_MS, exactly = 1) { resourceLoader.prewarmCore(any()) }
        Thread.sleep(SETTLE_MS)
        coVerify(exactly = 1) { resourceLoader.prewarmCore(any()) }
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

        coVerify(timeout = TIMEOUT_MS, exactly = 1) { resourceLoader.ensureLoaded(any()) }
        processOwner.registry.currentState = Lifecycle.State.CREATED
        Thread.sleep(50)
        processOwner.registry.currentState = Lifecycle.State.STARTED
        Thread.sleep(SETTLE_MS)
        gate.complete(Unit)
        Thread.sleep(SETTLE_MS)
        coVerify(exactly = 1) { resourceLoader.ensureLoaded(any()) }
    }

    private fun newDispatcher() = UnifiedStateDispatcher(
        appSettingsManager = mockk(relaxed = true),
        resourceLoader = resourceLoader,
        permissionManager = mockk(relaxed = true),
        chainState = mockk<TaskChainState> {
            every { clientType } returns "Official"
            every { chain } returns MutableStateFlow(emptyList())
        },
        coreProcessManager = mockk<MaaCoreProcessManager> {
            every { unexpectedDeath } returns MutableSharedFlow()
        },
        processExitJournal = mockk(relaxed = true),
        crashRecovery = mockk(relaxed = true),
        hotUpdate = mockk(relaxed = true),
        telemetry = mockk(relaxed = true),
    )

    private companion object {
        const val SETTLE_MS = 300L
        const val TIMEOUT_MS = 3_000L
    }
}
