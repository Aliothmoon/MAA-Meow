package com.aliothmoon.maameow.presentation.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import org.koin.core.context.GlobalContext

/** 上游 `pot == 6` 时显示 MAX，满潜干员不需要再招 */
internal const val FULL_POTENTIAL = 6

/** 上游满潜画刷是同色 40% 透明度（`#66` 前缀），用来把「已经满潜」压暗 */
private const val FULL_POTENTIAL_ALPHA = 0.4f

/** 上游后缀括号内外都带空格：`银灰 ( 3 )` */
internal fun bracketed(inner: String): String = " ( $inner )"

/**
 * 公招结果里的单个干员：头像 + 名字 + 潜能后缀。
 *
 * 后缀对齐上游 ToolboxViewModel.UpdateRecruitResult：
 * - 已获得 → ` ( 潜能 )`，满潜 → ` ( MAX )`
 * - 未获得 → ` ( !!! NEW !!! )`，并标红
 * - 未知（[owned] 为 null）→ 不加后缀
 *
 * [owned] 三态：true 已获得 / false 未获得 / null 未知（干员箱没识别过，或不在上游的显示范围内）。
 * 只有 false 才标红——把「没识别过干员箱」说成未获得会误导人。
 *
 * [operId] 为空串时（core 旧版本不带 id）退化成按名取头像。
 */
@Composable
fun RecruitOperChip(
    name: String,
    operId: String,
    owned: Boolean?,
    potential: Int? = null,
    modifier: Modifier = Modifier,
    avatarSize: Dp = 18.dp,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    val notOwned = owned == false
    val fullPotential = owned == true && potential == FULL_POTENTIAL
    val scheme = MaterialTheme.colorScheme
    // 预览环境里没有 Koin（OperAvatar 默认 koinInject 会抛），头像留空位、只显示名字；
    // 正式运行一定已 startKoin，这里走不到。
    val koin = remember { GlobalContext.getOrNull() }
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
            koin == null -> Box(avatarModifier)
            operId.isNotEmpty() -> OperAvatar(operId = operId, modifier = avatarModifier, loader = koin.get())
            else -> OperAvatarByName(name = name, modifier = avatarModifier, resourceDataManager = koin.get())
        }
        Text(
            text = name,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (notOwned) FontWeight.Bold else null,
            color = nameColor,
            maxLines = 1,
        )
        val suffix = when {
            notOwned -> bracketed(stringResource(R.string.recruit_oper_new))
            fullPotential -> bracketed(stringResource(R.string.recruit_oper_potential_max))
            owned == true && potential != null ->
                bracketed(stringResource(R.string.recruit_oper_potential, potential))
            else -> null
        }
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
