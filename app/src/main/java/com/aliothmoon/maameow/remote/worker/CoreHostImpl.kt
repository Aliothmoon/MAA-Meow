package com.aliothmoon.maameow.remote.worker

import android.os.DeadObjectException
import com.aliothmoon.maameow.ICoreEventCallback
import com.aliothmoon.maameow.ICoreHost
import com.aliothmoon.maameow.MaaCoreService
import com.aliothmoon.maameow.bridge.WorkerHostLib
import com.aliothmoon.maameow.maa.InputControlUtils
import com.aliothmoon.maameow.remote.CoreEvent
import com.aliothmoon.maameow.third.Ln
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * RemoteService 托管 MaaCore worker：起停、事件编号与补齐、bridge 输入注入、残影守卫
 * worker 由 libbridge 的 WorkerHost 拉起，这里是它的 Java 侧监听者
 */
internal class CoreHostImpl(
    private val nativeLibDir: String,
    private val startApp: (String, Int, Boolean) -> Boolean,
    private val staleGuard: (Boolean) -> Unit,
) : ICoreHost.Stub(), WorkerHostLib.Listener {

    private val log = CoreEventLog()
    private val core = WorkerCoreService(this)
    private val startLock = Any()
    private val dropped = AtomicInteger()

    @Volatile
    private var callback: ICoreEventCallback? = null

    init {
        WorkerHostLib.setListener(this)
    }

    override fun startWorker(): Int = synchronized(startLock) {
        WorkerHostLib.pid().takeIf { it > 0 }?.let { return it }
        WorkerHostLib.start(nativeLibDir).also { Ln.i("$TAG: worker started pid=$it") }
    }

    override fun stopWorker() = WorkerHostLib.shutdown(SHUTDOWN_GRACE_MS)

    override fun workerPid(): Int = WorkerHostLib.pid()

    override fun core(): MaaCoreService = core

    override fun setEventCallback(callback: ICoreEventCallback?) {
        this.callback = callback
    }

    override fun lastEventSeq(): Long = log.lastSeq()

    override fun eventsSince(seq: Long): List<CoreEvent> = log.since(seq)

    fun setStaleGuard(active: Boolean) = staleGuard(active)

    override fun onEvent(msg: Int, jsonUtf8: ByteArray) {
        // 终态先关残影守卫，避免与下一轮 Start 竞态
        if (CoreEventLog.isTerminal(msg)) staleGuard(false)
        deliver(log.append(msg, String(jsonUtf8, Charsets.UTF_8)))
    }

    override fun onTouch(action: Int, x: Int, y: Int, contact: Int, displayId: Int): Boolean = when (action) {
        CoreWire.INPUT_DOWN -> InputControlUtils.down(x, y, contact, displayId)
        CoreWire.INPUT_MOVE -> InputControlUtils.move(x, y, contact, displayId)
        CoreWire.INPUT_UP -> InputControlUtils.up(x, y, contact, displayId)
        else -> false
    }

    override fun onKey(action: Int, keyCode: Int, displayId: Int): Boolean = when (action) {
        CoreWire.INPUT_DOWN -> InputControlUtils.keyDown(keyCode, displayId)
        CoreWire.INPUT_UP -> InputControlUtils.keyUp(keyCode, displayId)
        else -> false
    }

    override fun onStartApp(packageName: String, displayId: Int, forceStop: Boolean): Boolean =
        startApp(packageName, displayId, forceStop)

    override fun onWorkerExit(pid: Int, signaled: Boolean, value: Int, reason: Int) {
        staleGuard(false)
        val json = JSONObject()
            .put("pid", pid)
            .put("signaled", signaled)
            .put("value", value)
            .put("reason", reason)
            .toString()
        Ln.w("$TAG: worker exited $json")
        deliver(log.append(CoreEvent.WORKER_EXITED, json))
    }

    private fun deliver(event: CoreEvent) {
        val cb = callback ?: return
        runCatching { cb.onEvent(event) }.onFailure {
            // 丢了也不回压：App 按 seq 跳号或定期查 lastEventSeq 补齐
            if (it is DeadObjectException && callback === cb) callback = null
            Ln.w("$TAG: deliver seq=${event.seq} failed (${dropped.incrementAndGet()}): ${it.message}")
        }
    }

    private companion object {
        const val TAG = "CoreHost"
        const val SHUTDOWN_GRACE_MS = 3_000
    }
}
