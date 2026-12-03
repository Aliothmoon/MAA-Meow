package com.aliothmoon.maameow.core

import android.app.Notification
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import com.aliothmoon.maameow.utils.log.NativeLogLib
import com.aliothmoon.maameow.core.CoreLog as Log
import com.aliothmoon.maameow.IBridgeShmCallback
import com.aliothmoon.maameow.MaaCoreCallback
import com.aliothmoon.maameow.MaaCoreService
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.bridge.BridgeClientLib
import com.aliothmoon.maameow.constant.MaaFiles
import com.aliothmoon.maameow.maa.AsstApiCallback
import com.aliothmoon.maameow.maa.AsstMsg
import com.aliothmoon.maameow.maa.CallbackJsonAbbreviator
import com.aliothmoon.maameow.maa.CallbackLogPolicy
import com.aliothmoon.maameow.maa.MaaCoreLibrary
import com.aliothmoon.maameow.remote.CoreMount
import com.aliothmoon.maameow.utils.CrashHandler
import com.aliothmoon.maameow.vfs.NativeVfsLib
import com.sun.jna.Pointer
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.system.exitProcess

/**
 * 运行在 :maacore（App UID）独立进程中的 MaaCoreService 实现
 *
 * 先初始化 libmaavfs.so 挂载表，再加载 libMaaCore.so 与 libbridge_client.so
 */
class MaaCoreServiceImpl : MaaCoreService.Stub() {

    companion object {
        private const val TAG = "MaaCoreService"
    }

    private val instanceSlot = CoreInstanceSlot()
    private val callback = AtomicReference<MaaCoreCallback?>()
    private val remoteService = AtomicReference<RemoteService?>()
    private val clientToken = Binder()
    private val crashInstalled = AtomicBoolean(false)
    private val envInitialized = AtomicBoolean(false)
    private val envLock = Any()
    private val remoteBridgeLock = Any()
    private var remoteDeathRecipient: IBinder.DeathRecipient? = null
    private var ownerMainToken: IBinder? = null

    @Volatile
    private var serviceHost: MaaCoreProcessService? = null

    internal fun attachServiceHost(service: MaaCoreProcessService) {
        serviceHost = service
    }

    internal fun detachServiceHost(service: MaaCoreProcessService) {
        if (serviceHost === service) {
            serviceHost = null
        }
    }

    private val shmCallback = object : IBridgeShmCallback.Stub() {
        override fun allocateShmPair(pixelsBytes: Long, ctrlBytes: Int): Array<ParcelFileDescriptor>? =
            BridgeClientLib.createShmPair(pixelsBytes, ctrlBytes)

        override fun onShmAttached(
            pixelsFd: ParcelFileDescriptor?,
            ctrlFd: ParcelFileDescriptor?,
        ) {
            try {
                if (pixelsFd != null && ctrlFd != null) {
                    BridgeClientLib.attachShm(pixelsFd, ctrlFd)
                }
            } finally {
                runCatching { pixelsFd?.close() }
                runCatching { ctrlFd?.close() }
            }
        }

        override fun onShmDetached(epoch: Int) {
            BridgeClientLib.detachShm(epoch)
        }
    }

    private val nativeRef = AsstApiCallback { msg, json, _ ->
        // 终态回调先于向主进程转发关闭残影守卫，避免与下一轮 Start() 竞态
        if (msg == AsstMsg.AllTasksCompleted.value ||
            msg == AsstMsg.TaskChainStopped.value ||
            msg == AsstMsg.Destroyed.value ||
            msg == AsstMsg.InitFailed.value
        ) {
            notifyStaleGuard(false)
            exitForeground()
        }
        val forwarded = runCatching { callback.get()?.onCallback(msg, json) }
        if (CallbackLogPolicy.shouldLog(msg)) {
            Log.i(TAG, "Callback: $msg, ${CallbackJsonAbbreviator.abbreviate(json)}")
        }
        forwarded.onFailure {
            Log.e(TAG, "Callback DROPPED, msg=$msg: ${it.message}")
        }
    }

    override fun initCoreEnv(
        overlayPackPath: String?,
        userDir: String?,
        mainProcessToken: IBinder?,
        remoteServiceBinder: IBinder?,
    ): Boolean = synchronized(envLock) {
        if (userDir.isNullOrBlank() || mainProcessToken == null) {
            Log.e(TAG, "initCoreEnv: invalid args")
            return false
        }
        if (!bindMainProcessOwnerLocked(mainProcessToken)) {
            return false
        }

        val debugDir = File(userDir, MaaFiles.DEBUG)
        runCatching { debugDir.mkdirs() }
        // 不可访问的路径进 AsstSetUserDir 会 abort 整个进程（#227），先自己判掉
        if (!File(userDir).let { it.isDirectory && it.canWrite() }) {
            Log.e(TAG, "initCoreEnv: userDir not writable: $userDir")
            return false
        }

        installCoreCrashHandler(File(debugDir, CrashHandler.CRASH_LOG_DIR))

        if (remoteServiceBinder != null) {
            val remote = RemoteService.Stub.asInterface(remoteServiceBinder)
            bindRemoteBridge(remote)
        }

        if (envInitialized.get()) {
            return true
        }

        if (!NativeVfsLib.isLoaded()) {
            Log.e(TAG, "initCoreEnv: libmaavfs not loaded")
            return false
        }
        val vfsOk = MaaCoreManager.openBasePackAssetFd()?.use { afd ->
            val fd = afd.parcelFileDescriptor.fd
            val offset = afd.startOffset
            val length = afd.length
            NativeVfsLib.init(
                fd,
                offset,
                length,
                overlayPackPath.orEmpty(),
            )
        } ?: false
        if (!vfsOk) {
            Log.e(TAG, "initCoreEnv: NativeVfsLib.init failed")
            return false
        }

        if (!BridgeClientLib.LOADED) {
            Log.e(TAG, "initCoreEnv: libbridge_client not loaded")
            return false
        }

        val core = requireMaaCore() ?: return false
        if (!core.AsstSetUserDir(userDir)) {
            Log.e(TAG, "initCoreEnv: AsstSetUserDir($userDir) failed")
            return false
        }
        Log.i(TAG, "initCoreEnv ok: MaaCore=${core.AsstGetVersion()} userDir=$userDir")
        envInitialized.set(true)
        return true
    }

    override fun rebindRemoteService(remoteServiceBinder: IBinder?) {
        val remote = remoteServiceBinder?.let { RemoteService.Stub.asInterface(it) }
        bindRemoteBridge(remote)
    }

    /** 绑定主进程令牌：主进程死亡瞬间内核投递 BR_DEAD_BINDER，立即终止 :maacore */
    private fun bindMainProcessOwnerLocked(token: IBinder): Boolean {
        val existing = ownerMainToken
        if (existing != null) {
            if (existing === token) return true
            Log.w(TAG, "Main process owner changed, terminating stale :maacore pid=${Process.myPid()}")
            destroy()
            return false
        }
        val ok = runCatching {
            token.linkToDeath({
                Log.w(TAG, "Main process died, terminating :maacore pid=${Process.myPid()}")
                destroy()
            }, 0)
            true
        }.onFailure {
            Log.e(TAG, "mainProcessToken.linkToDeath failed: ${it.message}")
        }.getOrDefault(false)
        if (!ok) return false
        ownerMainToken = token
        return true
    }

    private fun bindRemoteBridge(remote: RemoteService?) = synchronized(remoteBridgeLock) {
        val prev = remoteService.get()
        val prevBinder = prev?.asBinder()
        val nextBinder = remote?.asBinder()
        if (prevBinder === nextBinder) {
            if (remote != null) {
                runCatching { remote.attachBridgeSession(clientToken, shmCallback) }
            }
            return@synchronized
        }

        remoteDeathRecipient?.let { dr ->
            if (prevBinder != null) runCatching { prevBinder.unlinkToDeath(dr, 0) }
        }
        remoteDeathRecipient = null

        if (prev != null) {
            // 更换或断开特权进程时先清零旧 SHM，防止旧实例残帧与 epoch 阻塞新会话
            BridgeClientLib.detachShm(-1)
            if (prevBinder?.isBinderAlive == true) {
                runCatching { prev.detachBridgeSession(clientToken) }
            }
        }

        remoteService.set(remote)
        BridgeClientDriver.bindRemote(remote)
        if (remote == null) {
            BridgeClientLib.detachShm(-1)
            return@synchronized
        }

        val death = IBinder.DeathRecipient {
            handleRemoteServiceDeath(remote)
        }
        val linked = runCatching {
            nextBinder!!.linkToDeath(death, 0)
            true
        }.onFailure {
            Log.w(TAG, "remote linkToDeath failed: ${it.message}")
        }.getOrDefault(false)

        if (!linked) {
            remoteService.compareAndSet(remote, null)
            BridgeClientDriver.bindRemote(null)
            BridgeClientLib.detachShm(-1)
            abortInstanceOnRemoteDeath()
            return@synchronized
        }

        remoteDeathRecipient = death
        runCatching { remote.attachBridgeSession(clientToken, shmCallback) }
            .onFailure { Log.e(TAG, "attachBridgeSession failed: ${it.message}") }
    }

    private fun handleRemoteServiceDeath(deadRemote: RemoteService) {
        val cleared = synchronized(remoteBridgeLock) {
            if (remoteService.get() !== deadRemote) return@synchronized false
            remoteService.set(null)
            remoteDeathRecipient = null
            BridgeClientDriver.bindRemote(null)
            BridgeClientLib.detachShm(-1)
            true
        }
        if (!cleared) return
        Log.w(TAG, "Remote service died, stopping and destroying active MaaCore instance")
        abortInstanceOnRemoteDeath()
    }

    private fun <T> withInstance(
        defaultValue: T,
        logMissing: Boolean = true,
        block: (MaaCoreLibrary, Pointer) -> T,
    ): T = instanceSlot.withInstance(defaultValue, logMissing, block)

    /** 主进程已按服务死亡收尾，这里的 Stop/Destroy 回调不能再转发，否则 IDLE 会盖掉 ERROR */
    private fun abortInstanceOnRemoteDeath() {
        callback.set(null)
        exitForeground()
        instanceSlot.stopAndDestroy("remoteDeath")
    }

    override fun pid(): Int = Process.myPid()

    override fun destroy() {
        Log.i(TAG, "destroy requested, terminating :maacore pid=${Process.myPid()}")
        // 不等 AsstDestroy 直接 _exit(0)，SHM 槽位与残影守卫由提权侧 clientToken 死亡回调清理
        Runtime.getRuntime().halt(0)
    }

    override fun LoadResource(path: String?): Boolean {
        val core = requireMaaCore() ?: return false
        return core.AsstLoadResource(path).also {
            Log.i(TAG, "LoadResource($path) = $it")
        }
    }

    override fun CreateInstance(cb: MaaCoreCallback?): Boolean =
        instanceSlot.create(nativeRef) {
            if (cb != null) callback.set(cb)
        }

    override fun DestroyInstance() {
        notifyStaleGuard(false)
        exitForeground()
        instanceSlot.stopAndDestroy("DestroyInstance")
    }

    override fun hasInstance(): Boolean = instanceSlot.hasInstance()

    override fun SetInstanceOption(key: Int, value: String?): Boolean =
        withInstance(false) { core, handle ->
            core.AsstSetInstanceOption(handle, key, value).also {
                Log.i(TAG, "SetInstanceOption($key, $value) = $it")
            }
        }

    override fun AsyncConnect(
        adbPath: String?,
        address: String?,
        config: String?,
        block: Boolean,
    ): Int = withInstance(0) { core, handle ->
        core.AsstAsyncConnect(
            handle,
            adbPath,
            address,
            config,
            if (block) 1.toByte() else 0.toByte(),
        ).also {
            Log.i(TAG, "AsyncConnect($address, block=$block) = $it")
        }
    }

    override fun SetConnectionExtras(name: String?, extras: String?) {
        val core = requireMaaCore() ?: return
        core.AsstSetConnectionExtras(name, extras)
        Log.i(TAG, "SetConnectionExtras($name)")
    }

    override fun Connected(): Boolean =
        withInstance(false, logMissing = false) { core, handle -> core.AsstConnected(handle) }

    override fun AppendTask(type: String?, params: String?): Int =
        withInstance(0) { core, handle ->
            core.AsstAppendTask(handle, type, params).also {
                Log.i(TAG, "AppendTask($type) = $it")
            }
        }

    override fun SetTaskParams(taskId: Int, params: String?): Boolean =
        withInstance(false, logMissing = false) { core, handle ->
            core.AsstSetTaskParams(handle, taskId, params) != 0.toByte()
        }

    override fun GetTasksList(): IntArray =
        withInstance(IntArray(0)) { core, handle ->
            val buffer = IntArray(256)
            val count = core.AsstGetTasksList(handle, buffer, buffer.size.toLong())
            if (count > 0) buffer.copyOf(count.toInt()) else IntArray(0)
        }

    override fun Start(): Boolean =
        withInstance(false) { core, handle ->
            notifyStaleGuard(true)
            core.AsstStart(handle).also { ok ->
                Log.i(TAG, "Start() = $ok")
                if (!ok) notifyStaleGuard(false)
            }
        }

    override fun Stop(): Boolean {
        notifyStaleGuard(false)
        return withInstance(false, logMissing = false) { core, handle ->
            core.AsstStop(handle).also {
                Log.i(TAG, "Stop() = $it")
            }
        }
    }

    override fun Running(): Boolean =
        withInstance(false, logMissing = false) { core, handle -> core.AsstRunning(handle) }

    override fun GetVersion(): String =
        MaaCoreManager.MaaContext?.AsstGetVersion() ?: "MaaCore not loaded"

    override fun setLogMinPriority(priority: Int) {
        NativeLogLib.setMinPriority(priority)
    }

    override fun setLogTzOffsetSeconds(offsetSec: Int) {
        NativeLogLib.setTzOffsetSeconds(offsetSec)
    }

    override fun enterForeground(notificationId: Int, notification: Notification?): Boolean {
        val target = notification ?: return false
        val host = serviceHost ?: run {
            Log.w(TAG, "enterForeground skipped: serviceHost not attached")
            return false
        }
        return host.enterForeground(notificationId, target)
    }

    override fun exitForeground() {
        serviceHost?.exitForeground()
    }

    override fun SetUserDir(path: String?): Boolean = false

    override fun mountLayers(clearPrefixes: Array<out String>?, mounts: Array<out CoreMount>?): Boolean {
        mounts?.forEach { runCatching { it.fd?.close() } }
        return false
    }

    override fun AppendTaskWithMounts(type: String?, params: String?, mounts: Array<out CoreMount>?): Int {
        mounts?.forEach { runCatching { it.fd?.close() } }
        return 0
    }

    private fun notifyStaleGuard(active: Boolean) {
        runCatching { remoteService.get()?.setStaleFrameGuardActive(active) }
            .onFailure { Log.w(TAG, "setStaleFrameGuardActive($active) failed: ${it.message}") }
    }

    private fun requireMaaCore(): MaaCoreLibrary? = MaaCoreManager.MaaContext.also {
        if (it == null) Log.e(TAG, "MaaCore not loaded")
    }

    private fun installCoreCrashHandler(crashDir: File) {
        if (!crashInstalled.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e(TAG, "Uncaught exception in :maacore thread=${thread.name}", throwable)
            CrashHandler.writeCrashReport(
                crashDir = crashDir,
                filePrefix = "crash_core",
                throwable = throwable,
                extraHeader = "Process: :maacore (pid=${Process.myPid()})\nThread: ${thread.name}",
            )
            if (previous != null) previous.uncaughtException(thread, throwable)
            else {
                Process.killProcess(Process.myPid())
                exitProcess(1)
            }
        }
    }
}

/**
 * MaaCore 实例句柄并发租约槽位：
 * - 所有 Asst*(handle) 调用通过 [withInstance] 借用租约，确保销毁前在途调用计数排空归零
 * - [stopAndDestroy] 先置 closing 阻断新调用进入，再在锁外执行 AsstStop（避免终态回调重入死锁），
 *   等全部并发调用排空后最终调用 AsstDestroy
 */
internal class CoreInstanceSlot {
    private val lifecycleLock = Any()
    private val slotLock = ReentrantLock()
    private val drainedCondition: Condition = slotLock.newCondition()
    private var ptr: Pointer? = null
    private var closing: Boolean = false
    private var activeCalls: Int = 0

    fun <T> withInstance(
        defaultValue: T,
        logMissing: Boolean = true,
        block: (MaaCoreLibrary, Pointer) -> T,
    ): T {
        val core = MaaCoreManager.MaaContext ?: run {
            Log.e(TAG, "MaaCore not loaded")
            return defaultValue
        }
        val handle = slotLock.withLock {
            val cur = ptr
            if (cur == null || closing) {
                null
            } else {
                activeCalls++
                cur
            }
        } ?: run {
            if (logMissing) Log.w(TAG, "MaaCore instance unavailable or closing")
            return defaultValue
        }
        return try {
            block(core, handle)
        } finally {
            slotLock.withLock {
                activeCalls--
                if (activeCalls == 0) {
                    drainedCondition.signalAll()
                }
            }
        }
    }

    fun create(callback: AsstApiCallback, beforeCreate: () -> Unit = {}): Boolean {
        synchronized(lifecycleLock) {
            val core = MaaCoreManager.MaaContext ?: run {
                Log.e(TAG, "MaaCore not loaded")
                return false
            }
            stopAndDestroy("recreate")
            beforeCreate()
            val created = core.AsstCreateEx(callback, null)
            slotLock.withLock {
                ptr = created
                closing = false
            }
            val success = created != null
            Log.i(TAG, "CreateInstance() = $success")
            return success
        }
    }

    fun stopAndDestroy(reason: String) {
        synchronized(lifecycleLock) {
            val handle = slotLock.withLock {
                val cur = ptr ?: return
                if (closing) return
                closing = true
                activeCalls++
                cur
            }
            val core = MaaCoreManager.MaaContext
            if (core != null) {
                runCatching { core.AsstStop(handle) }
            }
            slotLock.withLock {
                activeCalls--
                while (activeCalls > 0) {
                    drainedCondition.awaitUninterruptibly()
                }
                ptr = null
                closing = false
            }
            if (core != null) {
                Log.i(TAG, "AsstDestroy($reason)")
                runCatching { core.AsstDestroy(handle) }
            }
        }
    }

    fun hasInstance(): Boolean = slotLock.withLock {
        ptr != null && !closing
    }

    private companion object {
        private const val TAG = "MaaCoreService"
    }
}
