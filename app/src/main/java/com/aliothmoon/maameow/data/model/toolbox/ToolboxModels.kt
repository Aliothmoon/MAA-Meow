package com.aliothmoon.maameow.data.model.toolbox

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/**
 * 公招识别结果 —— 一组标签组合对应的干员列表
 */
data class RecruitCalcResult(
    val tags: List<String>,
    val level: Int,
    val operators: List<RecruitOperator>,
)

data class RecruitOperator(
    val name: String,
    val level: Int,
    /** 干员 id（char_xxx_yyy），core 回调里带；缺省为空串表示未知 */
    val id: String = "",
    /**
     * 是否已拥有；null 表示未知（干员箱从未识别过，或不在上游的显示范围内）。
     */
    val owned: Boolean? = null,
    /** 潜能 0–6；只在 [owned] 为 true 时有值，未获得为 null（上游显示 !!! NEW !!!） */
    val potential: Int? = null,
)

/**
 * 仓库物品
 */
data class DepotItem(
    val id: String,
    val count: Int,
)

/**
 * 干员识别结果（可持久化）
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class OperBoxOperator(
    val id: String,
    val name: String,
    val rarity: Int,
    val elite: Int,
    val level: Int,
    val potential: Int,
    val own: Boolean,
    /** 主技能等级 1–7，只有一图流数据有，core 识别路径为 null */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val mainSkillLevel: Int? = null,
    // 全局 encodeDefaults 为真，不排除会给每个干员写两个空数组
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val skills: List<OperBoxSkill> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val equips: List<OperBoxEquip> = emptyList(),
) {
    val hasTrainingData: Boolean
        get() = mainSkillLevel != null || skills.isNotEmpty() || equips.isNotEmpty()

    /** 帕拉斯在干员识别里有彩蛋显示，对齐上游 ToolboxViewModel.Operator.IsPallas */
    val isPallas: Boolean get() = id == PALLAS_ID

    companion object {
        const val PALLAS_ID = "char_485_pallas"
    }
}

/** 技能专精，[level] 0–3 */
@Serializable
data class OperBoxSkill(
    val id: String,
    val level: Int,
)

/** 模组，[type] 为分支 X / Y */
@Serializable
data class OperBoxEquip(
    val id: String,
    val type: String,
    val level: Int,
)
