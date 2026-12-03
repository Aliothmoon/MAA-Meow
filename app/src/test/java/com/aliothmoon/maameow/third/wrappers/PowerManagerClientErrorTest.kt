package com.aliothmoon.maameow.third.wrappers

import android.os.IBinder
import android.os.IInterface
import android.os.SystemClock
import com.aliothmoon.maameow.third.Ln
import io.mockk.clearStaticMockk
import io.mockk.every
import io.mockk.just
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import java.lang.reflect.InvocationTargetException
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class PowerManagerClientErrorTest {

    @Before
    fun setUp() {
        clearStaticMockk(Ln::class, SystemClock::class)
        every { SystemClock.uptimeMillis() } returns 1234L
        every { Ln.w(any()) } just runs
        every { Ln.e(any(), any()) } just runs
    }

    @Test
    fun acquireProviderAbstractMethodErrorIsClientSide() {
        val cause = clientProviderError()
        assertTrue(PowerManager.isClientSideProviderError(cause))
        assertTrue(PowerManager.isClientSideProviderError(InvocationTargetException(cause)))
    }

    @Test
    fun otherFailuresAreNotClientSide() {
        assertFalse(PowerManager.isClientSideProviderError(null))
        assertFalse(PowerManager.isClientSideProviderError(IllegalStateException("no")))
        assertFalse(PowerManager.isClientSideProviderError(InvocationTargetException(RemoteException())))
    }

    @Test
    fun wakeUpWithDisplayIdPassesDisplayIdAndHandlesClientError() {
        val stub = FakePowerBinder()
        val pm = PowerManager(stub)

        assertTrue(pm.wakeUp(8))
        assertEquals(8, stub.lastDisplayId)

        stub.failure = clientProviderError()
        assertTrue(pm.wakeUp(9))
        assertEquals(9, stub.lastDisplayId)

        stub.failure = SecurityException("denied")
        assertFalse(pm.wakeUp(10))
    }

    @Test
    fun wakeUpForwardsDetailsAndFallsBackToDefault() {
        val stub = FakePowerBinder()
        val pm = PowerManager(stub)

        assertTrue(pm.wakeUp())
        assertEquals(2, stub.lastReason)
        assertEquals("maameow:wake", stub.lastDetails)

        assertTrue(pm.wakeUp("android.policy:FINGERPRINT"))
        assertEquals(2, stub.lastReason)
        assertEquals("android.policy:FINGERPRINT", stub.lastDetails)

        assertTrue(pm.wakeUp(""))
        assertEquals("maameow:wake", stub.lastDetails)

        assertTrue(pm.wakeUp(null))
        assertEquals("maameow:wake", stub.lastDetails)
    }

    private fun clientProviderError() = AbstractMethodError(
        "abstract method \"android.content.IContentProvider " +
            "android.content.ContentResolver.acquireProvider" +
            "(android.content.Context, java.lang.String)\"",
    )

    private class FakePowerBinder : IInterface {
        var lastDisplayId: Int = -1
        var lastReason: Int = -1
        var lastDetails: String? = null
        var failure: Throwable? = null

        override fun asBinder(): IBinder? = null

        @Suppress("unused")
        fun wakeUp(
            time: Long,
            reason: Int,
            details: String,
            opPackageName: String,
        ) {
            lastReason = reason
            lastDetails = details
            failure?.let { throw it }
        }

        @Suppress("unused")
        fun wakeUpWithDisplayId(
            time: Long,
            reason: Int,
            details: String,
            opPackageName: String,
            displayId: Int,
        ) {
            lastDisplayId = displayId
            failure?.let { throw it }
        }
    }

    private class RemoteException : Exception()

    companion object {
        // 静态 mock 每个用例重挂一次要 0.2 秒左右，整类只挂一次
        @JvmStatic
        @BeforeClass
        fun mockStatics() = mockkStatic(Ln::class, SystemClock::class)

        @JvmStatic
        @AfterClass
        fun unmockStatics() = unmockkStatic(Ln::class, SystemClock::class)
    }
}
