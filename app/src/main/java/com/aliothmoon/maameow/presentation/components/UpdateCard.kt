package com.aliothmoon.maameow.presentation.components

import android.widget.Toast
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.api.MirrorChyanCdkStatus
import com.aliothmoon.maameow.data.datasource.update.GitHubUrlProxy
import com.aliothmoon.maameow.data.model.LogColorRole
import com.aliothmoon.maameow.data.model.update.UpdateCheckResult
import com.aliothmoon.maameow.data.model.update.UpdateInfo
import com.aliothmoon.maameow.data.model.update.UpdateProcessState
import com.aliothmoon.maameow.data.model.update.UpdateSource
import com.aliothmoon.maameow.presentation.components.CollapsibleSection
import com.aliothmoon.maameow.presentation.components.iconClickable
import com.aliothmoon.maameow.presentation.viewmodel.UpdateViewModel
import com.aliothmoon.maameow.theme.MaaAnimatedVisibility
import com.aliothmoon.maameow.theme.themedColor
import com.aliothmoon.maameow.utils.Misc
import com.aliothmoon.maameow.utils.i18n.asString
import com.aliothmoon.maameow.utils.i18n.resolve
import java.util.Locale

/**
 * 更新管理卡片
 * 整合应用更新和资源更新功能
 */

@Composable
fun UpdateCard(
    viewModel: UpdateViewModel
) {
    val resourceUpdateState by viewModel.resourceUpdateState.collectAsStateWithLifecycle()
    val appUpdateState by viewModel.appUpdateState.collectAsStateWithLifecycle()
    val resIsChecking by viewModel.resourceChecking.collectAsStateWithLifecycle()
    val appIsChecking by viewModel.appChecking.collectAsStateWithLifecycle()
    val resourceCheckResult by viewModel.resourceCheckResult.collectAsStateWithLifecycle()
    val appCheckResult by viewModel.appCheckResult.collectAsStateWithLifecycle()
    val updateSource by viewModel.updateSource.collectAsStateWithLifecycle()
    val mirrorChyanCdk by viewModel.mirrorChyanCdk.collectAsStateWithLifecycle()
    val githubProxy by viewModel.githubProxy.collectAsStateWithLifecycle()
    val cdkExpiresAt by viewModel.cdkExpiresAt.collectAsStateWithLifecycle()
    val cdkState by viewModel.cdkState.collectAsStateWithLifecycle()
    val cdkChecking by viewModel.cdkChecking.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val resourceUpToDateMessage = stringResource(R.string.update_toast_resource_up_to_date)
    val appUpToDateMessage = stringResource(R.string.update_toast_app_up_to_date)
    val resourceUpdateCompleteMessage =
        stringResource(R.string.update_toast_resource_update_complete)
    val apkDownloadCompleteMessage = stringResource(R.string.update_toast_apk_download_complete)
    val resourceCheckFailedFormat = stringResource(R.string.update_toast_check_resource_failed)
    val appCheckFailedFormat = stringResource(R.string.update_toast_check_app_failed)
    val resourceUpdateFailedFormat = stringResource(R.string.update_toast_resource_update_failed)

    var resourceErrorMessage by remember { mutableStateOf<String?>(null) }
    var appErrorMessage by remember { mutableStateOf<String?>(null) }

    // ==================== 资源检查结果处理 ====================

    LaunchedEffect(resourceCheckResult) {
        when (val result = resourceCheckResult) {
            is UpdateCheckResult.UpToDate -> {
                Toast.makeText(
                    context,
                    resourceUpToDateMessage,
                    Toast.LENGTH_SHORT
                ).show()
                viewModel.dismissResourceCheckResult()
            }

            is UpdateCheckResult.Error -> {
                resourceErrorMessage =
                    resourceCheckFailedFormat.format(result.error.text.resolve(context))
                viewModel.dismissResourceCheckResult()
            }

            else -> {}
        }
    }

    // ==================== 应用检查结果处理 ====================

    LaunchedEffect(appCheckResult) {
        when (val result = appCheckResult) {
            is UpdateCheckResult.UpToDate -> {
                Toast.makeText(
                    context,
                    appUpToDateMessage,
                    Toast.LENGTH_SHORT
                ).show()
                viewModel.dismissAppCheckResult()
            }

            is UpdateCheckResult.Error -> {
                appErrorMessage = appCheckFailedFormat.format(result.error.text.resolve(context))
                viewModel.dismissAppCheckResult()
            }

            else -> {}
        }
    }

    // ==================== 下载过程状态处理 ====================

    LaunchedEffect(resourceUpdateState) {
        when (val state = resourceUpdateState) {
            is UpdateProcessState.Failed -> {
                resourceErrorMessage =
                    resourceUpdateFailedFormat.format(state.error.text.resolve(context))
            }

            is UpdateProcessState.Success -> {
                Toast.makeText(
                    context,
                    resourceUpdateCompleteMessage,
                    Toast.LENGTH_SHORT
                ).show()
                viewModel.reset()
            }

            else -> {}
        }
    }

    LaunchedEffect(appUpdateState) {
        when (val state = appUpdateState) {
            is UpdateProcessState.Failed -> {
                appErrorMessage = state.error.text.resolve(context)
            }

            is UpdateProcessState.Success -> {
                Toast.makeText(
                    context,
                    apkDownloadCompleteMessage,
                    Toast.LENGTH_SHORT
                ).show()
                viewModel.resetAppUpdate()
            }

            else -> {}
        }
    }

    // ==================== 弹窗 ====================

    // 资源更新确认弹窗
    (resourceCheckResult as? UpdateCheckResult.Available)?.info?.let { updateInfo ->
        UpdateConfirmDialog(
            updateInfo = updateInfo,
            onConfirm = {
                viewModel.dismissResourceCheckResult()
                viewModel.confirmResourceDownload()
            },
            onDismiss = {
                viewModel.dismissResourceCheckResult()
            }
        )
    }

    // 应用更新确认弹窗
    (appCheckResult as? UpdateCheckResult.Available)?.info?.let { updateInfo ->
        AppUpdateConfirmDialog(
            updateInfo = updateInfo,
            currentVersion = viewModel.currentAppVersion,
            onConfirm = {
                viewModel.dismissAppCheckResult()
                viewModel.confirmAppDownload(updateInfo.version)
            },
            onDismiss = {
                viewModel.dismissAppCheckResult()
            }
        )
    }

    // 资源更新错误弹窗
    resourceErrorMessage?.let { message ->
        ErrorDialog(
            message = message,
            onDismiss = {
                resourceErrorMessage = null
                viewModel.reset()
            }
        )
    }

    // 应用更新错误弹窗
    appErrorMessage?.let { message ->
        ErrorDialog(
            message = message,
            onDismiss = {
                appErrorMessage = null
                viewModel.resetAppUpdate()
            }
        )
    }

    // ==================== 状态标记 ====================

    val resIsDownloading = resourceUpdateState is UpdateProcessState.Downloading
    val resIsUpdating = resourceUpdateState.isInProgress

    val appIsDownloading = appUpdateState is UpdateProcessState.Downloading
    val appIsInstalling = appUpdateState is UpdateProcessState.Installing
    val appIsUpdating = appIsDownloading || appIsInstalling

    // 解压、安装阶段不给取消和换源
    val anyDownloading = resIsDownloading || appIsDownloading

    // ==================== UI ====================

    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = stringResource(R.string.update_card_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )

            // ========== 更新项列表 ==========
            Column(
                modifier = Modifier.fillMaxWidth()
            ) {
                // ---- 应用更新行 ----
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(36.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.update_card_app),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )

                    if (!appIsUpdating) {
                        TextButton(
                            onClick = { viewModel.checkAppUpdate() },
                            enabled = !appIsChecking,
                            modifier = Modifier.defaultMinSize(minHeight = 1.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            if (appIsChecking) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp
                                )
                            } else {
                                Text(
                                    stringResource(R.string.update_card_check_button),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }
                }

                // 应用下载进度（动画展开/收起）
                MaaAnimatedVisibility(
                    visible = appIsUpdating,
                    enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                    exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut()
                ) {
                    AppUpdateProgress(
                        appUpdateState = appUpdateState,
                        onCancel = { viewModel.cancelAppDownload() },
                    )
                }

                // ---- 资源更新行 ----
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(36.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.update_card_resource),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )

                    if (!resIsUpdating) {
                        TextButton(
                            onClick = { viewModel.checkResourceUpdate() },
                            enabled = !resIsChecking,
                            modifier = Modifier.defaultMinSize(minHeight = 1.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            if (resIsChecking) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp
                                )
                            } else {
                                Text(
                                    stringResource(R.string.update_card_check_button),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }
                }

                // 资源下载/解压进度（动画展开/收起）
                MaaAnimatedVisibility(
                    visible = resIsUpdating,
                    enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                    exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut()
                ) {
                    ResourceUpdateProgress(
                        resourceUpdateState = resourceUpdateState,
                        onCancel = { viewModel.cancelResourceDownload() },
                    )
                }
            }

            // ========== 更新源选择 ==========

            var showInfoSource by remember { mutableStateOf<UpdateSource?>(null) }
            var pendingSwitchSource by remember { mutableStateOf<UpdateSource?>(null) }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.update_card_source_label),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )

                UpdateSourceButtonGroup(
                    selectedSource = updateSource,
                    onSourceSelected = { source ->
                        if (anyDownloading && source != updateSource) {
                            pendingSwitchSource = source
                        } else {
                            viewModel.setUpdateSource(source)
                        }
                    },
                    onInfoClick = { showInfoSource = it }
                )
            }

            // 更新源说明弹窗
            showInfoSource?.let { source ->
                val sourceName = stringResource(source.resId)
                AdaptiveTaskPromptDialog(
                    visible = true,
                    title = stringResource(R.string.update_card_about_title, sourceName),
                    onConfirm = {
                        Misc.openUriSafely(
                            context = context,
                            uriString = when (source) {
                                UpdateSource.GITHUB -> "https://github.com/MaaAssistantArknights/MaaResource"
                                UpdateSource.MIRROR_CHYAN -> "https://mirrorchyan.com/zh/projects?rid=MAA&os=android&channel=stable&source=maameow"
                            }
                        )
                        showInfoSource = null
                    },
                    onDismissRequest = { showInfoSource = null },
                    confirmText = stringResource(R.string.update_card_visit_site),
                    dismissText = stringResource(R.string.common_close),
                    icon = Icons.Rounded.Info,
                    landscapeAdaptive = true,
                    content = {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            when (source) {
                                UpdateSource.GITHUB -> Text(
                                    text = stringResource(R.string.update_card_github_desc),
                                    style = MaterialTheme.typography.bodyMedium,
                                    textAlign = TextAlign.Center
                                )

                                UpdateSource.MIRROR_CHYAN -> {
                                    val mirrorBrand =
                                        stringResource(R.string.update_card_mirror_brand)
                                    val mirrorDesc =
                                        stringResource(R.string.update_card_mirror_desc)
                                    val primary = MaterialTheme.colorScheme.primary
                                    Text(
                                        text = buildAnnotatedString {
                                            withStyle(
                                                SpanStyle(
                                                    color = primary,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            ) {
                                                append(mirrorBrand)
                                            }
                                            append(" ")
                                            append(mirrorDesc)
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                        }
                    }
                )
            }

            // CDK 输入框（仅 Mirror酱 时显示）
            MaaAnimatedVisibility(visible = updateSource == UpdateSource.MIRROR_CHYAN) {
                CdkInputField(
                    cdk = mirrorChyanCdk,
                    onCdkChange = { viewModel.setMirrorChyanCdk(it) },
                    status = {
                        CdkStatusLine(
                            cdk = mirrorChyanCdk,
                            checking = cdkChecking,
                            state = cdkState,
                            expiresAt = cdkExpiresAt,
                        )
                    },
                )
            }

            // GitHub 反代加速域名输入框（仅 GitHub 时显示）
            MaaAnimatedVisibility(visible = updateSource == UpdateSource.GITHUB) {
                GithubProxyInputField(
                    proxy = githubProxy,
                    onProxyChange = { viewModel.setGithubProxy(it) },
                )
            }

            // 下载中换源确认弹窗
            pendingSwitchSource?.let { source ->
                AdaptiveTaskPromptDialog(
                    visible = true,
                    title = stringResource(R.string.update_switch_source_title),
                    message = stringResource(
                        R.string.update_switch_source_message,
                        stringResource(source.resId)
                    ),
                    onConfirm = {
                        viewModel.switchSourceAndRestartDownload(source)
                        pendingSwitchSource = null
                    },
                    onDismissRequest = { pendingSwitchSource = null },
                    confirmText = stringResource(R.string.common_confirm),
                    dismissText = stringResource(R.string.common_cancel),
                    icon = Icons.Rounded.Info,
                    landscapeAdaptive = true,
                )
            }
        }
    }
}

/**
 * CDK 输入框
 */
@Composable
private fun CdkInputField(
    cdk: String,
    onCdkChange: (String) -> Unit,
    status: @Composable () -> Unit,
) {
    val context = LocalContext.current
    CollapsibleSecretField(
        title = stringResource(R.string.update_cdk_label),
        value = cdk,
        onValueChange = onCdkChange,
        placeholder = stringResource(R.string.update_cdk_placeholder),
        status = status,
        footer = {
            TextButton(
                onClick = { Misc.openUriSafely(context, "https://mirrorchyan.com/") }
            ) {
                Text(
                    text = stringResource(R.string.update_cdk_subscribe),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        },
    )
}


/** 规则对齐 WPF UpdateCredentialModel 的 StatusText / StatusBrush */
@Composable
private fun CdkStatusLine(
    cdk: String,
    checking: Boolean,
    state: MirrorChyanCdkStatus.State,
    expiresAt: Long,
) {
    if (cdk.isBlank()) return
    val now = System.currentTimeMillis() / 1000
    val (text, role) = when {
        checking -> stringResource(R.string.update_cdk_status_checking) to LogColorRole.INFO
        state is MirrorChyanCdkStatus.State.Invalid ->
            stringResource(R.string.update_error_key_invalid) to LogColorRole.ERROR

        state is MirrorChyanCdkStatus.State.Expired || expiresAt in 1..now ->
            stringResource(R.string.update_error_key_expired) to LogColorRole.ERROR

        state is MirrorChyanCdkStatus.State.Failed ->
            (state.reason?.text?.asString()
                ?: stringResource(R.string.update_cdk_status_failed)) to LogColorRole.ERROR

        expiresAt > now -> {
            val days = (expiresAt - now) / 86_400.0
            stringResource(
                R.string.update_cdk_status_remaining_days,
                String.format(Locale.ROOT, "%.1f", days)
            ) to if (days <= 7) LogColorRole.WARNING else LogColorRole.SUCCESS
        }

        state is MirrorChyanCdkStatus.State.Valid ->
            stringResource(R.string.update_cdk_status_expiration_unknown) to LogColorRole.INFO

        else -> return
    }
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = role.themedColor(),
        modifier = Modifier.padding(vertical = 4.dp),
    )
}

@Composable
private fun AppUpdateProgress(
    appUpdateState: UpdateProcessState,
    onCancel: () -> Unit
) {
    when (appUpdateState) {
        is UpdateProcessState.Downloading -> {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(
                            R.string.update_progress_app_downloading,
                            appUpdateState.progress.toString()
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = appUpdateState.speed,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    CancelDownloadButton(onCancel = onCancel)
                }
                LinearProgressIndicator(
                    progress = { appUpdateState.progress / 100f },
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        is UpdateProcessState.Installing -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp
                )
                Text(
                    text = stringResource(R.string.update_progress_app_installing),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }

        else -> {}
    }
}

/**
 * 进度行尾部的取消按钮
 */
@Composable
private fun CancelDownloadButton(onCancel: () -> Unit) {
    // 不压最小触控尺寸的话 IconButton 会把进度行顶到 48dp
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        IconButton(
            onClick = onCancel,
            modifier = Modifier.size(24.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = stringResource(R.string.update_cancel_download_cd),
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * 资源更新进度显示
 */
@Composable
private fun ResourceUpdateProgress(
    resourceUpdateState: UpdateProcessState,
    onCancel: () -> Unit
) {
    when (resourceUpdateState) {
        is UpdateProcessState.Downloading -> {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(
                            R.string.update_progress_resource_downloading,
                            resourceUpdateState.progress.toString()
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = resourceUpdateState.speed,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    CancelDownloadButton(onCancel = onCancel)
                }
                LinearProgressIndicator(
                    progress = { resourceUpdateState.progress / 100f },
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        is UpdateProcessState.Extracting -> {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(
                            R.string.update_progress_resource_extracting,
                            resourceUpdateState.progress.toString()
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "${resourceUpdateState.current}/${resourceUpdateState.total}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                LinearProgressIndicator(
                    progress = { resourceUpdateState.progress / 100f },
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.secondary
                )
            }
        }

        is UpdateProcessState.Deferred -> {
            Text(
                text = stringResource(R.string.update_progress_resource_deferred),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
            )
        }

        else -> {}
    }
}

/**
 * 更新源选择按钮组
 */
@Composable
private fun UpdateSourceButtonGroup(
    selectedSource: UpdateSource,
    onSourceSelected: (UpdateSource) -> Unit,
    onInfoClick: (UpdateSource) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        UpdateSource.entries.forEach { source ->
            val sourceName = stringResource(source.resId)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .selectable(
                        selected = source == selectedSource,
                        onClick = { onSourceSelected(source) },
                        role = Role.RadioButton
                    )
            ) {
                RadioButton(
                    selected = source == selectedSource,
                    onClick = null
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = sourceName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = stringResource(
                        R.string.update_card_about_source_cd,
                        sourceName
                    ),
                    modifier = Modifier
                        .padding(start = 2.dp)
                        .size(16.dp)
                        .iconClickable { onInfoClick(source) },
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

/**
 * 应用更新确认弹窗
 */
@Composable
private fun AppUpdateConfirmDialog(
    updateInfo: UpdateInfo,
    currentVersion: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AdaptiveTaskPromptDialog(
        visible = true,
        title = stringResource(R.string.dialog_update_found_title),
        onConfirm = onConfirm,
        onDismissRequest = onDismiss,
        confirmText = stringResource(R.string.dialog_update_now),
        confirmColor = Color(0xFF4CAF50),
        dismissText = stringResource(R.string.dialog_update_later),
        icon = Icons.Rounded.Info,
        landscapeAdaptive = true,
        guardDismissFromAutoClick = true,
        content = {
            // 更新说明自带版本号
            if (!updateInfo.releaseNote.isNullOrBlank()) {
                ReleaseNoteText(markdown = updateInfo.releaseNote, modifier = Modifier.fillMaxWidth())
            } else {
                Text(
                    text = "$currentVersion → ${updateInfo.version}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )
            }
        }
    )
}

/**
 * 错误提示弹窗
 */
@Composable
private fun ErrorDialog(
    message: String,
    onDismiss: () -> Unit
) {
    AdaptiveTaskPromptDialog(
        visible = true,
        title = stringResource(R.string.dialog_update_failed_title),
        message = message,
        onConfirm = onDismiss,
        onDismissRequest = onDismiss,
        confirmText = stringResource(R.string.common_confirm),
        dismissText = null,
        icon = Icons.Rounded.Warning,
        confirmColor = MaterialTheme.colorScheme.error
    )
}

/**
 * GitHub 反代加速域名输入框
 *
 * 复用 [CollapsibleSection] 的折叠/展开交互，与 CDK 输入框的 UX 一致；
 * 但代理域名不是机密，明文展示，不提供密码遮蔽能力。
 */
@Composable
private fun GithubProxyInputField(
    proxy: String,
    onProxyChange: (String) -> Unit,
) {
    val context = LocalContext.current
    val invalidMessage = stringResource(R.string.update_github_proxy_invalid)
    // 本地缓冲：输入期间由 local 驱动输入框，避免 DataStore 异步回流把 value 覆盖成旧值导致光标跳到开头
    var local by remember { mutableStateOf(proxy) }
    var focused by remember { mutableStateOf(false) }
    // 失焦后再与外部值对齐；输入中回流的是上一拍旧值，接了会冲掉刚打的字
    LaunchedEffect(proxy, focused) {
        if (!focused && proxy != local) local = proxy
    }
    CollapsibleSection(
        title = stringResource(R.string.update_github_proxy_label),
        sectionKey = "github_proxy",
        initiallyExpanded = proxy.isEmpty(),
    ) {
        OutlinedTextField(
            value = local,
            onValueChange = {
                local = it
                onProxyChange(it)
            },
            placeholder = { Text(stringResource(R.string.update_github_proxy_placeholder)) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 4.dp)
                .onFocusChanged {
                    // 失焦时校验：非空且非法才提示，空值表示不启用，保留用户原文不清空
                    if (focused && !it.isFocused && local.isNotBlank() &&
                        GitHubUrlProxy.normalize(local) == null
                    ) {
                        Toast.makeText(context, invalidMessage, Toast.LENGTH_SHORT).show()
                    }
                    focused = it.isFocused
                },
        )
        Text(
            text = stringResource(R.string.update_github_proxy_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 4.dp),
        )
    }
}
