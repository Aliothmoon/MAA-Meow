package com.aliothmoon.maameow.data.model

import androidx.compose.runtime.Immutable

@Immutable
data class RecruitCombination(
    val starLevel: Int,
    val tags: List<String>,
    /** 已按星级倒序 */
    val opers: List<RecruitOper>
)

@Immutable
data class RecruitOper(
    val starLevel: Int,
    val name: String,
    /** 干员 id（char_xxx_yyy），core 回调里带；缺省为空串表示未知 */
    val id: String = "",
    /**
     * 是否已拥有；null 表示未知（干员箱从未识别过，或不在上游的显示范围内）。
     */
    val owned: Boolean? = null,
    /** 潜能 0–6；只在 [owned] 为 true 时有值，未获得为 null（上游显示 !!! NEW !!!） */
    val potential: Int? = null,
)

@Immutable
data class RecruitTagsLog(
    val label: String,
    val tags: List<String>,
    val kind: RecruitTagsKind,
)

enum class RecruitTagsKind { DETECTED, SELECTED, SPECIAL, ROBOT }
