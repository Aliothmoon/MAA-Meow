package com.aliothmoon.maameow.presentation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.RecruitCombination
import com.aliothmoon.maameow.data.model.RecruitOperOwnership

/** 上游满潜画刷 `#66` 前缀 */
private const val FULL_POTENTIAL_ALPHA = 0.4f

private fun bracketed(inner: String): String = "( $inner )"

/** 上游后缀标记，各语言相同不走字符串资源 */
internal val RecruitOperOwnership.badge: String?
    get() = when (this) {
        RecruitOperOwnership.NotOwned -> "!!! NEW !!!"
        RecruitOperOwnership.Unknown -> null
        is RecruitOperOwnership.Owned -> when {
            isFullPotential -> "MAX"
            else -> potential?.toString()
        }
    }

@Immutable
internal data class RecruitOperA11y(
    val starFormat: String,
    val operNotOwned: String,
    val operPotential: String,
    val operPotentialMax: String,
) {
    fun starText(level: Int): String = starFormat.format(level)

    fun oper(name: String, ownership: RecruitOperOwnership): String = when (ownership) {
        RecruitOperOwnership.NotOwned -> operNotOwned.format(name)
        RecruitOperOwnership.Unknown -> name
        is RecruitOperOwnership.Owned -> when {
            ownership.isFullPotential -> operPotentialMax.format(name)
            ownership.potential != null -> operPotential.format(name, ownership.potential)
            else -> name
        }
    }

    fun comboDescription(combo: RecruitCombination): String = buildString {
        append(starText(combo.starLevel)).append(", ")
        append(combo.tags.joinToString(" + "))
        combo.opers.groupBy { it.starLevel }.forEach { (star, group) ->
            append("; ").append(starText(star)).append(": ")
            append(group.joinToString(", ") { oper(it.name, it.ownership) })
        }
    }
}

@Composable
internal fun rememberRecruitOperA11y(): RecruitOperA11y = RecruitOperA11y(
    starFormat = stringResource(R.string.log_a11y_star),
    operNotOwned = stringResource(R.string.log_a11y_recruit_oper_not_owned),
    operPotential = stringResource(R.string.log_a11y_recruit_oper_potential),
    operPotentialMax = stringResource(R.string.log_a11y_recruit_oper_potential_max),
)

@Composable
fun RecruitOperChip(
    name: String,
    operId: String,
    ownership: RecruitOperOwnership,
    modifier: Modifier = Modifier,
    avatarSize: Dp = 18.dp,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    val notOwned = ownership.isNotOwned
    val fullPotential = ownership is RecruitOperOwnership.Owned && ownership.isFullPotential
    val scheme = MaterialTheme.colorScheme
    val inPreview = LocalInspectionMode.current
    val nameColor = when {
        notOwned -> scheme.error
        fullPotential -> contentColor.copy(alpha = FULL_POTENTIAL_ALPHA)
        else -> contentColor
    }
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (notOwned) scheme.errorContainer.copy(alpha = 0.6f) else Color.Transparent)
            .padding(
                horizontal = if (notOwned) 4.dp else 0.dp,
                vertical = if (notOwned) 1.dp else 0.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val avatarModifier = Modifier.size(avatarSize)
        when {
            inPreview -> Box(avatarModifier)
            operId.isNotEmpty() -> OperAvatar(operId = operId, modifier = avatarModifier)
            else -> OperAvatarByName(name = name, modifier = avatarModifier)
        }
        Text(
            text = name,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (notOwned) FontWeight.Bold else null,
            color = nameColor,
            maxLines = 1,
        )
        val suffix = ownership.badge?.let(::bracketed)
        if (suffix != null) {
            Text(
                text = suffix,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (notOwned) FontWeight.Bold else null,
                color = nameColor,
                maxLines = 1,
            )
        }
    }
}

internal fun List<RecruitCombination>.hasRecruitOperLegend(): Boolean =
    any { c -> c.opers.any { it.ownership.isNotOwned || it.ownership.hasPotentialSuffix } }

@Composable
fun RecruitOperLegend(
    combos: List<RecruitCombination>,
    modifier: Modifier = Modifier,
) {
    val hasNotOwned = combos.any { c -> c.opers.any { it.ownership.isNotOwned } }
    val hasPotential = combos.any { c -> c.opers.any { it.ownership.hasPotentialSuffix } }
    if (!hasNotOwned && !hasPotential) return
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (hasNotOwned) {
            Text(
                text = stringResource(R.string.recruit_oper_not_owned_legend),
                style = MaterialTheme.typography.labelSmall,
                color = scheme.error,
            )
        }
        if (hasPotential) {
            Text(
                text = stringResource(R.string.recruit_oper_potential_legend),
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
            )
        }
    }
}
