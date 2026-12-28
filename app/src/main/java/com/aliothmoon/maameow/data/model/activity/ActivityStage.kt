package com.aliothmoon.maameow.data.model.activity

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.math.BigDecimal

/**
 * 活动关卡（UI 使用）
 * 迁移自 WPF ActivityStage
 */
data class ActivityStage(
    val display: String,           // 显示名称 (如 "ME-8")
    val value: String,             // 关卡代码 (如 "ME-8")
    val drop: String? = null,      // 掉落物品 ID
    val orundumEfficiency: BigDecimal? = null,  // 每点理智的合成玉产出，仅搓玉关有
    val unmetCoreVersion: String? = null,  // Core 版本不够时的最低要求
    val activity: StageActivityInfo? = null,  // 所属活动信息
    val activityKey: String = "",  // 活动标识
    val groupActivity: StageActivityInfo? = null,  // 活动组级信息，不受关卡级覆盖
) {
    /**
     * 关卡是否可用（活动进行中）
     */
    val isAvailable: Boolean
        get() = activity?.isOpen ?: true

    companion object {
        /**
         * 从原始数据创建
         */
        fun fromRaw(
            raw: ActivityStageRaw,
            activity: StageActivityInfo?,
            activityKey: String,
            groupActivity: StageActivityInfo?,
            unmetCoreVersion: String? = null,
        ): ActivityStage {
            return ActivityStage(
                display = raw.display,
                value = raw.value,
                // 版本不够不给掉落，免得库存保持拿它当目标
                drop = raw.drop.takeIf { unmetCoreVersion == null },
                orundumEfficiency = (raw.orundumEfficiency as? JsonPrimitive)?.contentOrNull
                    ?.toBigDecimalOrNull()
                    ?.takeIf { unmetCoreVersion == null && it > BigDecimal.ZERO },
                unmetCoreVersion = unmetCoreVersion,
                activity = activity,
                activityKey = activityKey,
                groupActivity = groupActivity,
            )
        }
    }
}
