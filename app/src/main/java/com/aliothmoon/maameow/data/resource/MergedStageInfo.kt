package com.aliothmoon.maameow.data.resource

import androidx.annotation.StringRes
import com.aliothmoon.maameow.data.model.activity.StageActivityInfo
import java.math.BigDecimal
import java.time.DayOfWeek

/**
 * 合并关卡信息（用于统一查找）
 */
data class MergedStageInfo(
    val code: String,                               // 关卡代码 (value)
    val displayName: String,                        // 显示名称
    val openDays: List<DayOfWeek> = emptyList(),    // 空 = 每天开放
    val activity: StageActivityInfo? = null,        // 活动信息
    val drop: String? = null,                       // 掉落物品 ID
    val orundumEfficiency: BigDecimal? = null,      // 每点理智的合成玉产出，仅搓玉关有
    val unmetCoreVersion: String? = null,           // Core 版本不够时的最低要求
    @StringRes val tipRes: Int? = null,             // 关卡提示信息
    val dropGroups: List<List<String>> = emptyList(), // 分组掉落物品 ID（技能书、芯片/芯片组等）
    val weightedDrops: Map<String, Int> = emptyMap() // 折算成一个总数的掉落，物品 ID → 权重
) {
    /**
     * 检查关卡在指定日期是否开放
     * 迁移自 WPF StageManager.IsStageOpen
     */
    fun isStageOpen(dayOfWeek: DayOfWeek): Boolean {
        activity?.let {
            if (it.isOpen) return true                    // 活动进行中 → 开放
            if (!it.isResourceCollection) return false    // 非资源收集的过期活动 → 关闭
        }
        // 永久关卡按 openDays 判断
        return openDays.isEmpty() || dayOfWeek in openDays
    }
}