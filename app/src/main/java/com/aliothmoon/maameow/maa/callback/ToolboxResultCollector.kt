package com.aliothmoon.maameow.maa.callback

import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.data.achievement.AchievementEvents
import com.aliothmoon.maameow.data.achievement.AchievementRepository
import com.aliothmoon.maameow.data.model.toolbox.DepotItem
import com.aliothmoon.maameow.data.model.toolbox.OperBoxOperator
import com.aliothmoon.maameow.data.model.toolbox.RecruitCalcResult
import com.aliothmoon.maameow.data.model.toolbox.RecruitOperator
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.atomic.AtomicInteger

/** 像素画填色进度 */
data class PixelPaintProgress(val done: Int, val total: Int, val color: Int)

/**
 * 单个公招干员与干员箱的比对结果。
 *
 * [potential] 只在 [owned] 为 true 时有值；未获得时为 null，由 UI 显示「未获得」标记。
 */
data class RecruitOperOwnership(
    val owned: Boolean,
    val potential: Int?,
)

/**
 * 公招「是否已获得 + 潜能」比对器。
 *
 * 一次取好干员箱，逐个干员查，免得每个干员都读一遍仓库。
 * [ownedNames] 为 null 表示干员箱从未识别过，此时一律判未知——
 * 把「没识别过干员箱」说成「未获得」会误导人，所以不强调。
 *
 * 显示范围对齐上游 ToolboxViewModel.UpdateRecruitResult：组合星级 ≥ 4，或干员本身
 * 是 1 星（支援机械），才在名字后面标后缀；其余星级上游也不标。
 */
class RecruitOwnedLookup internal constructor(
    private val resourceDataManager: ResourceDataManager,
    private val ownedNames: Set<String>?,
    /** 基准名 → 潜能，与 [ownedNames] 同一批数据取出；[ownedNames] 为 null 时为空 */
    private val potentials: Map<String, Int> = emptyMap(),
) {
    /**
     * @param tagLevel 所在组合的星级；与 [level] 一起决定是否在显示范围内
     * @return null 表示未知（干员箱没识别过，或不在上游的显示范围内）
     */
    fun of(operId: String, operName: String, level: Int, tagLevel: Int): RecruitOperOwnership? {
        val owned = ownedNames ?: return null
        if (tagLevel < SHOW_POTENTIAL_TAG_LEVEL && level != ROBOT_STAR) return null
        // 干员 id 认不到就退回按名查（core 旧版本不带 id）；都查不到只能拿原名比
        val baseName = resourceDataManager.getCharacterById(operId)?.name
            ?: resourceDataManager.getCharacterByNameOrAlias(operName)?.name
            ?: operName
        return RecruitOperOwnership(
            owned = baseName in owned,
            potential = potentials[baseName],
        )
    }

    private companion object {
        /** 上游条件 `tagLevel >= 4` */
        const val SHOW_POTENTIAL_TAG_LEVEL = 4

        /** 上游条件 `operLevel == 1`：1 星支援机械单独标 */
        const val ROBOT_STAR = 1
    }
}

/** 同星级内的分组：未获得最前，已获得按潜能升序，未知最后 */
private const val RANK_NOT_OWNED = 0
private const val RANK_OWNED = 1
private const val RANK_UNKNOWN = 2

/** 等干员箱分片装载的上限；装载失败时 isLoaded 永远到不了 true */
private const val ROSTER_WAIT_MS = 30_000L

private fun ownershipRank(owned: Boolean?): Int = when (owned) {
    false -> RANK_NOT_OWNED
    true -> RANK_OWNED
    null -> RANK_UNKNOWN
}

/**
 * 上游排序：星级降序，同星级里未获得的排最前、已拥有的按潜能升序、未知的排最后。
 *
 * 对齐 ToolboxViewModel 的 `OrderByDescending(OperLevel).ThenBy(Potential)`：
 * 未获得记 -1，所以同星级里新的干员总是排在最前面。
 *
 * 未知（干员箱没识别过，或不在上游显示范围内）不能共用 -1：它不是「未获得」，
 * 混进同一档会抢在潜能已知的干员前面，把「未获得」这个重点冲淡。
 */
internal fun <T> recruitOperOrder(
    starLevel: (T) -> Int,
    owned: (T) -> Boolean?,
    potential: (T) -> Int?,
): Comparator<T> = compareByDescending<T> { starLevel(it) }
    .thenBy { ownershipRank(owned(it)) }
    .thenBy { potential(it) ?: 0 }

/** 工具类任务结果：SubTaskHandler 回调转发，干员识别还被一图流拉取复用。 */
class ToolboxResultCollector(
    private val resourceDataManager: ResourceDataManager,
    private val achievementRepository: AchievementRepository,
    private val depotRepository: DepotRepository,
    private val operBoxRepository: OperBoxRepository,
) {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val achievement = DoubleSyncAchievement()

    /** 每次公招结果落库 +1；分片装载完成后据此判断要不要重算 */
    private val recruitGeneration = AtomicInteger(0)

    /**
     * 最近一次公招回调的原始入参；分片装载完成后据此重算，免得「先到结果、后装名单」时
     * 永远停在未知。
     */
    private data class PendingRecruit(val details: JSONObject, val profileId: String?)

    @Volatile
    private var pendingRecruit: PendingRecruit? = null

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

    private val _recruitResults = MutableStateFlow<List<RecruitCalcResult>>(emptyList())
    val recruitResults: StateFlow<List<RecruitCalcResult>> = _recruitResults.asStateFlow()

    fun onRecruitTagsDetected(details: JSONObject?) {
        val tags = details?.getJSONArray("tags")
            ?.mapNotNull { it?.toString() }
            ?: return
        _recruitTags.value = tags
    }

    /**
     * @param profileId 开跑时捕获的配置档；识别期间切了档也不会拿新档的干员箱去比
     * @param owned 调用方已取好的比对器；为 null 时这里自己取（结果会先于日志落库）
     */
    fun onRecruitResult(
        details: JSONObject?,
        profileId: String? = null,
        owned: RecruitOwnedLookup? = null,
    ) {
        details ?: return
        details.getJSONArray("result") ?: return
        val generation = recruitGeneration.incrementAndGet()
        pendingRecruit = PendingRecruit(details, profileId)
        // 名单还在装载就先把结果落库，等装载完再补一次比对
        if (!operBoxRepository.isLoaded.value) {
            ioScope.launch { awaitRosterThenRecompute(generation) }
        }
        publishRecruitResult(details, profileId, owned)
    }

    private fun publishRecruitResult(
        details: JSONObject,
        profileId: String?,
        owned: RecruitOwnedLookup?,
    ) {
        val result = details.getJSONArray("result") ?: return
        val lookup = owned ?: runCatching { recruitOwnedLookup(profileId) }
            .onFailure { Timber.w(it, "公招结果比对干员箱失败，降级为未知") }
            .getOrNull()
        val parsed = result.mapNotNull { entry ->
            val obj = entry as? JSONObject ?: return@mapNotNull null
            val level = obj.getIntValue("level", 0)
            val tags = obj.getJSONArray("tags")?.mapNotNull { it?.toString() } ?: emptyList()
            val opers = obj.getJSONArray("opers")?.mapNotNull { operEntry ->
                val oper = operEntry as? JSONObject ?: return@mapNotNull null
                val operId = oper.getString("id").orEmpty()
                val operName = oper.getString("name") ?: ""
                val operLevel = oper.getIntValue("level", 0)
                val ownership = lookup?.of(operId, operName, operLevel, level)
                RecruitOperator(
                    name = operName,
                    level = operLevel,
                    id = operId,
                    owned = ownership?.owned,
                    potential = ownership?.potential,
                )
            }?.sortedWith(recruitOperOrder({ it.level }, { it.owned }, { it.potential })) ?: emptyList()
            RecruitCalcResult(tags = tags, level = level, operators = opers)
        }
        _recruitResults.value = parsed
    }

    /** 等干员箱分片装载完再补算一次；期间若又有新结果进来就作废 */
    private suspend fun awaitRosterThenRecompute(generation: Int) {
        // 分片装载失败时 isLoaded 永远到不了 true，超时兜底免得协程一直挂着
        val ready = withTimeoutOrNull(ROSTER_WAIT_MS) {
            operBoxRepository.isLoaded.first { it }
        } ?: run {
            Timber.w("等待干员箱装载超时，公招结果保持未知")
            return
        }
        if (!ready) return
        if (recruitGeneration.get() != generation) return
        val pending = pendingRecruit ?: return
        Timber.i("干员箱装载完成，重算公招结果的拥有状态")
        publishRecruitResult(pending.details, pending.profileId, owned = null)
    }

    /**
     * 公招结果比对用的干员箱；[profileId] 为空读活跃档。
     *
     * 未拥有按基准名判，对齐 [applyOperBoxResult]：升变形态同名不同 ID，
     * 按 ID 判会把只解锁了升变形态的干员算成未获得。
     */
    fun recruitOwnedLookup(profileId: String? = null): RecruitOwnedLookup {
        val snapshot = operBoxRepository.snapshotOf(profileId)
        if (!snapshot.hasSynced) {
            return RecruitOwnedLookup(resourceDataManager, ownedNames = null)
        }
        // 潜能按基准名取：同一干员的升变形态潜能共享，不能按形态 id 各记各的
        val potentials = HashMap<String, Int>(snapshot.owned.size)
        val ownedNames = snapshot.owned.mapTo(HashSet()) {
            val baseName = resourceDataManager.getCharacterById(it.id)?.name ?: it.name
            potentials.putIfAbsent(baseName, it.potential)
            baseName
        }
        return RecruitOwnedLookup(resourceDataManager, ownedNames, potentials)
    }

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
        // 空名单一律当识别失败：落库会把整张花名册写成「未拥有」，之后公招也会把已有干员标成新的。
        // 对齐 onDepotResult 的空结果守卫。
        if (rawOwnOpers.isEmpty()) {
            Timber.w("干员箱识别结果为空，跳过落库")
            return
        }
        val roster = resourceDataManager.operators.value
        // 升变形态保留原 ID：core 编队预检按形态 ID 对位，一图流也会给全部形态
        val ownOpers = rawOwnOpers.distinctBy { it.id }
        // 未拥有按基准名判，对齐上游：升变形态同名不同 ID，本地识别只回当前形态，按 ID 判会把基础形态算成未拥有
        val ownedNames = ownOpers.mapTo(HashSet()) {
            resourceDataManager.getCharacterById(it.id)?.name ?: it.name
        }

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
