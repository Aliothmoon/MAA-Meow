package com.aliothmoon.maameow.presentation.view.panel.common

import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.resource.StageAliasMapper
import com.aliothmoon.maameow.data.resource.StageGroup
import com.aliothmoon.maameow.data.resource.StageInfo
import com.aliothmoon.maameow.presentation.clearInputFocus
import com.aliothmoon.maameow.presentation.components.GuideAnchor
import com.aliothmoon.maameow.presentation.components.ITextFieldWithFocus
import com.aliothmoon.maameow.presentation.components.LocalGuideHighlight
import com.aliothmoon.maameow.presentation.components.guideHighlight
import com.aliothmoon.maameow.theme.MaaAnimatedVisibility

/**
 * 已选关卡徽章：主色底、白字、圆角
 * 与选关状态卡片「当前执行」徽章共用同一样式
 */
@Composable
internal fun StageBadge(
    text: String,
    modifier: Modifier = Modifier
) {
    Surface(
        color = MaterialTheme.colorScheme.primary,
        shape = RoundedCornerShape(4.dp),
        modifier = modifier
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
        )
    }
}

/**
 * 关卡代码 → 展示文案（选关徽章、计划摘要等唯一入口）：
 * - 空串 → [emptyLabel]（默认「当前/上次」）
 * - 否则在 [stageGroups] 里查 displayName，再查常驻与剿灭映射（含不在列表里的自定义剿灭），都没有回退代码本身
 */
@Composable
fun stageDisplayName(
    code: String,
    stageGroups: List<StageGroup>,
    emptyLabel: String = stringResource(R.string.panel_fight_stage_reset_current),
): String = when {
    code.isEmpty() -> emptyLabel
    else -> stageGroups.firstNotNullOfOrNull { group ->
        group.stages.firstOrNull { it.code == code }?.displayName
    } ?: StageInfo.displayNameRes(code)?.let { stringResource(it) } ?: code
}

/**
 * 分组关卡选择按钮组（可折叠）
 * 标题行：左侧区块名，右侧「已选关卡」徽章 + 展开/收起箭头；点击标题行切换折叠
 * 展开后显示分组标题 + 每个分组下的关卡自动换行平铺
 * 默认折叠
 *
 * 传 [customLabel] 时列表末尾多一个自定义入口（如库存保持的「自定义关卡」），
 * 选中后由调用方决定在哪放出输入框；[customSelected] 只负责它的选中态
 */
@Composable
internal fun GroupedStageButtonGroup(
    label: String,
    selectedValue: String,
    stageGroups: List<StageGroup>,
    onItemSelected: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** 选关到实际下发关卡的转换（如自定义剿灭），按钮与徽章都显示转换后的关卡 */
    resolveStage: (String) -> String = { it },
    onRemove: (() -> Unit)? = null,
    customLabel: String? = null,
    customSelected: Boolean = false,
    onCustomSelected: (() -> Unit)? = null,
    emptyLabel: String = stringResource(R.string.panel_fight_stage_reset_current),
    /** 演示指到选关时，折叠描标题行，展开描目标关卡 */
    guided: Boolean = false,
    /** 展开选关列表前清除当前输入焦点并收起软键盘，避免抽屉场景键盘遮挡展开内容与下方输入框 */
    clearFocusOnExpand: Boolean = false,
    dragHandle: (@Composable () -> Unit)? = null,
    /** 变化时收起 */
    collapseSignal: Int = 0,
    onExpandedChange: ((Boolean) -> Unit)? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(collapseSignal) { if (collapseSignal != 0) expanded = false }
    val currentOnExpandedChange by rememberUpdatedState(onExpandedChange)
    DisposableEffect(expanded) {
        currentOnExpandedChange?.invoke(expanded)
        onDispose { if (expanded) currentOnExpandedChange?.invoke(false) }
    }
    val focusManager = LocalFocusManager.current
    val hostView = LocalView.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val selectedDisplay = stageDisplayName(resolveStage(selectedValue), stageGroups, emptyLabel)
    val guideKey = LocalGuideHighlight.current
        ?.takeIf { guided && it.anchor == GuideAnchor.STAGE_ITEM }?.key

    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier.bringIntoViewOnExpand(expanded),
    ) {
        // 折叠标题行
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .guideHighlight(guideKey != null && !expanded, corner = 4.dp)
                .clip(RoundedCornerShape(4.dp))
                .clickable {
                    if (clearFocusOnExpand && !expanded) {
                        clearInputFocus(focusManager, hostView, keyboardController)
                    }
                    expanded = !expanded
                }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            dragHandle?.invoke()
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            StageBadge(text = selectedDisplay)
            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
            if (onRemove != null) {
                CollapsibleRowTrailing(onRemove)
            }
        }

        // 分组内容（折叠时隐藏）
        MaaAnimatedVisibility(
            visible = expanded,
            enter = expandVertically(),
            exit = shrinkVertically()
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                stageGroups.forEach { group ->
                    // TODO: i18n — 用 group.isPermanent 替代硬编码字符串比较
                    val displayTitle = if (group.isPermanent) {
                        stringResource(R.string.panel_fight_stage_group_permanent)
                    } else {
                        group.title
                    }
                    // 分组标题
                    Text(
                        text = displayTitle,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        // TODO: i18n — 用 group.isPermanent 替代硬编码字符串比较
                        color = if (group.isPermanent) Color(0xFF388E3C) else Color(0xFFE65100),
                        modifier = Modifier.padding(top = 4.dp)
                    )

                    // 分组内的关卡（自动换行平铺）
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        group.stages.forEach { stage ->
                            val isSelected = !customSelected && stage.code == selectedValue
                            val resolved = resolveStage(stage.code)
                            StagePill(
                                text = if (resolved == stage.code) {
                                    stage.displayName
                                } else {
                                    stageDisplayName(resolved, stageGroups, emptyLabel)
                                },
                                selected = isSelected,
                                open = stage.isOpenToday,
                                onClick = { onItemSelected(stage.code) },
                                modifier = Modifier.guideHighlight(guideKey == stage.code, corner = 16.dp),
                            )
                        }
                    }
                }

                // 自定义入口：手输代码或别名，样式与上面的关卡胶囊一致
                if (customLabel != null) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp)
                    ) {
                        StagePill(
                            text = customLabel,
                            selected = customSelected,
                            open = true,
                            onClick = { onCustomSelected?.invoke() },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StagePill(
    text: String,
    selected: Boolean,
    open: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
        color = when {
            selected -> MaterialTheme.colorScheme.primary
            !open -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.38f)
            else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
        },
        shape = RoundedCornerShape(16.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = when {
                selected -> MaterialTheme.colorScheme.onPrimary
                !open -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f)
                else -> MaterialTheme.colorScheme.onSurface
            },
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
        )
    }
}

@Composable
internal fun StageRow(
    onRemove: (() -> Unit)?,
    dragHandle: (@Composable () -> Unit)? = null,
    content: @Composable RowScope.() -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        dragHandle?.invoke()
        content()
        if (onRemove != null) {
            CollapsibleRowTrailing(onRemove)
        }
    }
}

@Composable
private fun CollapsibleRowTrailing(
    onRemove: () -> Unit,
) {
    IconButton(
        onClick = onRemove,
        modifier = Modifier.size(36.dp)
    ) {
        Icon(
            imageVector = Icons.Default.Close,
            contentDescription = stringResource(R.string.panel_fight_remove_stage),
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(20.dp)
        )
    }
}

/**
 * 关卡代码输入框
 * 支持别名自动映射：失去焦点时自动转换别名为实际关卡代码
 *
 * 例如：龙门币 → CE-6，经验 → LS-6
 *
 * @param commitOnChange 为 true 时每敲一下就原样回写（别名不在这里映射，留给调用方
 *   在读取时做），因为面板里有「保存」按钮，只靠失焦提交会漏掉最后一次输入
 */
@Composable
internal fun StageInputField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    stageCodes: List<String>,
    modifier: Modifier = Modifier,
    commitOnChange: Boolean = false
) {
    var textValue by remember(value) { mutableStateOf(value) }
    var showConvertedHint by remember { mutableStateOf(false) }
    var convertedCode by remember { mutableStateOf("") }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        ITextFieldWithFocus(
            value = textValue,
            onValueChange = { newValue ->
                textValue = newValue
                // 原样回写：这里映射别名的话，敲「龙门币」敲到一半就被替换成 CE-6 了
                if (commitOnChange) onValueChange(newValue)
                // 检查是否是已知别名，显示转换提示
                val mapped = StageAliasMapper.mapToStageCode(newValue, stageCodes)
                if (!mapped.equals(newValue, ignoreCase = true) && newValue.isNotBlank()) {
                    showConvertedHint = true
                    convertedCode = mapped
                } else {
                    showConvertedHint = false
                }
            },
            onFocusLost = {
                if (textValue.isNotBlank()) {
                    // 失去焦点时应用别名映射
                    val mapped = StageAliasMapper.mapToStageCode(textValue, stageCodes)
                    textValue = mapped
                    onValueChange(mapped)
                    showConvertedHint = false
                }
            },
            label = label,
            placeholder = placeholder,
            singleLine = true,
            supportingText = if (showConvertedHint) {
                {
                    Text(
                        stringResource(R.string.panel_fight_converted_prefix, convertedCode),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            } else null
        )
    }
}
