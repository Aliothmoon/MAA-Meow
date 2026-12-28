package com.aliothmoon.maameow.presentation.view.panel.mall

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.MallCatalog
import com.aliothmoon.maameow.data.model.MallConfig
import com.aliothmoon.maameow.data.model.MallList
import com.aliothmoon.maameow.presentation.components.ItemIcon

@Composable
internal fun MallList.pickerTitle(): String = when (this) {
    MallList.PRIORITY -> stringResource(R.string.panel_mall_picker_priority)
    MallList.BLACKLIST -> stringResource(R.string.panel_mall_picker_blacklist)
}

@Composable
internal fun MallAddItemButton(
    config: MallConfig,
    catalog: MallCatalog,
    target: MallList,
    onAddItem: (MallList) -> Unit,
) {
    val enabled = remember(config, catalog, target) { catalog.items.any { catalog.canAdd(config, target, it) } }
    // 两个同名入口固定用蓝、红区分，在动态配色下也保持白字对比度。
    val background = when (target) {
        MallList.PRIORITY -> Color(0xFF2B6BCA)
        MallList.BLACKLIST -> Color(0xFFD32F2F)
    }
    val destination = target.pickerTitle()
    Button(
        onClick = { onAddItem(target) },
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().semantics { onClick(label = destination, action = null) },
        shape = RoundedCornerShape(8.dp),
        colors = ButtonDefaults.buttonColors(containerColor = background, contentColor = Color.White),
        contentPadding = PaddingValues(vertical = 8.dp),
    ) {
        Text(
            text = stringResource(R.string.panel_mall_add_item),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/** 两份名单共用商品行。窄栏优先保留操作空间，名称移到下方。 */
@Composable
internal fun MallItemRowContent(
    name: String,
    itemId: String?,
    enabled: Boolean,
    onRemove: () -> Unit,
    isDragging: Boolean = false,
    handle: (@Composable () -> Unit)? = null,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val controls = 14.dp + MallDragHandleSize + 28.dp + 24.dp
        val stacked = maxWidth < controls
        val compact = maxWidth < controls + 16.dp + with(LocalDensity.current) { 56.sp.toDp() }
        val icon: @Composable () -> Unit = {
            if (itemId != null) {
                ItemIcon(itemId, Modifier.size(28.dp))
            } else {
                // 旧档可以含有无法映射到物品 ID 的手填关键词。
                Icon(Icons.Default.ShoppingCart, null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val remove: @Composable () -> Unit = {
            IconButton(onClick = onRemove, enabled = enabled && !isDragging, modifier = Modifier.size(24.dp)) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = stringResource(R.string.common_delete),
                    modifier = Modifier.size(16.dp),
                    tint = if (enabled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outlineVariant,
                )
            }
        }
        val label: @Composable (Modifier) -> Unit = { modifier ->
            Text(
                name,
                modifier = modifier,
                maxLines = when {
                    stacked -> 4
                    compact -> 2
                    else -> 1
                },
                textAlign = if (compact) TextAlign.Center else TextAlign.Start,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (stacked) {
                // 极窄时把手和删除优先，放不下就换行。黑名单无需给把手留空。
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    if (handle == null) icon() else handle()
                    remove()
                }
                if (handle != null) icon()
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 2.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = if (compact) Arrangement.SpaceBetween else Arrangement.spacedBy(4.dp),
                ) {
                    if (handle == null) Spacer(Modifier.size(MallDragHandleSize)) else handle()
                    icon()
                    if (!compact) label(Modifier.weight(1f).padding(start = 4.dp))
                    remove()
                }
            }
            if (compact) label(Modifier.padding(start = 4.dp, end = 4.dp, bottom = 4.dp))
        }
    }
}
