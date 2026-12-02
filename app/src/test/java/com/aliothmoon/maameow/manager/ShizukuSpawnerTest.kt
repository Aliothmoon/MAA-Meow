package com.aliothmoon.maameow.manager

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import timber.log.Timber

class ShizukuSpawnerTest {

    private val loggedErrors = mutableListOf<Throwable>()
    private val recordingTree = object : Timber.Tree() {
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            if (t != null) loggedErrors.add(t)
        }
    }

    @Before
    fun setUp() {
        loggedErrors.clear()
        Timber.plant(recordingTree)
    }

    @After
    fun tearDown() {
        Timber.uproot(recordingTree)
        unmockkObject(ShizukuSpawner)
    }

    @Test
    fun spawnThrowsClearIllegalStateWhenNewProcessReturnsNull() {
        val server = mockServer()
        every { server.newProcess(any(), any(), any()) } returns null

        val ex = assertThrows(IllegalStateException::class.java) {
            ShizukuSpawner.spawn("echo hi")
        }
        assertTrue(ex.message.orEmpty().contains("newProcess returned null"))
    }

    @Test
    fun findProcessesReturnsEmptyWhenNewProcessReturnsNull() {
        val server = mockServer()
        every { server.newProcess(any(), any(), any()) } returns null

        assertEquals(emptyList<ResidualProcess>(), ShizukuSpawner.findProcesses("maa"))
        val logged = loggedErrors.single()
        assertTrue(logged is IllegalStateException)
        assertTrue(logged.message.orEmpty().contains("newProcess returned null"))
    }

    @Test
    fun findProcessesReturnsEmptyAndDestroysProcessWhenStreamIsNull() {
        val server = mockServer()
        val proc = mockk<IRemoteProcess>(relaxed = true)
        every { proc.inputStream } returns null
        every { server.newProcess(any(), any(), any()) } returns proc

        assertEquals(emptyList<ResidualProcess>(), ShizukuSpawner.findProcesses("maa"))
        verify(exactly = 1) { proc.destroy() }
        val logged = loggedErrors.single()
        assertTrue(logged is IllegalStateException)
        assertTrue(logged.message.orEmpty().contains("inputStream is null"))
    }

    private fun mockServer(): IShizukuService {
        val server = mockk<IShizukuService>(relaxed = true)
        mockkObject(ShizukuSpawner, recordPrivateCalls = true)
        every { ShizukuSpawner["requireServer"]() } returns server
        return server
    }
}
