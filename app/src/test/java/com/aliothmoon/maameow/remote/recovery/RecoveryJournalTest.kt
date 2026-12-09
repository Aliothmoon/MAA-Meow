package com.aliothmoon.maameow.remote.recovery

import com.aliothmoon.maameow.third.Ln
import io.mockk.clearStaticMockk
import io.mockk.every
import io.mockk.just
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import org.junit.AfterClass
import org.junit.Assert.assertEquals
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

class RecoveryJournalTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Before
    fun setUp() {
        clearStaticMockk(Ln::class)
        every { Ln.w(any()) } just runs
    }

    @Test
    fun paths_isolateFromCoreDataDirAndAcrossAppsAndUsers() {
        val releaseJournal = RecoveryPaths.journalFile(0, "com.aliothmoon.maameow")
        assertEquals(File("/data/local/tmp/maameow_recovery/journal.json"), releaseJournal)
        assertFalse(releaseJournal.path.startsWith("/data/local/tmp/maameow/"))
        assertEquals(
            File("/data/local/tmp/maameow_recovery/journal_u999.json"),
            RecoveryPaths.journalFile(999, "com.aliothmoon.maameow"),
        )
        assertEquals(
            File("/data/local/tmp/maameow_recovery_dev/journal.json"),
            RecoveryPaths.journalFile(0, "com.aliothmoon.maameow.dev"),
        )
        assertEquals(
            File("/data/local/tmp/maameow_recovery/audio_v1.migrated"),
            RecoveryPaths.legacyAudioMigratedMarker(0, "com.aliothmoon.maameow"),
        )
        assertEquals(
            "maameow.recovery.com.aliothmoon.maameow",
            RecoveryPaths.leaseSocketName(0, "com.aliothmoon.maameow"),
        )
        assertEquals(
            "maameow.recovery.com.aliothmoon.maameow.dev.u999",
            RecoveryPaths.leaseSocketName(999, "com.aliothmoon.maameow.dev"),
        )
        assertTrue(RecoveryPaths.hasLegacyScreenFlag("com.aliothmoon.maameow"))
        assertFalse(RecoveryPaths.hasLegacyScreenFlag("com.aliothmoon.maameow.dev"))
    }

    @Test
    fun writeAtomic_deletesFileWhenJournalBecomesEmpty() {
        val file = File(tempDir.root, "recovery/journal.json")
        val session = RecoveryJournalSession(file, ownerPid = 42, bootId = "boot-a")
        assertFalse(file.exists())

        assertTrue(session.setPanelOff(true))
        assertTrue(file.exists())
        val saved = RecoveryJournalFile.read(file)
        assertNotNull(saved)
        assertEquals(42, saved!!.ownerPid)
        assertEquals("boot-a", saved.bootId)
        assertTrue(saved.panelOff)

        assertTrue(session.setPanelOff(false))
        assertFalse(file.exists())
    }

    @Test
    fun session_adoptsUnrecoveredInitialEntriesUnderNewOwner() {
        val file = File(tempDir.root, "recovery/journal.json")
        val residual = RecoveryJournal(
            ownerPid = 0,
            bootId = "boot-old",
            mutedAudio = mapOf(
                "com.game.b:10101" to AudioMuteRecord("com.game.b", 10101, AudioMuteKind.APPOPS, 3),
            ),
        )
        val session = RecoveryJournalSession(file, ownerPid = 88, bootId = "boot-new", initial = residual)

        val recC = AudioMuteRecord("com.game.c", 10102, AudioMuteKind.APPOPS, 0)
        assertTrue(session.putMutedAudio(recC))

        val saved = RecoveryJournalFile.read(file)!!
        assertEquals(88, saved.ownerPid)
        assertEquals("boot-new", saved.bootId)
        assertEquals(setOf("com.game.b:10101", "com.game.c:10102"), saved.mutedAudio.keys)
    }

    @Test
    fun session_rollsBackInMemoryStateWhenDiskWriteFails() {
        val file = File(tempDir.root, "recovery/journal.json")
        var allowWrite = true
        val session = RecoveryJournalSession(file, ownerPid = 7, bootId = "boot-a") { f, j ->
            if (allowWrite) RecoveryJournalFile.writeAtomic(f, j) else false
        }

        assertTrue(session.setDisplaySizeForced(true))
        allowWrite = false
        assertFalse(session.setPanelOff(true))
        assertFalse(session.snapshot().panelOff)
        assertTrue(session.snapshot().displaySizeForced)
    }

    @Test
    fun read_returnsNullOnCorruptedJson() {
        val file = File(tempDir.root, "corrupt.json").apply { writeText("{bad json") }
        assertNull(RecoveryJournalFile.read(file))
    }

    @Test
    fun touchDisableModeRestoreValue_persistsDeletesAndIsBackwardCompatible() {
        val file = File(tempDir.root, "recovery/journal.json")
        val session = RecoveryJournalSession(file, ownerPid = 55, bootId = "boot-a")

        assertTrue(session.setTouchDisableModeRestoreValue("1"))
        assertTrue(file.exists())
        val saved = RecoveryJournalFile.read(file)
        assertNotNull(saved)
        assertEquals("1", saved!!.touchDisableModeRestoreValue)

        assertTrue(session.setTouchDisableModeRestoreValue(null))
        assertFalse(file.exists())

        val legacyFile = File(tempDir.root, "recovery/legacy.json").apply {
            parentFile?.mkdirs()
            writeText("""{"version":1,"ownerPid":12,"bootId":"b1","displaySizeForced":true}""")
        }
        val legacy = RecoveryJournalFile.read(legacyFile)
        assertNotNull(legacy)
        assertTrue(legacy!!.displaySizeForced)
        assertNull(legacy.touchDisableModeRestoreValue)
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
