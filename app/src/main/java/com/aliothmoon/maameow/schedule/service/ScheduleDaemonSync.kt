package com.aliothmoon.maameow.schedule.service

import android.content.Context
import android.os.Process
import com.aliothmoon.maameow.BuildConfig
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.data.preferences.LabSettingsManager
import com.aliothmoon.maameow.domain.models.LabFeatures
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.root.ScheduleWakePlan
import com.aliothmoon.maameow.root.userIdOf
import com.aliothmoon.maameow.schedule.data.ScheduleStrategyRepository
import com.aliothmoon.maameow.schedule.model.ScheduleStrategy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 在实验室开关开启且提权服务已连接时，将近期触发计划（含刚过点尚未拉起的待补救项）同步给唤醒守护进程
 */
@OptIn(FlowPreview::class)
class ScheduleDaemonSync(
    private val context: Context,
    private val repository: ScheduleStrategyRepository,
    private val alarmManager: ScheduleAlarmManager,
    private val labSettings: LabSettingsManager,
) {
    companion object {
        private const val SYNC_DEBOUNCE_MS = 500L
        const val ENTRIES_PER_STRATEGY = 4
        const val HORIZON_MS = 8 * 24 * 60 * 60_000L
        const val MAX_ENTRIES = 64

        internal fun planEntries(
            strategies: List<ScheduleStrategy>,
            nowMs: Long,
            pending: (ScheduleStrategy) -> List<Long>,
            nextAfter: (ScheduleStrategy, Long) -> Long?,
        ): List<ScheduleWakePlan.Entry> {
            val horizon = nowMs + HORIZON_MS
            val entries = ArrayList<ScheduleWakePlan.Entry>()
            strategies.filter { it.enabled && ScheduleWakePlan.Entry.isValidId(it.id) }.forEach { strategy ->
                pending(strategy).forEach { entries += ScheduleWakePlan.Entry(strategy.id, it, strategy.silentStartWhenInUse) }
                var after = nowMs
                repeat(ENTRIES_PER_STRATEGY) {
                    val next = nextAfter(strategy, after)
                    if (next == null || next <= after || next > horizon) return@forEach
                    entries += ScheduleWakePlan.Entry(strategy.id, next, strategy.silentStartWhenInUse)
                    after = next
                }
            }
            return entries.sortedBy { it.scheduledTimeMs }.take(MAX_ENTRIES)
        }
    }

    private data class Input(
        val strategies: List<ScheduleStrategy>,
        val loaded: Boolean,
        val enabled: Boolean,
        val service: RemoteService?,
        val rescheduleCount: Int,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** null 表示未知，首次连上提权服务时即使开关关闭也发送一次空计划以清理残留守护进程 */
    private var daemonMayRun: Boolean? = null

    fun start() {
        scope.launch {
            labSettings.awaitLoaded()
            combine(
                repository.strategies.distinctUntilChangedBy { it.map(::scheduleKey) },
                repository.isLoaded,
                labSettings.enabledIds.map { LabFeatures.SCHEDULE_WAKE_DAEMON in it },
                RemoteServiceManager.state.map { (it as? RemoteServiceManager.ServiceState.Connected)?.service },
                alarmManager.rescheduleCount,
            ) { strategies, loaded, enabled, service, rescheduleCount ->
                Input(strategies, loaded, enabled, service, rescheduleCount)
            }
                .distinctUntilChanged()
                .debounce(SYNC_DEBOUNCE_MS)
                .collect { sync(it) }
        }
    }

    private fun sync(input: Input) {
        ScheduleDaemonEntry.setEnabled(context, input.enabled)
        val service = input.service ?: return
        if (!input.loaded) return
        val now = System.currentTimeMillis()
        val entries = if (input.enabled) {
            planEntries(
                input.strategies,
                now,
                pending = { alarmManager.pendingTriggers(it.id, now - ScheduleWakePlan.MAX_CATCHUP_MS, now) },
                nextAfter = { strategy, after ->
                    alarmManager.computeNextTrigger(strategy, after)?.toInstant()?.toEpochMilli()
                },
            )
        } else {
            emptyList()
        }
        // 已确认守护进程停止后不再重复发送空计划
        if (entries.isEmpty() && daemonMayRun == false) return
        runCatching { service.syncScheduleDaemon(buildPlan(entries).serialize()) }
            .onSuccess { ok ->
                if (ok) {
                    daemonMayRun = entries.isNotEmpty()
                    ScheduleDaemonEntry.markPlanSynced(context, entries.isNotEmpty())
                } else {
                    Timber.w("Schedule daemon sync rejected")
                }
            }
            .onFailure { Timber.w(it, "Sync schedule daemon failed") }
    }

    /** 仅提取排期相关字段，忽略执行结果回写避免重复同步 */
    private fun scheduleKey(s: ScheduleStrategy) = listOf(
        s.id, s.enabled, s.scheduleType, s.daysOfWeek, s.executionTimes,
        s.startTimeMs, s.intervalMinutes, s.silentStartWhenInUse,
    )

    private fun buildPlan(entries: List<ScheduleWakePlan.Entry>): ScheduleWakePlan = ScheduleWakePlan(
        BuildConfig.VERSION_CODE.toLong(),
        userIdOf(Process.myUid()),
        context.applicationInfo.sourceDir,
        entries,
    )
}
