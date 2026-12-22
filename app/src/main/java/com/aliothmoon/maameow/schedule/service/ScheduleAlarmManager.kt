package com.aliothmoon.maameow.schedule.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import androidx.core.content.edit
import com.aliothmoon.maameow.BuildConfig
import com.aliothmoon.maameow.root.ScheduleWakePlan
import com.aliothmoon.maameow.schedule.model.ScheduleStrategy
import com.aliothmoon.maameow.schedule.model.ScheduleType
import com.aliothmoon.maameow.schedule.receiver.BootReceiver
import com.aliothmoon.maameow.schedule.receiver.ScheduleReceiver
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class ScheduleAlarmManager internal constructor(
    private val context: Context,
    private val onReconcileJobSync: (Boolean) -> Unit,
) {
    constructor(context: Context) : this(
        context = context,
        onReconcileJobSync = { enabled -> ScheduleReconcileJobService.sync(context, enabled) },
    )

    companion object {
        val ACTION_SCHEDULE_TRIGGER = "${BuildConfig.APPLICATION_ID}.SCHEDULE_TRIGGER"
        val ACTION_SCHEDULE_RESYNC = "${BuildConfig.APPLICATION_ID}.SCHEDULE_RESYNC"
        const val EXTRA_STRATEGY_ID = "strategy_id"
        const val EXTRA_SCHEDULED_TIME = "scheduled_time"
        const val EXTRA_RETRY_COUNT = "retry_count"

        /** 配置持续不可读（如文件损坏）时不能无限拉起 FGS */
        const val MAX_RETRY_COUNT = 3
        private const val RETRY_DELAY_MS = 60_000L

        /** 重试用尽后只做轻量重排，不拉 FGS */
        const val RESYNC_DELAY_MS = 30 * 60_000L
        private const val RESYNC_REQUEST_CODE = 0x5C4E

        /** 固定时间策略认上次触发点的回拨窗口 */
        const val FIXED_RESUME_WINDOW_MS = 24 * 60 * 60_000L

        private const val FIRED_PREFS = "schedule_fired"

        /** 不能并入 FIRED_PREFS：重排会清掉非策略 id 的键 */
        private const val ALARM_PREFS = "schedule_alarm"
        private const val KEY_USE_ALARM_CLOCK = "use_alarm_clock"

        /** 已挂上的下次触发点，策略 id → scheduledTimeMs */
        private const val ARMED_PREFS = "schedule_armed"

        /** 重排时换下、已记漏触发的旧触发点，只留给守护进程补触发 */
        private const val REPLACED_SUFFIX = "#replaced"

        /** 重排时换下、还在宽限期内的旧触发点，过了宽限仍没触发才记漏触发 */
        private const val PARKED_SUFFIX = "#parked"

        /** 漏掉的触发点，"id@scheduledTimeMs" → 是否重启过 */
        private const val MISSED_PREFS = "schedule_missed"
        private const val MISSED_SEP = '@'

        /** 盖过重试（3 × 60 秒）和冷启动的投递延迟 */
        const val MISSED_GRACE_MS = 10 * 60_000L

        /** 守护进程补触发得更晚，等它的窗口过完再判漏 */
        fun missedGraceMs(daemonEnabled: Boolean): Long =
            if (daemonEnabled) ScheduleWakePlan.MAX_CATCHUP_MS else MISSED_GRACE_MS

        fun isMissed(armedMs: Long, firedMs: Long, nowMs: Long, graceMs: Long): Boolean =
            armedMs > 0L && armedMs + graceMs < nowMs && firedMs < armedMs

        /** 记下本次触发的时段，重排时据此防止时钟回拨导致重复执行；认领时也走这里，不依赖 Koin */
        fun markFired(context: Context, strategyId: String, scheduledTimeMs: Long) {
            if (scheduledTimeMs <= 0L) return
            // 先结算，写入后就分不清旧触发点跑没跑过
            settleParked(context, strategyId, System.currentTimeMillis(), ScheduleWakePlan.MAX_CATCHUP_MS, scheduledTimeMs)
            context.getSharedPreferences(FIRED_PREFS, Context.MODE_PRIVATE)
                .edit(commit = true) { putLong(strategyId, scheduledTimeMs) }
        }

        /** 宽限已过的换下触发点出结论；[firingMs] 为正在触发的时刻 */
        @Synchronized
        private fun settleParked(
            context: Context,
            strategyId: String,
            nowMs: Long,
            graceMs: Long,
            firingMs: Long = 0L,
        ) {
            val armedPrefs = context.getSharedPreferences(ARMED_PREFS, Context.MODE_PRIVATE)
            val parked = armedPrefs.getLong(strategyId + PARKED_SUFFIX, 0L)
            if (parked <= 0L || parked + graceMs >= nowMs) return
            val fired = context.getSharedPreferences(FIRED_PREFS, Context.MODE_PRIVATE).getLong(strategyId, 0L)
            val missed = parked != firingMs && isMissed(parked, fired, nowMs, graceMs)
            armedPrefs.edit {
                remove(strategyId + PARKED_SUFFIX)
                if (missed) putLong(strategyId + REPLACED_SUFFIX, parked)
            }
            if (missed) recordMissed(context, strategyId, parked, nowMs)
        }

        private fun recordMissed(context: Context, strategyId: String, scheduledTimeMs: Long, nowMs: Long) {
            val rebooted = nowMs - SystemClock.elapsedRealtime() > scheduledTimeMs
            Timber.w("策略 [%s] 漏触发: %d, 期间重启=%s", strategyId, scheduledTimeMs, rebooted)
            context.getSharedPreferences(MISSED_PREFS, Context.MODE_PRIVATE)
                .edit { putBoolean("$strategyId$MISSED_SEP$scheduledTimeMs", rebooted) }
        }

        internal fun reconcileAction(
            armedMs: Long,
            firedMs: Long,
            nowMs: Long,
            hasPendingIntent: Boolean,
            graceMs: Long,
        ): ReconcileAction = when {
            armedMs <= 0L -> ReconcileAction.REPAIR
            isMissed(armedMs, firedMs, nowMs, graceMs) -> ReconcileAction.REPAIR
            armedMs <= nowMs && firedMs >= armedMs -> ReconcileAction.REPAIR
            armedMs > nowMs && !hasPendingIntent -> ReconcileAction.REPAIR
            else -> ReconcileAction.KEEP
        }

        /**
         * 重排起点：上次触发点仍在「未来」说明时钟往回拨过，从它之后排，免得同一时段再跑一遍
         * 回拨超过一个周期（固定时间按 24 小时）视为时钟纠错，回到按当前时间算
         */
        fun resumeAfter(strategy: ScheduleStrategy, lastFiredMs: Long?, nowMs: Long): Long {
            if (lastFiredMs == null || lastFiredMs <= nowMs) return 0L
            val window = when (strategy.scheduleType) {
                ScheduleType.FIXED_TIME -> FIXED_RESUME_WINDOW_MS
                ScheduleType.INTERVAL -> (strategy.intervalMinutes ?: 0) * 60_000L
            }
            return if (lastFiredMs - nowMs <= window) lastFiredMs else 0L
        }

        /** 校验该时刻是否仍匹配当前策略排期（过滤守护进程持有的过期旧计划） */
        fun isTriggerTime(strategy: ScheduleStrategy, timeMs: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean =
            when (strategy.scheduleType) {
                // 按与注册闹钟一致的时区换算成绝对时刻比较，避免夏令时跳变顺延后本地时间对不上
                ScheduleType.FIXED_TIME -> {
                    val date = Instant.ofEpochMilli(timeMs).atZone(zone).toLocalDate()
                    date.dayOfWeek in strategy.daysOfWeek && strategy.executionTimes.any {
                        ZonedDateTime.of(date, it, zone).toInstant().toEpochMilli() == timeMs
                    }
                }

                ScheduleType.INTERVAL -> {
                    val start = strategy.startTimeMs
                    val intervalMs = (strategy.intervalMinutes ?: 0) * 60_000L
                    start != null && intervalMs > 0L && timeMs >= start && (timeMs - start) % intervalMs == 0L
                }
            }
    }

    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    /** 本次开机还没推过计划时守护进程不在，不能按它的窗口等 */
    private fun missedGraceMs(): Long = missedGraceMs(
        ScheduleDaemonEntry.isEnabled(context) && ScheduleDaemonEntry.planSyncedThisBoot(context) != false
    )

    private val showIntent: PendingIntent by lazy { mainActivityPendingIntent(context) }

    private val firedPrefs: SharedPreferences by lazy {
        context.getSharedPreferences(FIRED_PREFS, Context.MODE_PRIVATE)
    }

    private val alarmPrefs: SharedPreferences by lazy {
        context.getSharedPreferences(ALARM_PREFS, Context.MODE_PRIVATE)
    }

    private val armedPrefs: SharedPreferences by lazy {
        context.getSharedPreferences(ARMED_PREFS, Context.MODE_PRIVATE)
    }

    private val missedPrefs: SharedPreferences by lazy {
        context.getSharedPreferences(MISSED_PREFS, Context.MODE_PRIVATE)
    }

    private val _missedQueued = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** 漏触发入队即发，由应用进程取走上报 */
    val missedQueued: SharedFlow<Unit> = _missedQueued.asSharedFlow()

    private val _rescheduleCount = MutableStateFlow(0)

    /** 全量重排与巡检计数，供守护进程在时区变更或重启重排后同步更新计划 */
    val rescheduleCount: StateFlow<Int> = _rescheduleCount.asStateFlow()

    /** [rebooted]：触发点之后设备重启过，可能到点时就是关机的 */
    data class MissedTrigger(val strategyId: String, val scheduledTimeMs: Long, val rebooted: Boolean)

    /** 增量巡检单条启用策略的结论 */
    internal enum class ReconcileAction {
        /** 未来正常待触发，或刚过点仍在宽限期内等待延迟投递，不动 */
        KEEP,

        /** 未挂载、确认漏触发、已触发未续排或 PendingIntent 丢失，需补挂 */
        REPAIR,
    }

    /** 不放 DataStore：开机重排时它可能还没读完 */
    var useAlarmClock: Boolean
        get() = alarmPrefs.getBoolean(KEY_USE_ALARM_CLOCK, true)
        set(value) = alarmPrefs.edit { putBoolean(KEY_USE_ALARM_CLOCK, value) }

    /**
     * 按设定时间注册下一个闹钟，后台倒计时在触发后开始
     */
    fun scheduleNext(strategy: ScheduleStrategy, afterEpochMs: Long = 0L): Boolean {
        if (!strategy.enabled) {
            Timber.d("策略 [%s] 已禁用，跳过注册闹钟", strategy.id)
            return false
        }

        val nextTrigger = computeNextTrigger(strategy, afterEpochMs)
        if (nextTrigger == null) {
            Timber.d("策略 [%s] 未找到下一个触发时间，跳过注册闹钟", strategy.id)
            arm(strategy.id, 0L)
            return false
        }

        val scheduledTimeMs = nextTrigger.toInstant().toEpochMilli()
        // 没排成也要撤掉旧触发点，否则过期后会被误报成漏触发
        if (!register(strategy.id, scheduledTimeMs, scheduledTimeMs)) {
            arm(strategy.id, 0L)
            return false
        }
        arm(strategy.id, scheduledTimeMs)
        onReconcileJobSync(true)

        Timber.i(
            "已为策略 [%s] 注册闹钟，触发时间: %s",
            strategy.id,
            nextTrigger,
        )
        return true
    }

    /**
     * 配置暂不可读时保留本次触发，稍后重试；[retryCount] 为已重试次数
     * 重试与下次触发各占一个槽，重排不会冲掉在等的重试；用尽后转为定期重排，定时链不断
     */
    fun scheduleRetry(strategyId: String, scheduledTimeMs: Long, retryCount: Int = 0): Boolean {
        if (retryCount >= MAX_RETRY_COUNT) {
            Timber.w("策略 [%s] 已重试 %d 次，放弃本次触发，改为稍后重排", strategyId, retryCount)
            scheduleResync()
            return false
        }
        return register(
            strategyId,
            scheduledTimeMs,
            System.currentTimeMillis() + RETRY_DELAY_MS,
            retryCount = retryCount + 1,
        )
    }

    /** 稍后从持久化配置整批重排，由 BootReceiver 处理 */
    fun scheduleResync(): Boolean {
        if (!canScheduleExact()) {
            Timber.w("重排闹钟未注册：缺少精确闹钟权限")
            return false
        }
        return try {
            setExact(System.currentTimeMillis() + RESYNC_DELAY_MS, buildResyncPendingIntent())
            Timber.i("已注册 %d 分钟后重排闹钟", RESYNC_DELAY_MS / 60_000L)
            true
        } catch (e: SecurityException) {
            Timber.w(e, "重排闹钟注册失败：精确闹钟权限已撤销")
            false
        }
    }

    fun markFired(strategyId: String, scheduledTimeMs: Long) = markFired(context, strategyId, scheduledTimeMs)

    /** 返回 (fromMs, toMs] 内已注册或已认领但尚未启动服务的触发时刻，供守护进程重推计划时保留待补救项 */
    fun pendingTriggers(strategyId: String, fromMs: Long, toMs: Long): List<Long> =
        listOf(
            armedPrefs.getLong(strategyId, 0L),
            armedPrefs.getLong(strategyId + REPLACED_SUFFIX, 0L),
            armedPrefs.getLong(strategyId + PARKED_SUFFIX, 0L),
            firedPrefs.getLong(strategyId, 0L),
        )
            .filter { it in (fromMs + 1)..toMs && ScheduleTriggerClaim.startedBy(context, strategyId, it) == null }
            .distinct()

    /** 换上新触发点前，旧的过期没触发就记进漏触发队列；[scheduledTimeMs] 为 0 即撤掉 */
    @Synchronized
    private fun arm(strategyId: String, scheduledTimeMs: Long) {
        val armed = armedPrefs.getLong(strategyId, 0L)
        val fired = firedPrefs.getLong(strategyId, 0L)
        val now = System.currentTimeMillis()
        val grace = missedGraceMs()
        settleParked(context, strategyId, now, grace)
        val missed = isMissed(armed, fired, now, grace)
        if (missed) recordMissed(context, strategyId, armed, now)
        if (hasPendingMissed()) _missedQueued.tryEmit(Unit)
        armedPrefs.edit {
            // 冷启动重排覆盖刚过点但尚未触发的旧时刻时暂存下来，供守护进程补触发
            if (armed in 1..now && fired < armed) {
                putLong(strategyId + if (missed) REPLACED_SUFFIX else PARKED_SUFFIX, armed)
            }
            if (scheduledTimeMs > 0L) putLong(strategyId, scheduledTimeMs) else remove(strategyId)
        }
    }

    /** 是否有尚未取走上报的漏触发记录 */
    @Synchronized
    fun hasPendingMissed(): Boolean = missedPrefs.all.isNotEmpty()

    /** 同步定期巡检 Job 的启停状态 */
    fun syncReconcileJob(hasEnabledStrategies: Boolean) {
        onReconcileJobSync(hasEnabledStrategies)
    }

    /** 取走漏触发队列；同一触发点后来投递到了的（晚于重排）在此剔除 */
    @Synchronized
    fun drainMissed(): List<MissedTrigger> {
        val entries = missedPrefs.all
        if (entries.isEmpty()) return emptyList()
        missedPrefs.edit { clear() }
        return entries.mapNotNull { (key, value) ->
            val id = key.substringBeforeLast(MISSED_SEP)
            val time = key.substringAfterLast(MISSED_SEP).toLongOrNull() ?: return@mapNotNull null
            val fired = firedPrefs.getLong(id, 0L)
            if (fired == time) return@mapNotNull null
            MissedTrigger(id, time, value as? Boolean ?: false)
        }.sortedBy { it.scheduledTimeMs }
    }

    private fun register(
        strategyId: String,
        scheduledTimeMs: Long,
        triggerMs: Long,
        retryCount: Int = 0,
    ): Boolean {
        // setAlarmClock 也要精确闹钟权限，等待授权后统一恢复
        if (!canScheduleExact()) {
            Timber.w("策略 [%s] 未注册：缺少精确闹钟权限", strategyId)
            return false
        }
        return try {
            setExact(triggerMs, buildPendingIntent(strategyId, scheduledTimeMs, retryCount))
            true
        } catch (e: SecurityException) {
            // 系统可能在检查与注册之间撤销权限
            Timber.w(e, "策略 [%s] 注册失败：精确闹钟权限已撤销", strategyId)
            false
        }
    }

    private fun setExact(triggerMs: Long, operation: PendingIntent) {
        if (useAlarmClock) {
            // 强制脱 Doze 准时投递，代价是状态栏常驻闹钟图标
            alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerMs, showIntent), operation)
        } else {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, operation)
        }
    }

    /**
     * 取消策略的闹钟；[keepRetry] 为 true 时只撤下次触发
     * 编辑保存只换下次触发，在等的重试照常补跑
     */
    fun cancel(strategyId: String, keepRetry: Boolean = false) {
        cancelSlot(buildPendingIntent(strategyId, 0L))
        if (!keepRetry) {
            cancelSlot(buildPendingIntent(strategyId, 0L, retryCount = 1))
            // 禁用或删除后清除已挂记录，不再记漏触发或补触发
            armedPrefs.edit {
                remove(strategyId)
                remove(strategyId + REPLACED_SUFFIX)
                remove(strategyId + PARKED_SUFFIX)
            }
        }
        Timber.i("已取消策略 [%s] 的闹钟，保留重试=%s", strategyId, keepRetry)
    }

    private fun cancelSlot(pendingIntent: PendingIntent) {
        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()
    }

    /** API 31 起注册精确闹钟前须检查授权 */
    fun canScheduleExact(): Boolean {
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                alarmManager.canScheduleExactAlarms()
        return ExactAlarmSettings.isAllowed(Build.VERSION.SDK_INT, granted)
    }

    /** 31 以下没有那个系统开关页，入口要藏掉，否则点了什么也不会发生 */
    fun hasExactAlarmToggle(): Boolean = ExactAlarmSettings.hasToggle(Build.VERSION.SDK_INT)

    /**
     * 先撤后立：禁用的连重试一起撤，启用的只换下次触发，在等的重试保留
     * 起点见 [resumeAfter]
     */
    @Synchronized
    fun rescheduleAll(strategies: List<ScheduleStrategy>) {
        val now = System.currentTimeMillis()
        val fired = firedPrefs.all
        strategies.forEach { strategy ->
            if (!strategy.enabled) {
                cancel(strategy.id)
                return@forEach
            }
            cancel(strategy.id, keepRetry = true)
            scheduleNext(strategy, resumeAfter(strategy, fired[strategy.id] as? Long, now))
        }
        cancelSlot(buildResyncPendingIntent())

        pruneStalePrefs(strategies, fired.keys, armedPrefs.all.keys)
        onReconcileJobSync(strategies.any { it.enabled })
        _rescheduleCount.update { it + 1 }
    }

    /**
     * 无害增量自愈巡检：只修未挂载、过期未触发、已触发未续排或 PendingIntent 丢失的启用策略
     * 正常待触发与宽限期内的延迟闹钟保持不动，避免误杀在途触发
     */
    @Synchronized
    fun reconcile(strategies: List<ScheduleStrategy>): Int {
        val now = System.currentTimeMillis()
        val fired = firedPrefs.all
        val armed = armedPrefs.all
        val grace = missedGraceMs()
        var repaired = 0

        strategies.forEach { strategy ->
            if (!strategy.enabled) {
                if (armed.containsKey(strategy.id)) {
                    cancel(strategy.id)
                }
                return@forEach
            }
            settleParked(context, strategy.id, now, grace)
            val armedMs = armed[strategy.id] as? Long ?: 0L
            val firedMs = fired[strategy.id] as? Long ?: 0L
            val hasPending = armedMs > now && hasPendingTrigger(strategy.id)
            if (reconcileAction(armedMs, firedMs, now, hasPending, grace) == ReconcileAction.REPAIR) {
                Timber.i(
                    "定时巡检补排策略 [%s] (armed=%d, fired=%d, now=%d, hasPending=%s)",
                    strategy.id,
                    armedMs,
                    firedMs,
                    now,
                    hasPending,
                )
                cancel(strategy.id, keepRetry = true)
                if (scheduleNext(strategy, resumeAfter(strategy, fired[strategy.id] as? Long, now))) {
                    repaired++
                }
            }
        }

        if (hasPendingMissed()) _missedQueued.tryEmit(Unit)
        pruneStalePrefs(strategies, fired.keys, armed.keys)
        onReconcileJobSync(strategies.any { it.enabled })
        _rescheduleCount.update { it + 1 }
        return repaired
    }

    private fun pruneStalePrefs(
        strategies: List<ScheduleStrategy>,
        firedKeys: Set<String>,
        armedKeys: Set<String>,
    ) {
        val ids = strategies.mapTo(HashSet()) { it.id }
        val stale = firedKeys.filterNot { it in ids }
        if (stale.isNotEmpty()) firedPrefs.edit { stale.forEach(::remove) }
        val staleArmed = armedKeys.filterNot { it.removeSuffix(REPLACED_SUFFIX).removeSuffix(PARKED_SUFFIX) in ids }
        if (staleArmed.isNotEmpty()) armedPrefs.edit { staleArmed.forEach(::remove) }
        ScheduleTriggerClaim.prune(context, ids)
    }

    private fun hasPendingTrigger(strategyId: String): Boolean {
        val intent = Intent(ACTION_SCHEDULE_TRIGGER).apply {
            setClassName(context, ScheduleReceiver::class.java.name)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode(strategyId, retry = false),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) != null
    }

    fun computeNextTrigger(strategy: ScheduleStrategy, afterEpochMs: Long = 0L): ZonedDateTime? {
        return when (strategy.scheduleType) {
            ScheduleType.FIXED_TIME -> computeNextFixedTime(strategy, afterEpochMs)
            ScheduleType.INTERVAL -> computeNextInterval(strategy, afterEpochMs)
        }
    }

    /**
     * 扫描未来 7 天，匹配 dayOfWeek + executionTimes。
     */
    private fun computeNextFixedTime(
        strategy: ScheduleStrategy,
        afterEpochMs: Long
    ): ZonedDateTime? {
        if (strategy.daysOfWeek.isEmpty() || strategy.executionTimes.isEmpty()) {
            return null
        }

        val now = ZonedDateTime.now(ZoneId.systemDefault())
        val baseline = if (afterEpochMs > 0L) {
            val afterTime = Instant.ofEpochMilli(afterEpochMs).atZone(ZoneId.systemDefault())
            maxOf(now, afterTime)
        } else {
            now
        }

        for (dayOffset in 0..7) {
            val candidate = baseline.toLocalDate().plusDays(dayOffset.toLong())
            if (candidate.dayOfWeek !in strategy.daysOfWeek) continue

            for (time in strategy.executionTimes) {
                val trigger = ZonedDateTime.of(candidate, time, ZoneId.systemDefault())
                if (trigger.isAfter(baseline)) {
                    return trigger
                }
            }
        }

        return null
    }

    /**
     * 从 startTimeMs 起，每隔 intervalMinutes 触发一次。
     * 计算公式: next = startTime + ceil((baseline - startTime) / interval) * interval
     */
    private fun computeNextInterval(
        strategy: ScheduleStrategy,
        afterEpochMs: Long
    ): ZonedDateTime? {
        val startMs = strategy.startTimeMs ?: return null
        val intervalMs = (strategy.intervalMinutes ?: return null) * 60_000L
        if (intervalMs <= 0) return null

        val now = System.currentTimeMillis()
        val baseline = maxOf(now, afterEpochMs)

        val nextMs = if (startMs > baseline) {
            startMs
        } else {
            val elapsed = baseline - startMs
            val n = elapsed / intervalMs + 1
            startMs + n * intervalMs
        }

        return Instant.ofEpochMilli(nextMs).atZone(ZoneId.systemDefault())
    }

    /** 下次触发与重试按 requestCode 分槽，[retryCount] > 0 即重试槽 */
    private fun buildPendingIntent(
        strategyId: String,
        scheduledTimeMs: Long,
        retryCount: Int = 0,
    ): PendingIntent {
        val intent = Intent(ACTION_SCHEDULE_TRIGGER).apply {
            setClassName(context, ScheduleReceiver::class.java.name)
            putExtra(EXTRA_STRATEGY_ID, strategyId)
            putExtra(EXTRA_SCHEDULED_TIME, scheduledTimeMs)
            putExtra(EXTRA_RETRY_COUNT, retryCount)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode(strategyId, retry = retryCount > 0),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildResyncPendingIntent(): PendingIntent {
        val intent = Intent(ACTION_SCHEDULE_RESYNC).apply {
            setClassName(context, BootReceiver::class.java.name)
        }
        return PendingIntent.getBroadcast(
            context,
            RESYNC_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** 下次触发沿用旧 requestCode，升级前挂好的闹钟仍能被撤 */
    private fun requestCode(strategyId: String, retry: Boolean): Int =
        (if (retry) "$strategyId#retry" else strategyId).hashCode() and 0x7FFFFFFF
}
