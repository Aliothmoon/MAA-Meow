package com.aliothmoon.maameow.remote

import com.aliothmoon.maameow.BuildConfig
import com.aliothmoon.maameow.domain.models.RemoteBackend
import java.io.File

/**
 * 特权侧轻量运行期暂存目录与启动诊断日志命名单一真源
 *
 * 与 /data/local/tmp/maameow_recovery 严格隔离，仅用于存放启动期调试日志与临时文件
 */
object RemoteRuntimePaths {
    private const val BASE_APPLICATION_ID = "com.aliothmoon.maameow"

    const val BOOT_TRACE_LOG_NAME = "service_boot_debug.log"
    const val SHIZUKU_LAUNCH_LOG_NAME = "shizuku_launch_debug.log"
    const val ROOT_LAUNCH_LOG_NAME = "root_launch_debug.log"
    const val SHIZUKU_LOGCAT_LAUNCH_LOG_NAME = "shizuku_logcat_launch_debug.log"
    const val ROOT_LOGCAT_LAUNCH_LOG_NAME = "root_logcat_launch_debug.log"

    val RUNTIME_LOG_NAMES: List<String> = listOf(
        BOOT_TRACE_LOG_NAME,
        SHIZUKU_LAUNCH_LOG_NAME,
        ROOT_LAUNCH_LOG_NAME,
        SHIZUKU_LOGCAT_LAUNCH_LOG_NAME,
        ROOT_LOGCAT_LAUNCH_LOG_NAME,
    )

    fun logcatLaunchLogName(backend: RemoteBackend): String = when (backend) {
        RemoteBackend.SHIZUKU -> SHIZUKU_LOGCAT_LAUNCH_LOG_NAME
        RemoteBackend.ROOT -> ROOT_LOGCAT_LAUNCH_LOG_NAME
    }

    val RUNTIME_DIR: String = runtimeDirFor(BuildConfig.APPLICATION_ID)

    fun runtimeDirFor(applicationId: String = BuildConfig.APPLICATION_ID): String {
        val dirName = if (applicationId == BASE_APPLICATION_ID) {
            "maameow_runtime"
        } else {
            val suffix = applicationId.removePrefix("$BASE_APPLICATION_ID.").replace('.', '_')
            "maameow_runtime_$suffix"
        }
        return "/data/local/tmp/$dirName"
    }

    fun bootLogFile(fileName: String, applicationId: String = BuildConfig.APPLICATION_ID): File =
        File(runtimeDirFor(applicationId), File(fileName).name)
}
