package com.aliothmoon.maameow.telemetry

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import com.aliothmoon.maameow.data.log.ProcessExitLog
import com.aliothmoon.maameow.remote.ProcessExitRecord
import io.sentry.SentryEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** `:maacore` 意外死亡时短轮询 `ApplicationExitInfo` 补齐死因与内存占用 */
internal object TelemetryCoreExit {

    const val REASON_TAG = "core_exit.reason"
    const val STATUS_TAG = "core_exit.status"
    const val RSS_BUCKET_TAG = "core_exit.rss_bucket"
    const val IMPORTANCE_TAG = "core_exit.importance"
    const val DESCRIPTION_EXTRA = "core_exit.description"

    private const val CORE_PROCESS_SUFFIX = ":maacore"
    private const val MAX_DESCRIPTION_LENGTH = 500
    private const val MAX_EXIT_HISTORY = 16
    private const val FALLBACK_WINDOW_MS = 5_000L
    private const val MAX_POLL_ATTEMPTS = 8
    private const val POLL_INTERVAL_MS = 200L

    // ApplicationExitInfo.REASON_*（API 30+）
    private const val REASON_EXIT_SELF = 1
    private const val REASON_SIGNALED = 2
    private const val REASON_LOW_MEMORY = 3
    private const val REASON_CRASH = 4
    private const val REASON_CRASH_NATIVE = 5
    private const val REASON_ANR = 6
    private const val REASON_INITIALIZATION_FAILURE = 7
    private const val REASON_PERMISSION_CHANGE = 8
    private const val REASON_EXCESSIVE_RESOURCE_USAGE = 9
    private const val REASON_USER_REQUESTED = 10
    private const val REASON_USER_STOPPED = 11
    private const val REASON_DEPENDENCY_DIED = 12
    private const val REASON_OTHER = 13
    private const val REASON_FREEZER = 14
    private const val REASON_PACKAGE_STATE_CHANGE = 15
    private const val REASON_PACKAGE_UPDATED = 16

    private const val KB_PER_MB = 1024L

    internal data class CoreExitSnapshot(
        val pid: Int,
        val processName: String,
        val timestamp: Long,
        val reason: Int,
        val subreason: String,
        val status: Int,
        val importance: Int,
        val pssKb: Long,
        val rssKb: Long,
        val description: String?,
    )

    suspend fun enrich(event: SentryEvent, context: Context, pid: Int?, diedAtMs: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            event.setTag(REASON_TAG, "unsupported")
            return
        }
        enrichApi30(event, context, pid, diedAtMs)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun enrichApi30(event: SentryEvent, context: Context, pid: Int?, diedAtMs: Long) {
        val am = context.getSystemService(ActivityManager::class.java)
        if (am == null) {
            event.setTag(REASON_TAG, "unknown")
            return
        }
        val queryPid = pid?.takeIf { it > 0 } ?: 0
        val coreProcessName = "${context.packageName}$CORE_PROCESS_SUFFIX"
        val exit = try {
            awaitExit(
                coreProcessName = coreProcessName,
                pid = pid,
                diedAtMs = diedAtMs,
                query = {
                    am.getHistoricalProcessExitReasons(context.packageName, queryPid, MAX_EXIT_HISTORY)
                        .map { info ->
                            val record = ProcessExitRecord.from(info)
                            CoreExitSnapshot(
                                pid = record.pid,
                                processName = record.processName,
                                timestamp = record.timestamp,
                                reason = record.reason,
                                subreason = record.detailName,
                                status = record.status,
                                importance = record.importance,
                                pssKb = record.pssKb,
                                rssKb = record.rssKb,
                                description = record.description,
                            )
                        }
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            event.setTag(REASON_TAG, "unknown")
            return
        }
        if (exit == null) {
            event.setTag(REASON_TAG, "not_found")
            return
        }
        applyTo(event, exit)
    }

    internal suspend fun awaitExit(
        coreProcessName: String,
        pid: Int?,
        diedAtMs: Long,
        query: () -> List<CoreExitSnapshot>,
        pause: suspend (Long) -> Unit = ::delay,
        maxAttempts: Int = MAX_POLL_ATTEMPTS,
        pollIntervalMs: Long = POLL_INTERVAL_MS,
    ): CoreExitSnapshot? {
        repeat(maxAttempts) { attempt ->
            select(query(), coreProcessName, pid, diedAtMs)?.let { return it }
            if (attempt + 1 < maxAttempts) pause(pollIntervalMs)
        }
        return null
    }

    internal fun select(
        records: List<CoreExitSnapshot>,
        coreProcessName: String,
        pid: Int?,
        diedAtMs: Long,
    ): CoreExitSnapshot? {
        if (pid != null && pid > 0) {
            return records
                .filter { it.pid == pid && (it.processName.isEmpty() || it.processName == coreProcessName) }
                .maxByOrNull { it.timestamp }
        }
        val floor = if (diedAtMs > 0L) diedAtMs - FALLBACK_WINDOW_MS else Long.MIN_VALUE
        return records
            .filter { it.processName == coreProcessName && it.timestamp >= floor }
            .maxByOrNull { it.timestamp }
    }

    internal fun applyTo(event: SentryEvent, exit: CoreExitSnapshot) {
        event.setTag(REASON_TAG, classifyReason(exit.reason, exit.description))
        statusLabel(exit.reason, exit.status)?.let { event.setTag(STATUS_TAG, it) }
        event.setTag(RSS_BUCKET_TAG, rssBucket(exit.rssKb))
        event.setTag(IMPORTANCE_TAG, importanceLabel(exit.importance))

        event.setExtra("core_exit.reason_code", exit.reason)
        event.setExtra("core_exit.status_code", exit.status)
        if (exit.subreason.isNotBlank() && exit.subreason != "UNKNOWN") {
            event.setExtra("core_exit.subreason", exit.subreason)
        }
        if (exit.pssKb > 0L) {
            event.setExtra("core_exit.pss_mb", exit.pssKb / KB_PER_MB)
            event.setExtra("core_exit.pss_kb", exit.pssKb)
        }
        if (exit.rssKb > 0L) {
            event.setExtra("core_exit.rss_mb", exit.rssKb / KB_PER_MB)
            event.setExtra("core_exit.rss_kb", exit.rssKb)
        }
        exit.description?.takeIf { it.isNotBlank() }?.let {
            event.setExtra(DESCRIPTION_EXTRA, it.take(MAX_DESCRIPTION_LENGTH))
        }
    }

    internal fun classifyReason(reason: Int, description: String?): String {
        val desc = description.orEmpty()
        return when (reason) {
            REASON_EXIT_SELF -> "exit_self"
            REASON_SIGNALED -> "signaled"
            REASON_LOW_MEMORY -> if (TelemetryMissed.isSwipeClean(desc)) "swipe_clean" else "low_memory"
            REASON_CRASH -> "crash"
            REASON_CRASH_NATIVE -> "crash_native"
            REASON_ANR -> "anr"
            REASON_INITIALIZATION_FAILURE -> "init_failure"
            REASON_PERMISSION_CHANGE -> "permission_change"
            REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive_resource"
            REASON_USER_REQUESTED -> when {
                "installPackageLI" in desc -> "package_update"
                TelemetryMissed.isSwipeClean(desc) -> "swipe_clean"
                ProcessExitLog.isOemBackgroundKill(desc) -> "oem_kill"
                else -> "user_requested"
            }

            REASON_USER_STOPPED -> "user_stopped"
            REASON_DEPENDENCY_DIED -> "dependency_died"
            REASON_OTHER -> if (ProcessExitLog.isOemBackgroundKill(desc)) "oem_kill" else "other"
            REASON_FREEZER -> "freezer"
            REASON_PACKAGE_STATE_CHANGE -> "package_state_change"
            REASON_PACKAGE_UPDATED -> "package_update"
            else -> "other"
        }
    }

    internal fun statusLabel(reason: Int, status: Int): String? = when (reason) {
        REASON_SIGNALED, REASON_CRASH_NATIVE -> when (status) {
            4 -> "SIGILL"
            5 -> "SIGTRAP"
            6 -> "SIGABRT"
            7 -> "SIGBUS"
            8 -> "SIGFPE"
            9 -> "SIGKILL"
            11 -> "SIGSEGV"
            15 -> "SIGTERM"
            31 -> "SIGSYS"
            else -> if (status > 0) "sig_$status" else null
        }

        REASON_EXIT_SELF -> status.toString()
        else -> status.takeIf { it != 0 }?.toString()
    }

    internal fun rssBucket(rssKb: Long): String = when {
        rssKb <= 0L -> "unknown"
        rssKb < 256L * KB_PER_MB -> "under_256m"
        rssKb < 512L * KB_PER_MB -> "256m_512m"
        rssKb < 768L * KB_PER_MB -> "512m_768m"
        rssKb < 1024L * KB_PER_MB -> "768m_1g"
        else -> "1g_plus"
    }

    internal fun importanceLabel(importance: Int): String = when (importance) {
        100 -> "foreground"
        125 -> "foreground_service"
        200 -> "visible"
        230 -> "perceptible"
        300 -> "service"
        325 -> "top_sleeping"
        350 -> "cant_save_state"
        400 -> "cached"
        1000 -> "gone"
        else -> "other"
    }
}
