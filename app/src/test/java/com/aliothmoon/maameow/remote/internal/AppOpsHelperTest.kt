package com.aliothmoon.maameow.remote.internal

import android.app.AppOpsManager.MODE_ALLOWED
import android.app.AppOpsManager.MODE_DEFAULT
import android.app.AppOpsManager.MODE_IGNORED
import com.aliothmoon.maameow.third.Ln
import com.android.internal.app.IAppOpsService
import io.mockk.clearStaticMockk
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.AfterClass
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class AppOpsHelperTest {
    private val service = mockk<IAppOpsService>(relaxed = true)
    private val binder = { service }
    private val pkg = "com.example"
    private val uid = 10_100
    private val code = 42
    private val pkgOp = AppOp("op") { code }
    private val uidOp = AppOp("op", uidScoped = true) { code }

    @Before
    fun setUp() {
        clearStaticMockk(Ln::class)
        every { Ln.i(any()) } just runs
        every { Ln.w(any()) } just runs
    }

    @Test
    fun set_packageOp_writesPackageModeOnly() {
        every { service.checkOperation(code, uid, pkg) } returnsMany listOf(MODE_IGNORED, MODE_ALLOWED)

        assertTrue(AppOpsHelper.set(pkgOp, pkg, uid, MODE_ALLOWED, binder))
        verify { service.setMode(code, uid, pkg, MODE_ALLOWED) }
        verify(exactly = 0) { service.setUidMode(any(), any(), any()) }
    }

    @Test
    fun set_uidScopedOp_writesBothLevels() {
        every { service.checkOperation(code, uid, pkg) } returnsMany listOf(MODE_IGNORED, MODE_ALLOWED)

        assertTrue(AppOpsHelper.set(uidOp, pkg, uid, MODE_ALLOWED, binder))
        verify { service.setUidMode(code, uid, MODE_ALLOWED) }
        verify { service.setMode(code, uid, pkg, MODE_ALLOWED) }
    }

    @Test
    fun set_uidLevelThrows_stillWritesPackageLevel() {
        every { service.setUidMode(any(), any(), any()) } throws SecurityException("denied")
        every { service.checkOperation(code, uid, pkg) } returnsMany listOf(MODE_IGNORED, MODE_ALLOWED)

        assertTrue(AppOpsHelper.set(uidOp, pkg, uid, MODE_ALLOWED, binder))
        verify { service.setMode(code, uid, pkg, MODE_ALLOWED) }
    }

    @Test
    fun set_alreadyAtTarget_skipsWrites() {
        every { service.checkOperation(code, uid, pkg) } returns MODE_ALLOWED

        assertTrue(AppOpsHelper.set(uidOp, pkg, uid, MODE_ALLOWED, binder))
        verify(exactly = 0) { service.setUidMode(any(), any(), any()) }
        verify(exactly = 0) { service.setMode(any(), any(), any(), any()) }
    }

    @Test
    fun set_failsWhenReadBackDiffers() {
        every { service.checkOperation(code, uid, pkg) } returns MODE_IGNORED

        assertFalse(AppOpsHelper.set(pkgOp, pkg, uid, MODE_ALLOWED, binder))
    }

    @Test
    fun set_binderThrows_returnsFalse() {
        every { service.setMode(any(), any(), any(), any()) } throws SecurityException("denied")
        every { service.checkOperation(code, uid, pkg) } returns MODE_IGNORED

        assertFalse(AppOpsHelper.set(pkgOp, pkg, uid, MODE_ALLOWED, binder))
    }

    @Test
    fun set_invalidUid_neverTouchesBinder() {
        assertFalse(AppOpsHelper.set(pkgOp, pkg, 0, MODE_ALLOWED, binder))
        verify(exactly = 0) { service.checkOperation(any(), any(), any()) }
        verify(exactly = 0) { service.setMode(any(), any(), any(), any()) }
    }

    @Test
    fun unavailableOp_neverTouchesBinder() {
        val op = AppOp("op") { null }

        assertFalse(AppOpsHelper.set(op, pkg, uid, MODE_ALLOWED, binder))
        assertNull(AppOpsHelper.check(op, pkg, uid, binder))
        verify(exactly = 0) { service.checkOperation(any(), any(), any()) }
        verify(exactly = 0) { service.setMode(any(), any(), any(), any()) }
    }

    @Test
    fun mutePlayAudio_packageModeEnough_doesNotTouchUidMode() {
        every { service.checkOperation(code, uid, pkg) } returnsMany listOf(MODE_ALLOWED, MODE_IGNORED)

        val res = AppOpsHelper.mutePlayAudio(pkg, uid, binder, pkgOp)

        assertTrue(res.muted)
        assertFalse(res.uidModeWritten)
        verify(exactly = 1) { service.setMode(code, uid, pkg, MODE_IGNORED) }
        verify(exactly = 0) { service.setUidMode(any(), any(), any()) }
    }

    @Test
    fun mutePlayAudio_escalatesToUidModeWhenPackageModeNotEnough() {
        every { service.checkOperation(code, uid, pkg) } returnsMany listOf(
            MODE_ALLOWED,
            MODE_ALLOWED,
            MODE_IGNORED,
        )

        val res = AppOpsHelper.mutePlayAudio(pkg, uid, binder, pkgOp)

        assertTrue(res.muted)
        assertTrue(res.uidModeWritten)
        verify(exactly = 1) { service.setMode(code, uid, pkg, MODE_IGNORED) }
        verify(exactly = 1) { service.setUidMode(code, uid, MODE_IGNORED) }
    }

    @Test
    fun restorePlayAudio_writesModeAllowedForBothLevelsNeverModeDefault() {
        var resetCalled = false
        every { service.checkOperation(code, uid, pkg) } returnsMany listOf(MODE_IGNORED, MODE_ALLOWED)

        val ok = AppOpsHelper.restorePlayAudio(
            packageName = pkg,
            uid = uid,
            originalMode = MODE_DEFAULT,
            uidModeWritten = true,
            service = binder,
            resetFallback = { resetCalled = true; true },
            op = pkgOp,
        )

        assertTrue(ok)
        assertFalse(resetCalled)
        verify(exactly = 1) { service.setUidMode(code, uid, MODE_ALLOWED) }
        verify(exactly = 1) { service.setMode(code, uid, pkg, MODE_ALLOWED) }
        verify(exactly = 0) { service.setUidMode(code, uid, MODE_DEFAULT) }
        verify(exactly = 0) { service.setMode(code, uid, pkg, MODE_DEFAULT) }
    }

    @Test
    fun restorePlayAudio_modeDefaultReadBackNotTreatedAsAudible_escalatesToReset() {
        var resetPkg: String? = null
        every { service.checkOperation(code, uid, pkg) } returns MODE_DEFAULT

        val ok = AppOpsHelper.restorePlayAudio(
            packageName = pkg,
            uid = uid,
            originalMode = MODE_DEFAULT,
            uidModeWritten = false,
            service = binder,
            resetFallback = { resetPkg = it; true },
            op = pkgOp,
        )

        assertTrue(ok)
        assertTrue(resetPkg == pkg)
        verify { service.setUidMode(code, uid, MODE_ALLOWED) }
        verify { service.setMode(code, uid, pkg, MODE_ALLOWED) }
    }

    @Test
    fun restorePlayAudio_alreadyAudibleWithoutUidOverride_skipsBinderWrites() {
        var resetCalled = false
        every { service.checkOperation(code, uid, pkg) } returns MODE_ALLOWED

        val ok = AppOpsHelper.restorePlayAudio(
            packageName = pkg,
            uid = uid,
            originalMode = MODE_ALLOWED,
            uidModeWritten = false,
            service = binder,
            resetFallback = { resetCalled = true; true },
            op = pkgOp,
        )

        assertTrue(ok)
        assertFalse(resetCalled)
        verify(exactly = 0) { service.setMode(any(), any(), any(), any()) }
        verify(exactly = 0) { service.setUidMode(any(), any(), any()) }
    }

    @Test
    fun restorePlayAudio_fallsBackToResetOnlyWhenStillIgnored() {
        var resetPkg: String? = null
        every { service.checkOperation(code, uid, pkg) } returns MODE_IGNORED

        val ok = AppOpsHelper.restorePlayAudio(
            packageName = pkg,
            uid = uid,
            originalMode = MODE_ALLOWED,
            uidModeWritten = true,
            service = binder,
            resetFallback = { resetPkg = it; true },
            op = pkgOp,
        )

        assertTrue(ok)
        assertTrue(resetPkg == pkg)
        verify { service.setUidMode(code, uid, MODE_ALLOWED) }
        verify { service.setMode(code, uid, pkg, MODE_ALLOWED) }
        verify(exactly = 0) { service.setUidMode(code, uid, MODE_DEFAULT) }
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
