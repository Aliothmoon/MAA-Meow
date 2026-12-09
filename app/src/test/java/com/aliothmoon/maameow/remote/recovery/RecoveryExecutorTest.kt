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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class RecoveryExecutorTest {

    @Before
    fun setUp() {
        clearStaticMockk(Ln::class)
        every { Ln.i(any()) } just runs
        every { Ln.w(any()) } just runs
        every { Ln.e(any()) } just runs
    }

    @Test
    fun sameBoot_recoversAllSideEffectsInPriorityOrder() {
        val actions = FakeActions()
        val recA = AudioMuteRecord("com.game.a", 10100, AudioMuteKind.APPOPS, 0)
        val recB = AudioMuteRecord("com.game.b", 10101, AudioMuteKind.PLAYERS, 0)
        val journal = RecoveryJournal(
            ownerPid = 123,
            bootId = "boot-1",
            displaySizeForced = true,
            panelOff = true,
            xmsfCut = true,
            mutedAudio = linkedMapOf(recA.key to recA, recB.key to recB),
            touchDisableModeRestoreValue = "1",
        )

        val remaining = RecoveryExecutor.recover(journal, currentBootId = "boot-1", actions = actions)

        assertTrue(remaining.isEmpty)
        assertNull(remaining.touchDisableModeRestoreValue)
        assertEquals(
            listOf(
                "display_size",
                "panel",
                "audio:com.game.a:true",
                "audio:com.game.b:true",
                "xmsf",
                "touch_disable_mode:1",
            ),
            actions.calls,
        )
    }

    @Test
    fun crossReboot_skipsVolatilePanelAndXmsfButRestoresPersistentItems() {
        val actions = FakeActions()
        val recAppOps = AudioMuteRecord("com.game.a", 10100, AudioMuteKind.APPOPS, 3)
        val recPlayers = AudioMuteRecord("com.game.b", 10101, AudioMuteKind.PLAYERS, 0)
        val journal = RecoveryJournal(
            ownerPid = 123,
            bootId = "boot-old",
            displaySizeForced = true,
            panelOff = true,
            xmsfCut = true,
            mutedAudio = linkedMapOf(recAppOps.key to recAppOps, recPlayers.key to recPlayers),
            touchDisableModeRestoreValue = "1",
        )

        val remaining = RecoveryExecutor.recover(journal, currentBootId = "boot-new", actions = actions)

        assertTrue(remaining.isEmpty)
        assertEquals(
            listOf("display_size", "audio:com.game.a:false", "audio:com.game.b:false", "touch_disable_mode:1"),
            actions.calls,
        )
    }

    @Test
    fun partialFailure_continuesOtherStepsAndRetainsOnlyFailedEntries() {
        val actions = FakeActions(
            displayOk = true,
            panelThrows = true,
            failAudio = setOf("com.game.b"),
            xmsfOk = false,
            touchDisableOk = false,
        )
        val recA = AudioMuteRecord("com.game.a", 10100, AudioMuteKind.APPOPS, 0)
        val recB = AudioMuteRecord("com.game.b", 10101, AudioMuteKind.APPOPS, 3)
        val journal = RecoveryJournal(
            ownerPid = 999,
            bootId = "boot-1",
            displaySizeForced = true,
            panelOff = true,
            xmsfCut = true,
            mutedAudio = linkedMapOf(recA.key to recA, recB.key to recB),
            touchDisableModeRestoreValue = "1",
        )

        val remaining = RecoveryExecutor.recover(journal, currentBootId = "boot-1", actions = actions)

        assertEquals(0, remaining.ownerPid)
        assertFalse(remaining.displaySizeForced)
        assertTrue(remaining.panelOff)
        assertTrue(remaining.xmsfCut)
        assertEquals(mapOf(recB.key to recB), remaining.mutedAudio)
        assertEquals("1", remaining.touchDisableModeRestoreValue)
    }

    private class FakeActions(
        private val displayOk: Boolean = true,
        private val panelThrows: Boolean = false,
        private val failAudio: Set<String> = emptySet(),
        private val xmsfOk: Boolean = true,
        private val touchDisableOk: Boolean = true,
    ) : RecoveryActions {
        val calls = mutableListOf<String>()

        override fun clearForcedDisplaySize(): Boolean {
            calls += "display_size"
            return displayOk
        }

        override fun restorePanelIfAwake(): Boolean {
            calls += "panel"
            if (panelThrows) error("binder died")
            return true
        }

        override fun restoreAudio(record: AudioMuteRecord, sameBoot: Boolean): Boolean {
            calls += "audio:${record.packageName}:$sameBoot"
            return record.packageName !in failAudio
        }

        override fun restoreXmsf(): Boolean {
            calls += "xmsf"
            return xmsfOk
        }

        override fun restoreTouchDisableMode(value: String): Boolean {
            calls += "touch_disable_mode:$value"
            return touchDisableOk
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
