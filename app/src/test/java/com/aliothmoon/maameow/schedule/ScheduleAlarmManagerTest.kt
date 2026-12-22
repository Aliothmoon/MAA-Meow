package com.aliothmoon.maameow.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.SystemClock
import com.aliothmoon.maameow.MainActivity
import com.aliothmoon.maameow.root.ScheduleWakePlan
import com.aliothmoon.maameow.schedule.model.ScheduleStrategy
import com.aliothmoon.maameow.schedule.model.ScheduleType
import com.aliothmoon.maameow.schedule.service.ScheduleAlarmManager
import io.mockk.EqMatcher
import io.mockk.OfTypeMatcher
import io.mockk.clearConstructorMockk
import io.mockk.clearStaticMockk
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZonedDateTime

private const val RESYNC_CODE = 0x5C4E

class ScheduleAlarmManagerTest {
    private val platformAlarms = mockk<AlarmManager>(relaxed = true)
    private val context = mockk<Context> {
        every { getSystemService(Context.ALARM_SERVICE) } returns platformAlarms
        every { getSharedPreferences(any(), any()) } returns mockk(relaxed = true)
    }
    private val alarms = spyk(ScheduleAlarmManager(context))
    private val strategy = ScheduleStrategy(
        id = "daily", name = "Daily", profileId = "profile-1",
        scheduleType = ScheduleType.INTERVAL,
        startTimeMs = System.currentTimeMillis() + 3_600_000L,
        intervalMinutes = 60,
    )

    // 清在 @After：下个用例构造字段时已是干净状态，与原先 unmockkAll 一致
    @After
    fun tearDown() {
        unmockkStatic(ZonedDateTime::class)
        clearStaticMockk(SystemClock::class, PendingIntent::class)
        clearConstructorMockk(Intent::class, AlarmManager.AlarmClockInfo::class)
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun mockStatics() {
            mockkStatic(SystemClock::class, PendingIntent::class)
            mockkConstructor(Intent::class, AlarmManager.AlarmClockInfo::class)
        }

        @JvmStatic
        @AfterClass
        fun unmockStatics() {
            unmockkStatic(SystemClock::class, PendingIntent::class)
            unmockkConstructor(Intent::class, AlarmManager.AlarmClockInfo::class)
        }
    }

    @Test
    fun fixedTimeInNextMinuteRegistersAtScheduledTime() {
        val now = ZonedDateTime.of(2026, 9, 9, 12, 0, 45, 0, ZoneId.systemDefault())
        val scheduled = now.plusMinutes(1).withSecond(0)
        // 整类挂会让 JDK 私有静态方法走不通，只在本用例挂
        mockkStatic(ZonedDateTime::class)
        every { ZonedDateTime.now(any<ZoneId>()) } returns now
        val scheduledTime = scheduled.toInstant().toEpochMilli()
        prepareRegistration(scheduledTime)

        assertTrue(alarms.scheduleNext(strategy.copy(
            scheduleType = ScheduleType.FIXED_TIME,
            daysOfWeek = setOf(scheduled.dayOfWeek),
            executionTimes = listOf(scheduled.toLocalTime()),
        )))

        verifyAlarmClockAt(scheduledTime)
        verify(exactly = 1) {
            anyConstructed<Intent>().putExtra(ScheduleAlarmManager.EXTRA_SCHEDULED_TIME, scheduledTime)
        }
    }

    @Test
    fun intervalStartingSoonRegistersAtScheduledTime() {
        val scheduledTime = System.currentTimeMillis() + 15_000L
        prepareRegistration(scheduledTime)

        assertTrue(alarms.scheduleNext(strategy.copy(startTimeMs = scheduledTime)))

        verifyAlarmClockAt(scheduledTime)
        verify(exactly = 1) {
            anyConstructed<Intent>().putExtra(ScheduleAlarmManager.EXTRA_SCHEDULED_TIME, scheduledTime)
        }
    }

    @Test
    fun exactModeRegistersWithoutAlarmClock() {
        val scheduledTime = System.currentTimeMillis() + 15_000L
        prepareRegistration()
        every { alarms.useAlarmClock } returns false

        assertTrue(alarms.scheduleNext(strategy.copy(startTimeMs = scheduledTime)))

        verify(exactly = 1) {
            platformAlarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, scheduledTime, any())
        }
        verify(exactly = 0) { platformAlarms.setAlarmClock(any(), any()) }
    }

    @Test
    fun missingPermissionSkipsRegistration() {
        every { alarms.canScheduleExact() } returns false
        assertFalse(alarms.scheduleNext(strategy))
        assertFalse(alarms.scheduleRetry(strategy.id, 123L))
        verify(exactly = 0) { platformAlarms.setAlarmClock(any(), any()) }
    }

    @Test
    fun revokedPermissionDuringRegistrationDoesNotCrash_andGrantAllowsRescheduling() {
        prepareRegistration()
        every { platformAlarms.setAlarmClock(any(), any()) } throws SecurityException("revoked")
        assertFalse(alarms.scheduleNext(strategy))
        every { platformAlarms.setAlarmClock(any(), any()) } returns Unit
        assertTrue(alarms.scheduleNext(strategy))
    }

    @Test
    fun retryIsCappedAndCarriesIncrementedCount() {
        prepareRegistration()

        assertTrue(alarms.scheduleRetry(strategy.id, 123L, retryCount = 0))
        verify(exactly = 1) {
            anyConstructed<Intent>().putExtra(ScheduleAlarmManager.EXTRA_RETRY_COUNT, 1)
        }
        assertTrue(alarms.scheduleRetry(strategy.id, 123L, retryCount = ScheduleAlarmManager.MAX_RETRY_COUNT - 1))
        assertFalse(alarms.scheduleRetry(strategy.id, 123L, retryCount = ScheduleAlarmManager.MAX_RETRY_COUNT))
        // 用尽不再拉 FGS，但要挂一个重排闹钟把定时链接上
        verify(exactly = 3) { platformAlarms.setAlarmClock(any(), any()) }
        verify(exactly = 1) { platformAlarms.setAlarmClock(any(), slotFor(RESYNC_CODE)) }
    }

    @Test
    fun rescheduleKeepsPendingRetry_butDisableDropsIt() {
        prepareRegistration()
        mockFiredPrefs(emptyMap())

        alarms.rescheduleAll(listOf(strategy))
        verify { platformAlarms.cancel(slotFor(nextCode("daily"))) }
        verify(exactly = 0) { platformAlarms.cancel(slotFor(retryCode("daily"))) }

        alarms.rescheduleAll(listOf(strategy.copy(enabled = false)))
        verify { platformAlarms.cancel(slotFor(retryCode("daily"))) }
    }

    @Test
    fun rescheduleAfterClockRollbackSkipsAlreadyFiredSlot() {
        // 时钟回拨后，已跑过的时段仍在「未来」，应排到明天而不是今天再跑一次
        val fired = ZonedDateTime.now(ZoneId.systemDefault()).plusMinutes(30).withSecond(0).withNano(0)
        val firedMs = fired.toInstant().toEpochMilli()
        val tomorrow = fired.plusDays(1).toInstant().toEpochMilli()
        prepareRegistration(tomorrow)
        val daily = strategy.copy(
            scheduleType = ScheduleType.FIXED_TIME,
            daysOfWeek = DayOfWeek.entries.toSet(),
            executionTimes = listOf(fired.toLocalTime()),
        )

        val after = ScheduleAlarmManager.resumeAfter(daily, firedMs, System.currentTimeMillis())
        assertEquals(firedMs, after)
        assertTrue(alarms.scheduleNext(daily, after))
        verifyAlarmClockAt(tomorrow)
    }

    @Test
    fun resumeAfterOnlyHonorsRollbackWithinOneCycle() {
        val now = 1_000_000_000L
        val hourly = strategy.copy(intervalMinutes = 60)
        val daily = strategy.copy(scheduleType = ScheduleType.FIXED_TIME)
        assertEquals(0L, ScheduleAlarmManager.resumeAfter(hourly, null, now))
        assertEquals(0L, ScheduleAlarmManager.resumeAfter(hourly, now - 1, now))
        assertEquals(now + 3_600_000L, ScheduleAlarmManager.resumeAfter(hourly, now + 3_600_000L, now))
        assertEquals(0L, ScheduleAlarmManager.resumeAfter(hourly, now + 3_600_001L, now))
        val dayMs = ScheduleAlarmManager.FIXED_RESUME_WINDOW_MS
        assertEquals(now + dayMs, ScheduleAlarmManager.resumeAfter(daily, now + dayMs, now))
        assertEquals(0L, ScheduleAlarmManager.resumeAfter(daily, now + dayMs + 1, now))
    }

    @Test
    fun missedOnlyAfterGraceAndWhenNotFired() {
        val armed = 1_000_000_000L
        val grace = ScheduleAlarmManager.MISSED_GRACE_MS
        val late = armed + grace
        assertFalse(ScheduleAlarmManager.isMissed(0L, 0L, late + 1, grace))
        assertFalse(ScheduleAlarmManager.isMissed(armed, 0L, late, grace))
        assertTrue(ScheduleAlarmManager.isMissed(armed, 0L, late + 1, grace))
        assertTrue(ScheduleAlarmManager.isMissed(armed, armed - 1, late + 1, grace))
        assertFalse(ScheduleAlarmManager.isMissed(armed, armed, late + 1, grace))
    }

    @Test
    fun daemonExtendsMissedGraceToItsCatchUpWindow() {
        assertEquals(ScheduleAlarmManager.MISSED_GRACE_MS, ScheduleAlarmManager.missedGraceMs(daemonEnabled = false))
        assertEquals(ScheduleWakePlan.MAX_CATCHUP_MS, ScheduleAlarmManager.missedGraceMs(daemonEnabled = true))
        val armed = 1_000_000_000L
        val stillCatchable = armed + ScheduleAlarmManager.MISSED_GRACE_MS + 1
        assertFalse(ScheduleAlarmManager.isMissed(armed, 0L, stillCatchable, ScheduleAlarmManager.missedGraceMs(true)))
    }

    @Test
    fun pendingTriggersAreArmedOrClaimedButUnstartedPointsInsideTheWindow() {
        val armed = usePrefs("schedule_armed")
        val fired = context.getSharedPreferences("schedule_fired", Context.MODE_PRIVATE) as FakeSharedPreferences
        val started = context.getSharedPreferences("schedule_started", Context.MODE_PRIVATE) as FakeSharedPreferences
        val now = 10_000_000L
        val from = now - 600_000L

        // 闹钟丢了：挂着的点过了还没触发
        armed.data["lost"] = now - 60_000L
        // 闹钟到了但起服务失败：认领过，已续排到下一次
        armed.data["failed"] = now + 3_600_000L
        fired.data["failed"] = now - 60_000L
        // 正常拉起
        armed.data["ok"] = now + 3_600_000L
        fired.data["ok"] = now - 60_000L
        started.data["ok"] = now - 60_000L
        // 过了补跑窗口
        armed.data["stale"] = from

        assertEquals(listOf(now - 60_000L), alarms.pendingTriggers("lost", from, now))
        assertEquals(listOf(now - 60_000L), alarms.pendingTriggers("failed", from, now))
        assertTrue(alarms.pendingTriggers("ok", from, now).isEmpty())
        assertTrue(alarms.pendingTriggers("stale", from, now).isEmpty())
        assertTrue(alarms.pendingTriggers("never-armed", from, now).isEmpty())
    }

    @Test
    fun rearmingOverAnUnfiredSlotQueuesItAsMissed() {
        val armed = usePrefs("schedule_armed")
        every { SystemClock.elapsedRealtime() } returns 30L * 86_400_000L
        prepareRegistration()
        val hourly = strategy.copy(startTimeMs = System.currentTimeMillis() - 7_200_000L)
        val stale = System.currentTimeMillis() - 3_600_000L
        armed.data[hourly.id] = stale

        assertTrue(alarms.scheduleNext(hourly))
        assertEquals(
            listOf(ScheduleAlarmManager.MissedTrigger(hourly.id, stale, rebooted = false)),
            alarms.drainMissed(),
        )
        assertTrue(alarms.drainMissed().isEmpty())

        // 之后别的触发点到了：照报
        armed.data[hourly.id] = stale
        assertTrue(alarms.scheduleNext(hourly))
        alarms.markFired(hourly.id, stale + 3_600_000L)
        assertEquals(1, alarms.drainMissed().size)

        // 同一触发点晚到：不报
        alarms.markFired(hourly.id, stale - 1)
        armed.data[hourly.id] = stale
        assertTrue(alarms.scheduleNext(hourly))
        alarms.markFired(hourly.id, stale)
        assertTrue(alarms.drainMissed().isEmpty())
    }

    @Test
    fun rearmingOverADueUnfiredPointKeepsItForTheDaemon() {
        val armed = usePrefs("schedule_armed")
        every { SystemClock.elapsedRealtime() } returns 30L * 86_400_000L
        prepareRegistration()
        val now = System.currentTimeMillis()
        val hourly = strategy.copy(startTimeMs = now - 7_200_000L)
        val due = now - 30_000L
        armed.data[hourly.id] = due

        alarms.rescheduleAll(listOf(hourly))
        assertTrue(armed.data.getValue(hourly.id) as Long > now)
        assertTrue(alarms.drainMissed().isEmpty())
        assertEquals(
            listOf(due),
            alarms.pendingTriggers(hourly.id, now - ScheduleAlarmManager.MISSED_GRACE_MS, System.currentTimeMillis()),
        )

        alarms.rescheduleAll(listOf(hourly))
        assertEquals(listOf(due), alarms.pendingTriggers(hourly.id, now - ScheduleAlarmManager.MISSED_GRACE_MS, now))
        alarms.rescheduleAll(listOf(hourly.copy(enabled = false)))
        assertTrue(alarms.pendingTriggers(hourly.id, now - ScheduleAlarmManager.MISSED_GRACE_MS, now).isEmpty())
    }

    /** 宽限期内重排换下 08:00 这类触发点，返回换下的时刻，并把它拨到宽限之后 */
    private fun parkThenExpire(hourly: ScheduleStrategy, armed: FakeSharedPreferences): Long {
        val due = System.currentTimeMillis() - 30_000L
        armed.data[hourly.id] = due
        assertTrue(alarms.scheduleNext(hourly))
        assertTrue(alarms.drainMissed().isEmpty())
        val key = armed.data.entries.single { it.value == due }.key
        val expired = due - ScheduleWakePlan.MAX_CATCHUP_MS
        armed.data[key] = expired
        return expired
    }

    @Test
    fun pointReplacedWithinGraceIsReportedOnceAfterGrace() {
        val armed = usePrefs("schedule_armed")
        every { SystemClock.elapsedRealtime() } returns 30L * 86_400_000L
        prepareRegistration()
        val hourly = strategy.copy(startTimeMs = System.currentTimeMillis() - 7_200_000L)

        listOf<() -> Unit>(
            { alarms.reconcile(listOf(hourly)) },
            { alarms.rescheduleAll(listOf(hourly)) },
            { alarms.markFired(hourly.id, System.currentTimeMillis()) },
        ).forEach { settle ->
            val expired = parkThenExpire(hourly, armed)
            settle()
            assertEquals(
                listOf(ScheduleAlarmManager.MissedTrigger(hourly.id, expired, rebooted = false)),
                alarms.drainMissed(),
            )
            alarms.rescheduleAll(listOf(hourly))
            assertTrue(alarms.drainMissed().isEmpty())
        }
    }

    @Test
    fun replacedPointThatFiredLateIsNotReported() {
        val armed = usePrefs("schedule_armed")
        prepareRegistration()
        val hourly = strategy.copy(startTimeMs = System.currentTimeMillis() - 7_200_000L)

        val expired = parkThenExpire(hourly, armed)
        alarms.markFired(hourly.id, expired)
        alarms.rescheduleAll(listOf(hourly))
        alarms.reconcile(listOf(hourly))
        assertTrue(alarms.drainMissed().isEmpty())
    }

    @Test
    fun disablingOrFailingToRescheduleClearsArmedSlot() {
        val armed = usePrefs("schedule_armed")
        prepareRegistration()
        armed.data[strategy.id] = 1L
        alarms.cancel(strategy.id)
        assertFalse(armed.data.containsKey(strategy.id))

        armed.data[strategy.id] = System.currentTimeMillis() + 3_600_000L
        every { alarms.canScheduleExact() } returns false
        assertFalse(alarms.scheduleNext(strategy))
        assertFalse(armed.data.containsKey(strategy.id))
        assertTrue(alarms.drainMissed().isEmpty())
    }

    @Test
    fun reconcileActionCoversAllStates() {
        val now = 1_000_000_000L
        val grace = ScheduleAlarmManager.MISSED_GRACE_MS

        // 从未挂载 -> 补挂
        assertEquals(
            ScheduleAlarmManager.ReconcileAction.REPAIR,
            ScheduleAlarmManager.reconcileAction(0L, 0L, now, hasPendingIntent = false, graceMs = grace),
        )
        // 超过宽限期未触发 -> 补挂
        assertEquals(
            ScheduleAlarmManager.ReconcileAction.REPAIR,
            ScheduleAlarmManager.reconcileAction(now - grace - 1, 0L, now, hasPendingIntent = true, graceMs = grace),
        )
        // 刚过点但在宽限期内（等待 ROM 延迟投递） -> 保持不动，严禁误杀
        assertEquals(
            ScheduleAlarmManager.ReconcileAction.KEEP,
            ScheduleAlarmManager.reconcileAction(now - 90_000L, 0L, now, hasPendingIntent = true, graceMs = grace),
        )
        assertEquals(
            ScheduleAlarmManager.ReconcileAction.KEEP,
            ScheduleAlarmManager.reconcileAction(now - grace, 0L, now, hasPendingIntent = false, graceMs = grace),
        )
        // 已 markFired 但未完成下次续排 -> 补挂
        assertEquals(
            ScheduleAlarmManager.ReconcileAction.REPAIR,
            ScheduleAlarmManager.reconcileAction(now - 30_000L, now - 30_000L, now, hasPendingIntent = false, graceMs = grace),
        )
        // 未来正常待触发且 PendingIntent 仍在 -> 不动
        assertEquals(
            ScheduleAlarmManager.ReconcileAction.KEEP,
            ScheduleAlarmManager.reconcileAction(now + 60_000L, 0L, now, hasPendingIntent = true, graceMs = grace),
        )
        // 未来触发点但 PendingIntent 被系统清空 -> 补挂
        assertEquals(
            ScheduleAlarmManager.ReconcileAction.REPAIR,
            ScheduleAlarmManager.reconcileAction(now + 60_000L, 0L, now, hasPendingIntent = false, graceMs = grace),
        )
    }

    @Test
    fun reconcileRepairsBrokenStrategies_andKeepsHealthyOrDelayedAlarms() {
        val prefs = mutableMapOf<String, FakeSharedPreferences>()
        every { context.getSharedPreferences(any(), any()) } answers {
            prefs.getOrPut(firstArg()) { FakeSharedPreferences() }
        }
        val armed = prefs.getOrPut("schedule_armed") { FakeSharedPreferences() }
        val fired = prefs.getOrPut("schedule_fired") { FakeSharedPreferences() }
        every { SystemClock.elapsedRealtime() } returns 30L * 86_400_000L
        prepareRegistration()

        val now = System.currentTimeMillis()
        val missed = strategy.copy(id = "missed", startTimeMs = now - 7_200_000L)
        val inGrace = strategy.copy(id = "in-grace", startTimeMs = now - 7_200_000L)
        val healthy = strategy.copy(id = "healthy", startTimeMs = now + 3_600_000L)
        val firedUnrearmed = strategy.copy(id = "fired-stuck", startTimeMs = now - 7_200_000L)
        val wipedPending = strategy.copy(id = "wiped-pi", startTimeMs = now + 3_600_000L)
        val disabledStale = strategy.copy(id = "disabled", enabled = false)

        // wiped-pi 模拟 PendingIntent.FLAG_NO_CREATE 返回 null
        every {
            PendingIntent.getBroadcast(any(), nextCode("wiped-pi"), any(), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
        } returns null

        armed.data["missed"] = now - 3_600_000L
        armed.data["in-grace"] = now - 90_000L
        armed.data["healthy"] = now + 3_600_000L
        armed.data["fired-stuck"] = now - 60_000L
        fired.data["fired-stuck"] = now - 60_000L
        armed.data["wiped-pi"] = now + 3_600_000L
        armed.data["disabled"] = now + 3_600_000L

        val jobSyncStates = mutableListOf<Boolean>()
        val target = spyk(ScheduleAlarmManager(context) { jobSyncStates += it })
        every { target.canScheduleExact() } returns true
        every { target.useAlarmClock } returns true

        val repaired = target.reconcile(listOf(missed, inGrace, healthy, firedUnrearmed, wipedPending, disabledStale))
        assertEquals(3, repaired)

        // 仅 missed 应入队漏触发（fired-stuck 已触发过、wiped-pi 尚未过点，均不误报 MISSED）
        assertEquals(listOf("missed"), target.drainMissed().map { it.strategyId })
        assertFalse(target.hasPendingMissed())

        // 宽限期与健康未来策略绝不能被 cancel 或重注册
        verify(exactly = 0) { platformAlarms.cancel(slotFor(nextCode("in-grace"))) }
        verify(exactly = 0) { platformAlarms.setAlarmClock(any(), slotFor(nextCode("in-grace"))) }
        verify(exactly = 0) { platformAlarms.cancel(slotFor(nextCode("healthy"))) }
        verify(exactly = 0) { platformAlarms.setAlarmClock(any(), slotFor(nextCode("healthy"))) }

        // 受损三条全部补挂，禁用残留被清理
        verify(exactly = 1) { platformAlarms.setAlarmClock(any(), slotFor(nextCode("missed"))) }
        verify(exactly = 1) { platformAlarms.setAlarmClock(any(), slotFor(nextCode("fired-stuck"))) }
        verify(exactly = 1) { platformAlarms.setAlarmClock(any(), slotFor(nextCode("wiped-pi"))) }
        verify(exactly = 1) { platformAlarms.cancel(slotFor(nextCode("disabled"))) }
        assertFalse(armed.data.containsKey("disabled"))

        // 仍有启用策略 -> 巡检 Job 保持开启；全禁用后再巡检 -> 关闭
        assertTrue(jobSyncStates.last())
        target.reconcile(listOf(disabledStale))
        assertFalse(jobSyncStates.last())
    }

    /** prefs 换成内存实现，返回 [name] 那份 */
    private fun usePrefs(name: String): FakeSharedPreferences {
        val prefs = mutableMapOf<String, FakeSharedPreferences>()
        every { context.getSharedPreferences(any(), any()) } answers {
            prefs.getOrPut(firstArg()) { FakeSharedPreferences() }
        }
        return prefs.getOrPut(name) { FakeSharedPreferences() }
    }

    private fun prepareRegistration(triggerTime: Long? = null) {
        every { alarms.canScheduleExact() } returns true
        every { alarms.useAlarmClock } returns true
        every { anyConstructed<Intent>().setClassName(any<Context>(), any()) } answers { self as Intent }
        every { anyConstructed<Intent>().setClass(any<Context>(), MainActivity::class.java) } answers { self as Intent }
        every { anyConstructed<Intent>().setFlags(any()) } answers { self as Intent }
        every { anyConstructed<Intent>().putExtra(any<String>(), any<String>()) } answers { self as Intent }
        every { anyConstructed<Intent>().putExtra(any<String>(), any<Long>()) } answers { self as Intent }
        every { anyConstructed<Intent>().putExtra(any<String>(), any<Int>()) } answers { self as Intent }
        every { PendingIntent.getBroadcast(any(), any(), any(), any()) } answers {
            slots.getOrPut(secondArg()) { mockk(relaxed = true) }
        }
        every { PendingIntent.getActivity(any(), any(), any(), any()) } returns mockk()
        if (triggerTime != null) {
            every {
                constructedWith<AlarmManager.AlarmClockInfo>(
                    EqMatcher(triggerTime),
                    OfTypeMatcher<PendingIntent>(PendingIntent::class),
                ).triggerTime
            } returns triggerTime
        }
    }

    private val slots = mutableMapOf<Int, PendingIntent>()

    private fun slotFor(requestCode: Int): PendingIntent =
        slots.getOrPut(requestCode) { mockk(relaxed = true) }

    private fun nextCode(id: String) = id.hashCode() and 0x7FFFFFFF
    private fun retryCode(id: String) = "$id#retry".hashCode() and 0x7FFFFFFF

    private fun mockFiredPrefs(fired: Map<String, Long>) {
        val prefs = mockk<SharedPreferences>(relaxed = true) {
            every { all } returns fired
        }
        every { context.getSharedPreferences(any(), any()) } returns prefs
    }

    private fun verifyAlarmClockAt(triggerTime: Long) {
        val info = slot<AlarmManager.AlarmClockInfo>()
        verify(exactly = 1) { platformAlarms.setAlarmClock(capture(info), any()) }
        assertEquals(triggerTime, info.captured.triggerTime)
    }
}
