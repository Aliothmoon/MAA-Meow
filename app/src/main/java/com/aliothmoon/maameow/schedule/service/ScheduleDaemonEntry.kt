package com.aliothmoon.maameow.schedule.service

import android.content.Context
import android.os.Bundle
import android.provider.Settings
import androidx.core.content.edit
import com.aliothmoon.maameow.domain.service.RunTriggerSource
import com.aliothmoon.maameow.root.ScheduleWakeDaemon
import timber.log.Timber

/**
 * 唤醒守护进程的 Provider 调用入口（运行在 Binder 线程，冷启动时可能早于 Application.onCreate，不依赖 Koin 与 DataStore）
 */
internal object ScheduleDaemonEntry {
    private const val PREFS = "schedule_daemon"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PLAN_BOOT = "plan_boot"
    private const val NO_BOOT = -1

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ENABLED, false) != enabled) {
            prefs.edit(commit = true) { putBoolean(KEY_ENABLED, enabled) }
        }
    }

    /** 守护进程活不过重启，记下推送时的开机次数 */
    fun markPlanSynced(context: Context, hasEntries: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit(commit = true) { putInt(KEY_PLAN_BOOT, if (hasEntries) bootCount(context) else NO_BOOT) }
    }

    /** 本次开机推送过非空计划，不保证守护进程还活着 */
    fun planSyncedThisBoot(context: Context): Boolean? {
        val boot = bootCount(context).takeIf { it != NO_BOOT } ?: return null
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_PLAN_BOOT, NO_BOOT) == boot
    }

    private fun bootCount(context: Context): Int =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, NO_BOOT)

    fun onTrigger(context: Context, extras: Bundle?): Bundle {
        val strategyId = extras?.getString(ScheduleWakeDaemon.KEY_STRATEGY_ID)
        val scheduledTime = extras?.getLong(ScheduleWakeDaemon.KEY_SCHEDULED_TIME, 0L) ?: 0L
        if (strategyId.isNullOrEmpty() || scheduledTime <= 0L) return result(ScheduleWakeDaemon.RESULT_FAILED)
        // 超过守护进程单次等待截止时间（如冻结期间积压的调用在解冻后才送达），直接丢弃
        val deadline = extras.getLong(ScheduleWakeDaemon.KEY_DEADLINE, 0L)
        if (deadline > 0L && System.currentTimeMillis() > deadline) {
            Timber.w("Schedule daemon call %s@%d arrived after its deadline, dropped", strategyId, scheduledTime)
            return result(ScheduleWakeDaemon.RESULT_FAILED)
        }
        if (!isEnabled(context)) {
            Timber.i("Schedule daemon knocked while disabled, asking it to stop")
            return result(ScheduleWakeDaemon.RESULT_STOP)
        }
        val source = if (extras.getString(ScheduleWakeDaemon.KEY_VIA) == ScheduleWakeDaemon.VIA_ACTIVITY) {
            RunTriggerSource.DAEMON_ACTIVITY
        } else {
            RunTriggerSource.DAEMON
        }
        if (!ScheduleTriggerClaim.claim(context, strategyId, scheduledTime)) {
            Timber.i(
                "Schedule %s@%d already started by %s",
                strategyId,
                scheduledTime,
                ScheduleTriggerClaim.startedBy(context, strategyId, scheduledTime)?.value,
            )
            return result(ScheduleWakeDaemon.RESULT_ALREADY_STARTED)
        }
        val handoffWakeLock = ScheduleWakeLock.acquire(context, ScheduleTriggerClaim.HANDOFF_WAKE_LOCK_MS)
        return try {
            ScheduleTriggerClaim.startService(context, strategyId, scheduledTime, 0, source)
            Timber.w(
                "Schedule %s@%d started by %s, late=%dms",
                strategyId,
                scheduledTime,
                source.value,
                System.currentTimeMillis() - scheduledTime,
            )
            result(ScheduleWakeDaemon.RESULT_CLAIMED)
        } catch (e: Exception) {
            ScheduleWakeLock.release(handoffWakeLock)
            Timber.w(e, "Schedule daemon start failed: %s@%d via %s", strategyId, scheduledTime, source.value)
            // 冷启动阶段 Timber 可能尚未初始化，将异常摘要回传给守护进程记录
            result(ScheduleWakeDaemon.RESULT_FAILED).apply {
                putString(ScheduleWakeDaemon.KEY_ERROR, "${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun result(code: Int): Bundle = Bundle().apply { putInt(ScheduleWakeDaemon.KEY_RESULT, code) }
}
