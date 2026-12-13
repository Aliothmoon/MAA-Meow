package com.aliothmoon.maameow.schedule.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.domain.service.RunTriggerSource
import com.aliothmoon.maameow.schedule.data.ScheduleStrategyRepository
import com.aliothmoon.maameow.schedule.model.ExecutionResult
import com.aliothmoon.maameow.schedule.service.ScheduleAlarmManager
import com.aliothmoon.maameow.schedule.service.ScheduleFailureReporter
import com.aliothmoon.maameow.schedule.service.ScheduleTriggerClaim
import com.aliothmoon.maameow.schedule.service.ScheduleWakeLock
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.koin.core.context.GlobalContext
import timber.log.Timber
import kotlin.time.Duration.Companion.milliseconds

class ScheduleReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ScheduleAlarmManager.ACTION_SCHEDULE_TRIGGER) return

        val strategyId = intent.getStringExtra(ScheduleAlarmManager.EXTRA_STRATEGY_ID) ?: return
        val scheduledTime = intent.getLongExtra(ScheduleAlarmManager.EXTRA_SCHEDULED_TIME, 0L)
        val retryCount = intent.getIntExtra(ScheduleAlarmManager.EXTRA_RETRY_COUNT, 0)

        val delayMs = if (scheduledTime > 0L) System.currentTimeMillis() - scheduledTime else 0L
        Timber.i(
            "Schedule alarm triggered: %s, delay=+%dms, retry=%d",
            strategyId,
            delayMs,
            retryCount,
        )
        // 抢在启动时的重排之前落盘，否则晚到的投递会被当成漏触发
        val claimed = ScheduleTriggerClaim.claim(context, strategyId, scheduledTime)
        // 重试属于当前通道的后续流程，不参与首次触发去重
        if (!claimed && retryCount == 0) {
            Timber.i(
                "Schedule alarm arrived after %s started it: %s@%d",
                ScheduleTriggerClaim.startedBy(context, strategyId, scheduledTime)?.value,
                strategyId,
                scheduledTime,
            )
            return
        }

        // onStartCommand 与 onReceive 同在主线程，返回前 Service 拿不到自己的锁
        val handoffWakeLock = ScheduleWakeLock.acquire(context, ScheduleTriggerClaim.HANDOFF_WAKE_LOCK_MS)
        try {
            ScheduleTriggerClaim.startService(context, strategyId, scheduledTime, retryCount, RunTriggerSource.ALARM)
        } catch (e: Exception) {
            // 服务未启动也要续排，包含系统拒绝启动与权限异常
            Timber.e(
                e,
                "startForegroundService failed for strategy %s, rescheduling next alarm",
                strategyId
            )
            val pendingResult = goAsync()
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    val koin = GlobalContext.get()
                    val repository: ScheduleStrategyRepository = koin.get()
                    val alarmManager: ScheduleAlarmManager = koin.get()
                    val failureReporter: ScheduleFailureReporter = koin.get()
                    val strategy = try {
                        withTimeout(5_000L.milliseconds) { repository.getById(strategyId) }
                    } catch (restoreError: Exception) {
                        Timber.w(restoreError, "Schedule fallback failed: %s", strategyId)
                        alarmManager.scheduleRetry(strategyId, scheduledTime, retryCount)
                        return@launch
                    }
                    if (strategy != null && strategy.enabled) {
                        // 先续排，结果写盘失败也不丢闹钟
                        alarmManager.scheduleNext(strategy, scheduledTime)
                        failureReporter.report(
                            strategyId = strategyId,
                            strategyName = strategy.name.ifEmpty { strategyId },
                            scheduledTimeMs = scheduledTime,
                            result = ExecutionResult.FAILED_UI_LAUNCH,
                            message = uiTextOf(
                                R.string.schedule_log_service_start_failed,
                                e.message ?: e.javaClass.simpleName,
                            ),
                            triggerSource = RunTriggerSource.ALARM,
                        )
                    }
                } catch (restoreError: Exception) {
                    Timber.e(restoreError, "Cannot restore schedule: %s", strategyId)
                } finally {
                    ScheduleWakeLock.release(handoffWakeLock)
                    pendingResult.finish()
                }
            }
        }
    }
}
