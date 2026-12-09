package com.aliothmoon.maameow.remote.internal

import com.aliothmoon.maameow.domain.models.LabFeatures
import com.aliothmoon.maameow.remote.recovery.RecoveryJournalFile
import com.aliothmoon.maameow.remote.recovery.RecoveryJournalStore
import com.aliothmoon.maameow.third.Ln
import com.aliothmoon.maameow.utils.device.Rom
import com.aliothmoon.maameow.utils.device.RomDetector
import io.mockk.clearStaticMockk
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TouchDisableModeGuardTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private lateinit var journalFile: File

    @Before
    fun setUp() {
        clearStaticMockk(Ln::class)
        every { Ln.i(any()) } just runs
        every { Ln.w(any()) } just runs
        every { Ln.e(any()) } just runs
        every { RomDetector.current } returns MAGIC_OS
        TouchDisableModeGuard.resetForTest()
        RemoteLabFlags.update(setOf(LabFeatures.MAGICOS_SKIP_PROXIMITY_WND))
        journalFile = File(tempDir.root, "recovery/journal.json")
        RecoveryJournalStore.activate(file = journalFile, ownerPid = 1001, bootId = "boot-test")
    }

    @After
    fun tearDown() {
        TouchDisableModeGuard.resetForTest()
        RemoteLabFlags.update(emptySet())
        RecoveryJournalStore.deactivate()
    }

    @Test
    fun nonMagicOrEmuiRoms_areCompleteNoOp() {
        val fake = FakePort(stored = "1")
        TouchDisableModeGuard.port = fake

        val otherRoms = listOf(
            Rom("hyperos", "2.0"),
            Rom("miui", "V14"),
            Rom("coloros", "V14"),
            Rom("originos", "4"),
            Rom("oneui", "6.1"),
            Rom("other", ""),
        )
        for (rom in otherRoms) {
            every { RomDetector.current } returns rom
            val token = TouchDisableModeGuard.suppress()
            assertFalse(token.active)
            TouchDisableModeGuard.release(token)
        }

        assertTrue(fake.ops.isEmpty())
        assertFalse(journalFile.exists())
    }

    @Test
    fun labFlagOff_isCompleteNoOpOnMagicOs() {
        RemoteLabFlags.update(emptySet())
        val fake = FakePort(stored = "1")
        TouchDisableModeGuard.port = fake

        val token = TouchDisableModeGuard.suppress()
        assertFalse(token.active)
        TouchDisableModeGuard.release(token)

        assertTrue(fake.ops.isEmpty())
        assertFalse(journalFile.exists())
    }

    @Test
    fun magicOsHarmonyEmui_persistsJournalBeforeMutateAndRestores() {
        for (rom in listOf(Rom("magicos", "10.0"), Rom("harmonyos", "4.2.0"), Rom("emui", "10.1.0"))) {
            var journalSeenAtWrite: String? = null
            val fake = FakePort(
                stored = "1",
                onBeforeWrite = {
                    journalSeenAtWrite = RecoveryJournalFile.read(journalFile)?.touchDisableModeRestoreValue
                },
            )
            TouchDisableModeGuard.port = fake
            val infos = mutableListOf<String>()
            val warns = mutableListOf<String>()

            every { RomDetector.current } returns rom
            val token = TouchDisableModeGuard.suppress(onInfo = infos::add, onWarn = warns::add)

            assertTrue("expected active token for $rom", token.active)
            assertEquals("1", journalSeenAtWrite)
            assertEquals("0", fake.stored)
            assertEquals("1", RecoveryJournalFile.read(journalFile)?.touchDisableModeRestoreValue)
            assertTrue(warns.isEmpty())
            assertTrue(infos.any { "suppressed (1->0 via binder)" in it })

            TouchDisableModeGuard.release(token, onInfo = infos::add, onWarn = warns::add)

            assertEquals("1", fake.stored)
            assertFalse(journalFile.exists())
            assertTrue(warns.isEmpty())
            assertTrue(infos.any { "restored (1 via binder)" in it })
        }
    }

    @Test
    fun absentKey_treatedAsDefaultEnabledAndRestoresToOne() {
        val fake = FakePort(stored = null)
        TouchDisableModeGuard.port = fake
        val infos = mutableListOf<String>()

        val token = TouchDisableModeGuard.suppress(onInfo = infos::add)

        assertTrue(token.active)
        assertEquals("0", fake.stored)
        assertEquals("1", RecoveryJournalFile.read(journalFile)?.touchDisableModeRestoreValue)
        assertTrue(infos.any { "absent->1->0" in it })

        TouchDisableModeGuard.release(token, onInfo = infos::add)
        assertEquals("1", fake.stored)
        assertFalse(journalFile.exists())
    }

    @Test
    fun alreadyDisabled_skipsWriteAndJournal() {
        val fake = FakePort(stored = "0")
        TouchDisableModeGuard.port = fake

        val token = TouchDisableModeGuard.suppress()

        assertFalse(token.active)
        assertEquals("0", fake.stored)
        assertTrue(fake.ops.none { it.startsWith("write:") })
        assertFalse(journalFile.exists())
    }

    @Test
    fun unreadableOnBothBackends_skipsWithWarning() {
        val fake = FakePort(
            stored = "1",
            readUnavailable = setOf(TouchDisableBackend.BINDER, TouchDisableBackend.CMD),
        )
        TouchDisableModeGuard.port = fake
        val warns = mutableListOf<String>()

        val token = TouchDisableModeGuard.suppress(onWarn = warns::add)

        assertFalse(token.active)
        assertTrue(fake.ops.none { it.startsWith("write:") })
        assertFalse(journalFile.exists())
        assertTrue(warns.any { "unreadable" in it })
    }

    @Test
    fun unexpectedNonNumericValue_skipsWithWarning() {
        val fake = FakePort(stored = "unexpected")
        TouchDisableModeGuard.port = fake
        val warns = mutableListOf<String>()

        val token = TouchDisableModeGuard.suppress(onWarn = warns::add)

        assertFalse(token.active)
        assertTrue(fake.ops.none { it.startsWith("write:") })
        assertFalse(journalFile.exists())
        assertTrue(warns.any { "unexpected" in it })
    }

    @Test
    fun inactiveRecoveryJournal_refusesToMutateSystemSetting() {
        RecoveryJournalStore.deactivate()
        val fake = FakePort(stored = "1")
        TouchDisableModeGuard.port = fake
        val warns = mutableListOf<String>()

        val token = TouchDisableModeGuard.suppress(onWarn = warns::add)

        assertFalse(token.active)
        assertEquals("1", fake.stored)
        assertTrue(fake.ops.isEmpty())
        assertTrue(warns.any { "journal inactive" in it })
    }

    @Test
    fun silentBinderRejection_fallsBackToCmdAndPrefersCmdOnRestore() {
        // 模拟 MagicOS SettingsProvider.PUT_system 拒写：返回 true 但底层值不变
        val fake = FakePort(
            stored = "1",
            silentRejectWrite = setOf(TouchDisableBackend.BINDER),
        )
        TouchDisableModeGuard.port = fake
        val infos = mutableListOf<String>()

        val token = TouchDisableModeGuard.suppress(onInfo = infos::add)

        assertTrue(token.active)
        assertEquals("0", fake.stored)
        assertTrue(infos.any { "via cmd" in it })

        fake.ops.clear()
        TouchDisableModeGuard.release(token, onInfo = infos::add)

        assertEquals("1", fake.stored)
        assertEquals("write:cmd:1", fake.ops.first())
        assertFalse(journalFile.exists())
    }

    @Test
    fun bothBackendsFail_clearsJournalWhenValueUnchanged() {
        val fake = FakePort(
            stored = "1",
            silentRejectWrite = setOf(TouchDisableBackend.BINDER),
            failWrite = setOf(TouchDisableBackend.CMD),
        )
        TouchDisableModeGuard.port = fake
        val warns = mutableListOf<String>()

        val token = TouchDisableModeGuard.suppress(onWarn = warns::add)

        assertFalse(token.active)
        assertEquals("1", fake.stored)
        assertFalse(journalFile.exists())
        assertTrue(warns.any { "suppress failed" in it })
    }

    @Test
    fun restoreFailure_retainsJournalAndEmergencyCleanupRecovers() {
        val fake = FakePort(stored = "1")
        TouchDisableModeGuard.port = fake
        val warns = mutableListOf<String>()

        val token = TouchDisableModeGuard.suppress(onWarn = warns::add)
        assertTrue(token.active)
        assertEquals("0", fake.stored)

        fake.failWrite = setOf(TouchDisableBackend.BINDER, TouchDisableBackend.CMD)
        TouchDisableModeGuard.release(token, onWarn = warns::add)

        assertEquals("0", fake.stored)
        assertEquals("1", RecoveryJournalFile.read(journalFile)?.touchDisableModeRestoreValue)
        assertTrue(warns.any { "restore failed" in it })

        fake.failWrite = emptySet()
        assertTrue(TouchDisableModeGuard.restoreIfNeeded())
        assertEquals("1", fake.stored)
        assertFalse(journalFile.exists())
    }

    @Test
    fun restoreFailure_subsequentSuppressReusesPendingRestoreAndRecoversOnRelease() {
        val fake = FakePort(stored = "1")
        TouchDisableModeGuard.port = fake

        val first = TouchDisableModeGuard.suppress()
        assertTrue(first.active)
        fake.failWrite = setOf(TouchDisableBackend.BINDER, TouchDisableBackend.CMD)
        TouchDisableModeGuard.release(first)
        assertEquals("0", fake.stored)

        // 恢复可用后再次冷唤醒，必须复用上次遗留的 pendingRestoreValue 并在本轮收尾恢复
        fake.failWrite = emptySet()
        val second = TouchDisableModeGuard.suppress()
        assertTrue(second.active)
        TouchDisableModeGuard.release(second)

        assertEquals("1", fake.stored)
        assertFalse(journalFile.exists())
    }

    @Test
    fun reentrantSuppressAndDoubleRelease_restoresExactlyOnce() {
        val fake = FakePort(stored = "1")
        TouchDisableModeGuard.port = fake

        val outer = TouchDisableModeGuard.suppress()
        val inner = TouchDisableModeGuard.suppress()
        assertTrue(outer.active)
        assertTrue(inner.active)
        assertEquals(1, fake.ops.count { it == "write:binder:0" })

        TouchDisableModeGuard.release(inner)
        TouchDisableModeGuard.release(inner) // 重复释放应为 no-op，不能把 outer 的计数减掉
        assertEquals("0", fake.stored)
        assertTrue(journalFile.exists())

        TouchDisableModeGuard.release(outer)
        TouchDisableModeGuard.release(outer)
        assertEquals("1", fake.stored)
        assertEquals(1, fake.ops.count { it == "write:binder:1" })
        assertFalse(journalFile.exists())
    }

    @Test
    fun restoreStandalone_worksWithoutInMemoryStateAndIsIdempotent() {
        RecoveryJournalStore.deactivate()
        val fake = FakePort(stored = "0")
        TouchDisableModeGuard.port = fake

        assertTrue(TouchDisableModeGuard.restoreStandalone("1"))
        assertEquals("1", fake.stored)

        fake.ops.clear()
        assertTrue(TouchDisableModeGuard.restoreStandalone("1"))
        assertTrue(fake.ops.none { it.startsWith("write:") })
        assertNull(RecoveryJournalStore.snapshot())
    }

    private class FakePort(
        var stored: String?,
        var readUnavailable: Set<TouchDisableBackend> = emptySet(),
        var failWrite: Set<TouchDisableBackend> = emptySet(),
        var silentRejectWrite: Set<TouchDisableBackend> = emptySet(),
        private val onBeforeWrite: (() -> Unit)? = null,
    ) : TouchDisableModePort {
        val ops = mutableListOf<String>()

        override fun read(backend: TouchDisableBackend): TouchDisableRead {
            ops += "read:${backend.label}"
            if (backend in readUnavailable) return TouchDisableRead.Unavailable
            val v = stored ?: return TouchDisableRead.Absent
            return TouchDisableRead.Value(v)
        }

        override fun write(backend: TouchDisableBackend, value: String): Boolean {
            ops += "write:${backend.label}:$value"
            onBeforeWrite?.invoke()
            if (backend in failWrite) return false
            if (backend in silentRejectWrite) return true
            stored = value
            return true
        }
    }

    companion object {
        private val MAGIC_OS = Rom("magicos", "10.0")

        @JvmStatic
        @BeforeClass
        fun mockStatics() {
            mockkStatic(Ln::class)
            mockkObject(RomDetector)
        }

        @JvmStatic
        @AfterClass
        fun unmockStatics() {
            unmockkObject(RomDetector)
            unmockkStatic(Ln::class)
        }
    }
}
