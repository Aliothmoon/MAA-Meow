package com.aliothmoon.maameow.core

import android.util.Log
import com.aliothmoon.maameow.maa.AsstApiCallback
import com.aliothmoon.maameow.maa.MaaCoreLibrary
import com.sun.jna.Pointer
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class MaaCoreServiceConcurrencyTest {

    @Test
    fun `stopAndDestroy waits for in-flight Asst calls without deadlock or UAF`() {
        val destroyedHandles = Collections.synchronizedSet(HashSet<Pointer>())
        val useAfterDestroyCount = AtomicInteger(0)
        val callbackRef = AtomicReference<AsstApiCallback?>()
        var nextPeer = 0x1000L

        lateinit var slot: CoreInstanceSlot
        val reentrantCallback = AsstApiCallback { _, _, _ ->
            // AsstStop 同步触发终态回调时重入，必须无死锁且快速返回默认值
            val running = slot.withInstance(false, logMissing = false) { core, h -> core.AsstRunning(h) }
            val setOk = slot.withInstance(false, logMissing = false) { core, h ->
                core.AsstSetTaskParams(h, 1, "{}") != 0.toByte()
            }
            assertFalse(running)
            assertFalse(setOk)
        }

        val fakeCore = mockk<MaaCoreLibrary>(relaxed = true) {
            every { AsstCreateEx(any(), any()) } answers {
                callbackRef.set(firstArg())
                Pointer(nextPeer++)
            }
            every { AsstSetTaskParams(any(), any(), any()) } answers {
                val ptr = firstArg<Pointer>()
                if (ptr in destroyedHandles) useAfterDestroyCount.incrementAndGet()
                Thread.yield()
                if (ptr in destroyedHandles) useAfterDestroyCount.incrementAndGet()
                1.toByte()
            }
            every { AsstRunning(any()) } answers {
                val ptr = firstArg<Pointer>()
                if (ptr in destroyedHandles) useAfterDestroyCount.incrementAndGet()
                true
            }
            every { AsstStop(any()) } answers {
                val ptr = firstArg<Pointer>()
                if (ptr in destroyedHandles) useAfterDestroyCount.incrementAndGet()
                callbackRef.get()?.invoke(20002, "{}", Pointer.NULL)
                true
            }
            every { AsstDestroy(any()) } answers {
                val ptr = firstArg<Pointer>()
                if (!destroyedHandles.add(ptr)) {
                    useAfterDestroyCount.incrementAndGet()
                }
            }
        }

        mockkStatic(Log::class)
        every { Log.i(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.e(any(), any()) } returns 0
        mockkObject(MaaCoreManager)
        every { MaaCoreManager.MaaContext } returns fakeCore

        slot = CoreInstanceSlot()

        val pool = Executors.newFixedThreadPool(8)
        try {
            repeat(50) { round ->
                assertTrue(slot.create(reentrantCallback))
                val startGun = CountDownLatch(1)
                val workersDone = CountDownLatch(6)
                val keepHammering = AtomicBoolean(true)

                repeat(6) { worker ->
                    pool.execute {
                        startGun.await()
                        while (keepHammering.get()) {
                            slot.withInstance(false, logMissing = false) { core, h ->
                                core.AsstSetTaskParams(h, worker, "{\"round\":$round}") != 0.toByte()
                            }
                            slot.withInstance(false, logMissing = false) { core, h ->
                                core.AsstRunning(h)
                            }
                        }
                        workersDone.countDown()
                    }
                }

                startGun.countDown()
                Thread.sleep(2)
                slot.stopAndDestroy("remoteDeath")
                keepHammering.set(false)
                assertTrue("workers deadlocked in round=$round", workersDone.await(5, TimeUnit.SECONDS))
                assertFalse(slot.hasInstance())
            }
        } finally {
            pool.shutdownNow()
            unmockkObject(MaaCoreManager)
            unmockkStatic(Log::class)
        }

        assertEquals("use-after-destroy or double-destroy detected", 0, useAfterDestroyCount.get())
        assertEquals(50, destroyedHandles.size)
    }
}
