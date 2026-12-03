package com.aliothmoon.maameow.core

import android.os.Binder
import android.os.IBinder
import com.aliothmoon.maameow.ICoreEventCallback
import com.aliothmoon.maameow.ICoreHost
import com.aliothmoon.maameow.MaaCoreService
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.data.core.CoreMountPlanner
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.remote.CoreEvent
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
import org.json.JSONObject
import timber.log.Timber

/**
 * App 侧的 MaaCore worker 入口：worker 跑在 RemoteService 下（uid 2000），这里经 ICoreHost 起停、取调用代理、收事件
 *
 * - 每拉起一次 worker 给一个新身份（[WorkerCore.asBinder]），调用方按身份判断 worker 是否换过
 * - 回调按 seq 送达：跳号、或 App 冻结期间漏掉的，按 seq 向 RemoteService 补齐
 */
class CoreWorkerManager(private val mountPlanner: CoreMountPlanner) {

    fun interface Callback {
        fun onCallback(msg: Int, json: String)
    }

    data class UnexpectedCoreDeath(val pid: Int, val diedAtMs: Long)

    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _service = MutableStateFlow<WorkerCore?>(null)
    val service: StateFlow<MaaCoreService?> = _service.asStateFlow()

    private val _unexpectedDeath = MutableSharedFlow<UnexpectedCoreDeath>(extraBufferCapacity = 4)
    val unexpectedDeath: SharedFlow<UnexpectedCoreDeath> = _unexpectedDeath.asSharedFlow()

    @Volatile
    private var host: ICoreHost? = null

    @Volatile
    private var stopping = false

    @Volatile
    private var callback: Callback? = null

    private val deliverLock = Any()
    private var lastSeq = 0L

    fun getOrNull(): MaaCoreService? = _service.value

    /** 当前实例的回调接收者；worker 的回调统一走 ICoreHost 事件流 */
    fun setCallback(cb: Callback?) {
        callback = cb
    }

    suspend fun ensureConnected(): MaaCoreService = mutex.withLock {
        _service.value?.let { return it }
        withContext(Dispatchers.IO) {
            val remote = RemoteServiceManager.getInstanceOrNull()
                ?: throw IllegalStateException("elevated service not connected")
            val h = bindHost(remote)
            stopping = false
            mountPlanner.clearTaskStage()
            val pid = h.startWorker()
            check(pid > 0) { "start MaaCore worker failed" }
            Timber.i("MaaCore worker ready pid=%d", pid)
            WorkerCore(h.core(), pid).also { _service.value = it }
        }
    }

    suspend fun restartProcess() = mutex.withLock {
        val h = host
        stopping = true
        _service.value = null
        if (h != null) {
            withContext(Dispatchers.IO) {
                runCatching { h.stopWorker() }.onFailure { Timber.w(it, "stopWorker failed") }
            }
        }
    }

    private fun bindHost(remote: RemoteService): ICoreHost {
        val h = remote.coreHost
        if (host?.asBinder() === h.asBinder()) return h
        host = h
        synchronized(deliverLock) { lastSeq = h.lastEventSeq() }
        h.setEventCallback(events)
        // RemoteService 死了 worker 随 lifeline 退出，按服务断开处理，不算 worker 意外死亡
        runCatching {
            remote.asBinder().linkToDeath({
                if (host === h) {
                    host = null
                    _service.value = null
                }
            }, 0)
        }
        scope.launch { catchUpLoop(h) }
        return h
    }

    /** oneway 投递给冻结中的 App 可能失败，定期按 seq 补齐，免得一直停在 RUNNING */
    private suspend fun catchUpLoop(h: ICoreHost) {
        while (host === h) {
            delay(CATCH_UP_INTERVAL_MS)
            if (callback == null || _service.value == null) continue
            val remoteLast = runCatching { h.lastEventSeq() }.getOrNull() ?: continue
            if (remoteLast > synchronized(deliverLock) { lastSeq }) catchUp(h, Long.MAX_VALUE)
        }
    }

    private fun catchUp(h: ICoreHost, before: Long) {
        val since = synchronized(deliverLock) { lastSeq }
        val missed = runCatching { h.eventsSince(since) }.getOrNull() ?: return
        synchronized(deliverLock) {
            missed.filter { it.seq < before }.forEach(::deliverLocked)
        }
    }

    private val events = object : ICoreEventCallback.Stub() {
        override fun onEvent(event: CoreEvent) {
            val h = host
            if (h != null && event.seq > synchronized(deliverLock) { lastSeq } + 1) catchUp(h, event.seq)
            synchronized(deliverLock) { deliverLocked(event) }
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
        val current = _service.value
        if (current == null || current.pid != pid) return
        _service.value = null
        Timber.w("MaaCore worker exited: %s (expected=%s)", json, stopping)
        if (!stopping) {
            _unexpectedDeath.tryEmit(UnexpectedCoreDeath(pid, System.currentTimeMillis()))
        }
    }

    /** 一个 worker 进程的调用代理；身份随 worker 换代，远端对象本身跨代不变 */
    private class WorkerCore(remote: MaaCoreService, val pid: Int) : MaaCoreService by remote {
        private val identity = Binder()
        override fun asBinder(): IBinder = identity
    }

    private companion object {
        const val CATCH_UP_INTERVAL_MS = 10_000L
    }
}
