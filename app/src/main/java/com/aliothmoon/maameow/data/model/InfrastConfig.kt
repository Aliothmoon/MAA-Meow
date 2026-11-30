package com.aliothmoon.maameow.data.model


import com.aliothmoon.maameow.data.resource.MaaCoreVersion
import com.aliothmoon.maameow.domain.enums.InfrastMode
import com.aliothmoon.maameow.domain.enums.InfrastRoomType
import com.aliothmoon.maameow.domain.enums.UiUsageConstants
import com.aliothmoon.maameow.maa.task.MaaTaskParams
import com.aliothmoon.maameow.maa.task.MaaTaskType
import com.aliothmoon.maameow.domain.service.MaaVfs
import com.aliothmoon.maameow.utils.JsonUtils
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import timber.log.Timber
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * 基建换班配置
 *
 * 完整迁移自 WPF InfrastTask.cs 和 InfrastSettingsUserControlModel.cs
 * 支持常规模式（Normal）、自定义模式（Custom）和队列轮换模式（Rotation）
 *
 * WPF 源文件:
 * - Model: InfrastTask.cs
 * - ViewModel: InfrastSettingsUserControlModel.cs
 * - View: InfrastSettingsUserControl.xaml
 */
@Serializable
data class InfrastConfig(
    // ============ 基建模式 ============

    /**
     * 基建切换模式
     * 对应 WPF: InfrastMode (enum)
     * - "Normal": 常规模式
     * - "Custom": 自定义基建配置
     * - "Rotation": 队列轮换模式
     */
    val mode: InfrastMode = InfrastMode.Normal,

    // ============ 自定义基建配置（Custom 模式） ============

    /**
     * 当前选择的内置预设 key
     * 对应 WPF: DefaultInfrast (string)
     *
     * - "user_defined": 手动选择文件
     * - 其他值: 对应 custom_infrast 目录下的预设文件名（不含 .json）
     *
     * 选择预设时会自动设置 customInfrastFile
     */
    val defaultInfrast: String = "user_defined",

    /**
     * 自定义基建配置文件的绝对路径
     * 对应 WPF: CustomInfrastFile -> InfrastTask.Filename
     *
     * 预设模式: {resourceDir}/custom_infrast/{preset}.json
     * 手动选择: 用户通过文件选择器指定的路径
     */
    val customInfrastFile: String = "",

    /**
     * 自定义基建计划选择
     * 对应 WPF: CustomInfrastPlanSelect
     *
     * - -1: 根据时间段自动轮换（time rotation）
     * - 0+: 指定计划索引
     */
    val customInfrastPlanSelect: Int = -1,

    // ============ 设施列表（有序） ============

    /**
     * 基建设施优先级列表（有序，含启用状态）
     * 对应 WPF: InfrastItemViewModels (ObservableCollection<DragItemViewModel>)
     *
     * Pair<InfrastRoomType, Boolean>:
     * - first: 设施类型
     * - second: 是否启用
     *
     * 列表顺序代表换班优先级，支持拖拽调整
     */
    val facilities: List<Pair<InfrastRoomType, Boolean>> =
        InfrastRoomType.values.map { it to true },

    // ============ 无人机用途 ============

    /**
     * 无人机使用方式
     * 对应 WPF: UsesOfDrones (string)
     *
     * 选项:
     * - "_NotUse": 不使用无人机
     * - "Money": 龙门币（制造站）
     * - "SyntheticJade": 合成玉（制造站）
     * - "CombatRecord": 作战记录（制造站）
     * - "PureGold": 赤金（贸易站）
     * - "OriginStone": 源石碎片（贸易站）
     * - "Chip": 芯片（贸易站）
     */
    val usesOfDrones: String = "Money",

    // ============ 心情阈值 ============

    /**
     * 宿舍心情阈值（百分比）
     * 对应 WPF: DormThreshold (int, 0-100%)
     *
     * 干员心情低于此值时将被替换下班休息
     * 范围: 0-100（百分比值）
     *
     * 注意:
     * - WPF中DormThreshold是百分比值(0-100)
     * - 传递给MAA Core时需要除以100转换为0.0-1.0浮点数
     * - Rotation模式下此参数不显示和使用
     */
    val dormThreshold: Int = 30,

    // ============ 高级设置 ============

    /**
     * 宿舍空位补信赖
     * 对应 WPF: DormTrustEnabled (bool)
     *
     * 启用后，宿舍有空位时会优先安排信赖未满的干员进入宿舍
     * 注意: Rotation模式下不显示此选项
     */
    val dormTrustEnabled: Boolean = true,

    /**
     * 宿舍是否使用未进驻筛选标签
     * 对应 WPF: DormFilterNotStationedEnabled (bool)
     *
     * 启用后，已在其他设施工作的干员不会被安排进宿舍休息
     * 注意: Rotation模式下不显示此选项
     */
    val dormFilterNotStationedEnabled: Boolean = true,

    /**
     * 制造站搓玉自动补货
     * 对应 WPF: OriginiumShardAutoReplenishment (bool)
     *
     * 启用后，制造站合成玉生产线会自动补充原料（源石碎片）
     */
    val originiumShardAutoReplenishment: Boolean = true,

    /**
     * 会客室留言板领取信用
     * 对应 WPF: receptionMessageBoard (bool)
     *
     * 启用后，会在会客室领取留言板的信用点
     */
    val receptionMessageBoard: Boolean = true,

    /**
     * 会客室线索交流
     * 对应 WPF: ReceptionClueExchange (bool)
     *
     * 启用后，会自动进行线索交流
     */
    val receptionClueExchange: Boolean = true,

    /**
     * 会客室赠送线索
     * 对应 WPF: ReceptionSendClue (bool)
     *
     * 启用后，会自动向好友赠送线索
     */
    val receptionSendClue: Boolean = true,

    /**
     * 继续专精
     * 对应 WPF: ContinueTraining (bool)
     *
     * 启用后，技能专精完成后会继续进行下一个专精任务
     */
    val continueTraining: Boolean = false,

    // ============ 常规模式效率算法（仅 Normal 模式生效） ============

    /**
     * 菲亚梅塔心情恢复开关
     * 对应 WPF: FiammettaRecoveryEnabled (bool)
     *
     * 关闭时 core 不把宿舍前置轮纳入子任务序列，[fiammettaTargets] 一并失效
     */
    val fiammettaRecoveryEnabled: Boolean = false,

    /**
     * 菲亚梅塔恢复目标，最多 3 个，core 取其中心情最低者，顺序无关
     * 仅 [fiammettaRecoveryEnabled] 开启时生效，可选值见 [UiUsageConstants.fiammettaTargetValues]
     */
    val fiammettaTargets: List<String> = UiUsageConstants.defaultFiammettaTargets,

    /** 红松骑士团跨设施组合 */
    val usePinusSylvestris: Boolean = false,

    /** 感知信息跨设施组合，优先度高于人间烟火 */
    val usePerceptionInformation: Boolean = false,

    /** 人间烟火跨设施组合 */
    val useWorldlyPlight: Boolean = false,

    /** 深海猎人跨设施组合，不与红松骑士团同时参与排班 */
    val useAbyssalHunter: Boolean = false,

    /** 周计划，迁移自 WPF InfrastTask.UseWeeklySchedule / WeeklySchedule */
    override val useWeeklySchedule: Boolean = false,
    override val weeklySchedule: Map<String, Boolean> = WeeklyScheduled.ALL_DAYS,

    /**
     * 自定义基建计划的时间段数据（不参与序列化）
     *
     * 由 UI 层解析配置文件后设置，用于 toTaskParams() 时间轮换解析
     * 结构: plans[planIndex] -> periods -> [startTime, endTime]
     */
    @Transient
    val customPlanPeriods: List<List<List<String>>> = emptyList(),

    /**
     * 自定义基建计划名称列表（持久化）
     *
     * 由 UI 层解析 customInfrastFile 后写入，用于任务完成回调自动切换下一个计划时：
     * - list.size 提供 plan 总数（对应 WPF InfrastTask.InfrastPlan.Count）
     * - 元素提供切换后的 plan 名称用于日志输出
     *
     * 列表为空表示 UI 尚未成功解析配置文件，此时自动切换流程会跳过。
     */
    val customPlanNames: List<String> = emptyList()
) : TaskParamProvider, WeeklyScheduled {

    override fun toTaskParams(ctx: TaskParamContext): List<MaaTaskParams> {
        val threshold = dormThreshold / 100.0
        val paramsJson = buildJsonObject {
            put("facility", buildJsonArray {
                availableFacilities().filter { it.second }
                    .map { it.first.name }
                    .forEach {
                        add(JsonPrimitive(it))
                    }
            })
            put("drones", usesOfDrones)
            put("continue_training", continueTraining)
            put("threshold", threshold)
            put("dorm_notstationed_enabled", dormFilterNotStationedEnabled)
            put("dorm_trust_enabled", dormTrustEnabled)
            put("replenish", originiumShardAutoReplenishment)
            put("reception_message_board", receptionMessageBoard)
            put("reception_clue_exchange", receptionClueExchange)
            put("reception_send_clue", receptionSendClue)
            // 始终下发，非 Normal 模式由 core 忽略
            put("fiammetta_recovery_enabled", fiammettaRecoveryEnabled)
            put("fiammetta_targets", buildJsonArray {
                fiammettaTargets
                    .filter { it.isNotBlank() }
                    .distinct()
                    .take(UiUsageConstants.MAX_FIAMMETTA_TARGETS)
                    .forEach { add(JsonPrimitive(it)) }
            })
            put("use_pinus_sylvestris", usePinusSylvestris)
            put("use_perception_information", usePerceptionInformation)
            put("use_worldly_plight", useWorldlyPlight)
            put("use_abyssal_hunter", useAbyssalHunter)
            put("mode", mode.value)
            if (mode == InfrastMode.Custom) {
                put("filename", ctx.vfs.canonicalize(customInfrastFile))
                put("plan_index", resolveCustomPlanIndex(customInfrastFile, ctx.vfs))
            }
        }

        return listOf(MaaTaskParams(MaaTaskType.INFRAST, paramsJson.toString()))
    }

    /**
     * 去重并把缺失的设施类型补为未启用，对应 WPF RefreshInfrastRoomList 的补全分支
     *
     * 只能补缺项，存量 JSON 里的未知房间名会让反序列化抛异常、整份 profiles 回退默认链
     */
    fun normalizedFacilities(): List<Pair<InfrastRoomType, Boolean>> {
        val known = facilities.distinctBy { it.first }
        val missing = InfrastRoomType.values.filterNot { room ->
            known.any { it.first == room }
        }
        return if (missing.isEmpty()) known else known + missing.map { it to false }
    }

    /**
     * 当前 core 认识的设施，用于展示与下发
     *
     * 旧 core 不认识的设施只隐藏不删除，换新 core 后原勾选状态还在
     */
    fun availableFacilities(
        coreVersion: String = MaaCoreVersion.current
    ): List<Pair<InfrastRoomType, Boolean>> = normalizedFacilities().filter {
        MaaCoreVersion.meetsMinimumRequired(it.first.minCoreVersion, coreVersion)
    }

    /** 用可见设施列表回写，被隐藏的设施原样接在末尾 */
    fun withAvailableFacilities(
        available: List<Pair<InfrastRoomType, Boolean>>
    ): InfrastConfig {
        val shown = available.mapTo(HashSet()) { it.first }
        return copy(facilities = available + normalizedFacilities().filterNot { it.first in shown })
    }

    /**
     * 解析自定义基建计划索引
     *
     * 对应 WPF: AsstInfrastTask.SerializeTask 中 plan_index 的解析逻辑
     * - customInfrastPlanSelect >= 0: 直接使用指定索引
     * - customInfrastPlanSelect == -1: 时间轮换，匹配当前时间所在的 period
     */
    private fun resolveCustomPlanIndex(file: String, vfs: MaaVfs): Int {
        if (customInfrastPlanSelect >= 0) return customInfrastPlanSelect

        // customPlanPeriods 由 UI 面板解析后填充, 但它是 @Transient 不持久化。
        // 定时冷启动等未经过配置面板的场景下它为空, 此时直接读文件兜底,
        // 否则时间轮换会恒定回退到班次 0。
        val effectivePeriods = customPlanPeriods.ifEmpty { loadPeriodsFromFile(file, vfs) }
        if (effectivePeriods.isEmpty()) return 0

        val now = LocalTime.now()
        val formatter = DateTimeFormatter.ofPattern("H:mm")

        for ((index, periods) in effectivePeriods.withIndex()) {
            for (period in periods) {
                if (period.size < 2) continue
                val start =
                    runCatching { LocalTime.parse(period[0], formatter) }.getOrNull() ?: continue
                val end =
                    runCatching { LocalTime.parse(period[1], formatter) }.getOrNull() ?: continue
                if (start <= end) {
                    if (now in start..end) return index
                } else {
                    // 跨午夜时间段，如 21:00 - 04:59
                    if (now >= start || now <= end) return index
                }
            }
        }
        return 0
    }

    /**
     * 从自定义基建配置文件读取各计划的时间段。
     *
     * 用于 [resolveCustomPlanIndex] 在 customPlanPeriods 为空时兜底, 保证时间轮换
     * (customInfrastPlanSelect == -1) 在定时冷启动等场景仍能按当前时间正确选班次。
     *
     * 对齐上游 WPF InfrastTask.OnDeserialized: 计划时间段始终以文件为准, 用时即时解析。
     * 文件缺失或解析失败时返回空, 由调用方回退到班次 0。
     */
    private fun loadPeriodsFromFile(file: String, vfs: MaaVfs): List<List<List<String>>> {
        if (file.isBlank()) return emptyList()
        return runCatching {
            val content = vfs.readUtf8(file) ?: return emptyList()
            JsonUtils.common
                .decodeFromString<CustomInfrastConfig>(content)
                .plans.map { it.period }
        }.getOrElse {
            Timber.w(it, "读取自定义基建时间段失败: %s", file)
            emptyList()
        }
    }
}