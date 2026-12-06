package com.aliothmoon.maameow.remote.internal

import com.aliothmoon.maameow.remote.recovery.RecoveryJournalStore
import com.aliothmoon.maameow.third.Ln
import io.mockk.clearStaticMockk
import io.mockk.every
import io.mockk.just
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ScreenManagerTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private val defaultOps = ScreenManager.ops
    private val fakeOps = FakeDisplaySizeOps()

    @Before
    fun setUp() {
        clearStaticMockk(Ln::class)
        every { Ln.i(any()) } just runs
        every { Ln.w(any()) } just runs
        every { Ln.e(any()) } just runs
        ScreenManager.ops = fakeOps
        fakeOps.clearResult = true
        ScreenManager.clearForcedDisplaySize()
    }

    @After
    fun tearDown() {
        fakeOps.clearResult = true
        ScreenManager.clearForcedDisplaySize()
        ScreenManager.ops = defaultOps
        RecoveryJournalStore.deactivate()
    }

    @Test
    fun secondFailedSetForcedDisplaySize_preservesExistingForcedMarker() {
        val journalFile = File(tempDir.root, "journal.json")
        RecoveryJournalStore.activate(journalFile, ownerPid = 100, bootId = "boot-1")

        fakeOps.setResult = true
        assertTrue(ScreenManager.setForcedDisplaySize(1080, 1920))
        assertTrue(RecoveryJournalStore.snapshot()!!.displaySizeForced)

        fakeOps.setResult = false
        assertFalse(ScreenManager.setForcedDisplaySize(720, 1280))
        assertTrue(RecoveryJournalStore.snapshot()!!.displaySizeForced)
        assertTrue(journalFile.exists())
    }

    @Test
    fun initialFailedSetForcedDisplaySize_rollsBackMarker() {
        val journalFile = File(tempDir.root, "journal.json")
        RecoveryJournalStore.activate(journalFile, ownerPid = 100, bootId = "boot-1")

        fakeOps.setResult = false
        assertFalse(ScreenManager.setForcedDisplaySize(1080, 1920))
        assertFalse(RecoveryJournalStore.snapshot()!!.displaySizeForced)
        assertFalse(journalFile.exists())
    }

    private class FakeDisplaySizeOps : ScreenManager.DisplaySizeOps {
        var setResult = true
        var clearResult = true

        override fun setForcedDisplaySize(width: Int, height: Int): Boolean = setResult
        override fun clearForcedDisplaySize(): Boolean = clearResult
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
