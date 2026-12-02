package com.aliothmoon.maameow.core

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import com.aliothmoon.maameow.MaaCoreService
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MaaCoreProcessManagerTest {

    @Before
    fun setUp() {
        mockkStatic(MaaCoreService.Stub::class)
    }

    @After
    fun tearDown() {
        unmockkStatic(MaaCoreService.Stub::class)
    }

    @Test
    fun unexpectedDisconnectUnbindsOnceAndEmitsDeathOnce() = runTest {
        val connSlot = slot<ServiceConnection>()
        val deathSlot = slot<IBinder.DeathRecipient>()
        val context = mockk<Context>(relaxed = true) {
            every { bindService(any<Intent>(), capture(connSlot), any<Int>()) } returns true
        }
        val binder = mockk<IBinder>(relaxed = true) {
            every { isBinderAlive } returns true
            every { linkToDeath(capture(deathSlot), 0) } returns Unit
        }
        val service = mockk<MaaCoreService>(relaxed = true) {
            every { asBinder() } returns binder
            every { pid() } returns 4321
        }
        every { MaaCoreService.Stub.asInterface(binder) } returns service

        val manager = MaaCoreProcessManager(context)
        val connectJob = async { manager.ensureConnected(timeoutMs = 5_000L) }
        testScheduler.runCurrent()
        connSlot.captured.onServiceConnected(ComponentName("pkg", "cls"), binder)
        connectJob.await()

        val deaths = mutableListOf<MaaCoreProcessManager.UnexpectedCoreDeath>()
        val collector = async { deaths += manager.unexpectedDeath.first() }
        testScheduler.runCurrent()

        connSlot.captured.onServiceDisconnected(ComponentName("pkg", "cls"))
        deathSlot.captured.binderDied()
        collector.await()

        assertNull(manager.service.value)
        assertEquals(1, deaths.size)
        assertEquals(4321, deaths.first().pid)
        verify(exactly = 1) { context.unbindService(connSlot.captured) }
    }

    @Test
    fun intentionalRestartDoesNotEmitUnexpectedDeath() = runTest {
        val connSlot = slot<ServiceConnection>()
        val deathSlot = slot<IBinder.DeathRecipient>()
        val context = mockk<Context>(relaxed = true) {
            every { bindService(any<Intent>(), capture(connSlot), any<Int>()) } returns true
        }
        val binder = mockk<IBinder>(relaxed = true) {
            every { isBinderAlive } returns true
            every { linkToDeath(capture(deathSlot), 0) } returns Unit
        }
        val service = mockk<MaaCoreService>(relaxed = true) {
            every { asBinder() } returns binder
            every { pid() } returns 5678
            every { destroy() } answers { deathSlot.captured.binderDied() }
        }
        every { MaaCoreService.Stub.asInterface(binder) } returns service

        val manager = MaaCoreProcessManager(context)
        val connectJob = async { manager.ensureConnected(timeoutMs = 5_000L) }
        testScheduler.runCurrent()
        connSlot.captured.onServiceConnected(ComponentName("pkg", "cls"), binder)
        connectJob.await()

        val deaths = mutableListOf<MaaCoreProcessManager.UnexpectedCoreDeath>()
        val job = async { manager.unexpectedDeath.collect { deaths += it } }
        testScheduler.runCurrent()

        manager.restartProcess()
        connSlot.captured.onServiceDisconnected(ComponentName("pkg", "cls"))
        testScheduler.runCurrent()
        job.cancel()

        assertTrue(deaths.isEmpty())
        verify(exactly = 1) { context.unbindService(connSlot.captured) }
    }

    @Test
    fun unexpectedDisconnectBeforePidResolvedStillEmitsDeath() = runTest {
        val connSlot = slot<ServiceConnection>()
        val context = mockk<Context>(relaxed = true) {
            every { bindService(any<Intent>(), capture(connSlot), any<Int>()) } returns true
        }
        val binder = mockk<IBinder>(relaxed = true) {
            every { isBinderAlive } returns true
        }
        val service = mockk<MaaCoreService>(relaxed = true) {
            every { asBinder() } returns binder
            every { pid() } returns 0
        }
        every { MaaCoreService.Stub.asInterface(binder) } returns service

        val manager = MaaCoreProcessManager(context)
        val connectJob = async { manager.ensureConnected(timeoutMs = 5_000L) }
        testScheduler.runCurrent()
        connSlot.captured.onServiceConnected(ComponentName("pkg", "cls"), binder)
        connectJob.await()

        val deaths = mutableListOf<MaaCoreProcessManager.UnexpectedCoreDeath>()
        val collector = async { deaths += manager.unexpectedDeath.first() }
        testScheduler.runCurrent()

        connSlot.captured.onServiceDisconnected(ComponentName("pkg", "cls"))
        collector.await()

        assertEquals(1, deaths.size)
        assertEquals(0, deaths.first().pid)
    }

    @Test
    fun enterAndExitForegroundDelegatesIdempotently() = runTest {
        val connSlot = slot<ServiceConnection>()
        val context = mockk<Context>(relaxed = true) {
            every { bindService(any<Intent>(), capture(connSlot), any<Int>()) } returns true
        }
        val binder = mockk<IBinder>(relaxed = true) {
            every { isBinderAlive } returns true
        }
        val notification = mockk<Notification>(relaxed = true)
        val service = mockk<MaaCoreService>(relaxed = true) {
            every { asBinder() } returns binder
            every { pid() } returns 9999
            every { enterForeground(9003, notification) } returns true
        }
        every { MaaCoreService.Stub.asInterface(binder) } returns service

        val manager = MaaCoreProcessManager(context)
        val connectJob = async { manager.ensureConnected(timeoutMs = 5_000L) }
        testScheduler.runCurrent()
        connSlot.captured.onServiceConnected(ComponentName("pkg", "cls"), binder)
        connectJob.await()

        // 未进前台时重复 exit 不发起跨进程调用
        manager.exitForeground()
        verify(exactly = 0) { service.exitForeground() }

        assertTrue(manager.enterForeground(9003, notification))
        manager.exitForeground()
        manager.exitForeground()

        verify(exactly = 1) { service.enterForeground(9003, notification) }
        verify(exactly = 1) { service.exitForeground() }
    }
}
