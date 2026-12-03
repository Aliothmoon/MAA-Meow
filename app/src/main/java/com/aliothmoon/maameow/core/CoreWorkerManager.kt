package com.aliothmoon.maameow.core

import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.aliothmoon.maameow.ICoreEventCallback
import com.aliothmoon.maameow.ICoreHost
import com.aliothmoon.maameow.MaaCoreService
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.data.core.CoreMountPlanner
import com.aliothmoon.maameow.domain.models.WorkerExit
import com.aliothmoon.maameow.domain.service.CoreSession
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.remote.CoreEvent
import com.aliothmoon.maameow.remote.DebugEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.BufferOverflow
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream

/**
 * App 侧的 MaaCore worker 入口：worker 跑在 RemoteService 下（uid 2000），这里经 ICoreHost 起停、取调用代理、收事件
 *
 * - 每拉起一次 worker 给一个新身份（[WorkerCore.asBinder]），调用方按身份判断 worker 是否换过
 * - 回调按 seq 送达：跳号、或 App 冻结期间漏掉的，按 seq 向 RemoteService 补齐
 */
class CoreWorkerManager(private val mountPlanner: CoreMountPlanner) : CoreSession {

    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _service = MutableStateFlow<WorkerCore?>(null)
    override val service: StateFlow<MaaCoreService?> = _service.asStateFlow()

    private val _unexpectedDeath = MutableSharedFlow<CoreSession.UnexpectedDeath>(extraBufferCapacity = 4)
    override val unexpectedDeath: SharedFlow<CoreSession.UnexpectedDeath> = _unexpectedDeath.asSharedFlow()

    /** worker 本地调试产物有变化，已在 RemoteService 侧合并 0.5 秒 */
    private val _debugChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val debugChanged: SharedFlow<Unit> = _debugChanged.asSharedFlow()

    @Volatile
    private var host: ICoreHost? = null

    @Volatile
    private var stopping = false

    @Volatile
    private var callback: CoreSession.Callback? = null

    private val deliverLock = Any()
    private var lastSeq = 0L
    private var exitedPid = 0

    override fun getOrNull(): MaaCoreService? = _service.value

    @Volatile
    override var localOutputs = false

    /** worker 的回调统一走 ICoreHost 事件流 */
    override fun setCallback(cb: CoreSession.Callback?) {
        callback = cb
    }

    override suspend fun ensureConnected(): MaaCoreService = mutex.withLock {
        _service.value?.let { return it }
        withContext(Dispatchers.IO) {
            val remote = RemoteServiceManager.getInstanceOrNull()
                ?: throw IllegalStateException("elevated service not connected")
            val h = bindHost(remote)
            stopping = false
            mountPlanner.clearTaskStage()
            // pid 会复用，只认这次启动之后的退出记录
            synchronized(deliverLock) { exitedPid = 0 }
            val pid = h.startWorker()
            check(pid > 0) { "start MaaCore worker failed" }
            val core = WorkerCore(h.core(), pid)
            // 退出记录可能先于这里到达，那时 _service 还是空的会被忽略
            synchronized(deliverLock) {
                check(exitedPid != pid) { "MaaCore worker $pid exited during start" }
                _service.value = core
            }
            Timber.i("MaaCore worker ready pid=%d", pid)
            core
        }
    }

    override suspend fun restartProcess(): Unit = mutex.withLock {
        val h = host
        stopping = true
        _service.value = null
        if (h != null) {
            withContext(Dispatchers.IO) {
                runCatching { h.stopWorker() }.onFailure { Timber.w(it, "stopWorker failed") }
            }
        }
    }

    /** worker 本地调试产物清单；还没连上 RemoteService 时为 null */
    fun listDebug(): List<DebugEntry>? = host?.let { h -> runCatching { h.listDebug() }.getOrNull() }

    /** 经管道把一个调试产物拉到 dest（先写 .part，字节数对得上才改名）；文件已被删掉返回 null */
    fun pullDebug(entry: DebugEntry, dest: File): Boolean? {
        val h = host ?: return false
        val (read, write) = ParcelFileDescriptor.createPipe()
        // 自己手里的写端必须立刻关，否则读端永远等不到 EOF
        val rc = try {
            runCatching { h.pullDebugFile(entry.path, write) }.getOrDefault(-1)
        } finally {
            write.close()
        }
        if (rc != 0) {
            read.close()
            return if (rc == 1) null else false
        }
        dest.parentFile?.mkdirs()
        val part = File(dest.parentFile, dest.name + ".part")
        // 单个文件出错不能打断整批对账
        val ok = runCatching {
            ParcelFileDescriptor.AutoCloseInputStream(read).use { input -> part.outputStream().use { input.copyTo(it) } }
        }.isSuccess
        if (!ok || part.length() != entry.size) {
            part.delete()
            return false
        }
        // rename 本身覆盖目标，先删会留下目标缺失的窗口
        if (!part.renameTo(dest) && !(dest.delete() && part.renameTo(dest))) {
            part.delete()
            return false
        }
        dest.setLastModified(entry.mtime)
        return true
    }

    /** worker 本地输出从 [offset] 起追加到 [dest]（null 只取长度）；返回源长度，不存在为 0，失败为 null */
    fun pullOutput(name: String, offset: Long, dest: File?): Long? {
        val h = host ?: return null
        val (read, write) = ParcelFileDescriptor.createPipe()
        val len = try {
            runCatching { h.pullOutput(name, offset, write) }.getOrNull()
        } finally {
            write.close()
        }
        if (len == null || len < 0) {
            read.close()
            return if (len == OUTPUT_NOT_FOUND) 0L else null
        }
        val copied = ParcelFileDescriptor.AutoCloseInputStream(read).use { input ->
            if (dest == null) {
                val buf = ByteArray(8192)
                while (input.read(buf) >= 0) Unit
                return len
            }
            dest.parentFile?.mkdirs()
            runCatching { FileOutputStream(dest, true).use { input.copyTo(it) } }.getOrElse { return null }
        }
        // 管道中途断了只推进到实际拿到的位置；offset 超过源长度时对方什么也不发，按源长度报
        val expected = (len - offset).coerceAtLeast(0)
        return if (copied < expected) offset + copied else len
    }

    private fun bindHost(remote: RemoteService): ICoreHost {
        val h = remote.coreHost
        if (host?.asBinder() === h.asBinder()) return h
        // RemoteService 死了 worker 随 lifeline 退出，按服务断开处理，不算 worker 意外死亡
        // 已经死了这里直接抛，不留下空转的补齐循环
        remote.asBinder().linkToDeath({
            if (host === h) {
                host = null
                _service.value = null
            }
        }, 0)
        synchronized(deliverLock) { lastSeq = h.lastEventSeq() }
        h.setEventCallback(events)
        host = h
        scope.launch { catchUpLoop(h) }
        return h
    }

    /** oneway 投递给冻结中的 App 可能失败，定期按 seq 补齐，免得一直停在 RUNNING；没有任务时也补，worker 退出记录靠它 */
    private suspend fun catchUpLoop(h: ICoreHost) {
        while (host === h) {
            delay(CATCH_UP_INTERVAL_MS)
            val remoteLast = runCatching { h.lastEventSeq() }.getOrNull() ?: continue
            if (remoteLast > synchronized(deliverLock) { lastSeq }) catchUp(h, Long.MAX_VALUE)
        }
    }

    /** 按页补齐 seq < [before] 的事件；拉取失败返回 false，lastSeq 停在缺口前 */
    private fun catchUp(h: ICoreHost, before: Long): Boolean {
        while (true) {
            val since = synchronized(deliverLock) { lastSeq }
            if (since >= before - 1) return true
            val page = runCatching { h.eventsSince(since) }.getOrNull() ?: return false
            if (page.isEmpty()) return true
            synchronized(deliverLock) {
                page.filter { it.seq < before }.forEach(::deliverLocked)
            }
            if (page.last().seq >= before - 1) return true
        }
    }

    private val events = object : ICoreEventCallback.Stub() {
        override fun onEvent(event: CoreEvent) {
            val h = host
            // 缺口补不上就先不送这条，等补齐循环按顺序一起取，免得把缺口永久跳过
            if (h != null && event.seq > synchronized(deliverLock) { lastSeq } + 1 && !catchUp(h, event.seq)) return
            synchronized(deliverLock) { deliverLocked(event) }
        }

        override fun onDebugChanged() {
            _debugChanged.tryEmit(Unit)
        }
    }

    private fun deliverLocked(event: CoreEvent) {
        if (event.seq <= lastSeq) return
        lastSeq = event.seq
        if (event.msg == CoreEvent.WORKER_EXITED) {
            onWorkerExited(event.json)
            return
        }
        runCatching { callback?.onCallback(event.msg, event.json) }
            .onFailure { Timber.w(it, "core callback failed, msg=%d", event.msg) }
    }

    private fun onWorkerExited(json: String) {
        val info = runCatching { JSONObject(json) }.getOrNull() ?: return
        val pid = info.optInt("pid")
        exitedPid = pid
        val current = _service.value
        if (current == null || current.pid != pid) return
        _service.value = null
        Timber.w("MaaCore worker exited: %s (expected=%s)", json, stopping)
        if (!stopping) {
            val exit = WorkerExit(info.optBoolean("signaled"), info.optInt("value"), info.optInt("reason"))
            _unexpectedDeath.tryEmit(CoreSession.UnexpectedDeath(pid, System.currentTimeMillis(), exit))
        }
    }

    /** 一个 worker 进程的调用代理；身份随 worker 换代，远端对象本身跨代不变 */
    private class WorkerCore(remote: MaaCoreService, val pid: Int) : MaaCoreService by remote {
        private val identity = Binder()
        override fun asBinder(): IBinder = identity
    }

    private companion object {
        const val CATCH_UP_INTERVAL_MS = 10_000L
        const val OUTPUT_NOT_FOUND = -2L
    }
}
