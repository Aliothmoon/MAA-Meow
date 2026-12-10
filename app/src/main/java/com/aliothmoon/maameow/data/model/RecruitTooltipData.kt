package com.aliothmoon.maameow.data.model

import androidx.compose.runtime.Immutable

@Immutable
data class RecruitCombination(
    val starLevel: Int,
    val tags: List<String>,
    /** 已按星级倒序 */
    val opers: List<RecruitOper>
)

const val RECRUIT_FULL_POTENTIAL = 6

@Immutable
sealed interface RecruitOperOwnership {
    /** 干员箱未同步或为空，或不在上游显示范围 */
    data object Unknown : RecruitOperOwnership

    data object NotOwned : RecruitOperOwnership

    /** [potential] 未知时为 null */
    @Immutable
    data class Owned(val potential: Int? = null) : RecruitOperOwnership {
        val isFullPotential: Boolean
            get() = potential != null && potential >= RECRUIT_FULL_POTENTIAL
    }

    val isNotOwned: Boolean get() = this is NotOwned

    val hasPotentialSuffix: Boolean get() = this is Owned && potential != null
}

@Immutable
data class RecruitOper(
    val starLevel: Int,
    val name: String,
    /** 旧 core 不带 id 时为空串 */
    val id: String = "",
    val ownership: RecruitOperOwnership = RecruitOperOwnership.Unknown,
)

@Immutable
data class RecruitTagsLog(
    val label: String,
    val tags: List<String>,
    val kind: RecruitTagsKind,
)

enum class RecruitTagsKind { DETECTED, SELECTED, SPECIAL, ROBOT }
