package com.aliothmoon.maameow.schedule.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Alarm
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.constant.Routes
import com.aliothmoon.maameow.domain.models.RemoteBackend
import com.aliothmoon.maameow.manager.PermissionManager
import com.aliothmoon.maameow.presentation.components.BackendReadyFixHost
import com.aliothmoon.maameow.presentation.components.InfoCard
import com.aliothmoon.maameow.presentation.components.SettingRow
import com.aliothmoon.maameow.presentation.components.TopAppBar
import com.aliothmoon.maameow.presentation.components.rememberBackendReadyFixState
import com.aliothmoon.maameow.presentation.onboarding.OnboardingTarget
import com.aliothmoon.maameow.presentation.onboarding.onboardingBlocksStartupDialogs
import com.aliothmoon.maameow.presentation.onboarding.onboardingTarget
import com.aliothmoon.maameow.schedule.model.ExecutionResult
import com.aliothmoon.maameow.schedule.model.ScheduleHealthIssue
import com.aliothmoon.maameow.schedule.model.ScheduleStrategy
import com.aliothmoon.maameow.schedule.service.AutoStartHelper
import com.aliothmoon.maameow.schedule.service.AutoStartTarget
import com.aliothmoon.maameow.schedule.service.ExactAlarmSettings
import com.aliothmoon.maameow.theme.MaaDesignTokens
import com.aliothmoon.maameow.theme.OpaqueTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun ScheduleListView(
    navController: NavController,
    viewModel: ScheduleListViewModel = koinViewModel(),
    isActivePage: () -> Boolean = { true },
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var deleteConfirmId by remember { mutableStateOf<String?>(null) }
    var showWakeDaemonDialog by remember { mutableStateOf(false) }
    val pageActive = isActivePage()

    val permissionManager: PermissionManager = koinInject()
    val scope = rememberCoroutineScope()

    val schedulePrefs = remember(context) {
        context.getSharedPreferences("schedule_prefs", Context.MODE_PRIVATE)
    }

    // 设置页没有结果回调，回来时重读精确闹钟开关与锁屏方式
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshExactAlarmPermission()
        viewModel.refreshDeviceSecure()
    }

    // 键取布尔而非计数，否则每次启停策略都会重跑整套跨进程探测
    val hasEnabledStrategy = state.strategies.any { it.enabled }
    // 引导期间不弹，也不标记本次开机已提醒
    val onboardingBlocking = onboardingBlocksStartupDialogs()
    var autoStartTarget by rememberAutoStartReminder(
        active = pageActive && !onboardingBlocking,
        enabled = hasEnabledStrategy,
        load = {
            withContext(Dispatchers.IO) {
                if (AutoStartHelper.shouldRemindThisBoot(context, schedulePrefs)) {
                    AutoStartHelper.resolveTarget(context)
                } else null
            }
        },
        onShown = {
            withContext(Dispatchers.IO) {
                AutoStartHelper.markRemindedThisBoot(context, schedulePrefs)
            }
        },
    )

    val backendFix = rememberBackendReadyFixState()
    if (pageActive) BackendReadyFixHost(backendFix)

    fun openExactAlarmSettings() {
        ExactAlarmSettings.open(context)
        viewModel.refreshExactAlarmPermission()
    }

    fun fixHealthIssue(issue: ScheduleHealthIssue) {
        when (issue) {
            ScheduleHealthIssue.BACKEND_DOWN,
            ScheduleHealthIssue.BACKEND -> backendFix.request()
            ScheduleHealthIssue.EXACT_ALARM -> openExactAlarmSettings()
            ScheduleHealthIssue.BATTERY ->
                scope.launch { permissionManager.requestBatteryWhitelist(context) }

            ScheduleHealthIssue.NOTIFICATION ->
                scope.launch { permissionManager.requestNotification(context) }

            ScheduleHealthIssue.OVERLAY ->
                scope.launch { permissionManager.requestOverlay(context) }

            ScheduleHealthIssue.UNLOCK_CREDENTIAL ->
                navController.navigate(Routes.SCHEDULE_WAKE_UNLOCK)

            ScheduleHealthIssue.WAKE_DAEMON -> showWakeDaemonDialog = true
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = stringResource(R.string.schedule_title),
                actions = {
                    // 与健康卡的精确闹钟项同一条路；允许之后该项消失，靠这个入口回到系统开关页
                    if (state.exactAlarmConfigurable) {
                        IconButton(onClick = { openExactAlarmSettings() }) {
                            Icon(
                                imageVector = Icons.Outlined.Alarm,
                                contentDescription = stringResource(R.string.schedule_exact_alarm_settings),
                            )
                        }
                    }
                    IconButton(onClick = { navController.navigate(Routes.SCHEDULE_WAKE_UNLOCK) }) {
                        Icon(
                            imageVector = Icons.Outlined.LockOpen,
                            contentDescription = stringResource(R.string.schedule_wake_unlock_title),
                        )
                    }
                    IconButton(onClick = { navController.navigate(Routes.SCHEDULE_APP_BLACKLIST) }) {
                        Icon(
                            imageVector = Icons.Outlined.Block,
                            contentDescription = stringResource(R.string.schedule_app_blacklist_title),
                        )
                    }
                    IconButton(
                        onClick = { navController.navigate(Routes.SCHEDULE_TRIGGER_LOG) },
                        modifier = Modifier.onboardingTarget(OnboardingTarget.SCHEDULE_TRIGGER_LOG),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.History,
                            contentDescription = stringResource(R.string.schedule_trigger_log_title),
                        )
                    }
                    IconButton(
                        onClick = { navController.navigate("schedule_edit/new") },
                        modifier = Modifier.onboardingTarget(OnboardingTarget.SCHEDULE_ADD),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Add,
                            contentDescription = stringResource(R.string.schedule_create_strategy),
                        )
                    }
                }
            )
        },
        // 外层 MainScreen 的 bottomBar 已消费导航栏 inset；此处不再重复预留，
        // 否则底部会多出一条等高于导航栏的空白条
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .onboardingTarget(OnboardingTarget.SCHEDULE_LIST),
            contentPadding = PaddingValues(
                horizontal = MaaDesignTokens.Spacing.listHorizontal,
                vertical = MaaDesignTokens.Spacing.sm,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state.healthIssues.isNotEmpty()) {
                item(key = "schedule-health") {
                    ScheduleHealthCard(
                        issues = state.healthIssues,
                        backend = state.startupBackend,
                        onFix = ::fixHealthIssue,
                    )
                }
            }
            if (state.strategies.isEmpty()) {
                item(key = "empty") {
                    // fillParentMaxSize 撑的是整个 LazyColumn 视口，上面有别的项时
                    // 会把空状态顶到折叠线以下
                    val isOnlyItem = state.healthIssues.isEmpty()
                    ScheduleEmptyState(
                        modifier = if (isOnlyItem) {
                            Modifier.fillParentMaxSize()
                        } else {
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 48.dp)
                        }
                    )
                }
            } else {
                items(state.strategies, key = { it.id }) { strategy ->
                    val targetName = if (strategy.orchestrationId.isNotBlank()) {
                        state.orchestrations.find { it.id == strategy.orchestrationId }?.let { orchestration ->
                            stringResource(R.string.schedule_orchestration_label, orchestration.name)
                        } ?: stringResource(R.string.schedule_orchestration_missing_label)
                    } else {
                        state.profiles.find { it.id == strategy.profileId }?.name
                    }
                    StrategyCard(
                        strategy = strategy,
                        profileName = targetName,
                        nextTrigger = viewModel.getNextTriggerTime(strategy),
                        onToggleEnabled = { viewModel.onToggleEnabled(strategy.id, it) },
                        onClick = { navController.navigate("schedule_edit/${strategy.id}") },
                        onDelete = { deleteConfirmId = strategy.id }
                    )
                }
            }
        }

        if (pageActive && deleteConfirmId != null) {
            OpaqueTheme {
                AlertDialog(
                    onDismissRequest = { deleteConfirmId = null },
                    title = { Text(stringResource(R.string.schedule_delete_strategy_title)) },
                    text = { Text(stringResource(R.string.schedule_delete_strategy_message)) },
                    confirmButton = {
                        TextButton(onClick = {
                            viewModel.onDeleteStrategy(deleteConfirmId!!)
                            deleteConfirmId = null
                        }) {
                            Text(
                                stringResource(R.string.common_delete),
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = {
                            deleteConfirmId = null
                        }) { Text(stringResource(R.string.common_cancel)) }
                    }
                )
            }
        }

        if (pageActive && showWakeDaemonDialog) {
            OpaqueTheme {
                AlertDialog(
                    onDismissRequest = { showWakeDaemonDialog = false },
                    title = { Text(stringResource(R.string.lab_schedule_wake_daemon_title)) },
                    text = { Text(stringResource(R.string.schedule_wake_daemon_dialog_message)) },
                    confirmButton = {
                        TextButton(onClick = {
                            viewModel.onEnableWakeDaemon()
                            showWakeDaemonDialog = false
                        }) { Text(stringResource(R.string.schedule_wake_daemon_enable)) }
                    },
                    dismissButton = {
                        FlowRow(horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = {
                                viewModel.onDismissWakeDaemon()
                                showWakeDaemonDialog = false
                            }) { Text(stringResource(R.string.common_dont_remind_again)) }
                            TextButton(onClick = { showWakeDaemonDialog = false }) {
                                Text(stringResource(R.string.common_later))
                            }
                        }
                    }
                )
            }
        }

        autoStartTarget?.takeIf { pageActive && hasEnabledStrategy && !onboardingBlocking }?.let { target ->
            OpaqueTheme {
                AlertDialog(
                    onDismissRequest = { autoStartTarget = null },
                    title = { Text(stringResource(R.string.schedule_auto_start_permission_title)) },
                    text = {
                        Text(
                            stringResource(
                                if (target is AutoStartTarget.AppDetails) {
                                    R.string.schedule_auto_start_permission_message_fallback
                                } else {
                                    R.string.schedule_auto_start_permission_message
                                }
                            )
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            AutoStartHelper.launch(context, target)
                            autoStartTarget = null
                        }) { Text(stringResource(R.string.schedule_go_to_settings)) }
                    },
                    dismissButton = {
                        // 已配好的用户不该每次重启都挨一遍，给个永久出口
                        Row {
                            TextButton(onClick = {
                                AutoStartHelper.markNeverRemind(schedulePrefs)
                                autoStartTarget = null
                            }) { Text(stringResource(R.string.schedule_auto_start_dont_remind)) }
                            TextButton(onClick = { autoStartTarget = null }) {
                                Text(stringResource(R.string.common_later))
                            }
                        }
                    }
                )
            }
        }
    }
}

/** 调用方保证仅在 issues 非空时展示 */
@Composable
private fun ScheduleHealthCard(
    issues: List<ScheduleHealthIssue>,
    backend: RemoteBackend,
    onFix: (ScheduleHealthIssue) -> Unit,
) {
    InfoCard(title = stringResource(R.string.schedule_health_title)) {
        issues.forEach { issue ->
            val (title, description) = scheduleHealthIssueText(issue, backend)
            SettingRow(
                title = title,
                description = description,
                trailing = {
                    TextButton(onClick = { onFix(issue) }) {
                        Text(
                            stringResource(
                                if (issue == ScheduleHealthIssue.WAKE_DAEMON) R.string.schedule_health_view
                                else R.string.schedule_health_fix
                            )
                        )
                    }
                },
            )
        }
    }
}

@Composable
private fun ScheduleEmptyState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.DateRange,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            stringResource(R.string.schedule_empty_state),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            stringResource(R.string.schedule_empty_hint_add),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
        )
    }
}

@Composable
private fun StrategyCard(
    strategy: ScheduleStrategy,
    profileName: String?,
    nextTrigger: String?,
    onToggleEnabled: (Boolean) -> Unit,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    ElevatedCard(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(strategy.name, style = MaterialTheme.typography.titleMedium)

                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = localizedScheduleStrategySummary(strategy),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (profileName != null) {
                    Text(
                        text = profileName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (strategy.enabled && nextTrigger != null) {
                    Text(
                        text = stringResource(R.string.schedule_next_trigger, nextTrigger),
                        modifier = Modifier.padding(top = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                val lastResultText = strategy.lastResult?.let {
                    formatExecutionResult(it, strategy.lastResultMessage)
                }
                if (lastResultText != null) {
                    Text(
                        text = lastResultText,
                        modifier = Modifier.padding(top = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = executionResultColor(
                            strategy.lastResult,
                            MaterialTheme.colorScheme.primary,
                            MaterialTheme.colorScheme.error,
                            MaterialTheme.colorScheme.tertiary,
                        ),
                    )
                }
            }

            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Outlined.Delete,
                    contentDescription = stringResource(R.string.common_delete),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Switch(
                checked = strategy.enabled,
                onCheckedChange = onToggleEnabled
            )
        }
    }
}

@Composable
private fun formatExecutionResult(result: ExecutionResult, message: String?): String {
    val label = when (result) {
        ExecutionResult.STARTED,
        ExecutionResult.FAILED_VALIDATION,
        ExecutionResult.FAILED_START,
        ExecutionResult.FAILED_UI_LAUNCH,
        ExecutionResult.SKIPPED_BUSY,
        ExecutionResult.SKIPPED_BLACKLIST,
        ExecutionResult.CANCELLED,
        ExecutionResult.MISSED -> {
            stringResource(R.string.schedule_last_result, scheduleExecutionResultLabel(result))
        }

        else -> return ""
    }
    return if (message.isNullOrBlank()) label else "$label · $message"
}

private fun executionResultColor(
    result: ExecutionResult?,
    successColor: Color,
    errorColor: Color,
    warningColor: Color,
): Color {
    return when (result) {
        ExecutionResult.STARTED -> successColor
        ExecutionResult.SKIPPED_BUSY,
        ExecutionResult.SKIPPED_BLACKLIST,
        ExecutionResult.CANCELLED -> warningColor

        ExecutionResult.FAILED_VALIDATION,
        ExecutionResult.FAILED_START,
        ExecutionResult.FAILED_UI_LAUNCH,
        ExecutionResult.MISSED -> errorColor

        else -> Color.Unspecified
    }
}
