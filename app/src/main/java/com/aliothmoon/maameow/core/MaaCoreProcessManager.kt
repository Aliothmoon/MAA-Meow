package com.aliothmoon.maameow.core

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Build
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Process
import com.aliothmoon.maameow.MaaCoreService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 主进程管理 :maacore 独立进程的绑定与换服重启
 *
 * 换服只需重启 :maacore，无需动特权进程与虚拟屏
 */
class MaaCoreProcessManager(
    private val context: Context,
) {
    private val mutex = Mutex()
    private val connLock = Any()

    /** 本主进程生命周期唯一身份令牌，供 :maacore linkToDeath 实现主死从随 */
    val mainProcessToken: IBinder = Binder()

    data class UnexpectedCoreDeath(val pid: Int, val diedAtMs: Long)

    private val _service = MutableStateFlow<MaaCoreService?>(null)
    val service: StateFlow<MaaCoreService?> = _service.asStateFlow()

    private val _unexpectedDeath = MutableSharedFlow<UnexpectedCoreDeath>(extraBufferCapacity = 4)
    val unexpectedDeath: SharedFlow<UnexpectedCoreDeath> = _unexpectedDeath.asSharedFlow()

    @Volatile
    private var activeConnection: ServiceConnection? = null

    @Volatile
    private var activeBinder: IBinder? = null

    @Volatile
    var lastCorePid: Int = 0
        private set

    private val fgLock = Any()
    private var coreForegroundActive = false

    fun enterForeground(notificationId: Int, notification: Notification): Boolean = synchronized(fgLock) {
        val svc = getOrNull() ?: return false
        coreForegroundActive = true
        runCatching {
            svc.enterForeground(notificationId, notification)
        }.onFailure {
            Timber.w(it, "enterCoreForeground failed")
        }.getOrDefault(false)
    }

    fun exitForeground(): Unit = synchronized(fgLock) {
        if (!coreForegroundActive) return
        coreForegroundActive = false
        runCatching { getOrNull()?.exitForeground() }
            .onFailure { Timber.w(it, "exitCoreForeground failed") }
    }

    fun getOrNull(): MaaCoreService? =
        _service.value?.takeIf { it.asBinder().isBinderAlive }

    suspend fun ensureConnected(timeoutMs: Long = CONNECT_TIMEOUT_MS): MaaCoreService {
        getOrNull()?.let { return it }
        return mutex.withLock {
            getOrNull()?.let { return@withLock it }
            bindLocked(timeoutMs)
        }
    }

    /** 换资源档时销毁旧 :maacore 进程，等待进程真正退出以清零进程级单例 */
    suspend fun restartProcess() = mutex.withLock {
        synchronized(fgLock) { coreForegroundActive = false }
        val (current, conn) = synchronized(connLock) {
            val pair = _service.value to activeConnection
            _service.value = null
            activeConnection = null
            activeBinder = null
            pair
        }
        val binder = current?.asBinder()
        val died = CompletableDeferred<Unit>()
        val deathRecipient = IBinder.DeathRecipient { died.complete(Unit) }
        var linked = false
        if (binder != null) {
            if (!binder.isBinderAlive) {
                died.complete(Unit)
            } else {
                linked = runCatching {
                    binder.linkToDeath(deathRecipient, 0)
                    true
                }.getOrElse {
                    died.complete(Unit)
                    false
                }
            }
        }
        val pid = current?.let { runCatching { it.pid() }.getOrDefault(0) } ?: 0
        if (current != null) {
            runCatching { current.destroy() }
                .onFailure { e ->
                    Timber.w(e, ":maacore destroy() failed")
                    if (e is DeadObjectException) died.complete(Unit)
                }
        }
        if (conn != null) {
            runCatching { context.unbindService(conn) }
                .onFailure { Timber.w(it, "unbind :maacore failed") }
        }
        try {
            if (binder != null && !died.isCompleted) {
                val exited = withTimeoutOrNull(RESTART_EXIT_TIMEOUT_MS) { died.await() } != null
                if (!exited && pid > 0) {
                    // 卡在收尾的旧进程不能留着，否则下次绑定可能复用它的旧资源状态
                    Timber.w(":maacore did not die within %dms after destroy(), killing pid=%d", RESTART_EXIT_TIMEOUT_MS, pid)
                    Process.killProcess(pid)
                    if (withTimeoutOrNull(RESTART_EXIT_TIMEOUT_MS) { died.await() } == null) {
                        Timber.e(":maacore pid=%d still alive after killProcess", pid)
                    }
                }
            }
        } finally {
            if (linked && binder != null) {
                runCatching { binder.unlinkToDeath(deathRecipient, 0) }
            }
        }
    }

    private suspend fun bindLocked(timeoutMs: Long): MaaCoreService {
        val oldConn = synchronized(connLock) {
            activeConnection.also {
                activeConnection = null
                activeBinder = null
                _service.value = null
            }
        }
        if (oldConn != null) {
            runCatching { context.unbindService(oldConn) }
        }

        val deferred = CompletableDeferred<MaaCoreService>()
        val deathReported = AtomicBoolean(false)
        val connection = object : ServiceConnection {
            @Volatile
            private var boundPid = 0

            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val stillActive = synchronized(connLock) { activeConnection === this }
                if (!stillActive) {
                    Timber.w("Ignoring stale :maacore onServiceConnected")
                    runCatching { context.unbindService(this) }
                    return
                }
                if (binder == null) {
                    deferred.completeExceptionally(IllegalStateException(":maacore returned null binder"))
                    return
                }
                val svc = MaaCoreService.Stub.asInterface(binder)
                val corePid = runCatching { svc.pid() }.getOrDefault(0)
                if (corePid > 0) {
                    boundPid = corePid
                    lastCorePid = corePid
                }
                val accepted = synchronized(connLock) {
                    if (activeConnection !== this) {
                        false
                    } else {
                        activeBinder = binder
                        _service.value = svc
                        true
                    }
                }
                if (!accepted) {
                    runCatching { context.unbindService(this) }
                    return
                }
                runCatching {
                    binder.linkToDeath({
                        detachDeadConnection(
                            this,
                            "process died unexpectedly",
                            if (boundPid > 0) boundPid else lastCorePid,
                            deathReported,
                        )
                    }, 0)
                }
                if (!deferred.isCompleted) deferred.complete(svc)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                detachDeadConnection(
                    this,
                    "service disconnected",
                    if (boundPid > 0) boundPid else lastCorePid,
                    deathReported,
                )
            }

            override fun onBindingDied(name: ComponentName?) {
                if (!deferred.isCompleted) {
                    deferred.completeExceptionally(IllegalStateException(":maacore binding died"))
                }
                detachDeadConnection(
                    this,
                    "binding died",
                    if (boundPid > 0) boundPid else lastCorePid,
                    deathReported,
                )
            }
        }

        val intent = Intent(context, MaaCoreProcessService::class.java)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT or Context.BIND_INCLUDE_CAPABILITIES
        } else {
            Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
        }
        synchronized(connLock) { activeConnection = connection }
        val ok = context.bindService(intent, connection, flags)
        if (!ok) {
            synchronized(connLock) {
                if (activeConnection === connection) activeConnection = null
            }
            throw IllegalStateException("bindService(MaaCoreProcessService) returned false")
        }

        return try {
            withTimeout(timeoutMs) { deferred.await() }
        } catch (e: Throwable) {
            val shouldUnbind = synchronized(connLock) {
                if (activeConnection === connection) {
                    activeConnection = null
                    activeBinder = null
                    _service.value = null
                    true
                } else {
                    false
                }
            }
            if (shouldUnbind) {
                runCatching { context.unbindService(connection) }
            }
            throw e
        }
    }

    private fun detachDeadConnection(
        conn: ServiceConnection,
        reason: String,
        deadPid: Int,
        deathReported: AtomicBoolean,
    ) {
        val toUnbind = synchronized(connLock) {
            if (activeConnection !== conn) return
            activeConnection = null
            activeBinder = null
            _service.value = null
            conn
        }
        synchronized(fgLock) { coreForegroundActive = false }
        Timber.w(":maacore %s (pid=%d), unbinding stale connection", reason, deadPid)
        // 断开 BIND_AUTO_CREATE，防止 AMS 反复拉起空进程
        runCatching { context.unbindService(toUnbind) }
            .onFailure { Timber.w(it, "unbind dead :maacore connection failed") }
        if (deathReported.compareAndSet(false, true)) {
            _unexpectedDeath.tryEmit(UnexpectedCoreDeath(deadPid, System.currentTimeMillis()))
        }
    }

    companion object {
        // 未 dexopt 的 debug 包或后台拉起时冷启较慢，放宽绑定超时避免误失败
        private const val CONNECT_TIMEOUT_MS = 25_000L
        private const val RESTART_EXIT_TIMEOUT_MS = 3_000L
    }
}