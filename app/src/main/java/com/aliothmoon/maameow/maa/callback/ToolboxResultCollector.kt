package com.aliothmoon.maameow.maa.callback

import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.data.achievement.AchievementEvents
import com.aliothmoon.maameow.data.achievement.AchievementRepository
import com.aliothmoon.maameow.data.model.RecruitCombination
import com.aliothmoon.maameow.data.model.RecruitOper
import com.aliothmoon.maameow.data.model.RecruitOperOwnership
import com.aliothmoon.maameow.data.model.toolbox.DepotItem
import com.aliothmoon.maameow.data.model.toolbox.OperBoxOperator
import com.aliothmoon.maameow.data.repository.DepotRepository
import com.aliothmoon.maameow.data.repository.DepotSnapshot
import com.aliothmoon.maameow.data.repository.OperBoxRepository
import com.aliothmoon.maameow.data.resource.ResourceDataManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

/** 像素画填色进度 */
data class PixelPaintProgress(val done: Int, val total: Int, val color: Int)

/** [owned] 为 null 时干员箱未同步或为空，一律未知 */
class RecruitOwnedLookup internal constructor(
    private val resourceDataManager: ResourceDataManager,
    /** 基准名 → 潜能（各形态取最大，0 为未知） */
    private val owned: Map<String, Int>?,
) {
    /** 上游显示范围：`tagLevel >= 4 || level == 1` */
    fun of(operId: String, operName: String, level: Int, tagLevel: Int): RecruitOperOwnership {
        val owned = owned ?: return RecruitOperOwnership.Unknown
        if (tagLevel < SHOW_POTENTIAL_TAG_LEVEL && level != ROBOT_STAR) {
            return RecruitOperOwnership.Unknown
        }
        // id 缺失时回退按名查（兼容旧 core）
        val baseName = resourceDataManager.getCharacterById(operId)?.name
            ?: resourceDataManager.normalizeCharacterName(operName)
        val potential = owned[baseName] ?: return RecruitOperOwnership.NotOwned
        return RecruitOperOwnership.Owned(potential.takeIf { it > 0 })
    }

    private companion object {
        const val SHOW_POTENTIAL_TAG_LEVEL = 4
        const val ROBOT_STAR = 1
    }
}

private const val RANK_NOT_OWNED = 0
private const val RANK_OWNED = 1
private const val RANK_UNKNOWN = 2

private fun ownershipRank(ownership: RecruitOperOwnership): Int = when (ownership) {
    RecruitOperOwnership.NotOwned -> RANK_NOT_OWNED
    is RecruitOperOwnership.Owned -> RANK_OWNED
    RecruitOperOwnership.Unknown -> RANK_UNKNOWN
}

/** 对齐上游 OrderByDescending(OperLevel).ThenBy(Potential)，未知单独置后 */
internal val recruitOperOrder: Comparator<RecruitOper> =
    compareByDescending<RecruitOper> { it.starLevel }
        .thenBy { ownershipRank(it.ownership) }
        .thenBy { (it.ownership as? RecruitOperOwnership.Owned)?.potential ?: Int.MAX_VALUE }

/** 工具类任务结果：SubTaskHandler 回调转发，干员识别还被一图流拉取复用 */
class ToolboxResultCollector(
    private val resourceDataManager: ResourceDataManager,
    private val achievementRepository: AchievementRepository,
    private val depotRepository: DepotRepository,
    private val operBoxRepository: OperBoxRepository,
) {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val achievement = DoubleSyncAchievement()

    fun onSessionStart() {
        achievement.clear()
        _pixelPaintProgress.value = null
    }

    /** 像素画填色进度，来自 Core 的 PixelPaintProgress 回调 */
    private val _pixelPaintProgress = MutableStateFlow<PixelPaintProgress?>(null)
    val pixelPaintProgress: StateFlow<PixelPaintProgress?> = _pixelPaintProgress.asStateFlow()

    /** 返回解析结果，免得调用方再解一遍 */
    fun onPixelPaintProgress(details: JSONObject?): PixelPaintProgress? {
        val done = details?.getIntValue("done") ?: return null
        val progress =
            PixelPaintProgress(done, details.getIntValue("total"), details.getIntValue("color"))
        _pixelPaintProgress.value = progress
        return progress
    }

    private val _recruitTags = MutableStateFlow<List<String>>(emptyList())
    val recruitTags: StateFlow<List<String>> = _recruitTags.asStateFlow()

    private val _recruitResults = MutableStateFlow<List<RecruitCombination>>(emptyList())
    val recruitResults: StateFlow<List<RecruitCombination>> = _recruitResults.asStateFlow()

    fun onRecruitTagsDetected(details: JSONObject?) {
        val tags = details?.getJSONArray("tags")
            ?.mapNotNull { it?.toString() }
            ?: return
        _recruitTags.value = tags
    }

    fun onRecruitResult(combos: List<RecruitCombination>) {
        _recruitResults.value = combos
    }

    /** [profileId] 为空读活跃档 */
    fun recruitOwnedLookup(profileId: String? = null): RecruitOwnedLookup {
        val snapshot = operBoxRepository.snapshotOf(profileId)
        if (!snapshot.hasSynced || snapshot.owned.isEmpty()) {
            return RecruitOwnedLookup(resourceDataManager, owned = null)
        }
        val owned = HashMap<String, Int>(snapshot.owned.size)
        snapshot.owned.forEach { owned.merge(baseNameOf(it), it.potential, ::maxOf) }
        return RecruitOwnedLookup(resourceDataManager, owned)
    }

    /** 升变形态同名不同 ID，拥有状态按基准名判 */
    private fun baseNameOf(oper: OperBoxOperator): String =
        resourceDataManager.getCharacterById(oper.id)?.name ?: oper.name

    fun clearRecruit() {
        _recruitTags.value = emptyList()
        _recruitResults.value = emptyList()
    }

    /**
     * @param profileId 开跑时捕获的配置档；识别期间切了档也不会把结果写进新档
     * @return 落库后的快照，未落库为 null
     */
    fun onDepotResult(details: JSONObject?, profileId: String? = null): DepotSnapshot? {
        details ?: return null
        if (!details.getBooleanValue("done")) return null

        val dataStr = details.getString("data") ?: return null
        val dataObj = com.alibaba.fastjson2.JSON.parseObject(dataStr) ?: return null
        val items = dataObj.entries.mapNotNull { (id, value) ->
            val count = (value as? Number)?.toInt() ?: return@mapNotNull null
            if (count > 0) DepotItem(id, count) else null
        }
        // 空结果多半是识别失败，不覆盖旧数据
        if (items.isEmpty()) {
            Timber.w("仓库识别结果为空，跳过落库")
            return null
        }
        val stored = depotRepository.set(items, profileId) ?: return null
        achievement.onDepotSuccess()
        ioScope.launch {
            achievementRepository.report {
                event = AchievementEvents.TOOLBOX_RESULT
                "tool" to "Depot"
                "maxCount" to (items.maxOfOrNull { it.count } ?: 0)
            }
        }
        return stored
    }

    fun onOperBoxResult(details: JSONObject?, profileId: String? = null) {
        details ?: return
        if (!details.getBooleanValue("done")) return

        val ownOpers = details.getJSONArray("own_opers")?.mapNotNull { entry ->
            val obj = entry as? JSONObject ?: return@mapNotNull null
            OperBoxOperator(
                id = obj.getString("id") ?: return@mapNotNull null,
                name = obj.getString("name") ?: "",
                rarity = obj.getIntValue("rarity", 0),
                elite = obj.getIntValue("elite", 0),
                level = obj.getIntValue("level", 0),
                potential = obj.getIntValue("potential", 0),
                own = true,
            )
        } ?: return

        applyOperBoxResult(ownOpers, profileId)
    }

    /** 落库 + 成就，Core 识别与一图流拉取共用 */
    fun applyOperBoxResult(rawOwnOpers: List<OperBoxOperator>, profileId: String? = null) {
        // 空结果多半是识别失败，不覆盖旧数据
        if (rawOwnOpers.isEmpty()) {
            Timber.w("干员箱识别结果为空，跳过落库")
            return
        }
        val roster = resourceDataManager.operators.value
        // 升变形态保留原 ID：core 编队预检按形态 ID 对位，一图流也会给全部形态
        val ownOpers = rawOwnOpers.distinctBy { it.id }
        // 未拥有按基准名判，对齐上游：升变形态同名不同 ID，本地识别只回当前形态，按 ID 判会把基础形态算成未拥有
        val ownedNames = ownOpers.mapTo(HashSet(), ::baseNameOf)

        val notOwned = roster
            .filter { (_, info) -> info.name !in ownedNames }
            .map { (id, info) ->
                OperBoxOperator(
                    id = id,
                    name = info.name,
                    rarity = info.rarity,
                    elite = 0,
                    level = 0,
                    potential = 0,
                    own = false,
                )
            }

        val ownedSorted = ownOpers.sortedWith(
            compareByDescending<OperBoxOperator> { it.rarity }
                .thenByDescending { it.elite }
                .thenByDescending { it.level }
                .thenByDescending { it.potential },
        )
        val notOwnedSorted = notOwned.sortedByDescending { it.rarity }

        operBoxRepository.set(ownedSorted, notOwnedSorted, profileId)
        achievement.onOperSuccess()
        ioScope.launch {
            achievementRepository.report {
                event = AchievementEvents.TOOLBOX_RESULT
                "tool" to "OperBox"
                // 按 ID 判，名字随客户端和显示语言变
                "hasPallas" to ownOpers.any { it.isPallas }
            }
        }
    }

    /** 本会话 Oper+Depot 成功回调后上报 DepotOperBox。 */
    private inner class DoubleSyncAchievement {
        @Volatile
        private var operDone = false

        @Volatile
        private var depotDone = false

        fun clear() {
            operDone = false
            depotDone = false
        }

        fun onOperSuccess() {
            operDone = true
            tryReport()
        }

        fun onDepotSuccess() {
            depotDone = true
            tryReport()
        }

        private fun tryReport() {
            if (!operDone || !depotDone) return
            operDone = false
            depotDone = false
            ioScope.launch {
                achievementRepository.report {
                    event = AchievementEvents.TOOLBOX_RESULT
                    "tool" to "DepotOperBox"
                }
            }
        }
    }
}
