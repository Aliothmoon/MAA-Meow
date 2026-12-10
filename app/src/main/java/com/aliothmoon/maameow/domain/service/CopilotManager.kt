package com.aliothmoon.maameow.domain.service

import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.api.CopilotApiService
import com.aliothmoon.maameow.data.model.CopilotConfig
import com.aliothmoon.maameow.data.model.copilot.CopilotListItem
import com.aliothmoon.maameow.data.model.copilot.CopilotOperator
import com.aliothmoon.maameow.data.model.copilot.CopilotTaskData
import com.aliothmoon.maameow.data.model.copilot.PrtsCopilotPage
import com.aliothmoon.maameow.data.model.copilot.PrtsCopilotSetPage
import com.aliothmoon.maameow.data.model.copilot.PrtsCopilotSummary
import com.aliothmoon.maameow.data.repository.CopilotRepository
import com.aliothmoon.maameow.maa.task.MaaTaskParams
import com.aliothmoon.maameow.maa.task.MaaTaskType
import com.aliothmoon.maameow.utils.JsonUtils
import com.aliothmoon.maameow.utils.i18n.LocalizedException
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

data class CopilotSetInfo(
    val id: Int,
    val name: String,
    val description: String,
    val copilotIds: List<Int>,
    val creator: String
)

/** 作业站神秘代码类型 */
enum class CopilotCodeType {
    /** 单个作业 */
    COPILOT,

    /** 作业集 */
    COPILOT_SET,
}

/**
 * 解析后的作业站神秘代码
 * @param ambiguous 旧格式（maa://、纯数字）无法区分作业/作业集；合并后统一当单个作业处理，此标记仅供未来迁移参考
 */
data class CopilotCode(
    val type: CopilotCodeType,
    val id: Int,
    val ambiguous: Boolean = false,
)

sealed class CopilotRequestException(message: String, cause: Throwable? = null) :
    Exception(message, cause) {
    class InvalidInput(val rawInput: String, val isSet: Boolean) :
        CopilotRequestException("invalid input: $rawInput")

    class Network(val isSet: Boolean, val detail: String?, cause: Throwable? = null) :
        CopilotRequestException(detail ?: "network error", cause)

    class NotFound(
        val id: Int,
        val isSet: Boolean,
        val statusCode: Int,
        val apiMessage: String?
    ) : CopilotRequestException("not found: id=$id status=$statusCode message=$apiMessage")

    class JsonError(val isSet: Boolean, detail: String?, cause: Throwable? = null) :
        CopilotRequestException(detail ?: "json error", cause)
}

/** HTTP 状态码或响应体业务码 */
class CopilotStatusException(val code: Int, message: String? = null) :
    Exception(message?.let { "status $code: $it" } ?: "status $code")

/** 作业站请求失败归类，原始异常只进日志 */
sealed interface CopilotFailure {
    data object Offline : CopilotFailure
    data object Timeout : CopilotFailure
    data object Network : CopilotFailure

    /** [code] 为空是返回内容解析不了 */
    data class Server(val code: Int?) : CopilotFailure
    data object Unknown : CopilotFailure

    companion object {
        fun of(e: Throwable): CopilotFailure {
            val chain = generateSequence(e) { it.cause }.take(8).toList()
            // 外层泛化 IOException 可能包着更具体的原因
            return chain.firstNotNullOfOrNull(::specific)
                ?: if (chain.any { it is IOException }) Network else Unknown
        }

        private fun specific(t: Throwable): CopilotFailure? = when (t) {
            is CopilotStatusException -> Server(t.code)
            is UnknownHostException, is ConnectException,
            is NoRouteToHostException, is SSLException -> Offline
            is InterruptedIOException -> Timeout
            is SerializationException -> Server(null)
            else -> null
        }
    }
}

data class OperatorPromotion(
    val elite: Int,
    val level: Int,
)

data class OperatorDisplayItem(
    val name: String,
    /** 组内干员与无练度要求时为空 */
    val promotion: OperatorPromotion?,
    /** 0 为不带技能 */
    val skill: Int,
    /** 1..7 技能等级，8..10 专精 1..3；不带技能时为空 */
    val skillLevel: Int?,
    /** 0 为不带模组，1..5 依次对应 χ γ α Δ β */
    val module: Int?,
    val mismatchReason: OperatorMismatchReason? = null,
)

data class OperatorSummaryData(
    val operators: List<OperatorDisplayItem>,
    val groups: List<Pair<String, List<OperatorDisplayItem>>>,
    val totalCount: Int,
) {
    val isEmpty get() = totalCount == 0

    /** 只生成展示副本，先绑定原始位置的原因，再对独立干员及各组内候选按同一规则稳定排序 */
    fun withMatch(match: OperatorMatch): OperatorSummaryData {
        if (
            match.operators.size != operators.size ||
            match.groups.size != groups.size ||
            groups.indices.any { match.groups[it].size != groups[it].second.size }
        ) return this
        return copy(
            operators = operators.mapIndexed { index, oper ->
                oper.copy(mismatchReason = match.operators[index])
            }.sortedBy { it.matchDisplayOrder },
            groups = groups.mapIndexed { groupIndex, (name, opers) ->
                val reasons = match.groups[groupIndex]
                name to opers.mapIndexed { index, oper ->
                    oper.copy(mismatchReason = reasons[index])
                }.sortedBy { it.matchDisplayOrder }
            },
        )
    }
}

/** 满足在前，同一原因聚合，未拥有最后；sortedBy 保留同档原始顺序 */
private val OperatorDisplayItem.matchDisplayOrder: Int
    get() = when (mismatchReason) {
        null -> 0
        OperatorMismatchReason.MODULE -> 1
        OperatorMismatchReason.SKILL -> 2
        OperatorMismatchReason.LEVEL -> 3
        OperatorMismatchReason.ELITE -> 4
        OperatorMismatchReason.MISSING -> 5
    }

class CopilotManager(
    private val apiService: CopilotApiService,
    private val repository: CopilotRepository,
) {
    companion object {
        /** 旧格式前缀，长期保留解析兼容（见 parseCopilotCode） */
        private const val LEGACY_ID_PREFIX = "maa://"

        /** copilot/query 单页上限 */
        private const val ID_QUERY_LIMIT = 50

        /** 新格式前缀，prts://12345 为作业 */
        private const val NEW_ID_PREFIX = "prts://"

        /** 新格式作业集前缀，prts://s12345 为作业集 */
        private const val NEW_SET_ID_PREFIX = "prts://s"

        private const val BILIBILI_VIDEO_URL = "https://www.bilibili.com/video/"

        /** 同 WPF BVRegex；\b 防止命中 nav12 之类 */
        private val BILIBILI_VIDEO_ID_REGEX =
            Regex("""\b(?:av\d+|bv[a-z0-9]{10})(?:/\?p=\d+)?""", RegexOption.IGNORE_CASE)

        /** χ γ α Δ β */
        private const val MODULE_COUNT = 5
    }

    // ===== 作业解析 =====

    /**
     * 从 PRTS Plus ID 解析作业
     * 支持 parseCopilotCode 的全部格式
     * @return Triple(copilotId, taskData, originalJsonContent)
     */
    suspend fun parseFromId(idString: String): Result<Triple<Int, CopilotTaskData, String>> {
        val trimmed = idString.trim()
        val id = extractCopilotId(trimmed)
            ?: return Result.failure(CopilotRequestException.InvalidInput(trimmed, isSet = false))
        val response = apiService.getCopilot(id).getOrElse {
            return Result.failure(
                CopilotRequestException.Network(
                    isSet = false,
                    detail = it.message,
                    cause = it
                )
            )
        }
        if (response.statusCode != 200 || response.data == null) {
            return Result.failure(missingOrFailure(id, isSet = false, response.statusCode, response.message))
        }
        val content = response.data.content
        if (content.isBlank()) {
            return Result.failure(
                CopilotRequestException.JsonError(
                    isSet = false,
                    detail = "empty content"
                )
            )
        }
        val taskData = parseJson(content).getOrElse {
            return Result.failure(
                CopilotRequestException.JsonError(
                    isSet = false,
                    detail = it.message,
                    cause = it
                )
            )
        }
        // Save to local file
        repository.saveCopilotJson(id, content)
        return Result.success(Triple(id, taskData, content))
    }

    /**
     * 从 JSON 字符串解析作业数据
     */
    fun parseJson(json: String): Result<CopilotTaskData> {
        return runCatching {
            JsonUtils.common.decodeFromString<CopilotTaskData>(json)
        }
    }

    /**
     * 从本地文件解析作业
     */
    suspend fun parseFromFile(filePath: String): Result<Pair<CopilotTaskData, String>> {
        val json = repository.readCopilotJson(filePath)
            ?: return Result.failure(LocalizedException(uiTextOf(R.string.copilot_file_read_error)))
        val taskData = parseJson(json).getOrElse { return Result.failure(it) }
        return Result.success(Pair(taskData, json))
    }

    // ===== 作业集导入 =====

    /**
     * 获取作业集中的所有作业 ID 列表
     */
    suspend fun getCopilotSetInfo(idString: String): Result<CopilotSetInfo> {
        val trimmed = idString.trim()
        val id = extractCopilotId(trimmed)
            ?: return Result.failure(CopilotRequestException.InvalidInput(trimmed, isSet = true))
        val response = apiService.getCopilotSet(id).getOrElse {
            return Result.failure(
                CopilotRequestException.Network(
                    isSet = true,
                    detail = it.message,
                    cause = it
                )
            )
        }
        if (response.statusCode != 200 || response.data == null) {
            return Result.failure(missingOrFailure(id, isSet = true, response.statusCode, response.message))
        }
        val data = response.data
        return Result.success(
            CopilotSetInfo(
                id = data.id,
                name = data.name,
                description = data.description,
                copilotIds = data.copilotIds,
                creator = data.creator
            )
        )
    }

    suspend fun getCopilotSetIds(idString: String): Result<List<Int>> {
        return getCopilotSetInfo(idString).map { it.copilotIds }
    }

    /** 作业站用 HTTP 200 + 业务码 400/404 表示不存在，其余是服务异常 */
    private fun missingOrFailure(id: Int, isSet: Boolean, statusCode: Int, message: String?): CopilotRequestException =
        if (statusCode in 400..499) {
            CopilotRequestException.NotFound(id, isSet, statusCode, message)
        } else {
            CopilotRequestException.Network(isSet, message, statusFailure(statusCode, message))
        }

    private fun statusFailure(statusCode: Int, message: String?): Exception =
        if (statusCode in 400..599) {
            CopilotStatusException(statusCode, message?.ifBlank { null })
        } else {
            SerializationException("unexpected response: status_code=$statusCode")
        }

    suspend fun searchCopilots(query: Map<String, String>): Result<PrtsCopilotPage> {
        val response = apiService.queryCopilots(query).getOrElse { return Result.failure(it) }
        val page = response.data
        if (response.statusCode != 200 || page == null) {
            return Result.failure(statusFailure(response.statusCode, response.message))
        }
        return Result.success(page)
    }

    suspend fun searchCopilotSets(page: Int, limit: Int, keyword: String): Result<PrtsCopilotSetPage> {
        val response = apiService.querySets(page, limit, keyword).getOrElse { return Result.failure(it) }
        val data = response.data
        if (response.statusCode != 200 || data == null) {
            return Result.failure(statusFailure(response.statusCode, response.message))
        }
        return Result.success(data)
    }

    /** 查询结果不按集内顺序，这里还原；已删除或私有的丢掉 */
    suspend fun getCopilotSummaries(ids: List<Int>): Result<List<PrtsCopilotSummary>> {
        val unique = ids.filter { it > 0 }.distinct()
        val found = HashMap<Int, PrtsCopilotSummary>()
        for (chunk in unique.chunked(ID_QUERY_LIMIT)) {
            val page = searchCopilots(
                mapOf(
                    "page" to "1",
                    "limit" to ID_QUERY_LIMIT.toString(),
                    "copilot_ids" to chunk.joinToString(","),
                )
            ).getOrElse { return Result.failure(it) }
            page.data.forEach { found.putIfAbsent(it.id, it) }
        }
        return Result.success(unique.mapNotNull { found[it] })
    }

    // ===== PRTS Plus 评分 =====

    /**
     * 评分作业
     */
    suspend fun rateCopilot(id: Int, isLike: Boolean): Boolean {
        val rating = if (isLike) "Like" else "Dislike"
        val result = apiService.rateCopilot(id, rating)
        return result.isSuccess
    }

    // ===== 任务参数构建 =====

    /** [operBoxDataPath] 为 core 侧路径，非空即启用一图流数据辅助编队 */
    fun buildSingleTask(
        taskType: MaaTaskType,
        filePath: String,
        config: CopilotConfig,
        operBoxDataPath: String? = null,
    ): MaaTaskParams {
        if (taskType == MaaTaskType.PARADOX_COPILOT) {
            return MaaTaskParams(
                type = MaaTaskType.PARADOX_COPILOT,
                params = buildJsonObject {
                    put("filename", filePath)
                }.toString()
            )
        }
        return MaaTaskParams(
            type = taskType,
            params = buildJsonObject {
                put("filename", filePath)
                put("formation", config.formation)
                put("support_unit_usage", if (config.useSupportUnit) config.supportUnitUsage else 0)
                put("add_trust", config.addTrust)
                put("ignore_requirements", config.ignoreRequirements)
                put("loop_times", if (config.loop) config.loopTimes else 1)
                put("use_sanity_potion", config.useSanityPotion)
                if (config.useFormation) {
                    // 与 WPF 一致：1~4 直接透传，0 表示不指定
                    put("formation_index", config.formationIndex)
                }
                operBoxDataPath?.let { put("operbox_data_path", it) }
                userAdditionalParam(config)?.let { put("user_additional", it) }
            }.toString()
        )
    }

    fun buildListTask(
        tabIndex: Int,
        items: List<CopilotListItem>,
        config: CopilotConfig,
        operBoxDataPath: String? = null,
    ): List<MaaTaskParams> {
        // 上游 #16985: 每个作业项携带其在完整列表中的稳定下标 id(从0起), core 据此回传当前执行项,
        // 用于跳过失败作业后仍能把"成功"归属到正确项。坐标系须与 onCopilotTaskSuccess 对全列表取下标一致。
        val indexed = items.withIndex().filter { it.value.isChecked }
        // 保全/其他活动不支持战斗列表（同 WPF）
        if (tabIndex == 2) { // TAB_PARADOX
            return listOf(
                MaaTaskParams(
                    type = MaaTaskType.PARADOX_COPILOT,
                    params = buildJsonObject {
                        // core CopilotConfig{ id, filename } 两字段均必填
                        put("list", buildJsonArray {
                            indexed.forEach { (i, item) ->
                                add(buildJsonObject {
                                    put("id", i)
                                    put("filename", item.filePath)
                                })
                            }
                        })
                    }.toString()
                )
            )
        }

        return listOf(
            MaaTaskParams(
                type = MaaTaskType.COPILOT,
                params = buildJsonObject {
                    put("copilot_list", buildJsonArray {
                        indexed.forEach { (i, item) ->
                            add(buildJsonObject {
                                put("id", i)
                                put("filename", item.filePath)
                                // 不发 nav_name_override，由 core 6.17 起自己从作业文件推导导航 code
                                put("is_raid", item.isRaid)
                            })
                        }
                    })
                    put("formation", config.formation)
                    put(
                        "support_unit_usage",
                        if (config.useSupportUnit) config.supportUnitUsage else 0
                    )
                    put("add_trust", config.addTrust)
                    put("ignore_requirements", config.ignoreRequirements)
                    // 与 WPF 一致：战斗列表模式固定单次消费，不复用单作业循环次数配置
                    put("loop_times", 1)
                    put("use_sanity_potion", config.useSanityPotion)
                    if (config.useFormation) {
                        put("formation_index", config.formationIndex)
                    }
                    operBoxDataPath?.let { put("operbox_data_path", it) }
                    userAdditionalParam(config)?.let { put("user_additional", it) }
                }.toString()
            )
        )
    }

    // ===== 工具方法 =====

    /**
     * 解析作业站神秘代码，识别所有已知格式并提取数字 ID
     * 支持格式: "prts://1234", "prts://s1234", "s1234", "maa://1234", "maa://1234?list=1", "1234"
     */
    fun parseCopilotCode(input: String): CopilotCode? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null

        // 带前缀的格式（从长到短匹配，避免 prts://s 被 prts:// 抢先）
        if (trimmed.startsWith(NEW_SET_ID_PREFIX, ignoreCase = true)) {
            val id = trimmed.drop(NEW_SET_ID_PREFIX.length).toIntOrNull() ?: return null
            return CopilotCode(CopilotCodeType.COPILOT_SET, id)
        }
        if (trimmed.startsWith(NEW_ID_PREFIX, ignoreCase = true)) {
            val id = trimmed.drop(NEW_ID_PREFIX.length).toIntOrNull() ?: return null
            return CopilotCode(CopilotCodeType.COPILOT, id)
        }
        // 支持 maa:// 旧格式
        if (trimmed.startsWith(LEGACY_ID_PREFIX, ignoreCase = true)) {
            val rest = trimmed.drop(LEGACY_ID_PREFIX.length)
            val id = rest.substringBefore("?").substringBefore("/").toIntOrNull() ?: return null
            // maa://1234?list=1 为既有的作业集约定；无参数时类型不明确，默认单个作业
            return if (rest.contains("list=", ignoreCase = true)) {
                CopilotCode(CopilotCodeType.COPILOT_SET, id)
            } else {
                CopilotCode(CopilotCodeType.COPILOT, id, ambiguous = true)
            }
        }
        // s1234 格式作业集
        if (trimmed.length > 1 && (trimmed[0] == 's' || trimmed[0] == 'S')) {
            trimmed.drop(1).toIntOrNull()?.let {
                return CopilotCode(CopilotCodeType.COPILOT_SET, it)
            }
        }
        // 纯数字，类型不明确，默认单个作业
        return trimmed.toIntOrNull()?.let {
            CopilotCode(CopilotCodeType.COPILOT, it, ambiguous = true)
        }
    }

    fun extractVideoUrl(details: String): String {
        if (details.isBlank()) return ""
        val match = BILIBILI_VIDEO_ID_REGEX.find(details) ?: return ""
        return BILIBILI_VIDEO_URL + match.value
    }

    /**
     * 从输入字符串提取 copilot ID（不区分作业/作业集，路由由调用方负责）
     */
    private fun extractCopilotId(input: String): Int? {
        return parseCopilotCode(input)?.id
    }

    /**
     * 获取干员摘要（结构化）
     * 对齐 WPF CopilotModel.Output() 的展示逻辑
     */
    fun getOperatorSummary(data: CopilotTaskData): OperatorSummaryData {
        val operators = data.opers.map { toDisplayItem(it, showPromotion = true) }
        val groups = data.groups.map { group ->
            group.name to group.opers.map { toDisplayItem(it, showPromotion = false) }
        }

        return OperatorSummaryData(
            operators = operators,
            groups = groups,
            totalCount = operators.size + groups.size
        )
    }

    private fun toDisplayItem(oper: CopilotOperator, showPromotion: Boolean): OperatorDisplayItem {
        val req = oper.requirements
        return OperatorDisplayItem(
            name = oper.name,
            promotion = req?.takeIf { showPromotion && (it.elite > 0 || it.level > 0) }
                ?.let { OperatorPromotion(it.elite, it.level) },
            skill = oper.skill,
            skillLevel = req?.skillLevel?.takeIf { oper.skill > 0 && it in 1..10 },
            module = req?.module?.takeIf { it in 0..MODULE_COUNT },
        )
    }

    /** core 只认 name 与 skill，且仅在自动编队时生效；名字由调用方归一化为简中名 */
    private fun userAdditionalParam(config: CopilotConfig): JsonArray? {
        if (!config.formation || !config.addUserAdditional) return null
        val opers = config.userAdditionalOpers.filter { it.name.isNotBlank() }
        if (opers.isEmpty()) return null
        return buildJsonArray {
            opers.forEach { oper ->
                add(buildJsonObject {
                    put("name", oper.name)
                    put("skill", oper.skill.coerceIn(0, 3))
                })
            }
        }
    }
}
