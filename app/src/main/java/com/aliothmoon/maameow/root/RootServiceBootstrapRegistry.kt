package com.aliothmoon.maameow.root

import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CompletableDeferred
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** 按 token 认领回投的 binder；抽成接口便于连接器测试注入 */
interface BootstrapRegistry {
    fun register(token: String): CompletableDeferred<IBinder>

    fun unregister(token: String)
}

object RootServiceBootstrapRegistry : BootstrapRegistry {

    const val AUTHORITY_SUFFIX = ".root.bootstrap"
    const val METHOD_ATTACH_REMOTE_SERVICE = "attachRemoteService"
    const val METHOD_ACK_BOOTSTRAP = "ackBootstrap"

    /** 日志 fd 单独取：被 SELinux 拒收时整笔回包失败，不能连累 binder 交接 */
    const val METHOD_FETCH_LOG_FDS = "fetchLogFds"
    const val KEY_TOKEN = "token"
    const val KEY_SERVICE_BINDER = "service_binder"
    const val KEY_APP_BINDER = "app_binder"
    const val KEY_LIFELINE = "lifeline"
    const val KEY_LOG_FDS = "log_fds"
    const val KEY_LOG_MAX_SEGMENT_BYTES = "log_max_segment_bytes"
    const val KEY_LOG_MIN_PRIORITY = "log_min_priority"
    const val KEY_LOG_TZ_OFFSET_SEC = "log_tz_offset_sec"

    private data class TrackedFds(
        val binder: IBinder,
        val resources: List<Closeable>,
        val createdAtNanos: Long,
    )

    private val STALE_HANDSHAKE_FD_NANOS = TimeUnit.SECONDS.toNanos(30)

    private val pendingBinders = ConcurrentHashMap<String, CompletableDeferred<IBinder>>()
    private val trackedHandshakeFds = ConcurrentHashMap<String, TrackedFds>()
    private val appLifecycleBinder = Binder()

    // 写端常驻不写：App 进程一没内核就关掉它，各提权进程的读端随即 EOF
    private val lifeline: Array<ParcelFileDescriptor> by lazy { ParcelFileDescriptor.createPipe() }

    data class RemoteLogHandshake(
        val fds: ArrayList<ParcelFileDescriptor>,
        val maxSegmentBytes: Long,
        val minPriority: Int,
        val tzOffsetSec: Int,
    )

    @Volatile
    private var remoteLogProvider: (() -> RemoteLogHandshake?)? = null

    fun setRemoteLogProvider(provider: (() -> RemoteLogHandshake?)?) {
        remoteLogProvider = provider
    }

    fun openRemoteLogHandshake(): RemoteLogHandshake? =
        runCatching { remoteLogProvider?.invoke() }.getOrNull()

    /** 每次给一份 dup：回包写出时若按返回值语义关掉，关的也只是副本 */
    fun lifelineReadEnd(): ParcelFileDescriptor = lifeline[0].dup()

    override fun register(token: String): CompletableDeferred<IBinder> {
        return CompletableDeferred<IBinder>().also { pendingBinders[token] = it }
    }

    override fun unregister(token: String) {
        pendingBinders.remove(token)?.cancel()
    }

    fun attach(token: String, binder: IBinder): IBinder? {
        val deferred = pendingBinders.remove(token) ?: return null
        deferred.complete(binder)
        return appLifecycleBinder
    }

    fun trackHandshakeFds(
        token: String,
        binder: IBinder,
        resources: List<Closeable>,
    ) {
        if (resources.isEmpty()) return
        val nowNanos = System.nanoTime()
        pruneStaleHandshakeFds()
        trackedHandshakeFds.put(token, TrackedFds(binder, resources, nowNanos))?.let { previous ->
            closeAll(previous.resources)
        }
    }

    fun closeHandshakeFds(token: String) {
        for (key in listOf(token, logKey(token))) {
            trackedHandshakeFds.remove(key)?.let { tracked ->
                closeAll(tracked.resources)
            }
        }
    }

    /** 交接已成、ack 未到之间才取得到；日志 fd 跟着交接登记，一起随 ack 或服务死亡关闭 */
    fun trackLogFds(token: String, resources: List<Closeable>): Boolean {
        val binder = trackedHandshakeFds[token]?.binder ?: return false
        trackHandshakeFds(logKey(token), binder, resources)
        return true
    }

    private fun logKey(token: String) = "$token#log"

    fun closeHandshakeFdsForBinder(binder: IBinder) {
        val iterator = trackedHandshakeFds.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.binder === binder && trackedHandshakeFds.remove(entry.key, entry.value)) {
                closeAll(entry.value.resources)
            }
        }
    }

    internal fun pruneStaleHandshakeFds() {
        val nowNanos = System.nanoTime()
        val iterator = trackedHandshakeFds.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowNanos - entry.value.createdAtNanos >= STALE_HANDSHAKE_FD_NANOS) {
                if (trackedHandshakeFds.remove(entry.key, entry.value)) {
                    closeAll(entry.value.resources)
                }
            }
        }
    }

    private fun closeAll(resources: List<Closeable>) {
        for (res in resources) {
            runCatching { res.close() }
        }
    }
}
