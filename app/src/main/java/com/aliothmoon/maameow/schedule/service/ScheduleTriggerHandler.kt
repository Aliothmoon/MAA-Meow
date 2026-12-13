package com.aliothmoon.maameow.schedule.service

import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.domain.launch.LaunchPipeline
import com.aliothmoon.maameow.domain.service.RunTrigger
import com.aliothmoon.maameow.domain.service.RunTriggerSource
import com.aliothmoon.maameow.schedule.LaunchIntentMapper
import com.aliothmoon.maameow.schedule.data.ScheduleStrategyRepository
import com.aliothmoon.maameow.schedule.model.ExecutionResult
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import timber.log.Timber

/** 调度恢复先于启动，失败不拖断后续闹钟 */
class ScheduleTriggerHandler(
    private val repository: ScheduleStrategyRepository,
    private val alarmManager: ScheduleAlarmManager,
    private val launchPipeline: LaunchPipeline,
    private val triggerLogger: ScheduleTriggerLogger,
    private val appSettings: AppSettingsManager,
    private val readTimeoutMs: Long = DEFAULT_READ_TIMEOUT_MS,
) {
    companion object {
        const val DEFAULT_READ_TIMEOUT_MS = 5_000L
    }

    suspend fun handle(
        strategyId: String,
        scheduledTimeMs: Long,
        retryCount: Int = 0,
        triggerSource: RunTriggerSource = RunTriggerSource.ALARM,
    ) {
        val strategy = try {
            withTimeout(readTimeoutMs) { repository.getById(strategyId) }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is CancellationException && e !is TimeoutCancellationException) throw e
            val retryScheduled = alarmManager.scheduleRetry(strategyId, scheduledTimeMs, retryCount)
            Timber.w(
                e,
                "Schedule config unavailable: %s, attempt=%d, retry=%s",
                strategyId,
                retryCount,
                retryScheduled,
            )
            triggerLogger.writeClosed(
                strategyId = strategyId,
                strategyName = strategyId,
                scheduledTimeMs = scheduledTimeMs,
                result = ExecutionResult.FAILED_START,
                message = uiTextOf(R.string.schedule_log_data_unavailable),
                runMode = appSettings.runMode.value.name,
                triggerSource = triggerSource,
            )
            return
        }

        // 守护进程持有的计划可能早于策略删除或修改，已失效的触发点直接丢弃
        if (triggerSource.byDaemon &&
            (strategy == null || !strategy.enabled || !ScheduleAlarmManager.isTriggerTime(strategy, scheduledTimeMs))
        ) {
            Timber.w("Stale daemon trigger dropped: %s@%d", strategyId, scheduledTimeMs)
            return
        }

        if (strategy == null) {
            Timber.w("Schedule strategy missing: %s", strategyId)
            // 规则已删，连同在等的重试一起撤
            alarmManager.cancel(strategyId)
            triggerLogger.writeClosed(
                strategyId = strategyId,
                strategyName = strategyId,
                scheduledTimeMs = scheduledTimeMs,
                result = ExecutionResult.FAILED_VALIDATION,
                message = uiTextOf(R.string.schedule_log_strategy_missing),
                runMode = appSettings.runMode.value.name,
                triggerSource = triggerSource,
            )
            return
        }
        if (!strategy.enabled) {
            Timber.i("Skip disabled schedule: %s", strategyId)
            alarmManager.cancel(strategyId)
            return
        }

        alarmManager.markFired(strategy.id, scheduledTimeMs)
        // 本次启动挂起或进程被杀，也保留下次闹钟
        alarmManager.scheduleNext(strategy, scheduledTimeMs)
        // 顺带巡检其他启用策略，避免某条闹钟被系统吞掉后长期断链
        runCatching { repository.getAll() }
            .onSuccess { alarmManager.reconcile(it) }
            .onFailure { Timber.w(it, "Schedule peer reconcile skipped") }
        val request = LaunchIntentMapper.fromStrategy(
            strategy,
            scheduledTimeMs,
            trigger = RunTrigger(triggerSource, System.currentTimeMillis() - scheduledTimeMs),
        )
        launchPipeline.execute(request).join()
        Timber.i("Schedule pipeline finished: %s", request.requestId)
    }
}
