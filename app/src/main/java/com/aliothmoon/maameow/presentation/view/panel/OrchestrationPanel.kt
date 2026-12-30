package com.aliothmoon.maameow.presentation.view.panel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.TaskProfile
import com.aliothmoon.maameow.data.model.WakeUpConfig
import com.aliothmoon.maameow.data.preferences.Orchestration
import com.aliothmoon.maameow.domain.orchestration.OrchestrationExecution
import com.aliothmoon.maameow.domain.orchestration.OrchestrationPhase
import com.aliothmoon.maameow.domain.orchestration.OrchestrationRunState
import com.aliothmoon.maameow.presentation.components.textFieldHeightCap
import com.aliothmoon.maameow.presentation.viewmodel.OrchestrationViewModel

/**
 * 「编排」页：多条编排，每条是配置档的有序列表（可重复添加同一档，如 剿灭 → 公招 → 剿灭）。
 * 运行后逐档切号执行；某档没账号 / 不支持切号 / 出错都只记日志跳过，继续下一档。
 */
@Composable
fun OrchestrationPanel(viewModel: OrchestrationViewModel, modifier: Modifier = Modifier) {
    val orchestrations by viewModel.orchestrations.collectAsStateWithLifecycle()
    val profiles by viewModel.profiles.collectAsStateWithLifecycle()
    val runState by viewModel.runState.collectAsStateWithLifecycle()
    val events by viewModel.events.collectAsStateWithLifecycle()
    val loaded by viewModel.isLoaded.collectAsStateWithLifecycle()

    var newName by remember { mutableStateOf("") }
    var showCreate by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Orchestration?>(null) }
    var addingStepFor by remember { mutableStateOf<Orchestration?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(stringResource(R.string.orchestration_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            FilledTonalButton(onClick = { showCreate = !showCreate }) {
                Text(stringResource(if (showCreate) R.string.orchestration_cancel else R.string.orchestration_new))
            }
        }

        if (showCreate) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text(stringResource(R.string.orchestration_name_label)) },
                    singleLine = true,
                    modifier = Modifier.weight(1f).textFieldHeightCap(),
                )
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = {
                        viewModel.create(newName)
                        newName = ""
                        showCreate = false
                    },
                    enabled = newName.isNotBlank(),
                ) {
                    Text(stringResource(R.string.orchestration_create))
                }
            }
        }

        val running = runState as? OrchestrationRunState.Running
        if (running != null) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val stepLine = stringResource(
                        R.string.orchestration_running_step,
                        running.index + 1,
                        running.total,
                        running.profileName.ifEmpty { "-" },
                    ) + if (running.accountName.isNotEmpty()) {
                        stringResource(R.string.orchestration_running_account, running.accountName)
                    } else {
                        ""
                    }
                    val phaseRes = when (running.phase) {
                        OrchestrationPhase.CHECKING -> R.string.orchestration_phase_checking
                        OrchestrationPhase.WAITING_IDLE -> R.string.orchestration_phase_waiting_idle
                        OrchestrationPhase.STARTING -> R.string.orchestration_phase_starting
                        OrchestrationPhase.RUNNING -> R.string.orchestration_phase_running
                    }
                    Text(
                        stringResource(R.string.orchestration_running_title, running.orchestrationName),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(stepLine, style = MaterialTheme.typography.bodySmall)
                    Text(
                        stringResource(R.string.orchestration_status, stringResource(phaseRes)),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = { viewModel.stop() }) {
                        Text(stringResource(R.string.orchestration_stop))
                    }
                }
            }
        }

        if (events.isNotEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        stringResource(if (running != null) R.string.orchestration_log_running else R.string.orchestration_log_last),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    events.forEach { line ->
                        Text(line, fontSize = 11.sp, lineHeight = 15.sp)
                    }
                }
            }
        }

        if (loaded && orchestrations.isEmpty()) {
            Text(
                stringResource(R.string.orchestration_empty_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        orchestrations.forEach { orchestration ->
            OrchestrationCard(
                orchestration = orchestration,
                profiles = profiles,
                runningName = running?.orchestrationName,
                onRun = { viewModel.start(orchestration.id) },
                onDelete = { deleting = orchestration },
                onAddStep = { addingStepFor = orchestration },
                onRemoveStep = { stepId -> viewModel.removeStep(orchestration.id, stepId) },
                onMoveStep = { stepId, delta -> viewModel.moveStep(orchestration.id, stepId, delta) },
            )
        }
    }

    deleting?.let { orchestration ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.orchestration_delete_title)) },
            text = { Text(stringResource(R.string.orchestration_delete_message, orchestration.name)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(orchestration.id)
                    deleting = null
                }) { Text(stringResource(R.string.orchestration_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.orchestration_cancel)) }
            },
        )
    }

    addingStepFor?.let { orchestration ->
        val existingIds = remember(orchestration.steps) { orchestration.steps.map { it.profileId }.toSet() }
        val available = profiles.filterNot { it.id in existingIds }
        AlertDialog(
            onDismissRequest = { addingStepFor = null },
            title = { Text(stringResource(R.string.orchestration_add_step_title, orchestration.name)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (profiles.isEmpty()) {
                        Text(stringResource(R.string.orchestration_no_profiles))
                    } else if (available.isEmpty()) {
                        Text(stringResource(R.string.orchestration_all_added))
                    } else {
                        available.forEach { profile ->
                            val wake = OrchestrationExecution.effectiveWakeUp(profile.chain)
                            val account = wake?.accountName?.trim().orEmpty()
                            val hint = when {
                                wake == null || account.isEmpty() -> stringResource(R.string.orchestration_hint_no_account)
                                wake.clientType !in WakeUpConfig.ACCOUNT_SWITCH_CLIENT_TYPES -> stringResource(R.string.orchestration_hint_client_unsupported)
                                else -> stringResource(R.string.orchestration_hint_account, account, wake.clientType)
                            }
                            TextButton(
                                onClick = {
                                    viewModel.addStep(orchestration.id, profile.id)
                                    addingStepFor = null
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    stringResource(R.string.orchestration_profile_with_hint, profile.name, hint),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { addingStepFor = null }) { Text(stringResource(R.string.orchestration_close)) }
            },
        )
    }
}

@Composable
private fun OrchestrationCard(
    orchestration: Orchestration,
    profiles: List<TaskProfile>,
    runningName: String?,
    onRun: () -> Unit,
    onDelete: () -> Unit,
    onAddStep: () -> Unit,
    onRemoveStep: (String) -> Unit,
    onMoveStep: (String, Int) -> Unit,
) {
    val isThisRunning = runningName == orchestration.name && runningName != null
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        orchestration.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        stringResource(R.string.orchestration_profile_count, orchestration.steps.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = onRun, enabled = runningName == null && orchestration.steps.isNotEmpty()) {
                        Text(stringResource(if (isThisRunning) R.string.orchestration_running else R.string.orchestration_run))
                    }
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = onDelete, enabled = runningName == null) { Text(stringResource(R.string.orchestration_delete)) }
                }
            }

            if (orchestration.steps.isEmpty()) {
                Text(
                    stringResource(R.string.orchestration_empty_card),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                HorizontalDivider()
                orchestration.steps.forEachIndexed { index, step ->
                    val profile = profiles.firstOrNull { it.id == step.profileId }
                    val wake = profile?.let { OrchestrationExecution.effectiveWakeUp(it.chain) }
                    val account = wake?.accountName?.trim().orEmpty()
                    val summary = when {
                        profile == null -> stringResource(R.string.orchestration_profile_deleted_skip)
                        wake == null || account.isEmpty() -> stringResource(R.string.orchestration_hint_no_account)
                        wake.clientType !in WakeUpConfig.ACCOUNT_SWITCH_CLIENT_TYPES -> stringResource(R.string.orchestration_hint_client_unsupported_card, wake.clientType)
                        else -> stringResource(R.string.orchestration_hint_account, account, wake.clientType)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "${index + 1}. ${profile?.name ?: stringResource(R.string.orchestration_profile_deleted)}",
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TextButton(
                            onClick = { onMoveStep(step.id, -1) },
                            enabled = index > 0,
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp),
                        ) { Text("↑") }
                        TextButton(
                            onClick = { onMoveStep(step.id, 1) },
                            enabled = index < orchestration.steps.lastIndex,
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp),
                        ) { Text("↓") }
                        TextButton(
                            onClick = { onRemoveStep(step.id) },
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp),
                        ) { Text(stringResource(R.string.orchestration_remove)) }
                    }
                }
                HorizontalDivider()
            }

            OutlinedButton(onClick = onAddStep, enabled = runningName == null) {
                Text(stringResource(R.string.orchestration_add_profile))
            }
        }
    }
}
