package com.aliothmoon.maameow.manager

import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.overlay.screensaver.ScreenSaverOverlayManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PrimaryScreenKeepOnSyncTest {

    private lateinit var remoteState: MutableStateFlow<RemoteServiceManager.ServiceState>
    private lateinit var saverShowing: MutableStateFlow<Boolean>
    private lateinit var screenSaver: ScreenSaverOverlayManager
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        remoteState = MutableStateFlow(RemoteServiceManager.ServiceState.Disconnected)
        saverShowing = MutableStateFlow(false)
        screenSaver = mockk { every { showing } returns saverShowing }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        mockkObject(RemoteServiceManager)
        every { RemoteServiceManager.state } returns remoteState
    }

    @After
    fun tearDown() {
        scope.cancel()
        unmockkObject(RemoteServiceManager)
    }

    @Test
    fun coldConnectWithKeepOnFalse_skipsRedundantIpc() = runBlocking {
        val sent = mutableListOf<Boolean>()
        val service = fakeService(sent)
        val sync = PrimaryScreenKeepOnSync(screenSaver, scope)

        sync.start()
        remoteState.value = RemoteServiceManager.ServiceState.Connected(service)

        assertTrue(sent.isEmpty())
    }

    @Test
    fun activityAndScreenSaver_orCombinedAndDeduplicated() = runBlocking {
        val sent = mutableListOf<Boolean>()
        val service = fakeService(sent)
        val sync = PrimaryScreenKeepOnSync(screenSaver, scope)

        sync.start()
        remoteState.value = RemoteServiceManager.ServiceState.Connected(service)

        sync.setActivityKeepOn(true)
        saverShowing.value = true
        sync.setActivityKeepOn(false)
        saverShowing.value = false

        assertEquals(listOf(true, false), sent)
    }

    @Test
    fun reconnectWhileKeepOnActive_resyncsToNewService() = runBlocking {
        val sent1 = mutableListOf<Boolean>()
        val sent2 = mutableListOf<Boolean>()
        val service1 = fakeService(sent1)
        val service2 = fakeService(sent2)
        val sync = PrimaryScreenKeepOnSync(screenSaver, scope)

        sync.start()
        saverShowing.value = true
        remoteState.value = RemoteServiceManager.ServiceState.Connected(service1)
        remoteState.value = RemoteServiceManager.ServiceState.Died
        remoteState.value = RemoteServiceManager.ServiceState.Connected(service2)

        assertEquals(listOf(true), sent1)
        assertEquals(listOf(true), sent2)
    }

    @Test
    fun remoteError_clearsCacheAndRetriesOnNextConnect() = runBlocking {
        val failing = mockk<RemoteService>()
        every { failing.setPrimaryScreenKeepOn(any()) } throws RuntimeException("binder dead")
        val sent2 = mutableListOf<Boolean>()
        val recovered = fakeService(sent2)
        val sync = PrimaryScreenKeepOnSync(screenSaver, scope)

        sync.start()
        sync.setActivityKeepOn(true)
        remoteState.value = RemoteServiceManager.ServiceState.Connected(failing)
        remoteState.value = RemoteServiceManager.ServiceState.Connected(recovered)

        assertEquals(listOf(true), sent2)
    }

    private fun fakeService(sent: MutableList<Boolean>): RemoteService = mockk<RemoteService>().apply {
        every { setPrimaryScreenKeepOn(any()) } answers {
            sent += firstArg<Boolean>()
        }
    }
}
