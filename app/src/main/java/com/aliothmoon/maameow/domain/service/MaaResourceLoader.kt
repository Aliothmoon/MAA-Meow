package com.aliothmoon.maameow.domain.service

import android.os.DeadObjectException
import android.os.IBinder
import com.aliothmoon.maameow.MaaCoreService
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.core.CoreMountPlanner
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.data.resource.MaaFileSystem
import com.aliothmoon.maameow.domain.models.ClientResourceProfile
import com.aliothmoon.maameow.domain.models.WorkerStartException
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.manager.RemoteServiceManager.useRemoteService
import com.aliothmoon.maameow.remote.CoreMount
import com.aliothmoon.maameow.utils.log.NativeLogLib
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MaaResourceLoader(
    private val pathConfig: MaaPathConfig,
    private val appSettings: AppSettingsManager,
    private val chainState: TaskChainState,
    private val hotUpdate: HotUpdateGate,
    private val fileSystem: MaaFileSystem,
    private val coreSession: CoreSession,
    private val mountPlanner: CoreMountPlanner,
) {
    /**
     * worker 内存资源态的签名：热更以外任一字段变化即重启 worker 从干净进程重装
     * （同一路径下 MaaCore 不会重载 OCR / ONNX 模型，全球服资源也卸不掉）；只有热更变了走进程内重载
     */
    private data class CoreSignature(
        val profile: String,
        val resourceRev: Int,
        val hotUpdateRev: Int,
        val gamePackages: Map<String, String>,
        val overridesEnabled: Boolean,
        val overridesStamp: Long,
        val invalidateSeq: Int,
    ) {
        fun sameExceptHotUpdate(other: CoreSignature?) = other != null && copy(hotUpdateRev = other.hotUpdateRev) == other
    }

    /** 用户改了 overrides 也要重启 worker 重新暂存；按路径、大小、修改时间粗算，目录里通常只有几个文件 */
    private fun overridesStamp(): Long =
        File(pathConfig.overridesDir, "resource").walkTopDown().filter { it.isFile }.sortedBy { it.path }
            .fold(17L) { acc, f -> ((acc * 31 + f.path.hashCode()) * 31 + f.length()) * 31 + f.lastModified() }

    private val restartingCore = AtomicBoolean(false)
    private val invalidateCounter = AtomicInteger(0)

    private val loadMutex = Mutex()

    /** 已接触过 LoadResource 的 worker 身份（中途失败也记为已污染） */
    @Volatile
    private var loadedCoreBinder: IBinder? = null

    /** [loadedCoreBinder] 已加载的资源签名；null = 不可复用 */
    @Volatile
    private var loadedSignature: CoreSignature? = null

    /** Ready 对应的特权服务进程 binder */
    @Volatile
    private var loadedRemoteBinder: IBinder? = null

    /** 最近一次失败时的资源版本，用于判定 permanent 失败后资源是否更新过 */
    @Volatile
    private var failedAtResourceRev: Int = -1

    private fun currentSignature(clientType: String) = CoreSignature(
        profile = ClientResourceProfile.of(clientType),
        resourceRev = fileSystem.revision.value,
        hotUpdateRev = hotUpdate.coreRevision.value,
        gamePackages = appSettings.gamePackages.value,
        overridesEnabled = appSettings.tasksOverrideEnabled.value,
        overridesStamp = if (appSettings.tasksOverrideEnabled.value) overridesStamp() else 0L,
        invalidateSeq = invalidateCounter.get(),
    )

    class RemoteServiceConnectException(cause: Throwable) : Exception(cause.message, cause)

    sealed class State {
        data object NotLoaded : State()
        data class Loading(val message: String = "") : State()
        data class Reloading(val message: String = "") : State()
        data object Ready : State()

        data class Failed(
            val message: String,
            val permanent: Boolean = false,
            val cause: Throwable? = null,
        ) : State()
    }

    private val _state = MutableStateFlow<State>(State.NotLoaded)
    val state: StateFlow<State> = _state.asStateFlow()

    suspend fun load(clientType: String = chainState.clientType): Result<Unit> =
        loadMutex.withLock { loadLocked(clientType) }

    /**
     * 唯一的 worker 装载入口：
     * - 签名未变且同一 worker 存活时直接复用
     * - 旧 worker 已被旧签名或半途失败污染时统一重启，消除热替换与 C++ TaskData 残留
     */
    private suspend fun ensureCoreLoadedLocked(
        clientType: String,
        sig: CoreSignature,
    ): Pair<MaaCoreService?, String?> {
        pathConfig.ensureDirectories()
        val existing = coreSession.getOrNull()
        if (existing != null && loadedCoreBinder === existing.asBinder() && loadedSignature == sig) {
            Timber.i("MaaCore worker already loaded for %s, reusing", clientType)
            return existing to null
        }
        if (existing != null && loadedCoreBinder === existing.asBinder() && sig.sameExceptHotUpdate(loadedSignature)) {
            val err = reloadHotUpdateLocked(existing, clientType, sig)
            if (err == null) return existing to null
            Timber.w("in-process hot update reload failed (%s), restarting worker", err)
        }

        if (loadedCoreBinder != null) {
            restartCoreProcessLocked()
        }

        val (maa, layers) = connectAndInitCoreLocked(clientType, sig)
            ?: return null to "Failed to initialize MaaCore worker"
        val minPrio = if (appSettings.debugMode.value) android.util.Log.VERBOSE else android.util.Log.WARN
        runCatching { maa.setLogMinPriority(minPrio) }
        runCatching { maa.setLogTzOffsetSeconds(NativeLogLib.currentTzOffsetSeconds()) }

        // 下发 LoadResource 即视为污染，中途失败下次也会走重启
        loadedCoreBinder = maa.asBinder()
        loadedSignature = null

        val err = loadCoreLayersLocked(maa, layers)
        if (err != null) {
            return maa to err
        }
        loadedSignature = sig
        return maa to null
    }

    /** 拉起 worker、下发挂载表并设 UserDir；失败重启 worker 重试一次 */
    private suspend fun connectAndInitCoreLocked(
        clientType: String,
        sig: CoreSignature,
    ): Pair<MaaCoreService, List<String>>? {
        repeat(2) { attempt ->
            val maa = coreSession.ensureConnected()
            val plan = mountPlanner.build(clientType, sig.gamePackages, sig.overridesEnabled)
            val envOk = try {
                mountOrLocalOutputs(maa, plan) && maa.SetUserDir(MaaVfsPaths.USER_DIR)
            } catch (e: DeadObjectException) {
                Timber.w(e, "elevated service died during worker init (attempt=%d)", attempt + 1)
                false
            } finally {
                plan.mounts.forEach { runCatching { it.fd?.close() } }
            }
            if (envOk) return maa to plan.layers
            if (attempt == 0) {
                Timber.w("worker init failed, restarting worker and retrying once")
                restartCoreProcessLocked()
            }
        }
        return null
    }

    /**
     * 外置输出打不开，或输出 fd 被 SELinux 拒收（整笔调用失败、提权进程却还活着）：去掉 FIXED 输出挂载，
     * worker 的 asst.log、crash.log 经 LOCAL userdir 落本地，由 App 拉取
     */
    private fun mountOrLocalOutputs(maa: MaaCoreService, plan: CoreMountPlanner.Plan): Boolean {
        if (!plan.hasFixedOutputs) return mountLocalOutputs(maa, plan)
        // 挂完再切模式：中途翻成 false 会让槽位镜像拿旧槽覆盖外置 asst.log
        return try {
            maa.mountLayers(emptyArray(), plan.mounts.toTypedArray()).also {
                if (!it) return@also
                coreSession.localOutputs = false
                if (!plan.hasCoreLog) coreSession.attachLocalCoreLog()
            }
        } catch (e: DeadObjectException) {
            if (RemoteServiceManager.getInstanceOrNull()?.asBinder()?.pingBinder() != true) throw e
            Timber.w(e, "output fds rejected, worker writes outputs locally")
            mountLocalOutputs(maa, plan)
        }
    }

    private fun mountLocalOutputs(maa: MaaCoreService, plan: CoreMountPlanner.Plan): Boolean =
        maa.mountLayers(emptyArray(), plan.mounts.filter { it.kind != CoreMount.KIND_FIXED }.toTypedArray())
            .also {
                if (!it) return@also
                coreSession.localOutputs = true
                coreSession.attachLocalCoreLog()
            }

    /**
     * 热更进程内重载：替换 hot_update 节点后从第 1 层重跑，只重载变化层会让热更盖过覆盖层，被旧热更改过的任务也复原不了
     * 任务运行中 worker 会拒绝挂载，由调用方退回重启
     */
    private fun reloadHotUpdateLocked(maa: MaaCoreService, clientType: String, sig: CoreSignature): String? {
        val plan = mountPlanner.buildHotUpdate(clientType, sig.gamePackages, sig.overridesEnabled)
        val mounted = try {
            maa.mountLayers(arrayOf(MaaVfsPaths.HOT_UPDATE_ROOT), plan.mounts.toTypedArray())
        } finally {
            plan.mounts.forEach { runCatching { it.fd?.close() } }
        }
        if (!mounted) return "mount hot update failed"
        loadedSignature = null
        loadCoreLayersLocked(maa, plan.layers)?.let { return it }
        loadedSignature = sig
        Timber.i("Hot update reloaded in-process for %s", clientType)
        return null
    }

    /** 层序决定覆盖优先级，由挂载表一并给出；base 与自定义包名失败不能放行 */
    private fun loadCoreLayersLocked(maa: MaaCoreService, layers: List<String>): String? {
        for (layer in layers) {
            val ok = maa.LoadResource(layer)
            if (ok) {
                Timber.i("LoadResource succeeded: %s", layer)
                continue
            }
            Timber.w("LoadResource failed: %s", layer)
            when (layer) {
                MaaVfsPaths.BASE_ROOT -> return "Failed to load main resource"
                MaaVfsPaths.GAME_PACKAGE_ROOT -> return "Failed to load game package config"
            }
        }
        return null
    }

    private suspend fun loadLocked(clientType: String): Result<Unit> {
        val sig = currentSignature(clientType)
        val existing = coreSession.getOrNull()
        val restartNeeded = loadedCoreBinder != null &&
            (existing == null || loadedCoreBinder !== existing.asBinder() || loadedSignature != sig)

        _state.value = if (restartNeeded) State.Reloading() else State.Loading()
        if (!fileSystem.isReady()) {
            failedAtResourceRev = sig.resourceRev
            Timber.e("MaaResourceLoader.load() aborted: bundled maa_base.pak unavailable")
            _state.value = State.Failed("Bundled resource pack unavailable", permanent = true)
            return Result.failure(Exception("Resource pack unavailable"))
        }
        Timber.i("MaaCore resources loading, client type=%s restart=%s", clientType, restartNeeded)

        var inCoreLoad = false
        return try {
            useRemoteService(reason = "resource-load") { srv ->
                // 连上时已并行触发，这里幂等等它跑完，保证 Ready 之前特权侧已初始化
                srv.setup()
                srv.setForceFullscreenOnVirtualDisplay(appSettings.forceFullscreenOnVirtualDisplay.value)
                inCoreLoad = true
                val (maa, err) = ensureCoreLoadedLocked(clientType, sig)
                if (err != null || maa == null) {
                    val msg = err ?: "Failed to start MaaCore worker"
                    _state.value = State.Failed(msg)
                    return@useRemoteService Result.failure(Exception(msg))
                }

                loadedRemoteBinder = srv.asBinder()
                _state.value = State.Ready
                Result.success(Unit)
            }
        } catch (e: TimeoutCancellationException) {
            failLoad(e, inCoreLoad, "Resource loading timeout")
        } catch (e: CancellationException) {
            // 调用方被取消（如 viewModelScope），不能把 Loading 留给后来的等待者
            if (_state.value is State.Loading || _state.value is State.Reloading) _state.value = State.NotLoaded
            throw e
        } catch (e: Exception) {
            failLoad(e, inCoreLoad, "Resource loading exception")
        } finally {
            if (restartingCore.getAndSet(false)) {
                when {
                    coreSession.getOrNull() == null -> reset()
                    RemoteServiceManager.state.value !is RemoteServiceManager.ServiceState.Connected ->
                        onRemoteServiceDisconnected()
                }
            }
        }
    }

    private fun failLoad(e: Exception, inCoreLoad: Boolean, fallbackMessage: String): Result<Unit> {
        Timber.e(e, "MaaResourceLoader failed (inCoreLoad=%s)", inCoreLoad)
        val failure = if (inCoreLoad) e else RemoteServiceConnectException(e)
        val permanent = e is WorkerStartException && e.environmentUnsupported
        if (permanent) failedAtResourceRev = fileSystem.revision.value
        _state.value = State.Failed(e.message ?: fallbackMessage, permanent = permanent, cause = failure)
        return Result.failure(failure)
    }

    /** 重启 worker 清空 C++ 进程级单例与旧挂载，虚拟屏与特权进程不动 */
    private suspend fun restartCoreProcessLocked() {
        Timber.i("Restarting MaaCore worker for clean resource reload")
        restartingCore.set(true)
        loadedSignature = null
        try {
            coreSession.restartProcess()
        } catch (e: CancellationException) {
            // 旧 worker 可能还活着，保留身份让下次加载继续重启，不能在它上面叠加载
            throw e
        } catch (e: Exception) {
            Timber.w(e, "restart MaaCore worker failed")
        }
        loadedCoreBinder = null
    }

    /** 资源签名与已加载的不一致时重新加载（由内部统一重启 worker） */
    suspend fun ensureLoaded(clientType: String = chainState.clientType): Result<Unit> {
        return when (val s = _state.value) {
            is State.Ready -> {
                val currentRemote = RemoteServiceManager.getInstanceOrNull()
                val currentCore = coreSession.getOrNull()
                when {
                    currentCore == null || loadedCoreBinder !== currentCore.asBinder() -> {
                        reset()
                        load(clientType)
                    }
                    currentRemote != null && resetIfStale(currentRemote) -> load(clientType)
                    loadedSignature == currentSignature(clientType) -> Result.success(Unit)
                    else -> {
                        Timber.i("Core signature changed, reloading for %s", clientType)
                        load(clientType)
                    }
                }
            }

            is State.Failed -> if (s.permanent && failedAtResourceRev == fileSystem.revision.value) {
                Result.failure(s.cause ?: Exception(s.message))
            } else {
                load(clientType)
            }

            is State.Loading, is State.Reloading -> {
                // 等进行中的那次释放锁再看结果：StateFlow 会合并掉失败后紧跟的 reset，first {} 可能永远等不到终态
                loadMutex.withLock { }
                when (val after = _state.value) {
                    is State.Ready -> ensureLoaded(clientType)
                    is State.Failed -> Result.failure(after.cause ?: Exception(after.message))
                    else -> load(clientType)
                }
            }

            else -> load(clientType)
        }
    }

    /** 已完成资源加载的那个 worker；换过或没加载完返回 null，调用方不能拿新 worker 顶替 */
    fun loadedCoreOrNull(): MaaCoreService? {
        val core = coreSession.getOrNull() ?: return null
        return core.takeIf { it.asBinder() === loadedCoreBinder && loadedSignature != null }
    }

    /** worker 已消失时清零全部状态 */
    fun reset() {
        if (restartingCore.get()) {
            Timber.i("Skip resource reset while worker restart is in progress")
            return
        }
        loadedCoreBinder = null
        loadedSignature = null
        loadedRemoteBinder = null
        _state.value = State.NotLoaded
    }

    fun onCoreProcessDied() {
        if (restartingCore.get() || coreSession.getOrNull() != null) {
            Timber.i("Skip core-died fail mark while worker is restarting or already replaced")
            return
        }
        loadedCoreBinder = null
        loadedSignature = null
        loadedRemoteBinder = null
        _state.value = State.Failed("MaaCore worker died")
    }

    /** 特权断开时 worker 随之退出，清签名等下次重装 */
    fun onRemoteServiceDisconnected() {
        if (restartingCore.get()) return
        loadedRemoteBinder = null
        loadedSignature = null
        _state.value = State.NotLoaded
    }

    /** 已连上的特权进程与加载时不一致时作废 Ready */
    fun resetIfStale(service: RemoteService): Boolean {
        if (_state.value !is State.Ready) return false
        val loaded = loadedRemoteBinder
        if (loaded == null || loaded === service.asBinder()) return false
        Timber.w("Elevated service replaced since resources were loaded, dropping Ready")
        onRemoteServiceDisconnected()
        return true
    }

    /** 覆盖文件或配置变更后标记签名失效，下次 ensureLoaded 自动重启 worker 干净重装 */
    fun invalidate() {
        invalidateCounter.incrementAndGet()
        if (restartingCore.get()) return
        _state.value = State.NotLoaded
    }
}
