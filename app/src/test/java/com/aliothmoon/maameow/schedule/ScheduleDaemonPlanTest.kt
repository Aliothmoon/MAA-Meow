package com.aliothmoon.maameow.schedule

import com.aliothmoon.maameow.schedule.model.ScheduleStrategy
import com.aliothmoon.maameow.schedule.model.ScheduleType
import com.aliothmoon.maameow.schedule.service.ScheduleAlarmManager
import com.aliothmoon.maameow.schedule.service.ScheduleDaemonSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

class ScheduleDaemonPlanTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val monday = LocalDate.of(2026, 12, 14).with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY))
    private val hour = 3_600_000L

    private fun at(date: LocalDate, time: LocalTime) =
        ZonedDateTime.of(date, time, zone).toInstant().toEpochMilli()

    @Test
    fun fixedTimeMatchesOnlyConfiguredDayAndMinute() {
        val fixed = ScheduleStrategy(
            id = "fixed",
            name = "F",
            profileId = "p",
            daysOfWeek = setOf(DayOfWeek.MONDAY),
            executionTimes = listOf(LocalTime.of(8, 0), LocalTime.of(20, 30)),
        )
        assertTrue(ScheduleAlarmManager.isTriggerTime(fixed, at(monday, LocalTime.of(8, 0)), zone))
        assertTrue(ScheduleAlarmManager.isTriggerTime(fixed, at(monday, LocalTime.of(20, 30)), zone))
        assertFalse(ScheduleAlarmManager.isTriggerTime(fixed, at(monday.plusDays(1), LocalTime.of(8, 0)), zone))
        assertFalse(ScheduleAlarmManager.isTriggerTime(fixed, at(monday, LocalTime.of(9, 0)), zone))
        assertFalse(ScheduleAlarmManager.isTriggerTime(fixed, at(monday, LocalTime.of(8, 0)) + 1_000L, zone))
    }

    @Test
    fun fixedTimeInsideDstGapMatchesItsShiftedAlarm() {
        // 2027-03-14 纽约 02:00 拨到 03:00，02:30 的闹钟落在 03:30
        val newYork = ZoneId.of("America/New_York")
        val sunday = LocalDate.of(2027, 3, 14)
        val fixed = ScheduleStrategy(
            id = "dst",
            name = "D",
            profileId = "p",
            daysOfWeek = setOf(DayOfWeek.SUNDAY),
            executionTimes = listOf(LocalTime.of(2, 30)),
        )
        val shifted = ZonedDateTime.of(sunday, LocalTime.of(2, 30), newYork)
        assertEquals(LocalTime.of(3, 30), shifted.toLocalTime())
        assertTrue(ScheduleAlarmManager.isTriggerTime(fixed, shifted.toInstant().toEpochMilli(), newYork))
    }

    @Test
    fun intervalMatchesOnlyAlignedPointsFromStart() {
        val start = 1_700_000_000_000L
        val interval = ScheduleStrategy(
            id = "interval",
            name = "I",
            profileId = "p",
            scheduleType = ScheduleType.INTERVAL,
            startTimeMs = start,
            intervalMinutes = 90,
        )
        assertTrue(ScheduleAlarmManager.isTriggerTime(interval, start))
        assertTrue(ScheduleAlarmManager.isTriggerTime(interval, start + 3 * 90 * 60_000L))
        assertFalse(ScheduleAlarmManager.isTriggerTime(interval, start + 60_000L))
        assertFalse(ScheduleAlarmManager.isTriggerTime(interval, start - 90 * 60_000L))
        assertFalse(ScheduleAlarmManager.isTriggerTime(interval.copy(intervalMinutes = 0), start))
        assertFalse(ScheduleAlarmManager.isTriggerTime(interval.copy(startTimeMs = null), start))
    }

    @Test
    fun planTakesNextFewTriggersPerEnabledStrategyWithinHorizon() {
        val now = 1_000_000L
        val strategies = listOf(
            ScheduleStrategy(id = "hourly", name = "H", profileId = "p"),
            ScheduleStrategy(id = "daily", name = "D", profileId = "p", silentStartWhenInUse = true),
            ScheduleStrategy(id = "weekly", name = "W", profileId = "p"),
            ScheduleStrategy(id = "off", name = "O", profileId = "p", enabled = false),
            ScheduleStrategy(id = "a,b", name = "B", profileId = "p"),
        )
        val step = mapOf(
            "hourly" to hour,
            "daily" to 24 * hour,
            "weekly" to 7 * 24 * hour,
            "off" to hour,
            "a,b" to hour,
        )

        val entries = ScheduleDaemonSync.planEntries(strategies, now, pending = { emptyList() }) { s, after ->
            after + step.getValue(s.id)
        }

        assertEquals(ScheduleDaemonSync.ENTRIES_PER_STRATEGY, entries.count { it.strategyId == "hourly" })
        assertEquals(ScheduleDaemonSync.ENTRIES_PER_STRATEGY, entries.count { it.strategyId == "daily" })
        assertEquals(1, entries.count { it.strategyId == "weekly" })
        assertTrue(entries.none { it.strategyId == "off" || it.strategyId == "a,b" })
        assertEquals(entries.sortedBy { it.scheduledTimeMs }, entries)
        assertTrue(entries.filter { it.strategyId == "daily" }.all { it.silentWhenInUse })
        assertEquals(now + hour, entries.first().scheduledTimeMs)
    }

    @Test
    fun replanKeepsJustPassedUnstartedTriggers() {
        val now = 1_000_000L
        val strategies = listOf(
            ScheduleStrategy(id = "missed", name = "M", profileId = "p"),
            ScheduleStrategy(id = "off", name = "O", profileId = "p", enabled = false),
        )

        val entries = ScheduleDaemonSync.planEntries(strategies, now, pending = { listOf(now - 30_000L) }) { _, after ->
            after + hour
        }

        assertEquals(listOf(now - 30_000L, now + hour), entries.take(2).map { it.scheduledTimeMs })
        assertTrue(entries.all { it.strategyId == "missed" })
    }

    @Test
    fun planIsCappedAndToleratesNonAdvancingSchedules() {
        val many = (1..30).map { ScheduleStrategy(id = "s$it", name = "S", profileId = "p") }
        val none: (ScheduleStrategy) -> List<Long> = { emptyList() }

        val entries = ScheduleDaemonSync.planEntries(many, 0L, none) { _, after -> after + 60_000L }

        assertEquals(ScheduleDaemonSync.MAX_ENTRIES, entries.size)
        assertTrue(ScheduleDaemonSync.planEntries(many.take(1), 0L, none) { _, after -> after }.isEmpty())
        assertTrue(ScheduleDaemonSync.planEntries(many.take(1), 0L, none) { _, _ -> null }.isEmpty())
    }
}
