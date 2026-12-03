package com.aliothmoon.maameow.manager

import android.os.IBinder
import android.os.SystemClock
import com.aliothmoon.maameow.domain.models.RemoteBackend
import com.aliothmoon.maameow.manager.RemoteServiceManager.ServiceState
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

/** 同一后端连上就死连续 3 次停止自动重连，换后端或手动重连重新计数 */
class RemoteServiceManagerBreakerTest {

    private val callbacks = field("connectorCallbacks").get(RemoteServiceManager)
        as RemoteServiceConnectorBackend.Callbacks

    @Before
    fun setUp() {
        reset()
        every { SystemClock.elapsedRealtime() } returns 1_000L
        configure(RemoteBackend.SHIZUKU)
        every { RemoteAccessCoordinator.isGranted(any()) } returns false
    }

    @After
    fun tearDown() = reset()

    @Test
    fun sameBackend_threeQuickDeaths_refusesBind() {
        repeat(3) { connectThenDie(RemoteBackend.SHIZUKU) }

        RemoteServiceManager.bind()

        assertRefused(true)
    }

    @Test
    fun twoQuickDeaths_stillBinds() {
        repeat(2) { connectThenDie(RemoteBackend.SHIZUKU) }

        RemoteServiceManager.bind()

        assertRefused(false)
    }

    @Test
    fun otherBackend_resetsCount() {
        repeat(3) { connectThenDie(RemoteBackend.SHIZUKU) }
        configure(RemoteBackend.ROOT)

        RemoteServiceManager.bind()

        assertRefused(false)
    }

    @Test
    fun force_resetsCount() {
        repeat(3) { connectThenDie(RemoteBackend.SHIZUKU) }

        RemoteServiceManager.bind(force = true)

        assertRefused(false)
    }

    private fun connectThenDie(backend: RemoteBackend) {
        field("boundBackend").set(RemoteServiceManager, backend)
        callbacks.onConnected(backend, mockk<IBinder>(relaxed = true))
        callbacks.onDisconnected(backend)
    }

    private fun configure(backend: RemoteBackend) {
        every { RemoteAccessCoordinator.refresh() } returns RemoteAccessState(configuredBackend = backend)
    }

    private fun assertRefused(refused: Boolean) {
        val state = RemoteServiceManager.state.value
        assertTrue(state.toString(), state is ServiceState.Error)
        val message = (state as ServiceState.Error).exception.message.orEmpty()
        assertEquals(message, refused, message.contains("in a row"))
    }

    private fun reset() {
        field("quickDeaths").setInt(RemoteServiceManager, 0)
        field("quickDeathBackend").set(RemoteServiceManager, null)
        field("boundBackend").set(RemoteServiceManager, null)
        @Suppress("UNCHECKED_CAST")
        (field("_state").get(RemoteServiceManager) as MutableStateFlow<ServiceState>).value = ServiceState.Disconnected
    }

    companion object {
        private fun field(name: String) =
            RemoteServiceManager::class.java.getDeclaredField(name).apply { isAccessible = true }

        @JvmStatic
        @BeforeClass
        fun mockObjects() {
            mockkObject(ShizukuManager, RootManager)
            every { ShizukuManager.isAvailable() } returns false
            every { ShizukuManager.isGranted() } returns false
            every { RootManager.isAvailable() } returns false
            every { RootManager.isGranted() } returns false
            mockkObject(RemoteAccessCoordinator)
            mockkStatic(SystemClock::class)
        }

        @JvmStatic
        @AfterClass
        fun unmockObjects() = unmockkAll()
    }
}
