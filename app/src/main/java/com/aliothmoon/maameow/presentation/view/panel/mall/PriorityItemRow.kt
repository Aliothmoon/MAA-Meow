package com.aliothmoon.maameow.presentation.view.panel.mall

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DragIndicator
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import sh.calvin.reorderable.ReorderableCollectionItemScope

internal val MallDragHandleSize = 32.dp

@Composable
fun ReorderableCollectionItemScope.PriorityItemRow(
    item: String,
    itemId: String?,
    isDragging: Boolean,
    enabled: Boolean,
    onDragStarted: () -> Unit,
    onDragStopped: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (isDragging || !enabled) {
                MaterialTheme.colorScheme.surfaceVariant
            } else {
                MaterialTheme.colorScheme.surface
            }
        ),
        border = BorderStroke(
            width = 1.dp,
            color = if (isDragging) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = if (isDragging) 8.dp else 0.dp),
        shape = MaterialTheme.shapes.extraSmall
    ) {
        MallItemRowContent(item, itemId, enabled, onRemove, isDragging) {
            // 只有把手能拖，行的其余区域保持滚动语义
            Icon(
                Icons.Default.DragIndicator,
                contentDescription = stringResource(R.string.panel_mall_drag_reorder),
                tint = if (enabled) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.outlineVariant
                },
                modifier = Modifier
                    .size(MallDragHandleSize)
                    .draggableHandle(
                        enabled = enabled,
                        onDragStarted = { onDragStarted() },
                        onDragStopped = onDragStopped
                    )
                    .padding(6.dp)
            )
        }
    }
}
