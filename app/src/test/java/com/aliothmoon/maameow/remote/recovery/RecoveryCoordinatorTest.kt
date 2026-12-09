package com.aliothmoon.maameow.remote.recovery

import com.aliothmoon.maameow.third.Ln
import io.mockk.clearStaticMockk
import io.mockk.every
import io.mockk.just
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

class RecoveryCoordinatorTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Before
    fun setUp() {
        clearStaticMockk(Ln::class)
        every { Ln.i(any()) } just runs
        every { Ln.w(any()) } just runs
        every { Ln.e(any()) } just runs
        RecoveryCoordinator.resetForTest()
    }

    @After
    fun tearDown() {
        RecoveryCoordinator.resetForTest()
    }

    @Test
    fun crashRecoveryFirst_clearsJournalThenNewSessionStartsClean() {
        val journalFile = File(tempDir.root, "recovery/journal.json")
        val recA = AudioMuteRecord("com.game.a", 10100, AudioMuteKind.APPOPS, 0)
        RecoveryJournalFile.writeAtomic(
            journalFile,
            RecoveryJournal(
                ownerPid = 100,
                bootId = "boot-1",
                displaySizeForced = true,
                panelOff = true,
                mutedAudio = mapOf(recA.key to recA),
            ),
        )

        val crashActions = FakeActions()
        val outcome = RecoveryCoordinator.runCrashRecovery(
            journalFile = journalFile,
            socketName = "test.sock",
            deadPid = 100,
            currentBootId = "boot-1",
            leaseAcquirer = NoOpLease,
            actions = crashActions,
        )

        assertEquals(CrashRecoveryOutcome.RECOVERED, outcome)
        assertFalse(journalFile.exists())
        assertEquals(listOf("display_size", "panel", "audio:com.game.a"), crashActions.calls)

        val newSessionActions = FakeActions()
        RecoveryCoordinator.ensureSessionReady(
            userId = 0,
            myPid = 200,
            currentBootId = "boot-1",
            journalFile = journalFile,
            socketName = "test.sock",
            leaseAcquirer = NoOpLease,
            actions = newSessionActions,
            legacyScreenRecover = {},
        )

        assertTrue(newSessionActions.calls.isEmpty())
        assertTrue(RecoveryJournalStore.isActive())
        assertFalse(journalFile.exists())
    }

    @Test
    fun newSessionFirst_lateCrashRecoverySkipsStaleOwnerWithoutTouchingNewState() {
        val journalFile = File(tempDir.root, "recovery/journal.json")
        RecoveryJournalFile.writeAtomic(
            journalFile,
            RecoveryJournal(
                ownerPid = 100,
                bootId = "boot-1",
                panelOff = true,
            ),
        )

        val newSessionActions = FakeActions()
        RecoveryCoordinator.ensureSessionReady(
            userId = 0,
            myPid = 200,
            currentBootId = "boot-1",
            journalFile = journalFile,
            socketName = "test.sock",
            leaseAcquirer = NoOpLease,
            actions = newSessionActions,
            legacyScreenRecover = {},
        )
        assertEquals(listOf("panel"), newSessionActions.calls)

        assertTrue(RecoveryJournalStore.setDisplaySizeForced(true))

        val lateCrashActions = FakeActions()
        val outcome = RecoveryCoordinator.runCrashRecovery(
            journalFile = journalFile,
            socketName = "test.sock",
            deadPid = 100,
            currentBootId = "boot-1",
            leaseAcquirer = NoOpLease,
            actions = lateCrashActions,
        )

        assertEquals(CrashRecoveryOutcome.STALE_OWNER, outcome)
        assertTrue(lateCrashActions.calls.isEmpty())
        val saved = RecoveryJournalFile.read(journalFile)
        assertNotNull(saved)
        assertEquals(200, saved!!.ownerPid)
        assertTrue(saved.displaySizeForced)
    }

    @Test
    fun partialRecoveryFailure_adoptedByNewSessionAndPreservedAcrossNewWrites() {
        val journalFile = File(tempDir.root, "recovery/journal.json")
        val recA = AudioMuteRecord("com.game.a", 10100, AudioMuteKind.APPOPS, 0)
        val recB = AudioMuteRecord("com.game.b", 10101, AudioMuteKind.APPOPS, 3)
        RecoveryJournalFile.writeAtomic(
            journalFile,
            RecoveryJournal(
                ownerPid = 100,
                bootId = "boot-1",
                mutedAudio = linkedMapOf(recA.key to recA, recB.key to recB),
            ),
        )

        val actions = FakeActions(failAudio = setOf("com.game.b"))
        RecoveryCoordinator.ensureSessionReady(
            userId = 0,
            myPid = 200,
            currentBootId = "boot-1",
            journalFile = journalFile,
            socketName = "test.sock",
            leaseAcquirer = NoOpLease,
            actions = actions,
            legacyScreenRecover = {},
        )

        val recC = AudioMuteRecord("com.game.c", 10102, AudioMuteKind.APPOPS, 0)
        assertTrue(RecoveryJournalStore.putMutedAudio(recC))

        val saved = RecoveryJournalFile.read(journalFile)!!
        assertEquals(200, saved.ownerPid)
        assertEquals(setOf(recB.key, recC.key), saved.mutedAudio.keys)
    }

    @Test
    fun leaseSerializesCrashRecoveryAndNewSessionStartup() {
        val journalFile = File(tempDir.root, "recovery/journal.json")
        RecoveryJournalFile.writeAtomic(
            journalFile,
            RecoveryJournal(ownerPid = 100, bootId = "boot-1", displaySizeForced = true),
        )

        val lock = ReentrantLock()
        val leaseAcquirer = RecoveryLeaseAcquirer { _, _, _ ->
            lock.lock()
            RecoveryLease { lock.unlock() }
        }

        val enteredRecovery = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val crashActions = object : RecoveryActions {
            override fun clearForcedDisplaySize(): Boolean {
                enteredRecovery.countDown()
                allowFinish.await(2, TimeUnit.SECONDS)
                return true
            }

            override fun restorePanelIfAwake() = true
            override fun restoreAudio(record: AudioMuteRecord, sameBoot: Boolean) = true
            override fun restoreXmsf() = true
            override fun restoreTouchDisableMode(value: String) = true
        }

        val crashThread = Thread {
            RecoveryCoordinator.runCrashRecovery(
                journalFile = journalFile,
                socketName = "test.sock",
                deadPid = 100,
                currentBootId = "boot-1",
                leaseAcquirer = leaseAcquirer,
                actions = crashActions,
            )
        }
        crashThread.start()
        assertTrue(enteredRecovery.await(2, TimeUnit.SECONDS))

        val newSessionActions = FakeActions()
        val sessionFinished = CountDownLatch(1)
        val sessionThread = Thread {
            RecoveryCoordinator.ensureSessionReady(
                userId = 0,
                myPid = 200,
                currentBootId = "boot-1",
                journalFile = journalFile,
                socketName = "test.sock",
                leaseAcquirer = leaseAcquirer,
                actions = newSessionActions,
                legacyScreenRecover = {},
            )
            sessionFinished.countDown()
        }
        sessionThread.start()

        assertFalse(sessionFinished.await(100, TimeUnit.MILLISECONDS))

        allowFinish.countDown()
        crashThread.join(2_000)
        assertTrue(sessionFinished.await(2, TimeUnit.SECONDS))
        assertTrue(newSessionActions.calls.isEmpty())
    }

    @Test
    fun leaseTimeout_crashRecoveryReturnsLeaseBusyWithoutTouchingJournal() {
        val journalFile = File(tempDir.root, "recovery/journal.json")
        RecoveryJournalFile.writeAtomic(
            journalFile,
            RecoveryJournal(ownerPid = 100, bootId = "boot-1", panelOff = true),
        )

        val actions = FakeActions()
        val outcome = RecoveryCoordinator.runCrashRecovery(
            journalFile = journalFile,
            socketName = "test.sock",
            deadPid = 100,
            currentBootId = "boot-1",
            leaseAcquirer = AlwaysBusyLease,
            actions = actions,
        )

        assertEquals(CrashRecoveryOutcome.LEASE_BUSY, outcome)
        assertTrue(actions.calls.isEmpty())
        assertTrue(journalFile.exists())
    }

    @Test
    fun leaseTimeout_ensureSessionReadyDefersWithoutOverwritingJournal() {
        val journalFile = File(tempDir.root, "recovery/journal.json")
        RecoveryJournalFile.writeAtomic(
            journalFile,
            RecoveryJournal(ownerPid = 100, bootId = "boot-1", displaySizeForced = true),
        )

        val firstActions = FakeActions()
        val firstReady = RecoveryCoordinator.ensureSessionReady(
            userId = 0,
            myPid = 200,
            currentBootId = "boot-1",
            journalFile = journalFile,
            socketName = "test.sock",
            leaseAcquirer = AlwaysBusyLease,
            actions = firstActions,
            legacyScreenRecover = {},
        )
        assertFalse(firstReady)
        assertFalse(RecoveryJournalStore.isActive())
        assertTrue(firstActions.calls.isEmpty())
        assertEquals(100, RecoveryJournalFile.read(journalFile)?.ownerPid)

        val retryActions = FakeActions()
        val secondReady = RecoveryCoordinator.ensureSessionReady(
            userId = 0,
            myPid = 200,
            currentBootId = "boot-1",
            journalFile = journalFile,
            socketName = "test.sock",
            leaseAcquirer = NoOpLease,
            actions = retryActions,
            legacyScreenRecover = {},
        )
        assertTrue(secondReady)
        assertTrue(RecoveryJournalStore.isActive())
        assertEquals(listOf("display_size"), retryActions.calls)
        assertFalse(journalFile.exists())
    }

    @Test
    fun samePidAcrossReboot_stillRecognizedAsPreviousOwnerAndRecovered() {
        val journalFile = File(tempDir.root, "recovery/journal.json")
        RecoveryJournalFile.writeAtomic(
            journalFile,
            RecoveryJournal(
                ownerPid = 200,
                bootId = "boot-old",
                displaySizeForced = true,
                panelOff = true,
            ),
        )

        val actions = FakeActions()
        val ready = RecoveryCoordinator.ensureSessionReady(
            userId = 0,
            myPid = 200,
            currentBootId = "boot-new",
            journalFile = journalFile,
            socketName = "test.sock",
            leaseAcquirer = NoOpLease,
            actions = actions,
            legacyScreenRecover = {},
        )

        assertTrue(ready)
        assertEquals(listOf("display_size"), actions.calls)
        assertFalse(journalFile.exists())
    }

    @Test
    fun emergencyCleanupUnderLease_serializesWithNewBackendStartup() {
        val journalFile = File(tempDir.root, "recovery/journal.json")
        val lock = ReentrantLock()
        val leaseAcquirer = RecoveryLeaseAcquirer { _, _, _ ->
            lock.lock()
            RecoveryLease { lock.unlock() }
        }

        assertTrue(
            RecoveryCoordinator.ensureSessionReady(
                userId = 0,
                myPid = 100,
                currentBootId = "boot-1",
                journalFile = journalFile,
                socketName = "test.sock",
                leaseAcquirer = leaseAcquirer,
                actions = FakeActions(),
                legacyScreenRecover = {},
            )
        )
        assertTrue(RecoveryJournalStore.setDisplaySizeForced(true))

        val inCleanup = CountDownLatch(1)
        val releaseCleanup = CountDownLatch(1)
        val oldCleanupThread = Thread {
            RecoveryCoordinator.runEmergencyCleanupUnderLease {
                inCleanup.countDown()
                releaseCleanup.await(2, TimeUnit.SECONDS)
                RecoveryJournalStore.setDisplaySizeForced(false)
            }
        }
        oldCleanupThread.start()
        assertTrue(inCleanup.await(2, TimeUnit.SECONDS))

        val newBackendGotLease = CountDownLatch(1)
        val newBackendThread = Thread {
            val lease = leaseAcquirer.acquire("test.sock", File(tempDir.root, "dummy.lock"), 2_000L)
            if (lease != null) {
                newBackendGotLease.countDown()
                lease.close()
            }
        }
        newBackendThread.start()

        assertFalse(newBackendGotLease.await(100, TimeUnit.MILLISECONDS))

        releaseCleanup.countDown()
        oldCleanupThread.join(2_000)
        assertTrue(newBackendGotLease.await(2, TimeUnit.SECONDS))
        assertFalse(journalFile.exists())
    }

    @Test
    fun emergencyCleanup_skipsAndDeactivatesWhenNewSessionAlreadyTookOverJournal() {
        val journalFile = File(tempDir.root, "recovery/journal.json")
        assertTrue(
            RecoveryCoordinator.ensureSessionReady(
                userId = 0,
                myPid = 100,
                currentBootId = "boot-1",
                journalFile = journalFile,
                socketName = "test.sock",
                leaseAcquirer = NoOpLease,
                actions = FakeActions(),
                legacyScreenRecover = {},
            )
        )
        assertTrue(RecoveryJournalStore.setDisplaySizeForced(true))

        RecoveryJournalFile.writeAtomic(
            journalFile,
            RecoveryJournal(ownerPid = 200, bootId = "boot-1", panelOff = true),
        )

        var cleanupRan = false
        RecoveryCoordinator.runEmergencyCleanupUnderLease {
            cleanupRan = true
            RecoveryJournalStore.setDisplaySizeForced(false)
        }

        assertFalse(cleanupRan)
        assertFalse(RecoveryJournalStore.isActive())
        val saved = RecoveryJournalFile.read(journalFile)
        assertNotNull(saved)
        assertEquals(200, saved!!.ownerPid)
        assertTrue(saved.panelOff)
    }

    @Test
    fun emergencyCleanup_skipsWhenJournalAlreadyDeletedByNewSession() {
        val journalFile = File(tempDir.root, "recovery/journal.json")
        assertTrue(
            RecoveryCoordinator.ensureSessionReady(
                userId = 0,
                myPid = 100,
                currentBootId = "boot-1",
                journalFile = journalFile,
                socketName = "test.sock",
                leaseAcquirer = NoOpLease,
                actions = FakeActions(),
                legacyScreenRecover = {},
            )
        )
        assertTrue(RecoveryJournalStore.setPanelOff(true))

        RecoveryJournalFile.delete(journalFile)

        var cleanupRan = false
        RecoveryCoordinator.runEmergencyCleanupUnderLease {
            cleanupRan = true
        }

        assertFalse(cleanupRan)
        assertFalse(RecoveryJournalStore.isActive())
    }

    @Test
    fun emergencyCleanup_deactivatesAndSkipsWhenLeaseBusy() {
        val journalFile = File(tempDir.root, "recovery/journal.json")
        var leaseAvailable = true
        val toggleLease = RecoveryLeaseAcquirer { _, _, _ ->
            if (leaseAvailable) RecoveryLease {} else null
        }

        assertTrue(
            RecoveryCoordinator.ensureSessionReady(
                userId = 0,
                myPid = 100,
                currentBootId = "boot-1",
                journalFile = journalFile,
                socketName = "test.sock",
                leaseAcquirer = toggleLease,
                actions = FakeActions(),
                legacyScreenRecover = {},
            )
        )
        assertTrue(RecoveryJournalStore.setDisplaySizeForced(true))

        leaseAvailable = false
        var cleanupRan = false
        RecoveryCoordinator.runEmergencyCleanupUnderLease {
            cleanupRan = true
        }

        assertFalse(cleanupRan)
        assertFalse(RecoveryJournalStore.isActive())
        assertTrue(journalFile.exists())
    }

    private object AlwaysBusyLease : RecoveryLeaseAcquirer {
        override fun acquire(socketName: String, fallbackLockFile: File, timeoutMs: Long): RecoveryLease? = null
    }

    private object NoOpLease : RecoveryLeaseAcquirer {
        override fun acquire(socketName: String, fallbackLockFile: File, timeoutMs: Long): RecoveryLease =
            RecoveryLease {}
    }

    private class FakeActions(
        private val failAudio: Set<String> = emptySet(),
    ) : RecoveryActions {
        val calls = mutableListOf<String>()

        override fun clearForcedDisplaySize(): Boolean {
            calls += "display_size"
            return true
        }

        override fun restorePanelIfAwake(): Boolean {
            calls += "panel"
            return true
        }

        override fun restoreAudio(record: AudioMuteRecord, sameBoot: Boolean): Boolean {
            calls += "audio:${record.packageName}"
            return record.packageName !in failAudio
        }

        override fun restoreXmsf(): Boolean {
            calls += "xmsf"
            return true
        }

        override fun restoreTouchDisableMode(value: String): Boolean {
            calls += "touch_disable_mode:$value"
            return true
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
