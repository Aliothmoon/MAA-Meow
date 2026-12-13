package com.aliothmoon.maameow.schedule.service

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.aliothmoon.maameow.domain.service.RunTriggerSource
import timber.log.Timber

/**
 * 原生闹钟与唤醒守护进程的跨通道去重（可能在 Application.onCreate 前调用，不依赖 Koin）。
 * claim 仅记录 fired，前台服务启动成功后才记录 started，以便单路启动失败时另一路仍可补救；
 * 仅精确匹配同一触发时刻，避免系统时钟回拨后误拦后续触发。
 */
internal object ScheduleTriggerClaim {
    private const val STARTED_PREFS = "schedule_started"
    private const val SOURCE_SUFFIX = "#src"

    /** 启动服务前的接力唤醒锁超时（Service 在 onStartCommand 中接手自己的锁，成功路径靠超时自动释放） */
    const val HANDOFF_WAKE_LOCK_MS = 10_000L

    @Synchronized
    fun claim(context: Context, strategyId: String, scheduledTimeMs: Long): Boolean {
        if (scheduledTimeMs <= 0L) return true
        return try {
            if (started(context).getLong(strategyId, 0L) == scheduledTimeMs) return false
            ScheduleAlarmManager.markFired(context, strategyId, scheduledTimeMs)
            true
        } catch (e: Exception) {
            Timber.w(e, "Schedule claim failed: %s", strategyId)
            true
        }
    }

    fun startService(
        context: Context,
        strategyId: String,
        scheduledTimeMs: Long,
        retryCount: Int,
        source: RunTriggerSource,
    ) {
        ContextCompat.startForegroundService(
            context,
            ScheduleExecutionService.triggerIntent(context, strategyId, scheduledTimeMs, retryCount, source),
        )
        runCatching { markStarted(context, strategyId, scheduledTimeMs, source) }
            .onFailure { Timber.w(it, "Schedule markStarted failed: %s", strategyId) }
    }

    @Synchronized
    fun markStarted(context: Context, strategyId: String, scheduledTimeMs: Long, source: RunTriggerSource) {
        if (scheduledTimeMs <= 0L) return
        started(context).edit(commit = true) {
            putLong(strategyId, scheduledTimeMs)
            putString(strategyId + SOURCE_SUFFIX, source.value)
        }
    }

    @Synchronized
    fun startedBy(context: Context, strategyId: String, scheduledTimeMs: Long): RunTriggerSource? {
        val prefs = started(context)
        if (prefs.getLong(strategyId, 0L) != scheduledTimeMs) return null
        return RunTriggerSource.of(prefs.getString(strategyId + SOURCE_SUFFIX, null))
    }

    @Synchronized
    fun prune(context: Context, keepIds: Set<String>) {
        val prefs = started(context)
        val stale = prefs.all.keys.filterNot { it.removeSuffix(SOURCE_SUFFIX) in keepIds }
        if (stale.isNotEmpty()) prefs.edit(commit = true) { stale.forEach(::remove) }
    }

    private fun started(context: Context): SharedPreferences =
        context.getSharedPreferences(STARTED_PREFS, Context.MODE_PRIVATE)
}
