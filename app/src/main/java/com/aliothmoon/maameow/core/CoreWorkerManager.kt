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
import com.aliothmoon.maameow.domain.models.WorkerStartException
import com.aliothmoon.maameow.domain.service.CoreSession
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.remote.CoreEvent
import com.aliothmoon.maameow.remote.DebugEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

    private class EventBinding(val host: ICoreHost, val sequencer: EventSequencer)

    @Volatile
    private var binding: EventBinding? = null

    private val host: ICoreHost? get() = binding?.host

    @Volatile
    private var stopping = false

    @Volatile
    private var callback: CoreSession.Callback? = null

    private val deliverLock = Any()
    // 旧 worker 的退出记录要等 2 秒排空事件才分配 seq，可能晚于秒崩的新 worker 到达，单槽会被它盖掉
    private val exitedPids = HashSet<Int>()

    override fun getOrNull(): MaaCoreService? = _service.value

    @Volatile
    override var localOutputs = false

    /** startWorker 调用次数：每次提权侧都会清掉本地 crash.log，本地输出镜像据此重置进度 */
    @Volatile
    var workerStarts = 0
        private set

    override fun attachLocalCoreLog() {
        runCatching { host?.attachLocalCoreLog() }.onFailure { Timber.w(it, "attach local core log failed") }
    }

    /** worker 的回调统一走 ICoreHost 事件流 */
    override fun setCallback(cb: CoreSession.Callback?) {
        callback = cb
    }

    override suspend fun syncEvents() {
        val b = binding ?: return
        withContext(Dispatchers.IO) { catchUp(b) }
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
            synchronized(deliverLock) { exitedPids.clear() }
            val pid = try {
                h.startWorker()
            } finally {
                workerStarts++
            }
            if (pid <= 0) throw workerStartFailure(runCatching { h.lastStartFailure() }.getOrNull())
            val core = WorkerCore(h.core(), pid)
            // 退出记录可能先于这里到达，那时 _service 还是空的会被忽略
            synchronized(deliverLock) {
                check(pid !in exitedPids) { "MaaCore worker $pid exited during start" }
                _service.value = core
            }
            Timber.i("MaaCore worker ready pid=%d", pid)
            core
        }
    }

    // 半途取消会留下已摘牌却还活着的 worker，下次 startWorker 会把它原样交回来
    override suspend fun restartProcess(): Unit = withContext(NonCancellable + Dispatchers.IO) {
        mutex.withLock {
            val h = host
            stopping = true
            _service.value = null
            if (h != null) runCatching { h.stopWorker() }.onFailure { Timber.w(it, "stopWorker failed") }
        }
    }

    /** worker 本地调试产物清单；还没连上 RemoteService 时为 null */
    fun listDebug(): List<DebugEntry>? = host?.let { h ->
        runCatching { h.listDebug() }.onFailure { Timber.w(it, "listDebug failed") }.getOrNull()
    }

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
            ParcelFileDescriptor.AutoCloseInputStream(read).use { input -> part.outputStream().use { input.copyTo(it, PIPE_CHUNK) } }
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
        // 没有新内容时对方直接关管道，这边也不必打开外置文件
        if (len <= offset) {
            read.close()
            return len
        }
        val copied = ParcelFileDescriptor.AutoCloseInputStream(read).use { input ->
            if (dest == null) {
                val buf = ByteArray(8192)
                while (input.read(buf) >= 0) Unit
                return len
            }
            dest.parentFile?.mkdirs()
            runCatching { FileOutputStream(dest, true).use { input.copyTo(it, PIPE_CHUNK) } }.getOrElse { return null }
        }
        // 管道中途断了只推进到实际拿到的位置
        return if (copied < len - offset) offset + copied else len
    }

    /** seq 只在一个 RemoteService 实例内连续：序号器、回调跟着 host 换，旧实例迟到的事件碰不到新序号 */
    private fun bindHost(remote: RemoteService): ICoreHost {
        val h = remote.coreHost
        if (host?.asBinder() === h.asBinder()) return h
        val sequencer = EventSequencer(deliverLock) { if (host === h) dispatch(it) }
        sequencer.resetTo(h.lastEventSeq())
        val b = EventBinding(h, sequencer)
        binding = b
        try {
            // RemoteService 死了 worker 随 lifeline 退出，按服务断开处理，不算 worker 意外死亡
            remote.asBinder().linkToDeath({
                if (binding === b) {
                    binding = null
                    _service.value = null
                }
            }, 0)
            h.setEventCallback(EventCallback(h, sequencer))
        } catch (e: Exception) {
            if (binding === b) binding = null
            throw e
        }
        scope.launch { catchUpLoop(b) }
        return h
    }

    /** oneway 投递给冻结中的 App 可能失败，定期按 seq 补齐，免得一直停在 RUNNING；没有任务时也补，worker 退出记录靠它 */
    private suspend fun catchUpLoop(b: EventBinding) {
        while (binding === b) {
            delay(CATCH_UP_INTERVAL_MS)
            catchUp(b)
        }
    }

    private fun catchUp(b: EventBinding) {
        val remoteLast = runCatching { b.host.lastEventSeq() }.getOrNull() ?: return
        if (remoteLast > b.sequencer.last()) b.sequencer.catchUp(Long.MAX_VALUE, fetchFrom(b.host))
    }

    private fun fetchFrom(h: ICoreHost): (Long) -> List<CoreEvent>? =
        { since -> runCatching { h.eventsSince(since) }.getOrNull() }

    private inner class EventCallback(
        private val h: ICoreHost,
        private val sequencer: EventSequencer,
    ) : ICoreEventCallback.Stub() {
        override fun onEvent(event: CoreEvent) = sequencer.onEvent(event, fetchFrom(h))

        override fun onDebugChanged() {
            _debugChanged.tryEmit(Unit)
        }
    }

    /** 由当前 host 的 [EventSequencer] 在 deliverLock 内按 seq 顺序调用 */
    private fun dispatch(event: CoreEvent) {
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
        exitedPids += pid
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
        const val PIPE_CHUNK = 64 * 1024
    }
}

/** [ICoreHost.lastStartFailure] 的 JSON 转成异常；解析不了就原样当详情 */
internal fun workerStartFailure(json: String?): WorkerStartException {
    val obj = json?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
        ?: return WorkerStartException(null, json ?: "no detail")
    val exit = obj["value"]?.jsonPrimitive?.intOrNull?.let { value ->
        WorkerExit(
            obj["signaled"]?.jsonPrimitive?.booleanOrNull == true,
            value,
            obj["reason"]?.jsonPrimitive?.intOrNull ?: 0,
        )
    }
    return WorkerStartException(exit, obj["error"]?.jsonPrimitive?.contentOrNull.orEmpty())
}
