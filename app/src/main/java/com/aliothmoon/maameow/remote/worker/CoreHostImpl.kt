package com.aliothmoon.maameow.remote.worker

import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import com.aliothmoon.maameow.ICoreEventCallback
import com.aliothmoon.maameow.ICoreHost
import com.aliothmoon.maameow.MaaCoreService
import com.aliothmoon.maameow.bridge.NativeBridgeLib
import com.aliothmoon.maameow.bridge.WorkerHostLib
import com.aliothmoon.maameow.maa.InputControlUtils
import com.aliothmoon.maameow.remote.CoreEvent
import com.aliothmoon.maameow.remote.CoreMount
import com.aliothmoon.maameow.remote.DebugEntry
import com.aliothmoon.maameow.remote.RemoteRuntimePaths
import com.aliothmoon.maameow.third.Ln
import com.aliothmoon.maameow.utils.scanFiles
import com.aliothmoon.maameow.utils.log.LogCatalog
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * RemoteService 托管 MaaCore worker：起停、事件编号与补齐、bridge 输入注入、残影守卫
 * worker 由 libbridge 的 WorkerHost 拉起，这里是它的 Java 侧监听者
 */
internal class CoreHostImpl(
    private val startApp: (String, Int, Boolean) -> Boolean,
    private val staleGuard: (Boolean) -> Unit,
) : ICoreHost.Stub(), WorkerHostLib.Listener {

    private val log = CoreEventLog()
    private val core = WorkerCoreService(this)
    private val startLock = Any()
    private val dispatcher = CoreEventDispatcher()
    private val debugRoot = File(RemoteRuntimePaths.WORKER_USER_DIR, "debug")
    // 读端卡住时写线程跟着卡，调试产物与输出各用一条，互不堵
    private val pullExecutor = Executors.newSingleThreadExecutor { Thread(it, "debug-pull").apply { isDaemon = true } }
    private val outputExecutor = Executors.newSingleThreadExecutor { Thread(it, "output-pull").apply { isDaemon = true } }

    init {
        WorkerHostLib.setListener(this)
    }

    override fun startWorker(): Int = synchronized(startLock) {
        WorkerHostLib.pid().takeIf { it > 0 }?.let { return it }
        // 本地 crash.log（输出 fd 被拒时才有）只留给上一个 worker，新 worker 从空文件开始，App 从头拉
        File(RemoteRuntimePaths.WORKER_USER_DIR, LogCatalog.CRASH_LOG).delete()
        // 上一个 worker 的退出记录可能还没到，残留的 pin 在这里清
        if (NativeBridgeLib.LOADED) NativeBridgeLib.clearRemotePinnedSlot()
        val pid = WorkerHostLib.start()
        if (pid > 0) Ln.i("$TAG: worker started pid=$pid") else Ln.e("$TAG: worker start failed ${lastStartFailure()}")
        if (pid > 0) WorkerHostLib.startDebugWatch(debugRoot.absolutePath)
        // 虚拟屏先于 worker 存在时补推一次，经 onShmChanged 走到 attachShm
        if (pid > 0 && NativeBridgeLib.LOADED) NativeBridgeLib.pushCurrentShm()
        pid
    }

    override fun lastStartFailure(): String? = WorkerHostLib.lastStartFailure()?.toString(Charsets.UTF_8)

    override fun stopWorker() = WorkerHostLib.shutdown(SHUTDOWN_GRACE_MS)

    override fun workerPid(): Int = WorkerHostLib.pid()

    override fun core(): MaaCoreService = core

    override fun setEventCallback(callback: ICoreEventCallback?) {
        dispatcher.setCallback(callback)
    }

    override fun lastEventSeq(): Long = log.lastSeq()

    override fun eventsSince(seq: Long): List<CoreEvent> = log.since(seq)

    override fun listDebug(): List<DebugEntry> {
        // 根下的 asst.log 等是本地输出（fd 被拒时），不算调试产物，也不能被限额删掉
        val files = scanFiles(debugRoot).filterTo(ArrayList()) { '/' in it.path }
        // BlackFlow、skill 等目录不受 MaaCore 的 filenum_ctrl 约束，按修改时间删最旧，删除经对账同步到外置
        // 条数也要限：小图攒多了清单会超出 binder 上限，同步整个停掉
        var total = files.sumOf { it.size }
        if (total > DEBUG_CAP_BYTES || files.size > DEBUG_CAP_FILES) {
            files.sortBy { it.mtime }
            val it = files.iterator()
            while ((total > DEBUG_CAP_BYTES || files.size > DEBUG_CAP_FILES) && it.hasNext()) {
                val f = it.next()
                if (File(debugRoot, f.path).delete()) {
                    total -= f.size
                    it.remove()
                }
            }
        }
        return files.takeLast(DEBUG_CAP_FILES).map { DebugEntry(it.path, it.size, it.mtime) }
    }

    override fun pullDebugFile(path: String?, sink: ParcelFileDescriptor?): Int {
        if (sink == null) return PULL_BAD_PATH
        // 同步打开、后台灌管道：管道缓冲只有 64 KB，同步灌完再返回会和 App 互等
        // 交给后台之前的任何失败都要关 sink，否则 App 一直等 EOF
        val input = try {
            val file = path?.let { resolveDebug(it) } ?: run {
                sink.close()
                return PULL_BAD_PATH
            }
            FileInputStream(file)
        } catch (e: Exception) {
            sink.close()
            return if (e is FileNotFoundException) PULL_NOT_FOUND else PULL_BAD_PATH
        }
        pullExecutor.execute {
            runCatching {
                input.use { src -> ParcelFileDescriptor.AutoCloseOutputStream(sink).use { src.copyTo(it, PIPE_CHUNK) } }
            }.onFailure { Ln.w("$TAG: pull $path failed: ${it.message}") }
        }
        return 0
    }

    override fun attachLocalCoreLog() {
        runCatching {
            core.mountLayers(emptyArray(), CoreMount.coreLogSlots(File(RemoteRuntimePaths.RUNTIME_DIR)).toTypedArray())
        }.onFailure { Ln.w("$TAG: attach local core log failed: ${it.message}") }
    }

    override fun pullOutput(name: String?, offset: Long, sink: ParcelFileDescriptor?): Long {
        if (sink == null) return PULL_BAD_PATH.toLong()
        if (name !in LogCatalog.LOCAL_OUTPUTS) {
            sink.close()
            return PULL_BAD_PATH.toLong()
        }
        val raf = try {
            RandomAccessFile(File(RemoteRuntimePaths.WORKER_USER_DIR, name!!), "r")
        } catch (_: FileNotFoundException) {
            sink.close()
            return OUTPUT_NOT_FOUND
        }
        val length = try {
            raf.length()
        } catch (e: Exception) {
            Ln.w("$TAG: stat output $name failed: ${e.message}")
            raf.close()
            sink.close()
            return PULL_BAD_PATH.toLong()
        }
        val from = offset.coerceIn(0, length)
        // 空闲时每轮都来问一次，没有新内容不必占线程、分配缓冲
        if (from == length) {
            raf.close()
            sink.close()
            return length
        }
        outputExecutor.execute {
            runCatching {
                raf.use { src ->
                    ParcelFileDescriptor.AutoCloseOutputStream(sink).use { out ->
                        src.seek(from)
                        val buf = ByteArray(PIPE_CHUNK)
                        var left = length - from
                        while (left > 0) {
                            val n = src.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            left -= n
                        }
                    }
                }
            }.onFailure { Ln.w("$TAG: pull output $name failed: ${it.message}") }
        }
        return length
    }

    private fun resolveDebug(path: String): File? {
        if (path.isEmpty() || path.startsWith("/") || path.split('/').any { it == ".." }) return null
        val file = File(debugRoot, path)
        return file.takeIf { it.canonicalPath.startsWith(debugRoot.canonicalPath + File.separator) }
    }

    override fun onDebugChanged() {
        dispatcher.notifyDebugChanged()
    }

    fun setStaleGuard(active: Boolean) = staleGuard(active)

    /** 帧共享内存交给 worker；worker 映射后自己持有，这里的 fd 由调用方关闭 */
    fun attachShm(pixels: ParcelFileDescriptor, ctrl: ParcelFileDescriptor) {
        if (WorkerHostLib.pid() <= 0) return
        val r = CoreWire.Reply(
            WorkerHostLib.call(CoreWire.ATTACH_SHM, ByteArray(0), intArrayOf(pixels.fd, ctrl.fd), SHM_CALL_TIMEOUT_MS),
        )
        if (!r.isOk) Ln.w("$TAG: attachShm -> ${r.status}")
    }

    fun detachShm(epoch: Int) {
        if (WorkerHostLib.pid() <= 0) return
        WorkerHostLib.call(CoreWire.DETACH_SHM, CoreWire.Writer().i32(epoch).bytes(), null, SHM_CALL_TIMEOUT_MS)
    }

    override fun onEvent(msg: Int, jsonUtf8: ByteArray) {
        // 终态先关残影守卫，避免与下一轮 Start 竞态
        if (CoreEventLog.isTerminal(msg)) staleGuard(false)
        dispatcher.deliver(log.append(msg, String(jsonUtf8, Charsets.UTF_8)))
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

    override fun onWorkerExit(pid: Int, signaled: Boolean, value: Int, reason: Int, stderrUtf8: ByteArray?) {
        // 退出记录最多晚 2 秒才到，新 worker 可能已经起来并 pin 了槽位
        if (WorkerHostLib.pid().let { it <= 0 || it == pid }) {
            staleGuard(false)
            // 死掉的 worker 可能还占着槽位，写端会一直绕开它
            if (NativeBridgeLib.LOADED) NativeBridgeLib.clearRemotePinnedSlot()
        }
        val json = JSONObject()
            .put("pid", pid)
            .put("signaled", signaled)
            .put("value", value)
            .put("reason", reason)
            .apply { if (stderrUtf8 != null && stderrUtf8.isNotEmpty()) put("stderr", stderrUtf8.toString(Charsets.UTF_8)) }
            .toString()
        Ln.w("$TAG: worker exited $json")
        dispatcher.deliver(log.append(CoreEvent.WORKER_EXITED, json))
    }

    private companion object {
        const val TAG = "CoreHost"
        const val SHUTDOWN_GRACE_MS = 3_000
        const val SHM_CALL_TIMEOUT_MS = 3_000
        const val DEBUG_CAP_BYTES = 200L * 1024 * 1024
        const val DEBUG_CAP_FILES = 3000
        const val PULL_NOT_FOUND = 1
        const val PULL_BAD_PATH = -1
        const val OUTPUT_NOT_FOUND = -2L
        const val PIPE_CHUNK = 64 * 1024
    }
}

/** 冻结中的 App 拒收 oneway 也抛 DeadObjectException，binder 真死才清回调，否则解冻后再也收不到推送 */
internal class CoreEventDispatcher {
    private val dropped = AtomicInteger()

    // 清空须 CAS：判断与写 null 之间新进程可能已注册新回调
    private val callback = AtomicReference<ICoreEventCallback?>()

    fun setCallback(callback: ICoreEventCallback?) {
        this.callback.set(callback)
        if (callback != null) dropped.set(0)
    }

    fun deliver(event: CoreEvent) {
        val cb = callback.get() ?: return
        runCatching { cb.onEvent(event) }.onFailure {
            handleFailure(cb, "deliver seq=${event.seq}", it)
        }
    }

    fun notifyDebugChanged() {
        val cb = callback.get() ?: return
        runCatching { cb.onDebugChanged() }.onFailure {
            handleFailure(cb, "onDebugChanged", it)
        }
    }

    private fun handleFailure(cb: ICoreEventCallback, op: String, error: Throwable) {
        val alive = cb.asBinder()?.isBinderAlive == true
        if (error is DeadObjectException && !alive && callback.compareAndSet(cb, null)) {
            Ln.w("CoreHost: $op failed, callback binder dead, cleared: ${error.message}")
            return
        }
        val n = dropped.incrementAndGet()
        if (n == 1 || n % 50 == 0) {
            Ln.w("CoreHost: $op failed ($n, alive=$alive): ${error.message}")
        }
    }
}
