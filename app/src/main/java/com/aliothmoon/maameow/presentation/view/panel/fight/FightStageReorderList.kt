package com.aliothmoon.maameow.presentation.view.panel.fight

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.resource.StageGroup
import com.aliothmoon.maameow.presentation.view.panel.common.StageBadge
import com.aliothmoon.maameow.presentation.view.panel.common.stageDisplayName

@Composable
internal fun FightStageReorderList(
    order: List<String>,
    originalPrimary: String,
    stageGroups: List<StageGroup>,
    resolveStage: (String) -> String,
    submitting: Boolean,
    onMove: (Int, Int) -> Unit,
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
                    enabled = !submitting,
                    contentPadding = buttonPadding,
                ) {
                    Text(stringResource(R.string.common_cancel))
                }
                TextButton(
                    onClick = onDone,
                    modifier = buttonModifier,
                    enabled = !submitting,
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
        val primaryEmpty = order.first().isEmpty()
        if (primaryEmpty != originalPrimary.isEmpty()) {
            FightStageOrderNotice(
                if (primaryEmpty) R.string.panel_fight_stage_reorder_use_current
                else R.string.panel_fight_stage_reorder_use_candidates,
            )
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val buttonSize = 48.dp
            val compact = maxWidth < 152.dp
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                order.forEachIndexed { index, stage ->
                    val primary = index == 0
                    val label = if (primary) stringResource(R.string.panel_fight_primary_stage_label)
                    else stringResource(R.string.panel_fight_alternate_stage_label, index)
                    val name = stageDisplayName(resolveStage(stage), stageGroups)
                    FlowRow(
                        horizontalArrangement = Arrangement.End,
                        itemVerticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = if (compact) Modifier.fillMaxWidth() else Modifier.weight(1f)) {
                            Text(label, style = MaterialTheme.typography.labelMedium)
                            StageBadge(text = name)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = { onMove(index, index - 1) },
                                enabled = !submitting && index > 0,
                                modifier = Modifier.size(buttonSize),
                            ) {
                                Icon(
                                    Icons.Filled.KeyboardArrowUp,
                                    stringResource(R.string.panel_fight_stage_reorder_move_up, label, name),
                                )
                            }
                            IconButton(
                                onClick = { onMove(index, index + 1) },
                                enabled = !submitting && index < order.lastIndex,
                                modifier = Modifier.size(buttonSize),
                            ) {
                                Icon(
                                    Icons.Filled.KeyboardArrowDown,
                                    stringResource(R.string.panel_fight_stage_reorder_move_down, label, name),
                                )
                            }
                        }
                    }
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
