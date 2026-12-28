package com.aliothmoon.maameow.presentation.view.panel.mall

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.MallCatalog
import com.aliothmoon.maameow.data.model.MallCategory
import com.aliothmoon.maameow.data.model.MallList
import com.aliothmoon.maameow.presentation.LocalFloatingWindowContext
import com.aliothmoon.maameow.presentation.components.ItemIcon
import com.aliothmoon.maameow.presentation.view.panel.FloatingPanelSheet
import com.aliothmoon.maameow.theme.OpaqueTheme
import kotlin.math.roundToInt

private val SheetShape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
private val IconSize = 32.dp
private val IconGap = 16.dp
private val RowHeight = 52.dp
private val TabPadding = 9.dp

internal data class MallPickerRows(val count: Int, val rowPx: Int) {
    val listPx get() = count * rowPx
}

/** 按实际像素均分剩余高度。空间不足一行时保留可滚动的最小行高，由父容器限制视口。 */
internal fun mallPickerRows(availablePx: Int, minRowPx: Int): MallPickerRows {
    val height = availablePx.coerceIn(minRowPx, minRowPx * 6)
    val count = height / minRowPx
    return MallPickerRows(count, height / count)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MallItemPickerSheet(
    target: MallList,
    choices: List<MallCatalog.Item>,
    onDismiss: () -> Unit,
    onSelect: (MallCatalog.Item) -> Unit,
) {
    if (LocalFloatingWindowContext.current) {
        FloatingPanelSheet {
            OpaqueTheme {
                FloatingSheet(onDismiss) { SheetContent(target, choices, onDismiss, onSelect) }
            }
        }
    } else {
        OpaqueTheme {
            ModalBottomSheet(
                onDismissRequest = onDismiss,
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                shape = SheetShape,
                containerColor = MaterialTheme.colorScheme.surface,
                scrimColor = MaterialTheme.colorScheme.scrim.copy(alpha = 0.45f),
                dragHandle = { SheetHandle() },
            ) {
                SheetContent(target, choices, onDismiss, onSelect)
            }
        }
    }
}

@Composable
private fun SheetHandle() {
    Box(Modifier.fillMaxWidth().height(20.dp), contentAlignment = Alignment.Center) {
        Spacer(Modifier.size(42.dp, 4.dp).background(MaterialTheme.colorScheme.outline.copy(alpha = 0.32f), CircleShape))
    }
}

/** 悬浮窗没有 Activity 窗口令牌，在原窗内贴底显示。 */
@Composable
private fun FloatingSheet(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    var drag by remember { mutableFloatStateOf(0f) }
    val threshold = with(LocalDensity.current) { 64.dp.toPx() }
    Box(Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.BottomCenter) {
        Spacer(
            Modifier.matchParentSize()
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.45f))
                .clickable(interactionSource = null, indication = null, onClick = onDismiss),
        )
        Surface(
            shape = SheetShape,
            modifier = Modifier.fillMaxWidth().offset { IntOffset(0, drag.roundToInt()) }
                .draggable(
                    orientation = Orientation.Vertical,
                    state = rememberDraggableState { drag = (drag + it).coerceAtLeast(0f) },
                    onDragStopped = {
                        if (drag >= threshold) onDismiss() else drag = 0f
                    },
                ),
        ) {
            Column {
                SheetHandle()
                content()
            }
        }
    }
}

@Composable
private fun SheetContent(
    target: MallList,
    choices: List<MallCatalog.Item>,
    onDismiss: () -> Unit,
    onSelect: (MallCatalog.Item) -> Unit,
) {
    var selected by remember(target) { mutableStateOf<MallCategory?>(null) }
    // 只对已通过互斥检查的候选分组。外部配置更新时避免停在空分类。
    val groups = remember(choices) { choices.groupBy { it.category } }
    val active = selected?.takeIf { it in groups }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val sheetWidth = maxWidth
        val inset = if (sheetWidth < 320.dp) 12.dp else 24.dp
        Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = inset, end = inset - 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    target.pickerTitle(),
                    modifier = Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                IconButton(onClick = onDismiss) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = stringResource(R.string.common_close),
                        modifier = Modifier.size(28.dp).background(MaterialTheme.colorScheme.surfaceVariant, CircleShape)
                            .padding(5.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Box {
                HorizontalDivider(Modifier.align(Alignment.BottomCenter), thickness = 0.5.dp)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()).widthIn(min = sheetWidth)
                        .padding(horizontal = inset - TabPadding).selectableGroup(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    CategoryTab(stringResource(R.string.panel_mall_picker_all), active == null, true) {
                        selected = null
                    }
                    for (category in MallCategory.entries) {
                        val label = when (category) {
                            MallCategory.TRAINING -> R.string.panel_mall_picker_training
                            MallCategory.MATERIAL -> R.string.panel_mall_picker_material
                            MallCategory.OTHER -> R.string.panel_mall_picker_other
                        }
                        CategoryTab(stringResource(label), active == category, category in groups) { selected = category }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                // 标题、分类测量完才知道列表的实际高度。按像素分配整行，避免首尾各露半行。
                val density = LocalDensity.current
                val rows = mallPickerRows(constraints.maxHeight, with(density) { RowHeight.roundToPx() })
                key(active) {
                    ProductList(active?.let(groups::getValue) ?: choices, inset, rows, onSelect)
                }
            }
        }
    }
}

@Composable
private fun CategoryTab(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier.selectable(selected, enabled = enabled, role = Role.Tab, onClick = onClick)
            .padding(horizontal = TabPadding).width(IntrinsicSize.Max).heightIn(min = 48.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            color = when {
                selected -> colors.primary
                enabled -> colors.onSurfaceVariant
                else -> colors.onSurface.copy(alpha = 0.38f)
            },
        )
        if (selected) {
            Spacer(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp).background(colors.primary, CircleShape))
        }
    }
}

@Composable
private fun ProductList(
    items: List<MallCatalog.Item>,
    inset: Dp,
    rows: MallPickerRows,
    onSelect: (MallCatalog.Item) -> Unit,
) {
    val state = rememberLazyListState()
    val thumb = MaterialTheme.colorScheme.outline.copy(alpha = 0.36f)
    val rowHeight = with(LocalDensity.current) { rows.rowPx.toDp() }
    val listHeight = with(LocalDensity.current) { rows.listPx.toDp() }
    LazyColumn(
        state = state,
        modifier = Modifier.fillMaxWidth().height(listHeight).drawWithContent {
            drawContent()
            val indicator = state.scrollIndicatorState ?: return@drawWithContent
            if (indicator.contentSize <= indicator.viewportSize) return@drawWithContent
            val scale = size.height / indicator.contentSize
            val width = 2.5.dp.toPx()
            drawRoundRect(
                color = thumb,
                topLeft = Offset(size.width - width - 4.dp.toPx(), indicator.scrollOffset * scale),
                size = Size(width, indicator.viewportSize * scale),
                cornerRadius = CornerRadius(width / 2f),
            )
        },
    ) {
        itemsIndexed(items, key = { _, item -> item.id }) { index, item ->
            Box(Modifier.fillMaxWidth().clickable(role = Role.Button) { onSelect(item) }.height(rowHeight)) {
                Row(
                    modifier = Modifier.fillMaxSize().padding(horizontal = inset),
                    horizontalArrangement = Arrangement.spacedBy(IconGap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ItemIcon(item.id, Modifier.size(IconSize))
                    Text(item.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (index < items.lastIndex) {
                    HorizontalDivider(
                        modifier = Modifier.align(Alignment.BottomCenter).padding(start = inset + IconSize + IconGap, end = inset),
                        thickness = 0.5.dp,
                    )
                }
            }
        }
    }
}
