package com.aliothmoon.maameow.manager

import android.os.Build
import android.os.Process
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.remote.RemoteRuntimePaths
import timber.log.Timber
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 远程服务绑定链路诊断日志（App 进程侧）
 *
 * 写入 {MaaPathConfig.debugDir}/service_bind_debug.log，并在特权服务启动成功或失败时
 * 将 /data/local/tmp/maameow_runtime* 下的 launcher / boot 诊断日志镜像到同目录，
 * 供遥测取证与离线日志导出读取
 */
object ServiceBootLogger {

    private const val FILE_NAME = "service_bind_debug.log"
    private const val MAX_BYTES = 512 * 1024L
    private const val RUNTIME_MIRROR_MAX_BYTES = 65_536

    private val RUNTIME_LOG_NAMES get() = RemoteRuntimePaths.RUNTIME_LOG_NAMES

    private val timeFmt = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")
    private val lock = Any()

    @Volatile
    private var debugDir: File? = null

    fun init(dir: File) {
        synchronized(lock) {
            runCatching { dir.mkdirs() }
            debugDir = dir
        }
        val pid = runCatching { Process.myPid() }.getOrDefault(-1)
        event(
            "SESSION",
            "app start pid=$pid device=${Build.MANUFACTURER.orEmpty()} ${Build.MODEL.orEmpty()} api=${Build.VERSION.SDK_INT}"
        )
    }

    fun event(stage: String, msg: String = "") {
        val dir = debugDir ?: return
        synchronized(lock) {
            runCatching {
                dir.mkdirs()
                val file = File(dir, FILE_NAME)
                rotateIfNeeded(file, dir)
                val time = Instant.now().atZone(ZoneId.systemDefault()).format(timeFmt)
                val line = if (msg.isEmpty()) "$time  $stage\n" else "$time  $stage  $msg\n"
                file.appendText(line)
            }.onFailure { Timber.w(it, "ServiceBootLogger write failed") }
        }
    }

    /** 把从特权暂存目录回捞到的启动日志镜像到 App debug 目录 */
    fun mirrorRuntimeLog(fileName: String, content: String) {
        if (content.isBlank()) return
        val dir = debugDir ?: return
        synchronized(lock) {
            runCatching {
                val safeName = File(fileName).name
                dir.mkdirs()
                val dst = File(dir, safeName)
                val tmp = File(dir, ".$safeName.tmp")
                tmp.writeText(content)
                // 旧版遗留的 shell 0644 日志不可原位 O_TRUNC，由目录属主先解链再原子移入
                if (dst.exists()) runCatching { dst.delete() }
                Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }.onFailure { Timber.w(it, "ServiceBootLogger mirror %s failed", fileName) }
        }
    }

    /** 特权服务 setup 完成后同步启动期 runtime 日志镜像 */
    fun syncFromRemote(srv: RemoteService) {
        for (name in RUNTIME_LOG_NAMES) {
            val tail = runCatching { srv.readRuntimeLogTail(name, RUNTIME_MIRROR_MAX_BYTES) }.getOrDefault("")
            if (tail.isNotBlank()) {
                mirrorRuntimeLog(name, tail)
            }
        }
    }

    /** 后台守护线程异步回捞启动日志，不阻塞特权服务连接关键路径 */
    fun syncFromRemoteAsync(srv: RemoteService) {
        Thread({ syncFromRemote(srv) }, "boot-log-mirror").apply {
            isDaemon = true
            start()
        }
    }

    private fun rotateIfNeeded(file: File, dir: File) {
        if (file.exists() && file.length() > MAX_BYTES) {
            val bak = File(dir, "$FILE_NAME.1")
            if (bak.exists()) bak.delete()
            file.renameTo(bak)
        }
    }
}
