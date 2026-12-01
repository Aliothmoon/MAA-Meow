package com.aliothmoon.maameow.domain.service

import android.os.DeadObjectException
import android.os.IBinder
import com.aliothmoon.maameow.MaaCoreService
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.core.MaaCoreProcessManager
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.data.resource.MaaFileSystem
import com.aliothmoon.maameow.domain.models.ClientResourceProfile
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.manager.RemoteServiceManager.useRemoteService
import com.aliothmoon.maameow.utils.JsonUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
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
    private val coreProcessManager: MaaCoreProcessManager,
) {
    /** 决定 :maacore 内存资源态的唯一签名；任一字段变化即重启 :maacore 从干净进程重装 */
    private data class CoreSignature(
        val profile: String,
        val resourceRev: Int,
        val hotUpdateRev: Int,
        val gamePackages: Map<String, String>,
        val overridesEnabled: Boolean,
        val invalidateSeq: Int,
    )

    private val restartingCore = AtomicBoolean(false)
    private val prewarming = AtomicBoolean(false)
    private val invalidateCounter = AtomicInteger(0)

    private val loadMutex = Mutex()

    /** 已接触过 LoadResource 的 :maacore 进程 binder（中途失败也记为已污染） */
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

    /** 与特权服务启动并行的 :maacore 预热：共用 [ensureCoreLoadedLocked]，失败交由正式 [load] 报错 */
    suspend fun prewarmCore(clientType: String = chainState.clientType) {
        // 旧版遗留文件清掉之前不起 :maacore，见 [purgeLegacyElevatedFilesOnce]
        if (!fileSystem.isReady() || !legacyPurgeMarker.isFile) return
        loadMutex.withLock {
            if (_state.value is State.Ready) return@withLock
            val sig = currentSignature(clientType)
            val existing = coreProcessManager.getOrNull()
            if (existing != null && loadedCoreBinder === existing.asBinder() && loadedSignature == sig) {
                return@withLock
            }
            // 需要重启旧 :maacore 的场景留给正式 load() 处理
            if (loadedCoreBinder != null) return@withLock

            prewarming.set(true)
            if (_state.value is State.NotLoaded || _state.value is State.Failed) {
                _state.value = State.Loading()
            }
            try {
                Timber.i("Prewarming :maacore via VFS in parallel, client type=%s", clientType)
                val remoteBinder = RemoteServiceManager.getInstanceOrNull()?.asBinder()
                val err = ensureCoreLoadedLocked(clientType, sig, remoteBinder).second
                if (err != null) {
                    Timber.w("prewarmCore: %s, will retry on load()", err)
                } else {
                    Timber.i("Prewarming :maacore finished, waiting for remote service bind")
                }
            } catch (e: Exception) {
                Timber.w(e, "prewarmCore failed, will retry on load()")
            } finally {
                prewarming.set(false)
                if (restartingCore.getAndSet(false) && coreProcessManager.getOrNull() == null) {
                    reset()
                }
                if (_state.value is State.Loading) {
                    _state.value = State.NotLoaded
                }
            }
        }
    }

    suspend fun load(clientType: String = chainState.clientType): Result<Unit> =
        loadMutex.withLock { loadLocked(clientType) }

    /**
     * 预热与正式加载共用的唯一 :maacore 装载入口：
     * - 签名未变且同一进程存活时直接重绑特权 binder 复用
     * - 旧进程已被任何旧签名或半途失败污染时统一重启 :maacore，彻底消除热替换与 C++ TaskData 残留
     */
    private suspend fun ensureCoreLoadedLocked(
        clientType: String,
        sig: CoreSignature,
        remoteBinder: IBinder?,
    ): Pair<MaaCoreService?, String?> {
        pathConfig.ensureDirectories()
        val existing = coreProcessManager.getOrNull()
        if (existing != null && loadedCoreBinder === existing.asBinder() && loadedSignature == sig) {
            if (remoteBinder != null) {
                existing.rebindRemoteService(remoteBinder)
            }
            Timber.i(":maacore already loaded for %s, rebound remote service directly", clientType)
            return existing to null
        }

        if (loadedCoreBinder != null) {
            restartCoreProcessLocked()
        }

        val maa = connectAndInitCoreLocked(remoteBinder)
            ?: return null to "Failed to initialize :maacore environment"
        val minPrio = if (appSettings.debugMode.value) android.util.Log.VERBOSE else android.util.Log.WARN
        runCatching { maa.setLogMinPriority(minPrio) }

        // 下发 LoadResource 即视为污染，中途失败下次也会走重启
        loadedCoreBinder = maa.asBinder()
        loadedSignature = null

        val err = loadCoreLayersLocked(maa, clientType, sig)
        if (err != null) {
            return maa to err
        }
        loadedSignature = sig
        return maa to null
    }

    private suspend fun connectAndInitCoreLocked(remoteBinder: IBinder?): MaaCoreService? {
        repeat(2) { attempt ->
            val maa = coreProcessManager.ensureConnected()
            val envOk = try {
                maa.initCoreEnv(
                    fileSystem.overlayPackPath(),
                    pathConfig.rootDir,
                    coreProcessManager.mainProcessToken,
                    remoteBinder,
                )
            } catch (e: DeadObjectException) {
                Timber.w(e, ":maacore died during initCoreEnv (attempt=%d)", attempt + 1)
                false
            }
            if (envOk) return maa
            if (attempt == 0) {
                Timber.w("initCoreEnv failed, restarting :maacore and retrying once")
                restartCoreProcessLocked()
            }
        }
        return null
    }

    private fun loadCoreLayersLocked(
        maa: MaaCoreService,
        clientType: String,
        sig: CoreSignature,
    ): String? {
        val isGlobal = sig.profile.isNotEmpty()
        val gamePackageDir = writeGamePackageLayer(sig.gamePackages)

        // LoadResource 顺序决定覆盖优先级，不能调换：
        // 1. 主资源（内置 maa_base.pak + GitHub/MirrorChyan 资源更新包 Overlay）
        if (!loadVfsLayer(maa, MaaVfsPaths.BASE_ROOT)) {
            return "Failed to load main resource"
        }

        // 2. 紧跟主资源，自定义游戏包名覆盖；失败不能放行
        if (gamePackageDir != null && !loadDiskResIfExists(maa, gamePackageDir)) {
            return "Failed to load game package config"
        }

        // 3. maa.plus 在线热更独立目录（MaaApiService 直接落盘 resource/tasks/tasks.json，供 LoadResource 合并 TaskData）
        loadDiskResIfExists(maa, pathConfig.syncRootDir.absolutePath)

        // 4. 全球服主资源层 -> 全球服 maa.plus 热更层
        if (isGlobal) {
            val globalSub = "global/$clientType/resource"
            if (fileSystem.list(globalSub).isNotEmpty()) {
                loadVfsLayer(maa, MaaVfsPaths.globalRoot(clientType))
            }
            loadDiskResIfExists(maa, File(pathConfig.syncResourceDir, "global/$clientType").absolutePath)
        }

        // 5. Android 特化覆盖层（按需释放默认模板）
        if (sig.overridesEnabled) {
            pathConfig.ensureOverridesTemplate()
            loadDiskResIfExists(maa, pathConfig.overridesDir)
        }
        return null
    }

    private suspend fun loadLocked(clientType: String): Result<Unit> {
        val sig = currentSignature(clientType)
        val existing = coreProcessManager.getOrNull()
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
            useRemoteService { srv ->
                // 连上时已并行触发，这里幂等等它跑完，保证 Ready 之前特权侧已初始化
                srv.setup()
                srv.setForceFullscreenOnVirtualDisplay(appSettings.forceFullscreenOnVirtualDisplay.value)
                purgeLegacyElevatedFilesOnce(srv)
                inCoreLoad = true
                val (maa, err) = ensureCoreLoadedLocked(clientType, sig, srv.asBinder())
                if (err != null || maa == null) {
                    val msg = err ?: "Failed to connect :maacore"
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
            throw e
        } catch (e: Exception) {
            failLoad(e, inCoreLoad, "Resource loading exception")
        } finally {
            if (restartingCore.getAndSet(false)) {
                when {
                    coreProcessManager.getOrNull() == null -> reset()
                    RemoteServiceManager.state.value !is RemoteServiceManager.ServiceState.Connected ->
                        onRemoteServiceDisconnected()
                }
            }
        }
    }

    private fun failLoad(e: Exception, inCoreLoad: Boolean, fallbackMessage: String): Result<Unit> {
        Timber.e(e, "MaaResourceLoader failed (inCoreLoad=%s)", inCoreLoad)
        val failure = if (inCoreLoad) e else RemoteServiceConnectException(e)
        _state.value = State.Failed(e.message ?: fallbackMessage, cause = failure)
        return Result.failure(failure)
    }

    private val legacyPurgeMarker: File
        get() = File(pathConfig.internalMaaDir, ".legacy_elevated_purged_v1")

    /**
     * 旧版 MaaCore 跑在提权进程里，Maa/ 下的 asst.log 等属主是 shell；交给提权侧一次性删掉，之后只由 App UID 写
     * MaaCore 整个进程期间都开着 asst.log，所以要赶在 :maacore 打开它之前删，已在跑的要重启
     */
    private suspend fun purgeLegacyElevatedFilesOnce(srv: RemoteService) {
        if (legacyPurgeMarker.isFile) return
        val deleted = runCatching { srv.purgeLegacyElevatedFiles(pathConfig.rootDir) }
            .onFailure { Timber.w(it, "purgeLegacyElevatedFiles failed, retry on next load") }
            .getOrNull() ?: return
        Timber.i("Purged %d legacy elevated-owned entries", deleted)
        runCatching { legacyPurgeMarker.apply { parentFile?.mkdirs() }.writeText("1") }
        if (deleted > 0 && loadedCoreBinder != null) restartCoreProcessLocked()
    }

    /** 重启 :maacore 清空 C++ 进程级单例与旧 Pack 映射，不影响特权进程与虚拟屏 */
    private suspend fun restartCoreProcessLocked() {
        Timber.i("Restarting :maacore process for clean resource reload")
        restartingCore.set(true)
        loadedCoreBinder = null
        loadedSignature = null
        runCatching { coreProcessManager.restartProcess() }
            .onFailure { Timber.w(it, "restart :maacore failed") }
    }

    private fun loadVfsLayer(maa: MaaCoreService, vfsDir: String): Boolean {
        return maa.LoadResource(vfsDir).also { ok ->
            if (ok) Timber.i("LoadResource (VFS) succeeded: %s", vfsDir)
            else Timber.w("LoadResource (VFS) failed: %s", vfsDir)
        }
    }

    private fun loadDiskResIfExists(maa: MaaCoreService, parentDir: String): Boolean {
        val resDir = File(parentDir, "resource")
        if (!resDir.exists()) {
            Timber.d("Resource directory not found, skipping: %s", resDir.absolutePath)
            return true
        }
        return maa.LoadResource(parentDir).also { ok ->
            if (ok) Timber.i("LoadResource (disk) succeeded: %s", parentDir)
            else Timber.w("LoadResource (disk) failed: %s", parentDir)
        }
    }

    /** 资源签名与已加载的不一致时重新加载（由内部统一重启 :maacore） */
    suspend fun ensureLoaded(clientType: String = chainState.clientType): Result<Unit> {
        return when (val s = _state.value) {
            is State.Ready -> {
                val currentRemote = RemoteServiceManager.getInstanceOrNull()
                val currentCore = coreProcessManager.getOrNull()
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
                Result.failure(Exception(s.message))
            } else {
                load(clientType)
            }

            is State.Loading, is State.Reloading -> {
                if (prewarming.get()) {
                    load(clientType)
                } else {
                    val terminal = _state.first { it is State.Ready || it is State.Failed }
                    if (terminal is State.Ready && loadedSignature == currentSignature(clientType)) {
                        Result.success(Unit)
                    } else if (terminal is State.Ready) {
                        load(clientType)
                    } else {
                        val failed = terminal as State.Failed
                        Result.failure(failed.cause ?: Exception(failed.message))
                    }
                }
            }

            else -> load(clientType)
        }
    }

    /** 已完成资源加载的那个 :maacore；进程换过或没加载完返回 null，调用方不能拿新进程顶替 */
    fun loadedCoreOrNull(): MaaCoreService? {
        val core = coreProcessManager.getOrNull() ?: return null
        return core.takeIf { it.asBinder() === loadedCoreBinder && loadedSignature != null }
    }

    /** :maacore 进程已消失时清零全部状态 */
    fun reset() {
        if (restartingCore.get()) {
            Timber.i("Skip resource reset while :maacore restart is in progress")
            return
        }
        loadedCoreBinder = null
        loadedSignature = null
        loadedRemoteBinder = null
        _state.value = State.NotLoaded
    }

    fun onCoreProcessDied() {
        if (restartingCore.get() || coreProcessManager.getOrNull() != null) {
            Timber.i("Skip core-died fail mark while :maacore is restarting or already rebound")
            return
        }
        loadedCoreBinder = null
        loadedSignature = null
        loadedRemoteBinder = null
        _state.value = State.Failed(":maacore process died")
    }

    /** 特权断开后清签名，下次加载重启 :maacore 避开重建实例 libomp abort */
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

    /** 覆盖文件或配置变更后标记签名失效，下次 ensureLoaded 自动重启 :maacore 干净重装 */
    fun invalidate() {
        invalidateCounter.incrementAndGet()
        if (restartingCore.get()) return
        _state.value = State.NotLoaded
    }

    private fun writeGamePackageLayer(overrides: Map<String, String>): String? {
        val dir = File(pathConfig.gamePackageDir)
        if (overrides.isEmpty()) {
            dir.deleteRecursively()
            return null
        }
        val base = fileSystem.readUtf8("config.json")
            ?: throw IllegalStateException("config.json missing from MaaFileSystem")
        File(dir, "resource/config.json").apply { parentFile?.mkdirs() }
            .writeText(gamePackageConfig(base, overrides))
        return dir.absolutePath
    }

    companion object {
        internal fun gamePackageConfig(base: String, overrides: Map<String, String>): String {
            val config = JsonUtils.common.parseToJsonElement(base).jsonObject
            return JsonObject(
                config + mapOf(
                    "packageName" to JsonObject(overrides.mapValues { JsonPrimitive(it.value) }),
                    "connection" to JsonArray(emptyList()),
                )
            ).toString()
        }
    }
}
