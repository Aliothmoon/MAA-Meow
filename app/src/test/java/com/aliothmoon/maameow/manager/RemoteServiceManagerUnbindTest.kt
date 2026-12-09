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
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/** 只有外部主动解绑才计数 */
class RemoteServiceManagerUnbindTest {

    private val callbacks = field("connectorCallbacks").get(RemoteServiceManager)
        as RemoteServiceConnectorBackend.Callbacks
    private val recipient = slot<IBinder.DeathRecipient>()
    private val binder = mockk<IBinder>(relaxed = true) {
        every { linkToDeath(capture(recipient), any()) } just Runs
    }

    @Before
    fun setUp() {
        field("boundBackend").set(RemoteServiceManager, null)
        field("currentDeathRecipient").set(RemoteServiceManager, null)
        (field("currentBinder").get(RemoteServiceManager) as AtomicReference<*>).set(null)
        @Suppress("UNCHECKED_CAST")
        (field("_state").get(RemoteServiceManager) as MutableStateFlow<ServiceState>).value = ServiceState.Disconnected
    }

    @Test
    fun unbind_whileConnected_counts() {
        connect()
        val before = RemoteServiceManager.explicitUnbindCount

        RemoteServiceManager.unbind("home-close")

        assertEquals(before + 1, RemoteServiceManager.explicitUnbindCount)
        assertEquals(ServiceState.Disconnected, RemoteServiceManager.state.value)
    }

    @Test
    fun unbind_whenNothingBound_doesNotCount() {
        val before = RemoteServiceManager.explicitUnbindCount

        RemoteServiceManager.unbind("home-close")

        assertEquals(before, RemoteServiceManager.explicitUnbindCount)
    }

    @Test
    fun callStuckRestart_doesNotCount() {
        connect()
        val before = RemoteServiceManager.explicitUnbindCount

        RemoteServiceManager::class.java.getDeclaredMethod("unbindIf", IBinder::class.java)
            .apply { isAccessible = true }
            .invoke(RemoteServiceManager, binder)

        assertEquals(ServiceState.Disconnected, RemoteServiceManager.state.value)
        assertEquals(before, RemoteServiceManager.explicitUnbindCount)
    }

    @Test
    fun binderDeath_doesNotCount() {
        connect()
        val before = RemoteServiceManager.explicitUnbindCount

        recipient.captured.binderDied()

        assertEquals(ServiceState.Died, RemoteServiceManager.state.value)
        assertEquals(before, RemoteServiceManager.explicitUnbindCount)
    }

    private fun connect() {
        field("boundBackend").set(RemoteServiceManager, RemoteBackend.SHIZUKU)
        callbacks.onConnected(RemoteBackend.SHIZUKU, binder)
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
            mockkStatic(SystemClock::class)
            every { SystemClock.elapsedRealtime() } returns 1_000L
        }

        @JvmStatic
        @AfterClass
        fun unmockObjects() = unmockkAll()
    }
}
