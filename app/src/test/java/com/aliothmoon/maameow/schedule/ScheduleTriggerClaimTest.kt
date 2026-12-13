package com.aliothmoon.maameow.schedule

import android.content.Context
import com.aliothmoon.maameow.domain.service.RunTriggerSource
import com.aliothmoon.maameow.schedule.service.ScheduleTriggerClaim
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleTriggerClaimTest {
    private val prefs = mutableMapOf<String, FakeSharedPreferences>()
    private val context = mockk<Context> {
        every { getSharedPreferences(any(), any()) } answers {
            prefs.getOrPut(firstArg()) { FakeSharedPreferences() }
        }
    }

    @Test
    fun onlyStartedBlocksTheSameTrigger_claimAloneLeavesRoomForTheOtherPath() {
        assertTrue(ScheduleTriggerClaim.claim(context, "s", 1_000L))
        assertEquals(1_000L, prefs.getValue("schedule_fired").getLong("s", 0L))
        assertTrue(ScheduleTriggerClaim.claim(context, "s", 1_000L))
        assertNull(ScheduleTriggerClaim.startedBy(context, "s", 1_000L))

        ScheduleTriggerClaim.markStarted(context, "s", 1_000L, RunTriggerSource.DAEMON)
        assertFalse(ScheduleTriggerClaim.claim(context, "s", 1_000L))
        assertEquals(RunTriggerSource.DAEMON, ScheduleTriggerClaim.startedBy(context, "s", 1_000L))

        assertTrue(ScheduleTriggerClaim.claim(context, "s", 2_000L))
        assertNull(ScheduleTriggerClaim.startedBy(context, "s", 2_000L))
    }

    @Test
    fun clockRolledBackAfterAFutureRunDoesNotBlockLaterTriggers() {
        ScheduleTriggerClaim.markStarted(context, "s", 9_000_000L, RunTriggerSource.ALARM)

        assertTrue(ScheduleTriggerClaim.claim(context, "s", 1_000L))
        ScheduleTriggerClaim.markStarted(context, "s", 1_000L, RunTriggerSource.ALARM)
        assertFalse(ScheduleTriggerClaim.claim(context, "s", 1_000L))
    }

    @Test
    fun pruneDropsDeletedStrategies() {
        ScheduleTriggerClaim.markStarted(context, "keep", 1_000L, RunTriggerSource.ALARM)
        ScheduleTriggerClaim.markStarted(context, "gone", 2_000L, RunTriggerSource.DAEMON_ACTIVITY)

        ScheduleTriggerClaim.prune(context, setOf("keep"))

        assertEquals(setOf("keep", "keep#src"), prefs.getValue("schedule_started").data.keys)
        assertEquals(RunTriggerSource.ALARM, ScheduleTriggerClaim.startedBy(context, "keep", 1_000L))
        assertTrue(ScheduleTriggerClaim.claim(context, "gone", 2_000L))
    }

    @Test
    fun unreadablePrefsLetTheTriggerThrough() {
        val broken = mockk<Context> {
            every { getSharedPreferences(any(), any()) } throws IllegalStateException("locked")
        }
        assertTrue(ScheduleTriggerClaim.claim(broken, "s", 1_000L))
    }

    @Test
    fun unknownScheduledTimeIsNeverBlocked() {
        ScheduleTriggerClaim.markStarted(context, "s", 0L, RunTriggerSource.ALARM)
        assertTrue(ScheduleTriggerClaim.claim(context, "s", 0L))
        assertTrue(prefs["schedule_started"]?.data.isNullOrEmpty())
    }
}
