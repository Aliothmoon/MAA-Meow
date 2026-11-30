package com.aliothmoon.maameow.data.log

import android.os.Build
import android.util.Log
import com.aliothmoon.maameow.BuildConfig
import com.aliothmoon.maameow.constant.LogConfig
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.utils.log.NativeLogLib
import java.io.File
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean

class ApplicationLogWriter(
    private val pathConfig: MaaPathConfig,
    private val appSettings: AppSettingsManager,
) {

    companion object {
        private const val LOG_DIR_NAME = "error_logs"
        private const val BASE_NAME = "error"
        private const val EXT = "log"
    }

    private val logDir: File by lazy {
        File(pathConfig.debugDir, LOG_DIR_NAME)
    }

    private val initialized = AtomicBoolean(false)
    private val dateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS (Z)")

    fun initNative() {
        if (!initialized.compareAndSet(false, true)) return
        val minPrio = if (appSettings.debugMode.value) Log.VERBOSE else Log.WARN
        runCatching {
            logDir.mkdirs()
            if (NativeLogLib.initPath(
                    logDir.absolutePath,
                    BASE_NAME,
                    EXT,
                    LogConfig.MAX_ERROR_LOG_SIZE,
                    LogConfig.MAX_ERROR_LOG_FILES,
                    minPrio,
                )
            ) {
                NativeLogLib.writeRaw(buildAppInfoHeader())
            }
        }
    }

    fun setDebugMode(enabled: Boolean) {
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
