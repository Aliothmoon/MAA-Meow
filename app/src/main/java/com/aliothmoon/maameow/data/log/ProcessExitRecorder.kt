package com.aliothmoon.maameow.data.log

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import com.aliothmoon.maameow.constant.Packages
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.domain.service.CrashRecoveryRecorder
import com.aliothmoon.maameow.domain.service.GameExitCause
import com.aliothmoon.maameow.domain.service.ProcessExitJournal
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.remote.ProcessExitRecord
import com.aliothmoon.maameow.utils.log.LogCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 系统记下的进程退出写进应用日志，按包名记水位只写一次
 * App 自身查自己不要权限；游戏要 DUMP，经提权服务查
 */
class ProcessExitRecorder(
    context: Context,
    private val pathConfig: MaaPathConfig,
    private val crashRecovery: CrashRecoveryRecorder,
) : ProcessExitJournal {

    private val appContext = context.applicationContext
    private val prefs by lazy { appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val mutex = Mutex()

    override suspend fun recordSelf() = guarded(appContext.packageName) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@guarded
        val exitInfos = withContext(Dispatchers.IO) {
            appContext.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(appContext.packageName, 0, ProcessExitLog.MAX_RECORDS)
        }
        val records = exitInfos.map(ProcessExitRecord::from)
        val fresh = record(ExitSubject.SELF, appContext.packageName, records)
        if (fresh.isNotEmpty()) {
            handleFreshSelfExits(fresh, exitInfos)
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun handleFreshSelfExits(
        fresh: List<ProcessExitRecord>,
        exitInfos: List<ApplicationExitInfo>,
    ) = withContext(Dispatchers.IO) {
        val byKey = exitInfos.associateBy { it.pid to it.timestamp }
        for (item in fresh) {
            when (item.reason) {
                ApplicationExitInfo.REASON_CRASH_NATIVE -> {
                    crashRecovery.recordSelfNativeCrash(item.pid, item.processName, item.timestamp)
                }

                ApplicationExitInfo.REASON_ANR -> {
                    val info = byKey[item.pid to item.timestamp] ?: continue
                    saveAnrTrace(info)
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun saveAnrTrace(info: ApplicationExitInfo) {
        runCatching {
            val stream = info.traceInputStream ?: return
            val bytes = stream.use { input ->
                val out = ByteArray(MAX_ANR_TRACE_BYTES)
                var total = 0
                while (total < out.size) {
                    val n = input.read(out, total, out.size - total)
                    if (n <= 0) break
                    total += n
                }
                out.copyOf(total)
            }
            if (bytes.isEmpty()) return
            val crashDir = File(pathConfig.debugDir, LogCatalog.APP_CRASH_DIR).apply { mkdirs() }
            val ts = Instant.ofEpochMilli(info.timestamp)
                .atZone(ZoneId.systemDefault())
                .format(ANR_FILE_FMT)
            val outFile = File(crashDir, "anr_${ts}_pid${info.pid}.txt")
            outFile.writeBytes(bytes)
            Timber.w("Saved ANR trace (%d bytes) to %s", bytes.size, outFile.name)
        }.onFailure { Timber.w(it, "save ANR trace failed for pid=%d", info.pid) }
    }

    override suspend fun recordGames() {
        for ((_, packageName) in Packages) recordGame(packageName)
    }

    override suspend fun recordGame(packageName: String): GameExitCause? {
        var cause: GameExitCause? = null
        guarded(packageName) {
            val since = mutex.withLock { watermark(packageName) }?.timestamp ?: 0L
            val records = fetch(packageName, since) ?: return@guarded
            cause = record(ExitSubject.GAME, packageName, records)
                .lastOrNull { it.processName == packageName }
                ?.let { ProcessExitLog.explain(it, RemoteServiceManager.lastServicePid) }
        }
        return cause
    }

    override suspend fun explainCoreDeath(pid: Int?, diedAtMs: Long): GameExitCause? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val coreProc = "${appContext.packageName}:maacore"
        val queryPid = pid?.takeIf { it > 0 } ?: 0
        var cause: GameExitCause? = null
        guarded(coreProc) {
            repeat(CORE_EXIT_POLL_ATTEMPTS) { attempt ->
                val matched = withContext(Dispatchers.IO) {
                    appContext.getSystemService(ActivityManager::class.java)
                        .getHistoricalProcessExitReasons(appContext.packageName, queryPid, ProcessExitLog.MAX_RECORDS)
                        .map(ProcessExitRecord::from)
                        .let { ProcessExitLog.matchCoreExit(it, coreProc, pid, diedAtMs) }
                }
                if (matched != null) {
                    cause = ProcessExitLog.explain(matched, servicePid = null)
                    return@guarded
                }
                if (attempt < CORE_EXIT_POLL_ATTEMPTS - 1) {
                    delay(CORE_EXIT_POLL_INTERVAL_MS)
                }
            }
        }
        return cause
    }

    /** 只是记日志，出什么错都不能挡住调用方：启动、连上服务、游戏死亡后的中止；取消照常上抛 */
    private suspend inline fun guarded(packageName: String, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "record process exit failed: %s", packageName)
        }
    }

    private suspend fun fetch(packageName: String, sinceMs: Long): List<ProcessExitRecord>? {
        val service = RemoteServiceManager.getInstanceOrNull() ?: return null
        return withContext(Dispatchers.IO) {
            runCatching { service.getProcessExitRecords(packageName, sinceMs, ProcessExitLog.MAX_RECORDS) }
                .onFailure { Timber.w(it, "query process exit reasons failed: %s", packageName) }
                .getOrNull()
        }
    }

    private suspend fun record(
        subject: ExitSubject,
        packageName: String,
        records: List<ProcessExitRecord>,
    ): List<ProcessExitRecord> = mutex.withLock {
        val watermark = watermark(packageName)
        val fresh = ProcessExitLog.selectNew(records, watermark)
        for (item in fresh) {
            val line = ProcessExitLog.format(subject, item)
            if (ProcessExitLog.isExpected(subject, item)) Timber.i(line) else Timber.w(line)
        }
        val next = fresh.lastOrNull()?.let { ProcessExitLog.Watermark(it.timestamp, it.pid) }
            ?: ProcessExitLog.Watermark(0L, 0).takeIf { watermark == null }
        if (next != null) saveWatermark(packageName, next)
        fresh
    }

    private fun watermark(packageName: String): ProcessExitLog.Watermark? {
        if (!prefs.contains(tsKey(packageName))) return null
        return ProcessExitLog.Watermark(prefs.getLong(tsKey(packageName), 0L), prefs.getInt(pidKey(packageName), 0))
    }

    // 同步落盘：刚写完日志就被杀，下次不至于再写一遍
    private fun saveWatermark(packageName: String, watermark: ProcessExitLog.Watermark) {
        prefs.edit(commit = true) {
            putLong(tsKey(packageName), watermark.timestamp)
            putInt(pidKey(packageName), watermark.pid)
        }
    }

    private fun tsKey(packageName: String) = "$packageName.ts"
    private fun pidKey(packageName: String) = "$packageName.pid"

    private companion object {
        const val PREFS = "process_exit_watermark"
        const val MAX_ANR_TRACE_BYTES = 256 * 1024
        const val CORE_EXIT_POLL_ATTEMPTS = 6
        const val CORE_EXIT_POLL_INTERVAL_MS = 200L
        val ANR_FILE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
    }
}
