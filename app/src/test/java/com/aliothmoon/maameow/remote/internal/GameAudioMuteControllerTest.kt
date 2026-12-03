package com.aliothmoon.maameow.remote.internal

import android.app.AppOpsManager
import com.aliothmoon.maameow.remote.recovery.AudioMuteKind
import com.aliothmoon.maameow.remote.recovery.AudioMuteRecord
import com.aliothmoon.maameow.remote.recovery.RecoveryJournalFile
import com.aliothmoon.maameow.remote.recovery.RecoveryJournalSession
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

class GameAudioMuteControllerTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Before
    fun setUp() {
        clearStaticMockk(Ln::class)
        every { Ln.d(any()) } just runs
        every { Ln.i(any()) } just runs
        every { Ln.w(any()) } just runs
        every { Ln.e(any()) } just runs
    }

    @Test
    fun playAudioRestoredOnlyWhenAllowed() {
        assertTrue(AppOpsHelper.isPlayAudioRestored(AppOpsManager.MODE_ALLOWED))
        assertFalse(AppOpsHelper.isPlayAudioRestored(AppOpsManager.MODE_DEFAULT))
        assertFalse(AppOpsHelper.isPlayAudioRestored(AppOpsManager.MODE_IGNORED))
        assertFalse(AppOpsHelper.isPlayAudioRestored(AppOpsManager.MODE_ERRORED))
    }

    @Test
    fun mutePreMutedPackage_preservedAcrossProcessRestart() {
        val journalFile = File(tempDir.root, "journal.json")
        val markerFile = File(tempDir.root, "audio_v1.migrated")
        val f1 = Fixture(journalFile, markerFile)
        f1.appOps.modes[PKG_A] = AppOpsManager.MODE_IGNORED

        assertTrue(f1.engine.setMuted(PKG_A, true))
        assertFalse(journalFile.exists())
        assertTrue(markerFile.exists())
        assertEquals(0, f1.appOps.muteCalls)

        val f2 = Fixture(journalFile, markerFile)
        f2.appOps.modes[PKG_A] = AppOpsManager.MODE_IGNORED
        repeat(3) {
            assertTrue(f2.engine.setMuted(PKG_A, false))
        }
        assertEquals(AppOpsManager.MODE_IGNORED, f2.appOps.modes[PKG_A])
        assertEquals(0, f2.appOps.restoreCalls)
    }

    @Test
    fun legacyUpgradeWithoutMarker_recoversOnceAndTransientErrorDoesNotConsumeMarker() {
        val journalFile = File(tempDir.root, "journal.json")
        val markerFile = File(tempDir.root, "audio_v1.migrated")
        val f = Fixture(journalFile, markerFile)
        f.appOps.modes[PKG_A] = AppOpsManager.MODE_IGNORED

        f.uids[PKG_A] = AppUidResult.Error(RuntimeException("binder busy"))
        assertFalse(f.engine.setMuted(PKG_A, false))
        assertFalse(markerFile.exists())

        f.uids[PKG_A] = AppUidResult.Found(UID_A)
        assertTrue(f.engine.setMuted(PKG_A, false))
        assertEquals(AppOpsManager.MODE_ALLOWED, f.appOps.modes[PKG_A])
        assertTrue(markerFile.exists())
        assertEquals(1, f.appOps.restoreCalls)

        f.appOps.modes[PKG_A] = AppOpsManager.MODE_IGNORED
        assertTrue(f.engine.setMuted(PKG_A, false))
        assertEquals(AppOpsManager.MODE_IGNORED, f.appOps.modes[PKG_A])
        assertEquals(1, f.appOps.restoreCalls)
    }

    @Test
    fun repeatedMute_preservesOriginalModeAndNeverMistakesAsPreMuted() {
        val f = Fixture(File(tempDir.root, "journal.json"), File(tempDir.root, "m"))
        f.appOps.modes[PKG_A] = AppOpsManager.MODE_ALLOWED

        assertTrue(f.engine.setMuted(PKG_A, true))
        assertTrue(f.engine.setMuted(PKG_A, true))

        val saved = RecoveryJournalFile.read(f.journalFile)
        assertNotNull(saved)
        assertEquals(AppOpsManager.MODE_ALLOWED, saved!!.mutedAudio.values.single().originalMode)

        assertTrue(f.engine.setMuted(PKG_A, false))
        assertEquals(AppOpsManager.MODE_ALLOWED, f.appOps.modes[PKG_A])
        assertFalse(f.journalFile.exists())
    }

    @Test
    fun unmuteIsStrictlyIdempotentAcrossRepeatedCalls() {
        val f = Fixture(File(tempDir.root, "journal.json"), File(tempDir.root, "m"))
        f.appOps.modes[PKG_A] = AppOpsManager.MODE_ALLOWED

        assertTrue(f.engine.setMuted(PKG_A, true))
        assertTrue(f.engine.setMuted(PKG_A, false))
        assertEquals(1, f.appOps.restoreCalls)

        assertTrue(f.engine.setMuted(PKG_A, false))
        assertTrue(f.engine.setMuted(PKG_A, false))
        assertEquals(1, f.appOps.restoreCalls)
    }

    @Test
    fun journalWriteFailure_abortsWithoutTouchingAppOps() {
        val f = Fixture(File(tempDir.root, "journal.json"), File(tempDir.root, "m"), failJournalWrite = true)
        f.appOps.modes[PKG_A] = AppOpsManager.MODE_ALLOWED

        assertFalse(f.engine.setMuted(PKG_A, true))
        assertEquals(0, f.appOps.muteCalls)
        assertEquals(AppOpsManager.MODE_ALLOWED, f.appOps.modes[PKG_A])
    }

    @Test
    fun appOpsMuteFailureAndRollbackFailure_keepsNeedsAppOpsRestoreFlagOnPlayersRecord() {
        val f = Fixture(File(tempDir.root, "journal.json"), File(tempDir.root, "m"))
        f.appOps.modes[PKG_A] = AppOpsManager.MODE_ALLOWED
        f.appOps.muteSucceeds = false
        f.appOps.failRestorePackages += PKG_A

        assertTrue(f.engine.setMuted(PKG_A, true))
        val saved = RecoveryJournalFile.read(f.journalFile)!!.mutedAudio.values.single()
        assertEquals(AudioMuteKind.PLAYERS, saved.kind)
        assertTrue(saved.needsAppOpsRestore)
        assertEquals(listOf(UID_A), f.players.engaged)

        assertFalse(f.engine.setMuted(PKG_A, false))
        assertNotNull(RecoveryJournalFile.read(f.journalFile))

        f.appOps.failRestorePackages.clear()
        assertTrue(f.engine.setMuted(PKG_A, false))
        assertFalse(f.journalFile.exists())
        assertEquals(listOf(UID_A, UID_A), f.players.restored)
    }

    @Test
    fun uidLookupTransientError_retriesWithSavedUidAndNeverDropsFailedRecord() {
        val f = Fixture(File(tempDir.root, "journal.json"), File(tempDir.root, "m"))
        f.appOps.modes[PKG_A] = AppOpsManager.MODE_ALLOWED
        assertTrue(f.engine.setMuted(PKG_A, true))

        f.uids[PKG_A] = AppUidResult.Error(RuntimeException("service died"))
        f.appOps.failRestorePackages += PKG_A
        assertFalse(f.engine.restoreAll())
        assertNotNull(RecoveryJournalFile.read(f.journalFile))

        f.appOps.failRestorePackages.clear()
        assertTrue(f.engine.restoreAll())
        assertNull(RecoveryJournalFile.read(f.journalFile))
    }

    @Test
    fun restoreRecord_dropsRecordOnlyOnExplicitNotInstalled() {
        val f = Fixture(File(tempDir.root, "journal.json"), File(tempDir.root, "m"))
        f.appOps.modes[PKG_A] = AppOpsManager.MODE_ALLOWED
        assertTrue(f.engine.setMuted(PKG_A, true))

        f.uids[PKG_A] = AppUidResult.NotInstalled
        assertTrue(f.engine.restoreAll())
        assertFalse(f.journalFile.exists())
        assertEquals(0, f.appOps.restoreCalls)
    }

    @Test
    fun restoreAll_restoresMultiplePackagesAndRetainsFailedRecordForRetry() {
        val f = Fixture(File(tempDir.root, "journal.json"), File(tempDir.root, "m"))
        f.appOps.modes[PKG_A] = AppOpsManager.MODE_ALLOWED
        f.appOps.modes[PKG_B] = AppOpsManager.MODE_ALLOWED

        assertTrue(f.engine.setMuted(PKG_A, true))
        assertTrue(f.engine.setMuted(PKG_B, true))

        f.appOps.failRestorePackages += PKG_B
        assertFalse(f.engine.restoreAll())

        assertEquals(AppOpsManager.MODE_ALLOWED, f.appOps.modes[PKG_A])
        val remaining = RecoveryJournalFile.read(f.journalFile)
        assertNotNull(remaining)
        assertEquals(setOf(PKG_B), remaining!!.mutedAudio.values.map { it.packageName }.toSet())

        f.appOps.failRestorePackages.clear()
        assertTrue(f.engine.restoreAll())
        assertEquals(AppOpsManager.MODE_ALLOWED, f.appOps.modes[PKG_B])
        assertNull(RecoveryJournalFile.read(f.journalFile))
    }

    private class Fixture(
        val journalFile: File,
        markerFile: File,
        failJournalWrite: Boolean = false,
    ) {
        val uids = mutableMapOf<String, AppUidResult>(
            PKG_A to AppUidResult.Found(UID_A),
            PKG_B to AppUidResult.Found(UID_B),
        )
        val appOps = FakeAppOps()
        val players = FakePlayers()
        val session = RecoveryJournalSession(
            file = journalFile,
            ownerPid = 1001,
            bootId = "boot-1",
            writer = if (failJournalWrite) { _, _ -> false } else RecoveryJournalFile::writeAtomic,
        )
        private val journalPort = object : AudioJournalPort {
            override fun recordsFor(packageName: String) = session.mutedAudioFor(packageName)
            override fun allRecords() = session.allMutedAudio()
            override fun put(record: AudioMuteRecord) = session.putMutedAudio(record)
            override fun remove(packageName: String, uid: Int) = session.removeMutedAudio(packageName, uid)
        }
        val engine = GameAudioMuteEngine(
            appOps = appOps,
            players = players,
            uidResolver = { uids[it] ?: AppUidResult.NotInstalled },
            journal = journalPort,
            migrationGate = FileLegacyMigrationGate { markerFile },
        )
    }

    private class FakeAppOps : AudioAppOpsPort {
        val modes = mutableMapOf<String, Int>()
        val failRestorePackages = mutableSetOf<String>()
        var muteSucceeds = true
        var muteCalls = 0
        var restoreCalls = 0

        override fun check(packageName: String, uid: Int): Int? = modes[packageName]

        override fun mute(packageName: String, uid: Int): AppOpsHelper.PlayAudioMuteResult {
            muteCalls++
            if (!muteSucceeds) return AppOpsHelper.PlayAudioMuteResult(muted = false, uidModeWritten = false)
            modes[packageName] = AppOpsManager.MODE_IGNORED
            return AppOpsHelper.PlayAudioMuteResult(muted = true, uidModeWritten = false)
        }

        override fun restore(
            packageName: String,
            uid: Int,
            originalMode: Int,
            uidModeWritten: Boolean,
        ): Boolean {
            restoreCalls++
            if (packageName in failRestorePackages) return false
            modes[packageName] = originalMode
            return true
        }
    }

    @Test
    fun playerVolumeRestoreFailure_retainsRecordUntilRestoreSucceeds() {
        val f = Fixture(File(tempDir.root, "journal.json"), File(tempDir.root, "m"))
        f.appOps.modes[PKG_A] = AppOpsManager.MODE_ALLOWED
        f.appOps.muteSucceeds = false
        assertTrue(f.engine.setMuted(PKG_A, true))

        f.players.restoreSucceeds = false
        assertFalse(f.engine.setMuted(PKG_A, false))
        assertNotNull(RecoveryJournalFile.read(f.journalFile))

        f.players.restoreSucceeds = true
        assertTrue(f.engine.setMuted(PKG_A, false))
        assertFalse(f.journalFile.exists())
    }

    private class FakePlayers : PlayerVolumePort {
        val engaged = mutableListOf<Int>()
        val restored = mutableListOf<Int>()
        var restoreSucceeds = true

        override fun engage(uid: Int): Boolean {
            engaged += uid
            return true
        }

        override fun restoreVolume(uid: Int): Boolean {
            restored += uid
            return restoreSucceeds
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

        const val PKG_A = "com.hypergryph.arknights"
        const val PKG_B = "com.hypergryph.arknights.bilibili"
        const val UID_A = 10200
        const val UID_B = 10201
    }
}
