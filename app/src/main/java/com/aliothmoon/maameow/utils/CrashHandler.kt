package com.aliothmoon.maameow.utils

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Process
import com.aliothmoon.maameow.constant.LogConfig
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.utils.log.LogCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.system.exitProcess

class CrashHandler(private val pathConfig: MaaPathConfig) : Thread.UncaughtExceptionHandler {

    companion object {
        private val HEADER_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss (Z)")
        private val FILE_TIME_FMT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")

        /** 纯文件崩溃写盘逻辑（不依赖 Timber） */
        fun writeCrashReport(
            crashDir: File,
            filePrefix: String,
            throwable: Throwable,
            appVersion: String? = null,
            extraHeader: String? = null,
        ) {
            runCatching {
                crashDir.mkdirs()
                val now = ZonedDateTime.now()
                val sb = StringBuilder()
                sb.appendLine("========== Crash Log ==========")
                sb.appendLine("Time: ${now.format(HEADER_TIME_FMT)}")
                sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
                sb.appendLine("Android Version: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                if (!appVersion.isNullOrBlank()) {
                    sb.appendLine("App Version: $appVersion")
                }
                if (!extraHeader.isNullOrBlank()) {
                    sb.appendLine(extraHeader)
                }
                sb.appendLine()
                sb.appendLine("========== Stack Trace ==========")
                val sw = StringWriter()
                PrintWriter(sw).use { pw -> throwable.printStackTrace(pw) }
                sb.append(sw.toString())

                val fileName = "${filePrefix}_${now.format(FILE_TIME_FMT)}.txt"
                File(crashDir, fileName).writeText(sb.toString())
            }
        }
    }

    private var context: Context? = null

    @SuppressLint("DefaultUncaughtExceptionDelegation")
    fun init(context: Context) {
        Timber.i("CrashHandler init")
        this.context = context.applicationContext
        Thread.setDefaultUncaughtExceptionHandler(this)
    }

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        try {
            Timber.e(throwable, "Uncaught exception occurred")
            writeCrashReport(
                crashDir = File(pathConfig.debugDir, LogCatalog.APP_CRASH_DIR),
                filePrefix = "crash",
                throwable = throwable,
                appVersion = getAppVersion(),
            )
        } catch (_: Exception) {
        } finally {
            Process.killProcess(Process.myPid())
            exitProcess(1)
        }
    }

    suspend fun cleanOldCrashLogs(): Unit = withContext(Dispatchers.IO) {
        try {
            val crashDir = File(pathConfig.debugDir, LogCatalog.APP_CRASH_DIR)
            if (crashDir.exists() && crashDir.isDirectory) {
                val files = crashDir.listFiles()?.sortedByDescending { it.lastModified() }
                files?.let {
                    if (it.size > LogConfig.MAX_CRASH_LOG_FILES) {
                        for (i in LogConfig.MAX_CRASH_LOG_FILES until it.size) {
                            it[i].delete()
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun getAppVersion(): String {
        return try {
            context?.let { ctx ->
                val packageInfo = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
                "${packageInfo.versionName} (${packageInfo.longVersionCode})"
            } ?: "Unknown"
        } catch (_: Exception) {
            "Unknown"
        }
    }
}
