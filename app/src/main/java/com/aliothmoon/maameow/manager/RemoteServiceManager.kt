package com.aliothmoon.maameow.manager

import android.annotation.SuppressLint
import android.content.Context
import android.os.IBinder
import android.os.SystemClock
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.LabSettingsManager
import android.util.Log
import com.aliothmoon.maameow.domain.models.RemoteBackend
import com.aliothmoon.maameow.remote.RemoteRuntimePaths
import com.aliothmoon.maameow.root.RootServiceBootstrapRegistry
import com.aliothmoon.maameow.utils.log.LogCatalog
import com.aliothmoon.maameow.utils.log.NativeLogLib
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.File
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds

class RemoteCallStuckException(val call: String, val threadDump: String?) :
    Exception("$call did not return, elevated service restarted")

/**
 * binder 阻塞取消不掉：超时只是不再等，交给 [onStuck] 善后
 * 判卡在 [scope] 里进行，调用方中途取消也照样善后，此时结果交给 [onAbandoned]
 */
internal suspend fun <R, E : Throwable> awaitOrAbandon(
    scope: CoroutineScope,
    timeoutMs: Long,
    block: () -> R,
    onAbandoned: (E) -> Unit,
    onStuck: suspend () -> E,
): R {
    val pending = scope.async { block() }
    val verdict = scope.async {
        if (withTimeoutOrNull(timeoutMs.milliseconds) { pending.join() } == null) onStuck() else null
    }
    val stuck = try {
        verdict.await()
    } catch (e: CancellationException) {
        scope.launch { runCatching { verdict.await()?.let(onAbandoned) } }
        throw e
    }
    if (stuck != null) throw stuck
    return pending.await()
}

object RemoteServiceManager {

    sealed class ServiceState {
        data object Disconnected : ServiceState()
        data object Connecting : ServiceState()
        data object Died : ServiceState()
        data class Connected(val service: RemoteService) : ServiceState()
        data class Error(val exception: Throwable) : ServiceState()
    }

    // 纯兜底：连接器自带超时先行归因，此处按其最坏时长再放余量
    private const val CONNECT_TIMEOUT_GRACE_MS = 2_000L

    /** 连上后这么快就死算「起来就崩」，连续 [MAX_QUICK_DEATHS] 次停止自动重连 */
    private const val QUICK_DEATH_MS = 10_000L
    private const val MAX_QUICK_DEATHS = 3

    // 调用方默认等待须晚于兜底：先于连接器超时就只剩裸超时，launcher 日志尾部等根因全被截胡
    private const val CALLER_WAIT_MARGIN_MS = 1_000L

    private const val SHORT_CAUSE_MAX = 120

    private const val DUMP_TIMEOUT_MS = 3_000L

    // 状态迁移（boundBackend / currentBinder / _state）统一在此锁内完成
    private val lock = Any()

    private val currentBinder = AtomicReference<IBinder>()
    private var currentDeathRecipient: BindingDeathRecipient? = null // guarded by lock
    private val _state = MutableStateFlow<ServiceState>(ServiceState.Disconnected)

    private val timeoutScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    // 卡住的调用挂在这，不拖住调用方
    private val callScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val connectAttempt = AtomicInteger(0)

    private val connectors: Map<RemoteBackend, RemoteServiceConnectorBackend> = mapOf(
        RemoteBackend.SHIZUKU to ShizukuProcessServiceConnector,
        RemoteBackend.ROOT to RootRemoteServiceConnector,
    )

    @Volatile
    private var boundBackend: RemoteBackend? = null

    // 只持有 Application Context
    @SuppressLint("StaticFieldLeak")
    @Volatile
    private var appSettingsRef: AppSettingsManager? = null

    @Volatile
    private var labSettingsRef: LabSettingsManager? = null

    // 起进程时的身份（uid），guarded by lock
    private var boundIdentity: Int? = null
    val state: StateFlow<ServiceState> = _state.asStateFlow()

    /** 最近连上的提权进程 pid，死后不清 */
    @Volatile
    var lastServicePid: Int? = null
        private set

    // 携带绑定时的 binder，迟到的死亡通知靠身份比对丢弃
    private class BindingDeathRecipient(val binder: IBinder) : IBinder.DeathRecipient {
        override fun binderDied() = onBinderDied(this)
    }

    private val connectorCallbacks = object : RemoteServiceConnectorBackend.Callbacks {
        override fun onConnected(backend: RemoteBackend, binder: IBinder) {
            val service: RemoteService
            // 发布 Connected 前先下发实验室开关
            labSettingsRef?.let { lab ->
                runCatching {
                    RemoteService.Stub.asInterface(binder).setLabFlags(lab.remoteEnabledIds.value.toTypedArray())
                }.onFailure { Timber.w(it, "handshake setLabFlags failed") }
            }
            synchronized(lock) {
                if (boundBackend != backend) {
                    ServiceBootLogger.event(
                        "CB_ON_CONNECTED_STALE",
                        "backend=$backend bound=$boundBackend"
                    )
                    Timber.w("Ignoring stale %s connection", backend)
                    // 没人认领的进程不收就成了孤儿
                    runCatching { RemoteService.Stub.asInterface(binder).destroy() }
                    return
                }
                ServiceBootLogger.event("CB_ON_CONNECTED", "backend=$backend")
                clearCurrentBinderLocked()
                val recipient = BindingDeathRecipient(binder)
                try {
                    binder.linkToDeath(recipient, 0)
                } catch (e: Exception) {
                    // binder 送达时已死亡
                    ServiceBootLogger.event("CB_ON_CONNECTED_DEAD", "backend=$backend ${e.message}")
                    Timber.e(e, "RemoteService binder dead on arrival: %s", backend)
                    RootServiceBootstrapRegistry.closeHandshakeFdsForBinder(binder)
                    boundBackend = null
                    _state.value = ServiceState.Error(e)
                    return
                }
                currentBinder.set(binder)
                currentDeathRecipient = recipient
                service = RemoteService.Stub.asInterface(binder)
                _state.value = ServiceState.Connected(service)
                connectedAtMs = SystemClock.elapsedRealtime()
                ServiceBootLogger.event("BINDER_CONNECTED", "backend=$backend linkToDeath ok")
            }
            runCatching { service.pid() }
                .onSuccess {
                    lastServicePid = it
                    ServiceBootLogger.event("SERVICE_PID", "pid=$it")
                }
                .onFailure { Timber.w(it, "query service pid failed") }
        }

        override fun onDisconnected(backend: RemoteBackend) {
            synchronized(lock) {
                if (boundBackend != backend) {
                    return
                }
                ServiceBootLogger.event("CB_ON_DISCONNECTED", "backend=$backend")
                Timber.i("RemoteService disconnected: %s", backend)
                // 被动断开由服务进程死亡触发，Connected 态下收敛为 Died 保证终态确定
                val wasConnected = _state.value is ServiceState.Connected
                clearCurrentBinderLocked()?.let { RootServiceBootstrapRegistry.closeHandshakeFdsForBinder(it) }
                boundBackend = null
                if (wasConnected) {
                    noteDeathLocked(backend)
                    ServiceBootLogger.event("STATE_DIED")
                    _state.value = ServiceState.Died
                } else {
                    ServiceBootLogger.event("STATE_DISCONNECTED")
                    _state.value = ServiceState.Disconnected
                }
            }
        }

        override fun onError(backend: RemoteBackend, throwable: Throwable) {
            synchronized(lock) {
                if (boundBackend != backend) {
                    return
                }
                ServiceBootLogger.event(
                    "CB_ON_ERROR",
                    "backend=$backend ${throwable.javaClass.simpleName}: ${throwable.message}"
                )
                Timber.e(throwable, "RemoteService connection failed: %s", backend)
                clearCurrentBinderLocked()
                boundBackend = null
                _state.value = ServiceState.Error(throwable)
            }
        }
    }

    fun initialize(
        context: Context,
        appSettings: AppSettingsManager,
        labSettings: LabSettingsManager,
        pathConfig: MaaPathConfig,
    ) {
        appSettingsRef = appSettings
        labSettingsRef = labSettings
        ServiceBootLogger.init(File(pathConfig.debugDir))
        ShizukuManager.initSui(context.packageName)
        RemoteAccessCoordinator.initialize(appSettings)
        RootRemoteServiceConnector.initialize(context)
        ShizukuProcessServiceConnector.initialize(context)
        // 提权进程是 shell 域，写不了 App 内部文件，日志环直接放外置
        val remoteLogDir = File(pathConfig.debugDir, LogCatalog.REMOTE.dir)
        RootServiceBootstrapRegistry.setRemoteLogProvider {
            runCatching {
                val fds = LogCatalog.REMOTE.openAppend(remoteLogDir)
                RootServiceBootstrapRegistry.RemoteLogHandshake(
                    fds = fds,
                    maxSegmentBytes = LogCatalog.REMOTE.segmentBytes,
                    minPriority = if (appSettings.debugMode.value) Log.VERBOSE else Log.WARN,
                    tzOffsetSec = NativeLogLib.currentTzOffsetSeconds(),
                )
            }.onFailure { Timber.w(it, "open remote log ring fds failed") }.getOrNull()
        }
    }

    fun readActiveLaunchLogTailFallback(maxBytes: Int = 65_536): Pair<String, String>? = runCatching {
        val backend = appSettingsRef?.startupBackend?.value ?: return@runCatching null
        val spawner = when (backend) {
            RemoteBackend.SHIZUKU -> ShizukuSpawner
            RemoteBackend.ROOT -> SuSpawner
        }
        val fileName = RemoteRuntimePaths.launchLogName(backend)
        val file = RemoteRuntimePaths.bootLogFile(fileName)
        val tail = spawner.readFileTail(file.path, maxBytes) ?: return@runCatching null
        fileName to tail
    }.getOrNull()

    private fun onBinderDied(recipient: BindingDeathRecipient) {
        synchronized(lock) {
            if (currentBinder.get() !== recipient.binder) {
                ServiceBootLogger.event("BINDER_DIED_STALE")
                return
            }
            ServiceBootLogger.event("BINDER_DIED")
            Timber.w("RemoteService binder died")
            clearCurrentBinderLocked()
            RootServiceBootstrapRegistry.closeHandshakeFdsForBinder(recipient.binder)
            val diedBackend = boundBackend
            boundBackend = null
            noteDeathLocked(diedBackend)
            ServiceBootLogger.event("STATE_DIED")
            _state.value = ServiceState.Died
        }
    }

    private var connectedAtMs = 0L
    private var quickDeaths = 0
    private var quickDeathBackend: RemoteBackend? = null

    private fun noteDeathLocked(backend: RemoteBackend?) {
        quickDeaths = if (SystemClock.elapsedRealtime() - connectedAtMs < QUICK_DEATH_MS) quickDeaths + 1 else 0
        quickDeathBackend = backend
    }

    private fun clearCurrentBinderLocked(): IBinder? {
        val binder = currentBinder.getAndSet(null)
        val recipient = currentDeathRecipient
        currentDeathRecipient = null
        if (binder != null && recipient != null) {
            runCatching {
                binder.unlinkToDeath(recipient, 0)
            }.onFailure {
                Timber.w(it, "unlinkToDeath failed")
            }
        }
        return binder
    }

    /** [force] 为用户手动重连：清掉「起来就崩」的计数再试 */
    fun bind(reason: String, force: Boolean = false) {
        val backend = RemoteAccessCoordinator.refresh().configuredBackend
        synchronized(lock) {
            // 熔断只针对出事的那个后端，换了后端重新计数
            if (force || backend != quickDeathBackend) {
                quickDeaths = 0
            } else if (quickDeaths >= MAX_QUICK_DEATHS) {
                ServiceBootLogger.event("BIND_REFUSED", "quickDeaths=$quickDeaths reason=$reason")
                Timber.e("Elevated service died right after connecting %d times, auto reconnect stopped", quickDeaths)
                _state.value = ServiceState.Error(
                    IllegalStateException("elevated service exited right after connecting $quickDeaths times in a row"),
                )
                return
            }
        }
        if (!RemoteAccessCoordinator.isGranted(backend)) {
            val exception = IllegalStateException("${backend.display} permission not granted")
            ServiceBootLogger.event("BIND_DENIED", "backend=$backend not granted")
            Timber.w(exception)
            synchronized(lock) {
                // 已起的进程不收掉就成了孤儿，之后的死亡还会回写状态
                unbindLocked()
                _state.value = ServiceState.Error(exception)
            }
            return
        }

        val identity = spawnIdentity(backend)
        val attempt: Int
        synchronized(lock) {
            if (_state.value is ServiceState.Connecting && boundBackend == backend) {
                ServiceBootLogger.event("BIND_SKIP", "already connecting backend=$backend")
                return
            }
            // Shizuku / su 重启不影响已起的进程，身份没变就别杀了重起
            if (_state.value is ServiceState.Connected && boundBackend == backend &&
                currentBinder.get()?.isBinderAlive == true &&
                identity != null && identity == boundIdentity
            ) {
                ServiceBootLogger.event("BIND_SKIP", "already connected backend=$backend uid=$identity")
                Timber.i("Keep connected %s service (uid=%d)", backend, identity)
                return
            }

            if (boundBackend != null) {
                Timber.i("Unbinding old service before binding new one")
                unbindLocked()
            }

            boundBackend = backend
            boundIdentity = identity
            attempt = connectAttempt.incrementAndGet()
            ServiceBootLogger.event("BIND", "backend=$backend attempt=$attempt reason=$reason")
            _state.value = ServiceState.Connecting
            ServiceBootLogger.event("CONNECTING", "backend=$backend attempt=$attempt")
            connectors.getValue(backend).connect(connectorCallbacks)
        }
        startConnectTimeout(attempt, backend)
    }

    /** 现在新起的进程会是什么身份，adb ↔ root 切换后旧进程不能沿用 */
    private fun spawnIdentity(backend: RemoteBackend): Int? = when (backend) {
        RemoteBackend.SHIZUKU -> ShizukuManager.serverUid()
        RemoteBackend.ROOT -> 0
    }

    private fun startConnectTimeout(attempt: Int, backend: RemoteBackend) {
        val timeoutMs = fallbackTimeoutMs(backend)
        timeoutScope.launch {
            delay(timeoutMs.milliseconds)
            synchronized(lock) {
                if (connectAttempt.get() != attempt ||
                    _state.value !is ServiceState.Connecting ||
                    boundBackend != backend
                ) {
                    return@launch
                }
                ServiceBootLogger.event(
                    "CONNECT_TIMEOUT",
                    "still CONNECTING after ${timeoutMs}ms (backend=$backend attempt=$attempt) — 服务进程疑似启动失败/未回投 binder，见 launch_debug.log"
                )
                runCatching {
                    connectors.getValue(backend).disconnect(currentBinder.get())
                }.onFailure {
                    Timber.w(it, "disconnect after connect timeout failed")
                }
                clearCurrentBinderLocked()
                boundBackend = null
                _state.value = ServiceState.Error(
                    TimeoutException("connect timeout after ${timeoutMs}ms (backend=$backend)")
                )
            }
        }
    }

    private fun unbindLocked() {
        val backend = boundBackend ?: return
        connectors.getValue(backend).disconnect(currentBinder.get())
        clearCurrentBinderLocked()
        boundBackend = null
    }

    private val explicitUnbinds = AtomicInteger(0)

    /** 外部主动解绑次数，卡死重启不算 */
    val explicitUnbindCount: Int get() = explicitUnbinds.get()

    fun unbind(reason: String) {
        synchronized(lock) {
            if (disconnectLocked(reason)) explicitUnbinds.incrementAndGet()
        }
    }

    private fun disconnectLocked(reason: String): Boolean {
        if (_state.value == ServiceState.Disconnected && boundBackend == null) return false
        ServiceBootLogger.event("UNBIND", "reason=$reason backend=$boundBackend")
        unbindLocked()
        // 主动解绑不覆盖待消费的 Died 信号
        if (_state.value != ServiceState.Died) {
            ServiceBootLogger.event("STATE_DISCONNECTED")
            _state.value = ServiceState.Disconnected
        }
        return true
    }

    private fun unbindIf(binder: IBinder) {
        synchronized(lock) {
            if (currentBinder.get() !== binder) return
            disconnectLocked("call-stuck")
        }
    }

    /** 超时就重启提权进程，把卡住的线程放出来；重启前先取线程栈 */
    suspend fun <R> callOrRestart(
        service: RemoteService,
        call: String,
        timeoutMs: Long,
        onAbandoned: (RemoteCallStuckException) -> Unit,
        block: (RemoteService) -> R,
    ): R = awaitOrAbandon(callScope, timeoutMs, { block(service) }, onAbandoned) {
        val dump = withTimeoutOrNull(DUMP_TIMEOUT_MS.milliseconds) {
            callScope.async { runCatching { service.dumpThreads() }.getOrNull() }.await()
        }
        ServiceBootLogger.event("CALL_STUCK", "call=$call after ${timeoutMs}ms")
        Timber.e("Remote call %s stuck for %dms, restarting elevated service", call, timeoutMs)
        unbindIf(service.asBinder())
        RemoteCallStuckException(call, dump)
    }

    private fun fallbackTimeoutMs(backend: RemoteBackend): Long =
        connectors.getValue(backend).worstCaseConnectMs + CONNECT_TIMEOUT_GRACE_MS

    /** 调用方默认等待：覆盖连接器超时与兜底超时，保证拿到的是带根因的 Error 而非裸超时 */
    private fun defaultWaitMs(backend: RemoteBackend): Long =
        fallbackTimeoutMs(backend) + CALLER_WAIT_MARGIN_MS

    /** [timeoutMs] 为 null 时按当前后端推算默认等待 */
    suspend fun getInstance(timeoutMs: Long? = null, reason: String = "on-demand"): RemoteService {
        getInstanceOrNull()?.let { return it }

        bind(reason)
        val waitMs =
            timeoutMs ?: defaultWaitMs(boundBackend ?: RemoteAccessCoordinator.configuredBackend())
        return try {
            withTimeout(waitMs.milliseconds) {
                // 连接中进程就死了会落到 Disconnected，不能干等到超时
                _state.first { it !is ServiceState.Connecting }
                    .let { currentState ->
                        when (currentState) {
                            is ServiceState.Connected -> currentState.service
                            is ServiceState.Error -> throw currentState.exception
                            else -> throw IllegalStateException("elevated service exited while connecting: $currentState")
                        }
                    }
            }
        } catch (e: TimeoutCancellationException) {
            ServiceBootLogger.event(
                "GET_INSTANCE_TIMEOUT",
                "after ${waitMs}ms state=${_state.value}"
            )
            throw e
        }
    }

    fun getInstanceOrNull(): RemoteService? {
        val current = _state.value
        return if (current is ServiceState.Connected) current.service else null
    }

    /** 当前已连接的后端；未连接返回 null */
    fun connectedBackendOrNull(): RemoteBackend? =
        if (_state.value is ServiceState.Connected) boundBackend else null


    /**
     * [timeoutMs] 为 null 时按当前后端推算默认等待
     * 整体切到 IO：[action] 里的同步 Binder 调用不能落在调用方（主）线程
     */
    suspend fun <R> useRemoteService(
        timeoutMs: Long? = null,
        reason: String = "on-demand",
        action: suspend (RemoteService) -> R
    ): R = withContext(Dispatchers.IO) {
        // 已连着当前后端就直接用：Shizuku / su 挂了，已起的进程照样能用
        if (boundBackend == RemoteAccessCoordinator.configuredBackend()) {
            getInstanceOrNull()?.let { return@withContext action(it) }
        }

        var accessState = RemoteAccessCoordinator.refresh()
        var backend = accessState.configuredBackend
        if (!accessState.isGranted(backend)) {
            val granted = RemoteAccessCoordinator.request(backend)
            accessState = RemoteAccessCoordinator.refresh()
            backend = accessState.configuredBackend
            if (!granted || !accessState.isGranted(backend)) {
                throw IllegalStateException("${backend.display} permission not granted")
            }
        }

        if (boundBackend != null && boundBackend != backend) {
            Timber.i("Rebinding remote service from %s to %s", boundBackend, backend)
            synchronized(lock) { disconnectLocked("backend-mismatch") }
        }

        val service = getInstance(timeoutMs, reason)
        action(service)
    }

    /** 连不上返回原因而不抛；调用方被取消照常抛 */
    suspend fun awaitConnected(reason: String = "on-demand"): Throwable? = try {
        useRemoteService(reason = reason) { }
        null
    } catch (e: TimeoutCancellationException) {
        e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e
    }

    /** 去掉 launcher 日志尾巴，全文已进 Timber 与 bind 日志 */
    fun shortCause(e: Throwable): String =
        e.message?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() }?.take(SHORT_CAUSE_MAX)
            ?: e.javaClass.simpleName
}
