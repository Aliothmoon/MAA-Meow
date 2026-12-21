package com.aliothmoon.maameow.root

import com.aliothmoon.maameow.root.ScheduleWakePlan.Entry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleWakePlanTest {
    private fun plan(entries: List<Entry>) = ScheduleWakePlan(
        1082L,
        10,
        "/data/app/~~x/com.aliothmoon.maameow-y/base.apk",
        entries,
    )

    @Test
    fun serializeRoundTripsAllFieldsAndSortsEntries() {
        val original = plan(listOf(Entry("b", 2_000L, false), Entry("a", 1_000L, true)))

        val parsed = ScheduleWakePlan.parse(original.serialize())

        assertNotNull(parsed)
        parsed!!
        assertEquals(original.versionCode, parsed.versionCode)
        assertEquals(original.userId, parsed.userId)
        assertEquals(original.apkPath, parsed.apkPath)
        assertEquals(listOf("a@1000", "b@2000"), parsed.entries.map { it.key() })
        assertTrue(parsed.entries[0].silentWhenInUse)
        assertFalse(parsed.entries[1].silentWhenInUse)
    }

    @Test
    fun parseRejectsWrongHeaderOrMissingRequiredFields() {
        val text = plan(listOf(Entry("a", 1_000L, false))).serialize()

        assertNull(ScheduleWakePlan.parse(null))
        assertNull(ScheduleWakePlan.parse(text.replaceFirst("maameow-sched-plan 1", "maameow-sched-plan 2")))
        assertNull(ScheduleWakePlan.parse(text.lines().filterNot { it.startsWith("apk=") }.joinToString("\n")))
        assertNull(ScheduleWakePlan.parse(text.replace("versionCode=1082", "versionCode=x")))
    }

    @Test
    fun badEntriesAreSkippedAndInvalidIdsNeverWritten() {
        val text = plan(listOf(Entry("ok", 1_000L, false), Entry("bad,id", 2_000L, false))).serialize()
        assertFalse(text.contains("bad,id"))

        val parsed = ScheduleWakePlan.parse(text + "entry=x,notanumber,0\nentry=y,-5,0\nentry=z\nfuture=1\n")

        assertEquals(listOf("ok@1000"), parsed!!.entries.map { it.key() })
    }

    @Test
    fun firstPendingWaitsOutGraceAndSkipsHandledOrTooLateEntries() {
        val t = 1_000_000L
        val b = t + 120_000L
        val p = plan(listOf(Entry("a", t, false), Entry("b", b, false)))
        val handled = HashSet<String>()

        assertEquals("a@$t", p.firstPending(t, handled)?.key())
        assertEquals(t + ScheduleWakePlan.GRACE_MS, p.firstPending(t, handled)!!.wakeAtMs())

        handled += "a@$t"
        assertEquals("b@$b", p.firstPending(t + 60_000L, handled)?.key())

        assertEquals("b@$b", p.firstPending(t + ScheduleWakePlan.MAX_CATCHUP_MS + 1, HashSet())?.key())
        assertNull(p.firstPending(b + ScheduleWakePlan.MAX_CATCHUP_MS + 1, handled))
    }

    @Test
    fun expiredListsOnlyUnhandledEntriesPastCatchUpWindow() {
        val t = 1_000_000L
        val b = t + 120_000L
        val p = plan(listOf(Entry("a", t, false), Entry("b", b, false)))
        val now = t + ScheduleWakePlan.MAX_CATCHUP_MS + 1

        assertEquals(listOf("a@$t"), p.expired(now, HashSet()).map { it.key() })
        assertTrue(p.expired(now, hashSetOf("a@$t")).isEmpty())
        assertTrue(p.expired(t + ScheduleWakePlan.MAX_CATCHUP_MS, HashSet()).isEmpty())
    }

    @Test
    fun namesAreSeparatedPerUser() {
        assertEquals("sched/u0", ScheduleWakePlan.dirName(0))
        assertEquals("sched_daemon_u10.log", ScheduleWakePlan.logFileName(10))
        assertEquals(listOf("sched_daemon_u10.log.old", "sched_daemon_u10.log"), ScheduleWakePlan.logFileNames(10))
        assertEquals(listOf("4321", "1082"), ScheduleWakePlan.lockState(4321, 1082L).trim().split(' '))
    }
}
