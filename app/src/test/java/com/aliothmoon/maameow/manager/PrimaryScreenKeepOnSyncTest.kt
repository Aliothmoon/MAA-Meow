package com.aliothmoon.maameow.manager

import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.overlay.screensaver.ScreenSaverOverlayManager
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class PrimaryScreenKeepOnSyncTest {

    private val remoteState = MutableStateFlow<RemoteServiceManager.ServiceState>(
        RemoteServiceManager.ServiceState.Disconnected
    )
    private val saverShowing = MutableStateFlow(false)
    private val screenSaver = mockk<ScreenSaverOverlayManager> { every { showing } returns saverShowing }
    private val pushed = LinkedBlockingQueue<Pair<String, Boolean>>()

    @Before
    fun setUp() {
        clearMocks(RemoteServiceManager)
        every { RemoteServiceManager.state } returns remoteState
    }

    @Test
    fun pushesCurrentStateOnEveryConnect() {
        PrimaryScreenKeepOnSync(screenSaver).start()
        saverShowing.value = true
        assertNoPush()

        remoteState.value = RemoteServiceManager.ServiceState.Connected(fakeService("s1"))
        assertEquals("s1" to true, next())

        remoteState.value = RemoteServiceManager.ServiceState.Died
        assertNoPush()

        remoteState.value = RemoteServiceManager.ServiceState.Connected(fakeService("s2"))
        assertEquals("s2" to true, next())
    }

    @Test
    fun activityAndScreenSaverAreOrCombinedAndDeduplicated() {
        val sync = PrimaryScreenKeepOnSync(screenSaver)
        sync.start()
        remoteState.value = RemoteServiceManager.ServiceState.Connected(fakeService("s"))
        assertEquals("s" to false, next())

        sync.setActivityKeepOn(true)
        assertEquals("s" to true, next())
        saverShowing.value = true
        sync.setActivityKeepOn(false)
        assertNoPush()
        saverShowing.value = false
        assertEquals("s" to false, next())
    }

    @Test
    fun remoteErrorRetriesOnNextConnect() {
        val failing = mockk<RemoteService> {
            every { setPrimaryScreenKeepOn(any()) } throws RuntimeException("binder dead")
        }
        val sync = PrimaryScreenKeepOnSync(screenSaver)
        sync.start()
        sync.setActivityKeepOn(true)

        remoteState.value = RemoteServiceManager.ServiceState.Connected(failing)
        remoteState.value = RemoteServiceManager.ServiceState.Connected(fakeService("recovered"))

        assertEquals("recovered" to true, next())
    }

    private fun next() = pushed.poll(2, TimeUnit.SECONDS)

    private fun assertNoPush() = assertNull(pushed.poll(150, TimeUnit.MILLISECONDS))

    private fun fakeService(name: String): RemoteService = mockk {
        every { setPrimaryScreenKeepOn(any()) } answers { pushed.put(name to firstArg<Boolean>()) }
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun mockObjects() = mockkObject(RemoteServiceManager)

        @JvmStatic
        @AfterClass
        fun unmockObjects() = unmockkObject(RemoteServiceManager)
    }
}
