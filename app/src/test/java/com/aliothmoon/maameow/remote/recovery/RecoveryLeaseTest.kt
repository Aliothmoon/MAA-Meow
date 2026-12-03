package com.aliothmoon.maameow.remote.recovery

import com.aliothmoon.maameow.third.Ln
import io.mockk.clearStaticMockk
import io.mockk.every
import io.mockk.just
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import org.junit.AfterClass
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class RecoveryLeaseTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Before
    fun setUp() {
        clearStaticMockk(Ln::class)
        every { Ln.w(any()) } just runs
    }

    @Test
    fun isAddressInUse_distinguishesContentionFromPermissionFailure() {
        assertTrue(DefaultRecoveryLeaseAcquirer.isAddressInUse(IOException("Address already in use")))
        assertTrue(
            DefaultRecoveryLeaseAcquirer.isAddressInUse(
                RuntimeException("wrap", IOException("bind failed: EADDRINUSE"))
            )
        )
        assertFalse(DefaultRecoveryLeaseAcquirer.isAddressInUse(IOException("Permission denied")))
        assertFalse(DefaultRecoveryLeaseAcquirer.isAddressInUse(SecurityException("SELinux denied")))
    }

    @Test
    fun fallbackFileLock_blocksWaiterUntilReleased() {
        val lockFile = File(tempDir.root, "recovery/journal.lock")
        val first = DefaultRecoveryLeaseAcquirer.acquireFileLock(
            lockFile,
            System.nanoTime() + TimeUnit.SECONDS.toNanos(1),
        )
        assertNotNull(first)

        val acquired = AtomicReference<RecoveryLease?>(null)
        val waiterDone = CountDownLatch(1)
        val waiter = Thread {
            acquired.set(
                DefaultRecoveryLeaseAcquirer.acquireFileLock(
                    lockFile,
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(2),
                )
            )
            waiterDone.countDown()
        }
        waiter.start()

        assertFalse(waiterDone.await(120, TimeUnit.MILLISECONDS))

        first!!.close()
        assertTrue(waiterDone.await(2, TimeUnit.SECONDS))
        assertNotNull(acquired.get())
        acquired.get()!!.close()
    }

    @Test
    fun fallbackFileLock_returnsNullOnTimeout() {
        val lockFile = File(tempDir.root, "recovery/journal.lock")
        val first = DefaultRecoveryLeaseAcquirer.acquireFileLock(
            lockFile,
            System.nanoTime() + TimeUnit.SECONDS.toNanos(1),
        )
        assertNotNull(first)
        try {
            val second = DefaultRecoveryLeaseAcquirer.acquireFileLock(
                lockFile,
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(80),
            )
            assertNull(second)
        } finally {
            first!!.close()
        }
    }

    companion object {
        // 静态 mock 每个用例重挂一次要 0.2 秒左右，整类只挂一次
        @JvmStatic
        @BeforeClass
        fun mockStatics() = mockkStatic(Ln::class)

        @JvmStatic
        @AfterClass
        fun unmockStatics() = unmockkStatic(Ln::class)
    }
}
