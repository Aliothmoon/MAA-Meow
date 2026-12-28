package com.aliothmoon.maameow.data.resource

import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.models.ClientResourceProfile
import com.aliothmoon.maameow.domain.models.GameMetadataKey
import com.aliothmoon.maameow.domain.service.GameMetadataGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * 界面用的本地游戏数据：干员、公招 Tag、肉鸽推荐、地图、材料、活动关卡
 *
 * 直接从 [MaaFileSystem] 只读映射读取，不依赖解压、提权服务或联网
 * 按「客户端档 + 显示语言 + 资源版本 + 热更版本」加载，同一档不重复解析
 */
class GameMetadataLoader(
    private val resourceDataManager: ResourceDataManager,
    private val itemHelper: ItemHelper,
    private val activityManager: ActivityManager,
    private val hotUpdateSync: HotUpdateSync,
    private val fileSystem: MaaFileSystem,
    private val chainState: TaskChainState,
    private val appSettings: AppSettingsManager,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val templateImageLoaders: List<TemplateImageLoader> = emptyList(),
) : GameMetadataGate {

    sealed interface State {
        data object Idle : State
        data class Loading(val key: GameMetadataKey) : State
        data class Ready(val key: GameMetadataKey) : State
        data class Failed(val key: GameMetadataKey, val error: Throwable) : State
    }

    private val started = AtomicBoolean(false)

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    // 失败档靠它重放
    private val retryToken = MutableStateFlow(0)

    // 只在收集协程里读写：(clientType, revision)
    private var loadedItemsKey: Pair<String, Int>? = null

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            // 未读盘时 clientType 会先落到 Official
            chainState.isLoaded.first { it }
            combine(targetFlow(), retryToken) { key, _ -> key }
                .conflate()
                .collect { key ->
                    if (key == null) _state.value = State.Idle else load(key)
                }
        }
    }

    /** 每次收集都现读各来源，不会落后于调用方刚做的切换 */
    private fun targetFlow(): Flow<GameMetadataKey?> = combine(
        fileSystem.revision,
        chainState.clientTypeFlow.map(ClientResourceProfile::metadataClient),
        appSettings.displayLanguageFlow,
        hotUpdateSync.revision,
    ) { revision, client, language, hotUpdate ->
        GameMetadataKey(client, language, revision, hotUpdate)
    }.distinctUntilChanged()

    private suspend fun load(key: GameMetadataKey) {
        if (_state.value == State.Ready(key)) return
        // 热更后缺图记忆作废
        templateImageLoaders.forEach { it.invalidateMissing() }
        _state.value = State.Loading(key)
        val mark = TimeSource.Monotonic.markNow()
        val itemsKey = key.clientType to key.revision
        val reloadItems = loadedItemsKey != itemsKey
        // 换服会使旧表失效。新服加载失败后切回旧服也必须重读。
        if (reloadItems) loadedItemsKey = null
        // 活动关卡单独兜错，不连累干员表
        runCatching { activityManager.load(key.clientType, hotUpdateSync.stageActivity()) }
            .onFailure { Timber.e(it, "Activity data load failed: %s", key) }
        var itemsLoaded = false
        try {
            coroutineScope {
                launch { resourceDataManager.load(key.clientType, key.language, key.revision) }
                // 物品名称随客户端资源档变化，换服或换资源版本都要重载
                if (reloadItems) launch { itemsLoaded = itemHelper.load(key.clientType) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "UI metadata load failed: %s", key)
            _state.value = State.Failed(key, e)
            return
        }
        if (itemsLoaded) loadedItemsKey = itemsKey
        _state.value = State.Ready(key)
        Timber.i("UI metadata ready %s in %dms", key, mark.elapsedNow().inWholeMilliseconds)
    }

    override suspend fun awaitCurrent(timeout: Duration): Boolean {
        val ready = withTimeoutOrNull(timeout) {
            chainState.isLoaded.first { it }
            retryIfFailed()
            combine(targetFlow(), _state) { want, have ->
                when {
                    want != null && have == State.Ready(want) -> true
                    want != null && have is State.Failed && have.key == want -> false
                    else -> null
                }
            }.filterNotNull().first()
        } ?: false
        if (!ready) {
            Timber.w("UI metadata not ready: %s", _state.value)
        }
        return ready
    }

    /** 先改成 Loading 再重放，等待方不会撞上旧的 Failed 立即返回 */
    private fun retryIfFailed() {
        val failed = _state.value as? State.Failed ?: return
        if (_state.compareAndSet(failed, State.Loading(failed.key))) {
            retryToken.update { it + 1 }
        }
    }
}
