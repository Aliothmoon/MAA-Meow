package com.aliothmoon.maameow.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import com.aliothmoon.maameow.data.model.toolbox.DepotItem
import com.aliothmoon.maameow.data.preferences.TaskChainState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import timber.log.Timber

/**
 * @param syncTimeMillis 上次全量识别；0=从未识别；merge 不更新
 * @param scanItems 本次识别原值，merge 不动
 * @param prevSyncTimeMillis 上次识别时间；0=无对比基线
 */
@Serializable
data class DepotSnapshot(
    val items: Map<String, Int> = emptyMap(),
    val syncTimeMillis: Long = 0L,
    val scanItems: Map<String, Int> = emptyMap(),
    val prevScanItems: Map<String, Int> = emptyMap(),
    val prevSyncTimeMillis: Long = 0L,
) {
    /** 至少完整识别过一次仓库，掉落累加与缺口重算以此为基线 */
    val hasSynced: Boolean get() = syncTimeMillis > 0L

    fun countOf(itemId: String): Int = items[itemId] ?: 0
}

/** 仓库分片：内存权威，set/merge 同步写内存并排队落盘。 */
class DepotRepository(
    store: DataStore<Preferences>,
    private val taskChainState: TaskChainState,
) {
    private val shards = ProfileShardStore(
        store = store,
        taskChainState = taskChainState,
        keyPrefix = KEY_PREFIX,
        serializer = DepotSnapshot.serializer(),
        empty = ::DepotSnapshot,
    )

    val snapshot: StateFlow<DepotSnapshot> get() = shards.snapshot

    /** 所有配置档的仓库快照，供小工具按配置档切换展示 */
    val snapshots: StateFlow<Map<String, DepotSnapshot>> get() = shards.all

    val isLoaded: StateFlow<Boolean> get() = shards.isLoaded

    fun start() = shards.start()

    fun set(items: List<DepotItem>, profileId: String? = null): DepotSnapshot? {
        val scan = items.associate { it.id to it.count }
        val transform: (DepotSnapshot) -> DepotSnapshot = { current ->
            DepotSnapshot(
                items = scan,
                syncTimeMillis = System.currentTimeMillis(),
                scanItems = scan,
                prevScanItems = current.scanItems,
                prevSyncTimeMillis = if (current.scanItems.isEmpty()) 0L else current.syncTimeMillis,
            )
        }
        return if (profileId.isNullOrEmpty()) shards.mutate(transform) else shards.mutateFor(profileId, transform)
    }

    /** 将单场战斗掉落写入指定配置档（传 null 时退回活跃档） */
    fun merge(drops: List<Pair<String, Int>>, profileId: String? = null): Boolean {
        val valid = drops.filter { (itemId, add) -> add > 0 && !shouldExclude(itemId) }
        // 整关只掉排除集（如声望、家具零件）时无须记账，不算失败
        if (valid.isEmpty()) return true
        var noBaseline = false
        val transform: (DepotSnapshot) -> DepotSnapshot = { current ->
            // 没有识别基线时累加只会得到残缺数据，留空让消费侧按无数据处理
            noBaseline = !current.hasSynced
            if (noBaseline) {
                current
            } else {
                val merged = current.items.toMutableMap()
                for ((itemId, add) in valid) {
                    merged[itemId] = (merged[itemId] ?: 0) + add
                }
                current.copy(items = merged)
            }
        }
        val targetId = profileId?.takeIf { it.isNotEmpty() } ?: taskChainState.profileId.value
        val changed = shards.mutateForChanged(targetId, transform)
        // 无基线是正常状态，不算写入失败
        if (noBaseline) return true
        if (!changed) {
            Timber.w("掉落未写入仓库：配置档已删除（profileId=%s, items=%d）", targetId, valid.size)
        }
        return changed
    }

    fun countOf(itemId: String): Int = snapshot.value.countOf(itemId)

    /** 按指定配置档读，避免运行中切档串读 */
    fun snapshotOf(profileId: String?): DepotSnapshot =
        if (profileId.isNullOrEmpty()) snapshot.value
        else shards.all.value[profileId] ?: DepotSnapshot()

    fun countOf(itemId: String, profileId: String?): Int = snapshotOf(profileId).countOf(itemId)

    fun hasSynced(profileId: String?): Boolean = snapshotOf(profileId).hasSynced

    private fun shouldExclude(itemId: String): Boolean =
        itemId.isEmpty() || !itemId.all { it in '0'..'9' } || itemId in EXCLUDED_ITEM_IDS

    companion object {
        private const val KEY_PREFIX = "depot_"

        private val Context.depotStore: DataStore<Preferences> by preferencesDataStore(
            name = "depot",
            corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
        )

        fun create(context: Context, taskChainState: TaskChainState) =
            DepotRepository(context.depotStore, taskChainState)

        private val EXCLUDED_ITEM_IDS = setOf(
            "3401",
            "3112", "3113", "3114",
            "5001",
        )
    }
}
