package com.aliothmoon.maameow.data.log

import android.os.Build
import android.util.Log
import com.aliothmoon.maameow.BuildConfig
import com.aliothmoon.maameow.constant.LogConfig
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.utils.log.LogCatalog
import com.aliothmoon.maameow.utils.log.NativeLogLib
import java.io.File
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import android.os.SystemClock

class ApplicationLogWriter(
    private val pathConfig: MaaPathConfig,
    private val appSettings: AppSettingsManager,
) {

    companion object {
        private const val BASE_NAME = "error"
        private const val EXT = "log"
        private const val RETRY_INTERVAL_MS = 3_000L
    }

    private val logDir: File by lazy {
        File(pathConfig.debugDir, LogCatalog.APP_ERROR_DIR)
    }

    private val initLock = Any()

    @Volatile
    private var initialized = false

    @Volatile
    private var lastAttemptMs = 0L

    private val dateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS (Z)")

    fun initNative() {
        ensureInitialized(force = true)
    }

    fun ensureInitialized(force: Boolean = false): Boolean {
        if (initialized) return true
        val now = runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }
        if (!force && lastAttemptMs > 0L && now - lastAttemptMs < RETRY_INTERVAL_MS) return false
        synchronized(initLock) {
            if (initialized) return true
            lastAttemptMs = now
            val minPrio = if (appSettings.debugMode.value) Log.VERBOSE else Log.WARN
            val ok = runCatching {
                logDir.mkdirs()
                NativeLogLib.initPath(
                    logDir.absolutePath,
                    BASE_NAME,
                    EXT,
                    LogConfig.MAX_ERROR_LOG_SIZE,
                    LogConfig.MAX_ERROR_LOG_FILES,
                    minPrio,
                )
            }.getOrDefault(false)
            if (ok) {
                initialized = true
                NativeLogLib.writeRaw(buildAppInfoHeader())
            }
            return ok
        }
    }

    fun setDebugMode(enabled: Boolean) {
        ensureInitialized()
        NativeLogLib.setMinPriority(if (enabled) Log.VERBOSE else Log.WARN)
    }

    fun writeDirect(priority: Int, tag: String?, message: String, throwable: Throwable?) {
        val text = if (throwable != null) {
            "$message\n${Log.getStackTraceString(throwable)}"
        } else {
            message
        }
        NativeLogLib.writeEntry(NativeLogLib.LOG_ID_MAIN, priority, tag ?: "NoTag", text)
    }

    @Suppress("UNUSED_PARAMETER")
    suspend fun flush(timeoutMs: Long = 2_000L) = Unit

    fun getLogFiles(): List<File> = try {
        logDir.listFiles()
            ?.filter { it.isFile && it.name.matches(Regex("error(\\.[0-9]+)?\\.log")) }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    } catch (_: Exception) {
        emptyList()
    }

    fun cleanupAll() {
        if (NativeLogLib.clearPathFiles()) {
            NativeLogLib.writeRaw(buildAppInfoHeader())
            return
        }
        runCatching {
            getLogFiles().forEach { it.delete() }
        }
    }

    private fun buildAppInfoHeader(): String = buildString {
        append("\n")
        append("=".repeat(60))
        append("\n")
        append("=== Application Start ===\n")
        append("Time       : ${ZonedDateTime.now().format(dateTimeFormatter)}\n")
        append("App Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n")
        append("Build Type : ${BuildConfig.BUILD_TYPE}\n")
        append("Device     : ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})\n")
        append("Android    : ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
        append("ABI        : ${Build.SUPPORTED_ABIS.joinToString(", ")}\n")
        append("=".repeat(60))
        append("\n")
    }
}
