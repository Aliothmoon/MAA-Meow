package com.aliothmoon.maameow.presentation.view.panel.mall

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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

/** 旧档可以含有无法映射到物品 ID 的手填关键词。 */
@Composable
internal fun MallItemLabel(name: String, itemId: String?, enabled: Boolean, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (itemId != null) {
            ItemIcon(itemId, Modifier.size(28.dp))
        } else {
            Icon(
                Icons.Default.ShoppingCart,
                contentDescription = null,
                modifier = Modifier.size(28.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            name,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
