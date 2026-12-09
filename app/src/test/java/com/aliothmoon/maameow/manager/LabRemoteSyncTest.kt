package com.aliothmoon.maameow.manager

import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.data.preferences.LabSettingsManager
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

class LabRemoteSyncTest {

    @Before
    fun setUp() {
        clearMocks(RemoteServiceManager)
    }

    @Test
    fun syncsOnlyWhenConnectedAndTracksFlagUpdates() {
        val remoteIds = MutableStateFlow(setOf("flag_a"))
        val serviceState = MutableStateFlow<RemoteServiceManager.ServiceState>(
            RemoteServiceManager.ServiceState.Disconnected
        )
        every { RemoteServiceManager.state } returns serviceState

        val pushed = LinkedBlockingQueue<Set<String>>()
        val service = mockk<RemoteService>(relaxed = true) {
            every { setLabFlags(any()) } answers {
                pushed.put(firstArg<Array<String>>().toSet())
            }
        }
        val labSettings = mockk<LabSettingsManager> {
            every { remoteEnabledIds } returns remoteIds
        }

        LabRemoteSync(labSettings).start()
        assertNull(pushed.poll(150, TimeUnit.MILLISECONDS))

        serviceState.value = RemoteServiceManager.ServiceState.Connected(service)
        assertEquals(setOf("flag_a"), pushed.poll(2, TimeUnit.SECONDS))

        remoteIds.value = setOf("flag_a", "flag_b")
        assertEquals(setOf("flag_a", "flag_b"), pushed.poll(2, TimeUnit.SECONDS))

        serviceState.value = RemoteServiceManager.ServiceState.Died
        remoteIds.value = emptySet()
        assertNull(pushed.poll(150, TimeUnit.MILLISECONDS))

        serviceState.value = RemoteServiceManager.ServiceState.Connected(service)
        assertEquals(emptySet<String>(), pushed.poll(2, TimeUnit.SECONDS))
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
