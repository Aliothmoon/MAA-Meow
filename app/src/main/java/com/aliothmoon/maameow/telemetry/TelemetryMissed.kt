package com.aliothmoon.maameow.telemetry

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import java.util.Locale

/** 定时漏触发的延误分桶与主进程最近一次退出的死因归类 */
internal object TelemetryMissed {

    private const val MAX_EXIT_HISTORY = 8

    private const val THIRTY_MINUTES_MS = 30 * 60_000L
    private const val TWO_HOURS_MS = 2 * 60 * 60_000L
    private const val TWENTY_FOUR_HOURS_MS = 24 * 60 * 60_000L

    // 对应 ApplicationExitInfo.REASON_*，平台常量要 API 30+ 才认
    private const val REASON_EXIT_SELF = 1
    private const val REASON_SIGNALED = 2
    private const val REASON_LOW_MEMORY = 3
    private const val REASON_CRASH = 4
    private const val REASON_CRASH_NATIVE = 5
    private const val REASON_ANR = 6
    private const val REASON_INITIALIZATION_FAILURE = 7
    private const val REASON_EXCESSIVE_RESOURCE_USAGE = 9
    private const val REASON_USER_REQUESTED = 10
    private const val REASON_USER_STOPPED = 11
    private const val REASON_OTHER = 13
    private const val REASON_FREEZER = 14
    private const val REASON_PACKAGE_UPDATED = 16

    // 与 ProcessExitLog 对齐的厂商后台查杀特征
    private val OEM_BACKGROUND_KILL_MARKERS = listOf(
        "com.vivo.abe",
        "com.vivo.pem",
        "com.vivo.sps",
        "forcestoppackagebyuid 1000",
        "the system laoding is too high",
        "the system loading is too high",
        "com.miui.powerkeeper",
        "miuimemoryservice",
        "autopowerkill",
        "screenoffcpucheckkill",
        "com.oplus.athena",
        "com.coloros.athena",
        "com.oplus.battery",
        "nirvana",
        "o-kill",
        "hans",
        "osense",
        "freecess",
        "powergenie",
        "iaware",
    )

    private val SWIPE_CLEAN_MARKERS = listOf(
        "remove task",
        "remove_task",
        "swipeupclean",
        "swipe_up_clean",
        "single-cleaner",
        "clear_all",
        "clean up",
    )

    fun tags(context: Context, delayMs: Long?): Map<String, String> = mapOf(
        "missed.bucket" to delayBucket(delayMs),
        "last_exit.reason" to lastExitReason(context),
    )

    internal fun delayBucket(delayMs: Long?): String = when {
        delayMs == null || delayMs < 0L -> "unknown"
        delayMs < THIRTY_MINUTES_MS -> "under_30m"
        delayMs < TWO_HOURS_MS -> "30m_2h"
        delayMs < TWENTY_FOUR_HOURS_MS -> "2h_24h"
        else -> "24h_plus"
    }

    internal fun classifyExit(reason: Int, status: Int, description: String?): String {
        val desc = description.orEmpty()
        return when (reason) {
            // vivo 单划清理在不强停时会记在 LOW_MEMORY 下且 desc="single-cleaner"
            REASON_LOW_MEMORY -> if (isSwipeClean(desc)) "swipe_clean" else "low_memory"
            REASON_CRASH, REASON_CRASH_NATIVE, REASON_INITIALIZATION_FAILURE -> "crash"
            REASON_ANR -> "anr"
            REASON_PACKAGE_UPDATED -> "package_update"
            REASON_EXIT_SELF -> "exit_self"
            REASON_SIGNALED -> "signaled"
            REASON_EXCESSIVE_RESOURCE_USAGE, REASON_FREEZER -> "oem_kill"
            REASON_USER_STOPPED -> "force_stop"
            REASON_USER_REQUESTED -> when {
                "installPackageLI" in desc -> "package_update"
                isSwipeClean(desc) -> "swipe_clean"
                isOemBackgroundKill(desc) -> "oem_kill"
                else -> "force_stop"
            }

            REASON_OTHER -> if (isOemBackgroundKill(desc)) "oem_kill" else "other"
            else -> "other"
        }
    }

    private fun lastExitReason(context: Context): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return "unsupported"
        return queryLastExitReasonApi30(context)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun queryLastExitReasonApi30(context: Context): String = runCatching {
        val am = context.getSystemService(ActivityManager::class.java) ?: return@runCatching "unknown"
        val mainExit = am.getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXIT_HISTORY)
            .filter { it.processName == context.packageName }
            .maxByOrNull { it.timestamp }
            ?: return@runCatching "none"
        classifyExit(mainExit.reason, mainExit.status, mainExit.description)
    }.getOrDefault("unknown")

    internal fun isOemBackgroundKill(desc: String): Boolean {
        if (desc.isEmpty()) return false
        val lower = desc.lowercase(Locale.ROOT)
        return OEM_BACKGROUND_KILL_MARKERS.any { it in lower }
    }

    internal fun isSwipeClean(desc: String): Boolean {
        if (desc.isEmpty()) return false
        val lower = desc.lowercase(Locale.ROOT)
        return SWIPE_CLEAN_MARKERS.any { it in lower }
    }
}
