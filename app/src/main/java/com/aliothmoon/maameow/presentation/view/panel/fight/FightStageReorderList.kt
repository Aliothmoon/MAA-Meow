package com.aliothmoon.maameow.presentation.view.panel.fight

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DragIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.moveFightStage
import com.aliothmoon.maameow.data.resource.StageGroup
import com.aliothmoon.maameow.presentation.view.panel.common.StageBadge
import com.aliothmoon.maameow.presentation.view.panel.common.stageDisplayName
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.ReorderableLazyListState

@Stable
internal class FightStageReorderDraft(val original: List<String>) {
    // Slot IDs move with their rows, even when two stage values are identical.
    private var slots by mutableStateOf(original.indices.toList())
    private var dragPreview by mutableStateOf<List<Int>?>(null)
    val visibleSlots: List<Int> get() = dragPreview ?: slots
    val isDragging: Boolean get() = dragPreview != null
    val reordered: List<String> get() = slots.map(original::get)
    val primary: String get() = original[slots.first()]

    fun startDrag() {
        dragPreview = slots
    }

    fun move(fromSlot: Int, toSlot: Int) {
        val before = visibleSlots
        val after = moveFightStage(before, before.indexOf(fromSlot), before.indexOf(toSlot))
        if (isDragging) dragPreview = after else slots = after
    }

    fun settleDrag() {
        slots = dragPreview ?: return
        dragPreview = null
    }
}

@Composable
internal fun FightStageReorderHeader(
    primary: String,
    originalPrimary: String,
    actionsEnabled: Boolean,
    onCancel: () -> Unit,
    onDone: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.panel_fight_stage_selection_title),
                fontWeight = FontWeight.Medium,
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                val buttonModifier = Modifier.widthIn(max = 52.dp)
                val buttonPadding = PaddingValues(horizontal = 2.dp)
                TextButton(
                    onClick = onCancel,
                    modifier = buttonModifier,
                    enabled = actionsEnabled,
                    contentPadding = buttonPadding,
                ) {
                    Text(stringResource(R.string.common_cancel))
                }
                TextButton(
                    onClick = onDone,
                    modifier = buttonModifier,
                    enabled = actionsEnabled,
                    contentPadding = buttonPadding,
                ) {
                    Text(stringResource(R.string.common_done))
                }
            }
        }
        Text(
            stringResource(R.string.panel_fight_stage_reorder_tip),
            style = MaterialTheme.typography.bodySmall,
        )
        val primaryEmpty = primary.isEmpty()
        if (primaryEmpty != originalPrimary.isEmpty()) {
            FightStageOrderNotice(
                if (primaryEmpty) R.string.panel_fight_stage_reorder_use_current
                else R.string.panel_fight_stage_reorder_use_candidates,
            )
        }
    }
}

internal fun LazyListScope.fightStageReorderRows(
    draft: FightStageReorderDraft,
    reorderable: ReorderableLazyListState,
    stageGroups: List<StageGroup>,
    resolveStage: (String) -> String,
    submitting: Boolean,
) {
    val slots = draft.visibleSlots
    itemsIndexed(slots, key = { _, slot -> slot }) { index, slot ->
        val label = if (index == 0) stringResource(R.string.panel_fight_primary_stage_label)
        else stringResource(R.string.panel_fight_alternate_stage_label, index)
        val name = stageDisplayName(resolveStage(draft.original[slot]), stageGroups)
        val moveUp = stringResource(R.string.panel_fight_stage_reorder_move_up, label, name)
        val moveDown = stringResource(R.string.panel_fight_stage_reorder_move_down, label, name)

        ReorderableItem(reorderable, key = slot, enabled = !submitting) { dragging ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .longPressDraggableHandle(
                        enabled = !submitting,
                        onDragStarted = { draft.startDrag() },
                        onDragStopped = { draft.settleDrag() },
                    )
                    .background(
                        if (dragging) MaterialTheme.colorScheme.surfaceVariant
                        else Color.Transparent,
                        MaterialTheme.shapes.extraSmall,
                    )
                    .padding(horizontal = 4.dp, vertical = 2.dp)
                    .semantics(mergeDescendants = true) {
                        if (!submitting && !draft.isDragging) {
                            customActions = buildList {
                                if (index > 0) {
                                    add(CustomAccessibilityAction(moveUp) {
                                        draft.move(slot, slots[index - 1])
                                        true
                                    })
                                }
                                if (index < slots.lastIndex) {
                                    add(CustomAccessibilityAction(moveDown) {
                                        draft.move(slot, slots[index + 1])
                                        true
                                    })
                                }
                            }
                        }
                    },
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Filled.DragIndicator,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column {
                    Text(label, style = MaterialTheme.typography.labelMedium)
                    StageBadge(text = name)
                }
            }
        }
    }
}

@Composable
internal fun FightStageOrderNotice(@StringRes message: Int) {
    Text(
        stringResource(message),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}
