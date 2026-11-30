package com.aliothmoon.maameow.manager

import android.content.Context
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.aliothmoon.maameow.ILogcatService
import com.aliothmoon.maameow.constant.LogConfig
import com.aliothmoon.maameow.domain.models.RemoteBackend
import com.aliothmoon.maameow.remote.LogcatCaptureServiceImpl
import com.aliothmoon.maameow.remote.RemoteRuntimePaths
import com.aliothmoon.maameow.remote.internal.LogcatRetention
import com.aliothmoon.maameow.remote.internal.RollingLogFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * logcat 服务与主服务同走进程路径，不依赖 Shizuku manager App 中转
 *
 * 提权侧只把 logcat 写入匿名管道，由 App 侧落盘到 debug/logcat/{app,core,remote}
 */
object LogcatServiceManager {

    // startCapture 等待须晚于连接器超时，否则拿不到带根因的失败日志
    private const val CONNECT_WAIT_GRACE_MS = 2_000L

    private val _service = MutableStateFlow<ILogcatService?>(null)

    private val connectors: Map<RemoteBackend, LogcatConnector> = mapOf(
        RemoteBackend.SHIZUKU to LogcatConnector(RemoteBackend.SHIZUKU, ShizukuSpawner),
        RemoteBackend.ROOT to LogcatConnector(RemoteBackend.ROOT, SuSpawner),
    )

    @Volatile
    private var boundBackend: RemoteBackend? = null

    /** 当前 App 侧已拉起的管道消费线程，key = target pid */
    private val activeReaders = ConcurrentHashMap<Int, ParcelFileDescriptor>()

    private val callbacks = object : RemoteServiceConnectorBackend.Callbacks {
        override fun onConnected(backend: RemoteBackend, binder: IBinder) {
            if (boundBackend != backend) {
                // 没人认领的进程不收就成了孤儿
                runCatching { ILogcatService.Stub.asInterface(binder).destroy() }
                return
            }
            Timber.i("LogcatService connected via %s", backend)
            _service.value = ILogcatService.Stub.asInterface(binder)
        }

        override fun onDisconnected(backend: RemoteBackend) {
            if (boundBackend != backend) return
            Timber.w("LogcatService process died, clearing binder")
            _service.value = null
            closeAllReaders()
        }

        override fun onError(backend: RemoteBackend, throwable: Throwable) {
            if (boundBackend != backend) return
            // 失败只记日志，_service 保持 null 由 startCapture 超时兜底
            boundBackend = null
            Timber.e(throwable, "bind LogcatService via %s failed", backend)
            ServiceBootLogger.event(
                "LOGCAT_BIND_ERROR",
                "backend=$backend ${throwable.javaClass.simpleName}: ${throwable.message}"
            )
        }
    }

    fun initialize(context: Context) {
        connectors.values.forEach { it.initialize(context) }
    }

    fun bind() {
        val existing = _service.value
        if (existing != null) {
            // 死 binder 不能当已绑定，否则永远早退
            if (existing.asBinder()?.isBinderAlive == true) return
            Timber.i("LogcatService binder is dead, rebinding")
            _service.value = null
        }
        val backend = RemoteAccessCoordinator.configuredBackend()
        val connector = connectors.getValue(backend)
        // 拉起是异步的，进行中别重复起进程
        if (boundBackend == backend && connector.isConnecting) return
        if (boundBackend != null && boundBackend != backend) unbind()

        boundBackend = backend
        ServiceBootLogger.event("LOGCAT_BIND_CALL", "backend=$backend")
        connector.connect(callbacks)
    }

    fun unbind() {
        val backend = boundBackend ?: return
        boundBackend = null
        closeAllReaders()
        connectors.getValue(backend).disconnect(_service.value?.asBinder())
        _service.value = null
    }

    /**
     * 通过匿名管道抓取三个进程（App 主进程、:maacore、特权进程）的 logcat，
     * 由 App 进程自行轮转落盘至 {debugDir}/logcat/{app,core,remote}/
     */
    suspend fun startCapture(
        appPid: Int,
        corePid: Int,
        remotePid: Int,
        debugDir: File,
    ) {
        val backend = boundBackend ?: RemoteAccessCoordinator.configuredBackend()
        val waitMs = connectors.getValue(backend).worstCaseConnectMs + CONNECT_WAIT_GRACE_MS
        val service = withTimeout(waitMs) {
            _service.first { it != null }
        } ?: return

        val logcatRoot = File(debugDir, "logcat").apply { mkdirs() }
        runCatching { LogcatRetention.prune(logcatRoot) }
            .onFailure { Timber.w(it, "prune logcat dir failed") }

        val timestamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        startPidPipe(service, appPid, File(logcatRoot, "app/logcat_$timestamp.log"))
        if (corePid > 0) {
            startPidPipe(service, corePid, File(logcatRoot, "core/logcat_$timestamp.log"))
        }
        if (remotePid > 0) {
            startPidPipe(service, remotePid, File(logcatRoot, "remote/logcat_$timestamp.log"))
        }
    }

    private fun startPidPipe(service: ILogcatService, pid: Int, outFile: File) {
        if (pid <= 0 || activeReaders.containsKey(pid)) return
        val pipe = runCatching { ParcelFileDescriptor.createPipe() }
            .onFailure { Timber.e(it, "createPipe failed for logcat pid=%d", pid) }
            .getOrNull() ?: return
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        if (activeReaders.putIfAbsent(pid, readEnd) != null) {
            runCatching { readEnd.close() }
            runCatching { writeEnd.close() }
            return
        }

        val started = runCatching {
            service.startCaptureToPipe(pid, writeEnd)
            true
        }.onFailure {
            Timber.e(it, "startCaptureToPipe failed for pid=%d", pid)
        }.getOrDefault(false)
        // Binder 已复制 writeEnd，App 侧立即关闭己方句柄以便对端退出时收到 EOF
        runCatching { writeEnd.close() }

        if (!started) {
            activeReaders.remove(pid, readEnd)
            runCatching { readEnd.close() }
            return
        }

        Thread {
            try {
                outFile.parentFile?.mkdirs()
                RollingLogFile(outFile, LogConfig.LOGCAT_MAX_CAPTURE_BYTES / 3).use { rolling ->
                    ParcelFileDescriptor.AutoCloseInputStream(readEnd).bufferedReader(Charsets.UTF_8)
                        .use { reader ->
                            while (true) {
                                val line = reader.readLine() ?: break
                                rolling.writeLine(line)
                                // 当前突发批次读空、即将阻塞等待下一行前统一刷盘，兼顾减 syscall 与实时落盘
                                if (!reader.ready()) {
                                    rolling.flush()
                                }
                            }
                        }
                }
            } catch (e: Exception) {
                Timber.d(e, "logcat pipe reader ended for pid=%d", pid)
            } finally {
                activeReaders.remove(pid, readEnd)
                runCatching { readEnd.close() }
            }
        }.apply {
            name = "app-logcat-pipe-$pid"
            isDaemon = true
        }.start()
    }

    private fun closeAllReaders() {
        val snapshot = activeReaders.entries.toList()
        activeReaders.clear()
        snapshot.forEach { (_, pfd) -> runCatching { pfd.close() } }
    }

    private class LogcatConnector(
        override val backend: RemoteBackend,
        spawner: ProcessSpawner,
    ) : ProcessServiceConnectorBackend(spawner) {
        override val eventPrefix = "${backend.name}_LOGCAT"
        override val processNameSuffix = "${backend.name.lowercase()}_logcat"
        override val serviceClass: Class<*> = LogcatCaptureServiceImpl::class.java
        override val logFileName = RemoteRuntimePaths.logcatLaunchLogName(backend)

        override fun destroyRemote(binder: IBinder) {
            ILogcatService.Stub.asInterface(binder)?.destroy()
        }
    }
}
