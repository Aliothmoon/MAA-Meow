package com.aliothmoon.maameow.remote.worker

import android.app.Notification
import android.os.IBinder
import com.aliothmoon.maameow.MaaCoreCallback
import com.aliothmoon.maameow.MaaCoreService
import com.aliothmoon.maameow.bridge.WorkerHostLib
import com.aliothmoon.maameow.remote.CoreMount
import com.aliothmoon.maameow.third.Ln

/**
 * RemoteService 侧的 MaaCoreService：把调用转成 ctrl 消息交给 worker
 * 卡死由宿主心跳兜底（SIGKILL 后挂起的调用立即失败），这里不另设超时
 */
internal class WorkerCoreService(private val host: CoreHostImpl) : MaaCoreService.Stub() {

    private fun call(type: Int, w: CoreWire.Writer = CoreWire.Writer()): CoreWire.Reply {
        val fds = w.fds.takeIf { it.isNotEmpty() }?.toIntArray()
        val reply = CoreWire.Reply(WorkerHostLib.call(type, w.bytes(), fds, 0))
        if (!reply.isOk && reply.status != CoreWire.STATUS_NO_INSTANCE) {
            Ln.w("$TAG: ctrl $type -> ${reply.status}")
        }
        return reply
    }

    private fun callBool(type: Int, w: CoreWire.Writer = CoreWire.Writer()): Boolean {
        val r = call(type, w)
        return r.isOk && r.payload.bool()
    }

    private fun callInt(type: Int, w: CoreWire.Writer): Int {
        val r = call(type, w)
        return if (r.isOk) r.payload.i32() else 0
    }

    override fun destroy() = host.stopWorker()

    override fun initCoreEnv(
        overlayPackPath: String?,
        userDir: String?,
        mainProcessToken: IBinder?,
        remoteServiceBinder: IBinder?,
    ): Boolean = false

    override fun rebindRemoteService(remoteServiceBinder: IBinder?) = Unit

    override fun pid(): Int = host.workerPid()

    override fun SetUserDir(path: String?): Boolean =
        callBool(CoreWire.SET_USER_DIR, CoreWire.Writer().str(path.orEmpty()))

    override fun mountLayers(clearPrefixes: Array<out String>?, mounts: Array<out CoreMount>?): Boolean {
        val w = CoreWire.Writer()
        val clear = clearPrefixes.orEmpty()
        w.i32(clear.size)
        clear.forEach { w.str(it) }
        val entries = mounts.orEmpty()
        w.i32(entries.size)
        entries.forEach { w.mount(it) }
        return try {
            call(CoreWire.MOUNT_LAYERS, w).isOk
        } finally {
            // worker 已经拿到自己的副本
            entries.forEach { runCatching { it.fd?.close() } }
        }
    }

    override fun LoadResource(path: String?): Boolean =
        callBool(CoreWire.LOAD_RESOURCE, CoreWire.Writer().str(path.orEmpty()))

    override fun CreateInstance(callback: MaaCoreCallback?): Boolean = callBool(CoreWire.CREATE_INSTANCE)

    override fun DestroyInstance() {
        host.setStaleGuard(false)
        call(CoreWire.DESTROY_INSTANCE)
    }

    override fun hasInstance(): Boolean = callBool(CoreWire.HAS_INSTANCE)

    override fun SetInstanceOption(key: Int, value: String?): Boolean =
        callBool(CoreWire.SET_INSTANCE_OPTION, CoreWire.Writer().i32(key).str(value.orEmpty()))

    override fun AsyncConnect(adbPath: String?, address: String?, config: String?, block: Boolean): Int =
        callInt(
            CoreWire.ASYNC_CONNECT,
            CoreWire.Writer().str(adbPath.orEmpty()).str(address.orEmpty()).str(config.orEmpty()).bool(block),
        )

    override fun SetConnectionExtras(name: String?, extras: String?) {
        call(CoreWire.SET_CONNECTION_EXTRAS, CoreWire.Writer().str(name.orEmpty()).str(extras.orEmpty()))
    }

    override fun Connected(): Boolean = callBool(CoreWire.CONNECTED)

    override fun AppendTask(type: String?, params: String?): Int = AppendTaskWithMounts(type, params, null)

    override fun AppendTaskWithMounts(type: String?, params: String?, mounts: Array<out CoreMount>?): Int {
        val entries = mounts.orEmpty()
        val w = CoreWire.Writer().str(type.orEmpty()).str(params.orEmpty()).i32(entries.size)
        entries.forEach { w.mount(it) }
        return try {
            callInt(CoreWire.APPEND_TASK, w)
        } finally {
            entries.forEach { runCatching { it.fd?.close() } }
        }
    }

    override fun SetTaskParams(taskId: Int, params: String?): Boolean =
        callBool(CoreWire.SET_TASK_PARAMS, CoreWire.Writer().i32(taskId).str(params.orEmpty()))

    override fun GetTasksList(): IntArray {
        val r = call(CoreWire.GET_TASKS_LIST)
        return if (r.isOk) r.payload.i32s() else IntArray(0)
    }

    override fun Start(): Boolean {
        host.setStaleGuard(true)
        return callBool(CoreWire.START).also { if (!it) host.setStaleGuard(false) }
    }

    override fun Stop(): Boolean {
        host.setStaleGuard(false)
        return callBool(CoreWire.STOP)
    }

    override fun Running(): Boolean = callBool(CoreWire.RUNNING)

    override fun GetVersion(): String {
        val r = call(CoreWire.GET_VERSION)
        return if (r.isOk) r.payload.str() else ""
    }

    override fun setLogMinPriority(priority: Int) =
        WorkerHostLib.post(CoreWire.SET_LOG_PRIORITY, CoreWire.Writer().i32(priority).bytes())

    override fun setLogTzOffsetSeconds(offsetSec: Int) =
        WorkerHostLib.post(CoreWire.SET_LOG_TZ_OFFSET, CoreWire.Writer().i32(offsetSec).bytes())

    override fun enterForeground(notificationId: Int, notification: Notification?): Boolean = false

    override fun exitForeground() = Unit

    private companion object {
        const val TAG = "WorkerCoreService"
    }
}
