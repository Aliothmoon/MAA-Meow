package com.aliothmoon.maameow.data.model

import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.resource.ActivityManager
import com.aliothmoon.maameow.data.resource.ResourceStageCode
import com.aliothmoon.maameow.domain.models.DropTarget
import com.aliothmoon.maameow.domain.models.putReportFields
import com.aliothmoon.maameow.maa.task.MaaTaskParams
import com.aliothmoon.maameow.maa.task.MaaTaskType
import com.aliothmoon.maameow.maa.task.TaskSlot
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 未开放关卡重置策略
 *
 * 迁移自 WPF FightStageResetMode
 * - CURRENT: 关卡不在列表中时重置为 ""（当前/上次）
 * - IGNORE: 保持原值不变
 */
@Serializable
enum class StageResetMode {
    CURRENT,
    IGNORE
}

/**
 * 理智作战配置
 *
 * 完整迁移自 WPF FightSettingsUserControlModel.cs
 * 包含常规设置和高级设置的全部配置项
 *
 * WPF 源文件:
 * - ViewModel: FightSettingsUserControlModel.cs (第37-1044行)
 * - View: FightSettingsUserControl.xaml (第21-488行)
 * - Model: FightTask.cs (第19-60行)
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class FightConfig(
    // ============ 常规设置 - 理智消耗 ============

    /**
     * 是否使用理智药
     *
     * 注意: 当使用源石时，此选项自动禁用
     */
    val useMedicine: Boolean = false,

    /**
     * 理智药数量
     *
     * 注意: 使用源石时会自动设为 999
     */
    val medicineNumber: Int = 999,

    /**
     * 是否使用源石
     *
     * 注意: 默认不保存此设置（AllowUseStoneSave=false）
     */
    val useStone: Boolean = false,

    /**
     * 源石数量
     *
     */
    val stoneNumber: Int = 0,

    // ============ 常规设置 - 战斗限制 ============

    /**
     * 是否限制战斗次数
     *
     */
    val hasTimesLimited: Boolean = false,

    /**
     * 最大战斗次数
     *
     * 默认值: 5（WPF 第453行）
     */
    val maxTimes: Int = 5,

    // ============ 常规设置 - 指定掉落 ============

    /**
     * 是否指定材料掉落
     *
     */
    val isSpecifiedDrops: Boolean = false,

    /**
     * 掉落材料 ID
     *
     * 材料列表从资源文件加载，排除特定材料（见 ViewModel 第548-564行）
     */
    val dropsItemId: String = "",

    /** 掉落数量；[isInventoryTarget]=true 时为库存目标。 */
    val dropsQuantity: Int = 5,

    /** true：按库存缺口刷，Start 时由 FightDropsRefresher 重算。 */
    val isInventoryTarget: Boolean = false,

    // ============ 常规设置 - 代理倍率与关卡 ============

    /**
     * 代理倍率
     *
     * 选项: 0(AUTO), 6, 5, 4, 3, 2, 1, -1(不切换)
     * 默认值: 0 (AUTO)
     * 可通过 HideSeries 隐藏
     */
    val series: Int = 0,

    /**
     * 首选关卡
     *
     * 可选关卡代码（如 "1-7"）或从关卡列表选择
     * 支持关卡代码自动转换（如 "龙门币"→"CE"）
     */
    val stage1: String = "",

    /**
     * 备选关卡列表（可动态增删）
     *
     * 迁移自 WPF FightTask.StagePlan（去掉首项主关卡后的剩余项，可为任意数量）
     * 仅在 UseAlternateStage=true 时参与选关；每项为关卡代码，允许为空（代表「当前/上次」，与 WPF 空 StagePlanItem 一致）
     *
     * 注: 取代旧的固定 stage2/stage3/stage4 字段，不做老配置迁移
     *     （ignoreUnknownKeys 静默忽略旧字段，升级后旧备选选择丢失，首选关卡保留）
     */
    val alternateStages: List<String> = emptyList(),

    // ============ 高级设置 - 剿灭相关 ============

    /**
     * 使用自定义剿灭
     *
     */
    val useCustomAnnihilation: Boolean = false,

    /**
     * 剿灭关卡选择
     *
     * 选项: "Annihilation", "Chernobog@Annihilation",
     *       "LungmenOutskirts@Annihilation", "LungmenDowntown@Annihilation"
     */
    val annihilationStage: String = "Annihilation",

    // ============ 高级设置 - 战斗策略 ============

    /**
     * 博朗台模式（节省理智模式）
     *
     * Tooltip: "等待理智恢复后再开始行动，在理智即将溢出时开始作战"
     */
    val isDrGrandet: Boolean = false,

    /**
     * 自定义关卡代码
     *
     * 启用后，关卡选择从下拉框变为文本输入框
     */
    val customStageCode: Boolean = false,

    /**
     * 使用备选关卡
     *
     * 启用后显示 Stage2, Stage3, Stage4
     * 与 HideUnavailableStage 互斥
     */
    val useAlternateStage: Boolean = false,

    // ============ 高级设置 - 保存与显示 ============

    /**
     * 允许保存源石使用
     *
     * 默认值: false（WPF 第728行）
     * 启用前需要弹出警告确认框（见 ViewModel 第728-754行）
     */
    val allowUseStoneSave: Boolean = false,

    /**
     * 使用即将过期的理智药
     */
    val useExpiringMedicine: Boolean = false,

    /**
     * 吃药临期天数 (1-30)
     * 对齐上游 v6.18.0-beta.3：下拉 24h×N 改为手输天数，上限放宽到 30
     */
    val medicineExpireDays: Int = 2,

    /** 与 [useExpiringMedicine] 独立生效；key 不能改回旧名，否则旧版隐藏的 true 会生效 */
    @SerialName("useExpireMedicineForActivityV2")
    val useExpireMedicineForActivity: Boolean = false,

    /**
     * 隐藏不可用关卡
     *
     * 默认值: true（WPF 第769行）
     * 与 UseAlternateStage 互斥
     */
    val hideUnavailableStage: Boolean = true,

    /**
     * 未开放关卡重置策略
     *
     * 迁移自 WPF FightTask.StageResetMode
     * HideUnavailableStage=true 时强制 CURRENT
     * UseAlternateStage=true 时强制 IGNORE
     */
    val stageResetMode: StageResetMode = StageResetMode.CURRENT,

    /**
     * 隐藏代理倍率选择
     *
     * 隐藏常规设置中的代理倍率选择下拉框
     */
    val hideSeries: Boolean = false,

    /**
     * 在刷理智设置中显示自定义基建计划
     *
     * 控制常规设置第4行的基建计划选择是否显示（Grid Row 4）
     * 注意: 暂不迁移此功能
     */
    val customInfrastPlanShowInFightSettings: Boolean = false,

    // ============ 高级设置 - 周计划 ============

    /**
     * 是否启用周计划
     *
     * 迁移自 WPF FightTask.UseWeeklySchedule
     * 启用后仅在 weeklySchedule 中勾选的日期执行该任务
     */
    override val useWeeklySchedule: Boolean = false,

    /**
     * 周计划配置
     *
     * 迁移自 WPF FightTask.WeeklySchedule
     * key 为 DayOfWeek 枚举名（MONDAY~SUNDAY），value 为是否启用
     */
    override val weeklySchedule: Map<String, Boolean> = WeeklyScheduled.ALL_DAYS,

    // TODO 旧档迁移，0.32.0 起连同 migrate() 里的处理一起删除，V2 的 SerialName 保留
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("useExpireMedicineForActivity")
    val legacyUseExpireMedicineForActivity: Boolean? = null,
) : TaskParamProvider, WeeklyScheduled {

    override fun migrate(): FightConfig {
        // 旧版列表里的 CE-6 换成 CE；手动输入的保留，对齐 WPF ResourceStageMigrationConverter
        val config = if (customStageCode) this else withResourcePrefixes()
        // 旧版活动选项嵌在临期药下，只保留原本生效的
        val legacy = legacyUseExpireMedicineForActivity ?: return config
        return config.copy(
            useExpireMedicineForActivity = legacy && useExpiringMedicine,
            legacyUseExpireMedicineForActivity = null,
        )
    }

    /** 关掉手动输入时，列表里只有 CE，手输的 CE-6 一并换过去 */
    fun withCustomStageCode(enabled: Boolean): FightConfig {
        val config = copy(customStageCode = enabled)
        return if (enabled) config else config.withResourcePrefixes()
    }

    private fun withResourcePrefixes(): FightConfig = copy(
        stage1 = ResourceStageCode.fromLegacyListed(stage1),
        alternateStages = alternateStages.map(ResourceStageCode::fromLegacyListed),
    )

    /**
     * 获取实际使用的关卡
     *
     * 根据备选关卡和关卡开放状态自动选择；候选全部未开放时返回 null，
     * 由调用方跳过任务，对齐 WPF GetFightStage：未开放关卡一律不下发 Core
     *
     * 需要 [ActivityManager] 判定关卡开放，故由调用方显式传入 ——
     * 早前这里用 GlobalContext 反向抓依赖，拿不到时会静默跳过全部开放判定、
     * 返回一个可能未开放的关卡，且单测因 Koin 未启动而只覆盖了那条降级分支
     */
    fun getActiveStage(activityManager: ActivityManager): String? {
        // 空串 = 当前/上次，视为可用
        if (stage1.isEmpty()) return ""

        val day = activityManager.getYjDayOfWeek()

        if (!useAlternateStage) {
            return stage1.takeIf { activityManager.isStageOpen(it, day) }
        }

        var candidates = (listOf(stage1) + alternateStages).filter { it.isNotEmpty() }

        // customStageCode 手动输入时跳过此检查仅 CURRENT 重置策略需要按候选列表成员过滤，
        // 故 stageList 延迟到此分支内构建，避免备选/IGNORE 场景每次白白重建整份合并关卡列表
        if (!customStageCode && stageResetMode == StageResetMode.CURRENT) {
            val stageList = activityManager.getMergedStageList(filterByToday = false)
            candidates = candidates.filter { code ->
                stageList.any { it.code == code }
            }
        }

        // 参考 WPF GetFightStage: 从上往下取第一个今日开放的关卡
        // 用 isStageOpen（经 getStageInfo 兜底，对齐 WPF StageManager.IsStageOpen）判定，
        // 而非「候选列表成员 + isOpenToday」；否则主线关卡（如 16-14，不在候选列表）会被误判未开放而跳过
        return candidates.firstOrNull { code -> activityManager.isStageOpen(code, day) }
    }

    /** 自定义剿灭时「当期剿灭」换成所选剿灭 */
    fun resolveAnnihilation(stage: String): String =
        if (stage == "Annihilation" && useCustomAnnihilation) annihilationStage else stage

    /** 实际下发 Core 的关卡，下发与「当前执行」显示共用；null = 无可用关卡 */
    fun getExecutingStage(activityManager: ActivityManager): String? =
        getActiveStage(activityManager)?.let(::resolveAnnihilation)

    /**
     * 验证配置有效性
     */
    fun isValid(): Boolean {
        // 必须至少指定一个关卡
        if (stage1.isEmpty()) return false

        // 如果指定掉落，必须选择材料
        if (isSpecifiedDrops && dropsItemId.isEmpty()) return false

        return true
    }

    override fun toTaskParams(ctx: TaskParamContext): List<MaaTaskParams> {
        val stage = getExecutingStage(ctx.activityManager)
            ?: run {
                ctx.appendLog(
                    uiTextOf(
                        R.string.runlog_fight_stage_unavailable,
                        ctx.node.name,
                        ctx.activityManager.getStageDisplayName(stage1),
                    ),
                    LogLevel.WARNING,
                )
                return emptyList()
            }

        // 理智药和碎石独立判断 (WPF line 721-722)
        val actualMedicine = if (useMedicine) medicineNumber else 0
        val actualStone = if (useStone) stoneNumber else 0

        // 次数: WPF 不限制时使用 Int.MAX_VALUE (line 724)
        val actualTimes = if (hasTimesLimited) maxTimes else Int.MAX_VALUE

        val expireDays = effectiveExpireDays(ctx.activityManager).takeIf { it > 0 }

        // 目标库存：未识别 skip；need≤0 直接不 append，省掉一次空任务往返
        val need = if (isSpecifiedDrops && isInventoryTarget && dropsItemId.isNotBlank()) {
            val synced = if (ctx.profileId.isNullOrEmpty()) {
                ctx.depotRepository.snapshot.value.hasSynced
            } else {
                ctx.depotRepository.hasSynced(ctx.profileId)
            }
            if (!synced) {
                ctx.appendLog(
                    uiTextOf(R.string.runlog_fight_inventory_unavailable, ctx.node.name),
                    LogLevel.WARNING,
                )
                return emptyList()
            }
            val currentCount = if (ctx.profileId.isNullOrEmpty()) {
                ctx.depotRepository.countOf(dropsItemId)
            } else {
                ctx.depotRepository.countOf(dropsItemId, ctx.profileId)
            }
            dropsQuantity - currentCount
        } else {
            null
        }
        if (need != null) {
            val dropName = ctx.itemHelper.getItemInfo(dropsItemId)?.name ?: dropsItemId
            val current = dropsQuantity - need
            if (need <= 0) {
                ctx.appendLog(
                    uiTextOf(
                        R.string.runlog_depot_plan_inventory_enough,
                        ctx.node.name,
                        dropName,
                        current,
                        dropsQuantity,
                    ),
                    LogLevel.TRACE,
                )
                return emptyList()
            }
            ctx.appendLog(
                uiTextOf(
                    R.string.runlog_depot_plan_inventory_insufficient,
                    ctx.node.name,
                    dropName,
                    current,
                    dropsQuantity,
                    need,
                ),
                LogLevel.TRACE,
            )
        }

        val paramsJson = buildJsonObject {
            put("stage", stage)
            put("medicine", actualMedicine)
            expireDays?.let { put("medicine_expire_days", it) }
            put("stone", actualStone)
            put("times", actualTimes)
            put("series", series)
            if (isDrGrandet) {
                put("DrGrandet", true)
            }
            if (isSpecifiedDrops && dropsItemId.isNotBlank()) {
                val dropQty = need ?: dropsQuantity
                put("drops", buildJsonObject {
                    put(dropsItemId, dropQty)
                })
            }
            putReportFields(ctx.report)
        }

        if (isSpecifiedDrops && isInventoryTarget && dropsItemId.isNotBlank()) {
            ctx.dropsRefresher.stage(
                slot = TaskSlot(ctx.node.id, 0),
                target = DropTarget(
                    dropId = dropsItemId,
                    dropCount = dropsQuantity,
                    stage = stage,
                    medicine = actualMedicine,
                    stone = actualStone,
                    series = series,
                    logLabel = ctx.node.name,
                    medicineExpireDays = expireDays,
                    drGrandet = isDrGrandet,
                    report = ctx.report,
                    maxTimes = actualTimes,
                ),
            )
        }

        return listOf(
            MaaTaskParams(
                type = MaaTaskType.FIGHT,
                params = paramsJson.toString(),
            ),
        )
    }

    /**
     * 有效临期天数，对齐 WPF GetMedicineExpireDays
     * 下发参数与日志展示共用，避免两处各算一遍
     */
    fun effectiveExpireDays(activityManager: ActivityManager): Int = maxOf(
        if (useExpiringMedicine) medicineExpireDays.coerceIn(MEDICINE_EXPIRE_DAYS_MIN, MEDICINE_EXPIRE_DAYS_MAX) else 0,
        if (useExpireMedicineForActivity) activityManager.getActivityAwareExpireDays() else 0,
    )

    companion object {
        /** 吃药临期天数范围，对齐上游 v6.18.0-beta.3 的 NumericUpDown Minimum=1 Maximum=30 */
        const val MEDICINE_EXPIRE_DAYS_MIN = 1
        const val MEDICINE_EXPIRE_DAYS_MAX = 30
    }
}