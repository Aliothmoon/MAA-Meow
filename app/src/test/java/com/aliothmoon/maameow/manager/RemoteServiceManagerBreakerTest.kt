package com.aliothmoon.maameow.manager

import android.os.IBinder
import android.os.SystemClock
import com.aliothmoon.maameow.domain.models.RemoteBackend
import com.aliothmoon.maameow.manager.RemoteServiceManager.ServiceState
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/** 同一后端连上就死连续 3 次停止自动重连，换后端或手动重连重新计数 */
class RemoteServiceManagerBreakerTest {

    private val callbacks = field("connectorCallbacks").get(RemoteServiceManager)
        as RemoteServiceConnectorBackend.Callbacks
    private var now = 1_000L

    @Before
    fun setUp() {
        reset()
        every { SystemClock.elapsedRealtime() } answers { now }
        configure(RemoteBackend.SHIZUKU)
        every { RemoteAccessCoordinator.isGranted(any()) } returns false
    }

    @After
    fun tearDown() = reset()

    @Test
    fun sameBackend_threeQuickDeaths_refusesBind() {
        repeat(3) { connectThenDie(RemoteBackend.SHIZUKU) }

        RemoteServiceManager.bind("test")

        assertRefused(true)
    }

    @Test
    fun twoQuickDeaths_stillBinds() {
        repeat(2) { connectThenDie(RemoteBackend.SHIZUKU) }

        RemoteServiceManager.bind("test")

        assertRefused(false)
    }

    @Test
    fun otherBackend_resetsCount() {
        repeat(3) { connectThenDie(RemoteBackend.SHIZUKU) }
        configure(RemoteBackend.ROOT)

        RemoteServiceManager.bind("test")

        assertRefused(false)
    }

    @Test
    fun force_resetsCount() {
        repeat(3) { connectThenDie(RemoteBackend.SHIZUKU) }

        RemoteServiceManager.bind("test", force = true)

        assertRefused(false)
    }

    @Test
    fun binderDeath_countsTowardsRefusal() {
        repeat(3) {
            val recipient = slot<IBinder.DeathRecipient>()
            val binder = mockk<IBinder>(relaxed = true) { every { linkToDeath(capture(recipient), any()) } just Runs }
            field("boundBackend").set(RemoteServiceManager, RemoteBackend.SHIZUKU)
            callbacks.onConnected(RemoteBackend.SHIZUKU, binder)
            recipient.captured.binderDied()
        }

        RemoteServiceManager.bind("test")

        assertRefused(true)
    }

    @Test
    fun switchingBackAfterOtherBackend_startsFromZero() {
        repeat(3) { connectThenDie(RemoteBackend.SHIZUKU) }
        configure(RemoteBackend.ROOT)
        RemoteServiceManager.bind("test")
        configure(RemoteBackend.SHIZUKU)

        RemoteServiceManager.bind("test")

        assertRefused(false)
    }

    @Test
    fun slowDeath_resetsCount() {
        repeat(2) { connectThenDie(RemoteBackend.SHIZUKU) }
        connectThenDie(RemoteBackend.SHIZUKU, aliveMs = 60_000)

        RemoteServiceManager.bind("test")

        assertRefused(false)
    }

    private fun connectThenDie(backend: RemoteBackend, aliveMs: Long = 0) {
        field("boundBackend").set(RemoteServiceManager, backend)
        callbacks.onConnected(backend, mockk<IBinder>(relaxed = true))
        now += aliveMs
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
        field("connectedAtMs").setLong(RemoteServiceManager, 0L)
        field("lastServicePid").set(RemoteServiceManager, null)
        field("currentDeathRecipient").set(RemoteServiceManager, null)
        (field("currentBinder").get(RemoteServiceManager) as AtomicReference<*>).set(null)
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
