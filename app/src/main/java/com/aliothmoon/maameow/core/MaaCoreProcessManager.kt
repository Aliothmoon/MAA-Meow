package com.aliothmoon.maameow.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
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

/**
 * 主进程管理 :maacore 独立进程的绑定与换服重启
 *
 * 换服只需重启 :maacore，无需动特权进程与虚拟屏
 */
class MaaCoreProcessManager(
    private val context: Context,
) {
    private val mutex = Mutex()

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
        val current = _service.value
        val conn = activeConnection
        _service.value = null
        activeConnection = null
        activeBinder = null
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
        activeConnection?.let { old ->
            runCatching { context.unbindService(old) }
            activeConnection = null
        }

        val deferred = CompletableDeferred<MaaCoreService>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (activeConnection !== this) {
                    Timber.w("Ignoring stale :maacore onServiceConnected")
                    return
                }
                if (binder == null) {
                    deferred.completeExceptionally(IllegalStateException(":maacore returned null binder"))
                    return
                }
                val svc = MaaCoreService.Stub.asInterface(binder)
                val corePid = runCatching { svc.pid() }.getOrDefault(0)
                if (corePid > 0) lastCorePid = corePid
                activeBinder = binder
                _service.value = svc
                runCatching {
                    binder.linkToDeath({
                        if (activeBinder === binder) {
                            val deadPid = if (corePid > 0) corePid else lastCorePid
                            Timber.w(":maacore process died unexpectedly (pid=%d)", deadPid)
                            _service.value = null
                            activeBinder = null
                            if (deadPid > 0) {
                                _unexpectedDeath.tryEmit(UnexpectedCoreDeath(deadPid, System.currentTimeMillis()))
                            }
                        }
                    }, 0)
                }
                if (!deferred.isCompleted) deferred.complete(svc)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (activeConnection !== this) return
                Timber.w(":maacore service disconnected")
                _service.value = null
                activeBinder = null
            }

            override fun onBindingDied(name: ComponentName?) {
                if (activeConnection !== this) return
                Timber.w(":maacore binding died")
                _service.value = null
                activeBinder = null
            }
        }

        val intent = Intent(context, MaaCoreProcessService::class.java)
        val flags = Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
        activeConnection = connection
        val ok = context.bindService(intent, connection, flags)
        if (!ok) {
            if (activeConnection === connection) activeConnection = null
            throw IllegalStateException("bindService(MaaCoreProcessService) returned false")
        }

        return try {
            withTimeout(timeoutMs) { deferred.await() }
        } catch (e: Throwable) {
            runCatching { context.unbindService(connection) }
            if (activeConnection === connection) activeConnection = null
            throw e
        }
    }

    companion object {
        // 未 dexopt 的 debug 包或后台拉起时冷启较慢，放宽绑定超时避免误失败
        private const val CONNECT_TIMEOUT_MS = 25_000L
        private const val RESTART_EXIT_TIMEOUT_MS = 3_000L
    }
}
