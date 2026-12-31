package com.aliothmoon.maameow.presentation.view.panel

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.constant.MaaApi
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.domain.service.MaaVfs
import com.aliothmoon.maameow.domain.service.MaaVfsPaths
import com.aliothmoon.maameow.data.model.CustomInfrastConfig
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.domain.enums.InfrastMode
import com.aliothmoon.maameow.domain.enums.InfrastRoomType
import com.aliothmoon.maameow.domain.enums.UiUsageConstants
import com.aliothmoon.maameow.presentation.LocalFloatingWindowContext
import com.aliothmoon.maameow.presentation.LocalInputFocusManager
import com.aliothmoon.maameow.presentation.components.CheckBoxWithExpandableTip
import com.aliothmoon.maameow.presentation.components.WeeklyScheduleSection
import com.aliothmoon.maameow.presentation.components.LocalPageVisible
import com.aliothmoon.maameow.presentation.components.launchOrToast
import com.aliothmoon.maameow.presentation.components.rememberPageVisible
import com.aliothmoon.maameow.presentation.components.rememberStagedBeyondViewportCount
import com.aliothmoon.maameow.presentation.components.tip.ExpandableTipContent
import com.aliothmoon.maameow.presentation.components.tip.ExpandableTipIcon
import com.aliothmoon.maameow.theme.MaaAnimatedVisibility
import com.aliothmoon.maameow.utils.JsonUtils
import com.aliothmoon.maameow.utils.Misc
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import sh.calvin.reorderable.ReorderableColumn
import timber.log.Timber

/**
 * 基建换班配置面板
 */
@Composable
fun InfrastConfigPanel(
    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit, modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(PaddingValues(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 4.dp)),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        val pagerState = rememberPagerState(
            initialPage = 0, pageCount = { 2 })
        val coroutineScope = rememberCoroutineScope()
        val inputFocus = LocalInputFocusManager.current

        // Tab 行
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.common_tab_general),
                style = MaterialTheme.typography.bodyMedium,
                color = if (pagerState.currentPage == 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = if (pagerState.currentPage == 0) FontWeight.Bold else FontWeight.Normal,
                modifier = Modifier.clickable(interactionSource = null, indication = null) {
                    inputFocus.clear()
                    coroutineScope.launch {
                        pagerState.animateScrollToPage(0)
                    }
                })
            Text(
                text = stringResource(R.string.common_tab_advanced),
                style = MaterialTheme.typography.bodyMedium,
                color = if (pagerState.currentPage == 1) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = if (pagerState.currentPage == 1) FontWeight.Bold else FontWeight.Normal,
                modifier = Modifier.clickable(interactionSource = null, indication = null) {
                    inputFocus.clear()
                    coroutineScope.launch {
                        pagerState.animateScrollToPage(1)
                    }
                })
        }

        HorizontalDivider(
            modifier = Modifier.padding(
                top = 4.dp, bottom = 8.dp
            )
        )

        // Tab 内容区
        HorizontalPager(
            pageSize = PageSize.Fill,
            state = pagerState,
            beyondViewportPageCount = rememberStagedBeyondViewportCount(pagerState, 1),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            userScrollEnabled = true
        ) { page ->
            CompositionLocalProvider(LocalPageVisible provides rememberPageVisible(pagerState, page)) {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxSize()
                ) {
                    when (page) {
                        0 -> {
                            item {
                                InfrastModeSection(config, onConfigChange)
                            }
                            item {
                                MaaAnimatedVisibility(
                                    visible = config.mode == InfrastMode.Custom,
                                    enter = expandVertically(),
                                    exit = shrinkVertically()
                                ) {
                                    CustomInfrastSection(config, onConfigChange)
                                }
                            }
                            item {
                                MaaAnimatedVisibility(
                                    visible = config.mode != InfrastMode.Custom,
                                    enter = expandVertically(),
                                    exit = shrinkVertically()
                                ) {
                                    UsesOfDronesSection(config, onConfigChange)
                                }
                            }
                            item {
                                MaaAnimatedVisibility(
                                    visible = config.mode != InfrastMode.Rotation,
                                    enter = expandVertically(),
                                    exit = shrinkVertically()
                                ) {
                                    DormThresholdSection(config, onConfigChange)
                                }
                            }
                            item {
                                GameReminderSection()
                            }
                            item {
                                FacilitiesSection(config, onConfigChange)
                            }
                        }

                        else -> {
                            item {
                                MaaAnimatedVisibility(
                                    visible = config.mode != InfrastMode.Rotation,
                                    enter = expandVertically(),
                                    exit = shrinkVertically()
                                ) {
                                    DormTrustEnabledSection(config, onConfigChange)
                                }
                            }
                            item {
                                MaaAnimatedVisibility(
                                    visible = config.mode != InfrastMode.Rotation,
                                    enter = expandVertically(),
                                    exit = shrinkVertically()
                                ) {
                                    DormFilterNotStationedSection(config, onConfigChange)
                                }
                            }
                            item {
                                OriginiumShardAutoReplenishmentSection(config, onConfigChange)
                            }
                            item {
                                ReceptionMessageBoardReceiveSection(config, onConfigChange)
                            }
                            item {
                                ReceptionClueExchangeSection(config, onConfigChange)
                            }
                            item {
                                ReceptionSendClueSection(config, onConfigChange)
                            }
                            item {
                                ContinueTrainingSection(config, onConfigChange)
                            }
                            item {
                                // 合并隐藏项，避免多出间距
                                MaaAnimatedVisibility(
                                    visible = config.mode == InfrastMode.Normal,
                                    enter = expandVertically(),
                                    exit = shrinkVertically()
                                ) {
                                    Column {
                                        FiammettaRecoverySection(config, onConfigChange)
                                        MaaAnimatedVisibility(
                                            visible = config.fiammettaRecoveryEnabled,
                                            enter = expandVertically(),
                                            exit = shrinkVertically()
                                        ) {
                                            FiammettaTargetsSection(
                                                config,
                                                onConfigChange,
                                                modifier = Modifier.padding(top = 12.dp)
                                            )
                                        }
                                    }
                                }
                            }
                            item {
                                MaaAnimatedVisibility(
                                    visible = config.mode == InfrastMode.Normal,
                                    enter = expandVertically(),
                                    exit = shrinkVertically()
                                ) {
                                    CrossFacilityTeamsSection(config, onConfigChange)
                                }
                            }
                            item {
                                WeeklyScheduleSection(
                                    config = config,
                                    onEnabledChange = { onConfigChange(config.copy(useWeeklySchedule = it)) },
                                    onScheduleChange = { onConfigChange(config.copy(weeklySchedule = it)) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 基建模式选择区域
 */
@Composable
private fun InfrastModeSection(
    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = stringResource(R.string.panel_infrast_mode_title),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            InfrastMode.values.forEach {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(
                        selected = config.mode == it,
                        onClick = { onConfigChange(config.copy(mode = it)) },
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = infrastModeLabel(it),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }

        // Rotation 模式提示文字
        MaaAnimatedVisibility(
            visible = config.mode == InfrastMode.Rotation,
            enter = expandVertically(),
            exit = shrinkVertically()
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(4.dp)
            ) {
                Text(
                    text = stringResource(R.string.panel_infrast_mode_rotation_tip),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }
    }
}

/**
 * 自定义基建配置区域（仅 Custom 模式显示）
 */
@Composable
private fun CustomInfrastSection(
    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit
) {
    val pathConfig: MaaPathConfig = koinInject()
    val vfs: MaaVfs = koinInject()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isInFloatingWindow = LocalFloatingWindowContext.current
    val resources = LocalResources.current

    // SAF 文件选择器（悬浮窗环境下不可用）
    val filePicker = if (!isInFloatingWindow) {
        rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri: Uri? ->
            uri ?: return@rememberLauncherForActivityResult
            scope.launch {
                val imported = withContext(Dispatchers.IO) {
                    runCatching {
                        val destDir = File(pathConfig.rootDir, "custom_infrast").apply { mkdirs() }
                        val rawName = queryFileName(context, uri) ?: "user_infrast.json"
                        val nameWithoutExt = rawName.substringBeforeLast(".")
                        val ext = rawName.substringAfterLast(".", "json")
                        val hash = Integer.toHexString(nameWithoutExt.hashCode()).takeLast(6)
                        val safeName = "${nameWithoutExt}_${hash}.${ext}"
                            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                        val destFile = File(destDir, safeName)
                        val tmpFile = File(destDir, "$safeName.tmp")
                        try {
                            val input = context.contentResolver.openInputStream(uri)
                                ?: throw FileNotFoundException(uri.toString())
                            input.use { src -> tmpFile.outputStream().use { src.copyTo(it) } }
                            if (!tmpFile.renameTo(destFile)) throw IOException("rename failed: $safeName")
                        } finally {
                            tmpFile.delete()
                        }
                        destFile
                    }
                }
                imported.onSuccess { destFile ->
                    onConfigChange(
                        config.copy(
                            defaultInfrast = UiUsageConstants.USER_DEFINED_INFRAST,
                            customInfrastFile = destFile.absolutePath,
                            customInfrastPlanSelect = -1
                        )
                    )
                }.onFailure { e ->
                    Timber.w(e, "Import custom infrast failed: %s", uri)
                    val detail = e.message ?: e.javaClass.simpleName
                    Toast.makeText(
                        context,
                        resources.getString(R.string.settings_import_failed, detail),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    } else null

    // 解析后的配置（用于计划下拉框）
    val (custom, setCustom) = remember { mutableStateOf<CustomInfrastConfig?>(null) }
    val (error, setError) = remember { mutableStateOf<String?>(null) }
    val fileNotFoundMsg = stringResource(R.string.panel_infrast_file_not_found)
    val parseFailedFmt = stringResource(R.string.panel_infrast_parse_failed, "%s")

    // 当文件路径变化时解析配置
    LaunchedEffect(config.customInfrastFile) {
        if (config.customInfrastFile.isBlank()) {
            setCustom(null)
            setError(null)
            return@LaunchedEffect
        }
        withContext(Dispatchers.IO) {
            try {
                val content = vfs.readUtf8(config.customInfrastFile)
                if (content != null) {
                    val parsed = JsonUtils.common.decodeFromString<CustomInfrastConfig>(content)
                    setCustom(parsed)
                    setError(null)
                    // 同步时间段数据 + 计划名列表 + 排班计划存在时自动选中第一个
                    val periods = parsed.plans.map { it.period }
                    val names = parsed.plans.mapIndexed { index, plan ->
                        plan.name ?: "Plan ${('A' + index)}"
                    }
                    val hasPeriodicPlan = parsed.plans.any { it.period.isNotEmpty() }
                    val autoSelect = !hasPeriodicPlan
                            && config.customInfrastPlanSelect == -1
                            && parsed.plans.isNotEmpty()
                    if (autoSelect
                        || periods != config.customPlanPeriods
                        || names != config.customPlanNames
                    ) {
                        val planIndex = if (autoSelect) 0 else config.customInfrastPlanSelect
                        onConfigChange(
                            config.copy(
                                customPlanPeriods = periods,
                                customPlanNames = names,
                                customInfrastPlanSelect = planIndex
                            )
                        )
                    }
                } else {
                    setCustom(null)
                    setError(fileNotFoundMsg)
                }
            } catch (e: Exception) {
                setCustom(null)
                setError(parseFailedFmt.format(e.message.orEmpty()))
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // 配置信息卡片（仅当 custom 有 title/description 时显示）
        if (custom != null && custom.plans.isNotEmpty()) {
            if (!custom.title.isNullOrBlank() || !custom.description.isNullOrBlank()) {
                var descExpanded by remember { mutableStateOf(false) }
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                    ), modifier = Modifier
                        .clip(CardDefaults.shape)
                        .clickable(
                            enabled = !custom.description.isNullOrBlank()
                        ) { descExpanded = !descExpanded }) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (!custom.title.isNullOrBlank()) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = custom.title.replace("\\n", "\n"),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f)
                                )
                                if (!custom.description.isNullOrBlank()) {
                                    ExpandableTipIcon(
                                        expanded = descExpanded,
                                        onExpandedChange = { descExpanded = it })
                                }
                            }
                        }
                        MaaAnimatedVisibility(
                            visible = descExpanded && !custom.description.isNullOrBlank(),
                            enter = expandVertically(),
                            exit = shrinkVertically()
                        ) {
                            Text(
                                text = custom.description?.replace("\\n", "\n") ?: "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // 在线生成器链接
        val context = LocalContext.current
        Text(
            text = stringResource(R.string.panel_infrast_scheduler_builder),
            style = MaterialTheme.typography.bodySmall.copy(
                textDecoration = TextDecoration.Underline
            ), color = MaterialTheme.colorScheme.primary, modifier = Modifier.clip(RoundedCornerShape(4.dp)).clickable {
                Misc.openUriSafely(context, MaaApi.BASE_SCHEDULING_SCHEMA)
            })

        val importBackgroundOnlyMessage =
            stringResource(R.string.panel_infrast_import_background_only)

        // 内置配置选择
        PresetButtonGroup(
            selectedPreset = config.defaultInfrast, onPresetSelected = { preset ->
                if (preset == UiUsageConstants.USER_DEFINED_INFRAST) {
                    if (filePicker != null) {
                        filePicker.launchOrToast(context, arrayOf("application/json"))
                    } else {
                        Toast.makeText(
                            context,
                            importBackgroundOnlyMessage,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } else {
                    val filePath = MaaVfsPaths.baseResourcePath("custom_infrast/$preset")
                    onConfigChange(
                        config.copy(
                            defaultInfrast = preset,
                            customInfrastFile = filePath,
                            customInfrastPlanSelect = -1
                        )
                    )
                }
            })

        // 排班计划选择
        if (custom != null && custom.plans.isNotEmpty()) {
            PlanSelectButtonGroup(
                plans = custom.plans,
                selectedPlanIndex = config.customInfrastPlanSelect,
                onPlanSelected = {
                    onConfigChange(config.copy(customInfrastPlanSelect = it))
                })
        }

        //  解析错误提示
        if (error != null) {
            Text(
                text = error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}

/**
 * 内置预设按钮组
 */
@Composable
private fun PresetButtonGroup(
    selectedPreset: String, onPresetSelected: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = stringResource(R.string.panel_infrast_presets_title),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )

        UiUsageConstants.defaultInfrastPresets.forEach { key ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { onPresetSelected(key) }) {
                RadioButton(
                    selected = selectedPreset == key,
                    onClick = { onPresetSelected(key) },
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = infrastPresetLabel(key),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}

/**
 * 计划选择按钮组
 */
@Composable
private fun PlanSelectButtonGroup(
    plans: List<CustomInfrastConfig.Plan>, selectedPlanIndex: Int, onPlanSelected: (Int) -> Unit
) {
    val hasPeriodicPlan = plans.any { it.period.isNotEmpty() }
    val hasNonPeriodicPlan = plans.any { it.period.isEmpty() }

    var now by remember { mutableStateOf(LocalTime.now()) }
    val pageVisible by LocalPageVisible.current
    LaunchedEffect(hasPeriodicPlan, pageVisible) {
        if (!hasPeriodicPlan || !pageVisible) return@LaunchedEffect
        while (isActive) {
            now = LocalTime.now()
            delay(60_000L - (System.currentTimeMillis() % 60_000L))
        }
    }

    // 计算当前时间匹配的计划, 匹配不到时兜底第一个
    val matchedPlan = if (hasPeriodicPlan) {
        val formatter = DateTimeFormatter.ofPattern("H:mm")
        plans.firstOrNull { plan ->
            plan.period.any { range ->
                if (range.size < 2) return@any false
                val start = runCatching { LocalTime.parse(range[0], formatter) }.getOrNull()
                    ?: return@any false
                val end = runCatching { LocalTime.parse(range[1], formatter) }.getOrNull()
                    ?: return@any false
                if (start <= end) now in start..end
                else now >= start || now <= end
            }
        }
    } else null
    val inPeriodGap = hasPeriodicPlan && matchedPlan == null
    val currentPlanDisplayName =
        (matchedPlan ?: plans.firstOrNull())?.name ?: "???"

    var tipExpanded by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.panel_infrast_plan_title),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            ExpandableTipIcon(
                expanded = tipExpanded, onExpandedChange = { tipExpanded = it })
        }

        val tip =
            stringResource(R.string.panel_infrast_plan_tip)
        ExpandableTipContent(
            visible = tipExpanded, tipText = tip
        )

        // 当前时间不在任何时间段内, 说明兜底行为
        if (inPeriodGap && selectedPlanIndex == -1) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = stringResource(
                            R.string.panel_infrast_plan_period_gap_warning,
                            currentPlanDisplayName
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }
        }

        // 时间轮换项（仅当存在带 period 的计划时显示）
        if (hasPeriodicPlan) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { onPlanSelected(-1) }) {
                RadioButton(
                    selected = selectedPlanIndex == -1,
                    onClick = { onPlanSelected(-1) },
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = stringResource(
                        R.string.panel_infrast_plan_auto_switch,
                        currentPlanDisplayName
                    ),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        // 各计划选项
        plans.forEachIndexed { index, plan ->
            val periodText = if (plan.period.isNotEmpty()) {
                plan.period.joinToString(", ") { range ->
                    if (range.size >= 2) "${range[0]}-${range[1]}" else ""
                }
            } else ""
            val label = buildString {
                append(plan.name ?: "Plan ${'A' + index}")
                if (periodText.isNotBlank()) append(" ($periodText)")
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { onPlanSelected(index) }) {
                RadioButton(
                    selected = selectedPlanIndex == index,
                    onClick = { onPlanSelected(index) },
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = label, style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        // 当前选中计划的描述
        if (selectedPlanIndex >= 0 && selectedPlanIndex < plans.size) {
            val desc = plans[selectedPlanIndex].description
            if (!desc.isNullOrBlank()) {
                Text(
                    text = desc,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 部分计划无时间段警告
        if (hasPeriodicPlan && hasNonPeriodicPlan) {
            Text(
                text = stringResource(R.string.panel_infrast_plan_missing_period_warning),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}

@Composable
private fun infrastModeLabel(mode: InfrastMode): String {
    return when (mode) {
        InfrastMode.Normal -> stringResource(R.string.panel_infrast_mode_normal)
        InfrastMode.Custom -> stringResource(R.string.panel_infrast_mode_custom)
        InfrastMode.Rotation -> stringResource(R.string.panel_infrast_mode_rotation)
    }
}

@Composable
private fun infrastPresetLabel(key: String): String {
    return when (key) {
        UiUsageConstants.USER_DEFINED_INFRAST -> stringResource(R.string.panel_infrast_preset_user_defined)
        "153_layout_3_times_a_day.json" -> stringResource(R.string.panel_infrast_preset_153_3x)
        "153_layout_4_times_a_day.json" -> stringResource(R.string.panel_infrast_preset_153_4x)
        "243_layout_3_times_a_day.json" -> stringResource(R.string.panel_infrast_preset_243_3x)
        "243_layout_4_times_a_day.json" -> stringResource(R.string.panel_infrast_preset_243_4x)
        "252_layout_3_times_a_day.json" -> stringResource(R.string.panel_infrast_preset_252_3x)
        "333_layout_for_Orundum_3_times_a_day.json" -> stringResource(R.string.panel_infrast_preset_333_3x)
        else -> key
    }
}

@Composable
private fun infrastRoomTypeLabel(roomType: InfrastRoomType): String {
    return when (roomType) {
        InfrastRoomType.Mfg -> stringResource(R.string.panel_infrast_room_mfg)
        InfrastRoomType.Trade -> stringResource(R.string.panel_infrast_room_trade)
        InfrastRoomType.Control -> stringResource(R.string.panel_infrast_room_control)
        InfrastRoomType.Power -> stringResource(R.string.panel_infrast_room_power)
        InfrastRoomType.Reception -> stringResource(R.string.panel_infrast_room_reception)
        InfrastRoomType.Office -> stringResource(R.string.panel_infrast_room_office)
        InfrastRoomType.Recycle -> stringResource(R.string.panel_infrast_room_recycle)
        InfrastRoomType.Dorm -> stringResource(R.string.panel_infrast_room_dorm)
        InfrastRoomType.Processing -> stringResource(R.string.panel_infrast_room_processing)
        InfrastRoomType.Training -> stringResource(R.string.panel_infrast_room_training)
        InfrastRoomType.AssistantChange -> stringResource(R.string.panel_infrast_room_assistant_change)
    }
}

@Composable
private fun localizedDroneUsageOptions(): List<Pair<String, String>> {
    return UiUsageConstants.droneUsageValues.map { usage ->
        usage to when (usage) {
            "_NotUse" -> stringResource(R.string.panel_infrast_drones_not_use)
            "Money" -> stringResource(R.string.panel_infrast_drones_money)
            "SyntheticJade" -> stringResource(R.string.panel_infrast_drones_synthetic_jade)
            "CombatRecord" -> stringResource(R.string.panel_infrast_drones_combat_record)
            "PureGold" -> stringResource(R.string.panel_infrast_drones_pure_gold)
            "OriginStone" -> stringResource(R.string.panel_infrast_drones_origin_stone)
            "Chip" -> stringResource(R.string.panel_infrast_drones_chip)
            else -> usage
        }
    }
}

/**
 * 无人机用途选择区域
 * 使用 RadioButton 单选按钮组，FlowRow 自动换行
 */
@Composable
private fun UsesOfDronesSection(
    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit
) {
    val options = localizedDroneUsageOptions()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = stringResource(R.string.panel_infrast_drones_title),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            options.forEach { (value, label) ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .widthIn(min = 80.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onConfigChange(config.copy(usesOfDrones = value)) }) {
                    RadioButton(
                        selected = config.usesOfDrones == value,
                        onClick = { onConfigChange(config.copy(usesOfDrones = value)) },
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = label, style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }
    }
}

/**
 * 心情阈值设置区域
 */
@Composable
private fun DormThresholdSection(
    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit
) {
    var tipExpanded by remember { mutableStateOf(false) }
    // 拖动时只改本地值，松手再提交，免得每帧都写盘
    var dragValue by remember(config.dormThreshold) { mutableFloatStateOf(config.dormThreshold.toFloat()) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.panel_infrast_dorm_threshold_title),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                ExpandableTipIcon(
                    expanded = tipExpanded, onExpandedChange = { tipExpanded = it })
            }
            Text(
                text = "${dragValue.toInt()}%",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
        }

        ExpandableTipContent(
            visible = tipExpanded,
            tipText = stringResource(R.string.panel_infrast_dorm_threshold_tip)
        )

        Slider(
            value = dragValue,
            onValueChange = { dragValue = it },
            onValueChangeFinished = { onConfigChange(config.copy(dormThreshold = dragValue.toInt())) },
            valueRange = 0f..100f,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

/**
 * 游戏内基建提醒设置说明
 */
@Composable
private fun GameReminderSection() {
    var tipExpanded by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.panel_infrast_game_reminder_title),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            ExpandableTipIcon(
                expanded = tipExpanded, onExpandedChange = { tipExpanded = it })
        }
        ExpandableTipContent(
            visible = tipExpanded,
            tipText = stringResource(R.string.panel_infrast_game_reminder_tip)
        )
    }
}

/**
 * 设施列表区域
 */
@Composable
private fun FacilitiesSection(
    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit
) {

    var tipExpanded by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.panel_infrast_facilities_title),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            ExpandableTipIcon(
                expanded = tipExpanded, onExpandedChange = { tipExpanded = it })
        }

        // Normal 模式下换班顺序由 core 统一安排
        val reorderable = config.mode != InfrastMode.Normal

        // List 不是稳定类型，不记忆会让列表每次重组都重建
        val facilities = remember(config.facilities) { config.availableFacilities() }

        ExpandableTipContent(
            visible = tipExpanded,
            tipText = stringResource(
                if (reorderable) R.string.panel_infrast_facilities_tip
                else R.string.panel_infrast_facilities_tip_normal
            )
        )

        FacilityList(
            facilities = facilities,
            reorderable = reorderable,
            onFacilitiesChange = { onConfigChange(config.withAvailableFacilities(it)) })

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = {
                    onConfigChange(
                        config.withAvailableFacilities(facilities.map { it.first to true }),
                    )
                },
                modifier = Modifier.weight(1f),
                shape = MaterialTheme.shapes.small,
            ) {
                Text(stringResource(R.string.common_select_all))
            }

            OutlinedButton(
                onClick = {
                    onConfigChange(
                        config.withAvailableFacilities(facilities.map { it.first to false }),
                    )
                },
                modifier = Modifier.weight(1f),
                shape = MaterialTheme.shapes.small,
            ) {
                Text(stringResource(R.string.common_clear))
            }
        }
    }
}

/**
 * 设施列表展示（勾选 + 可选的拖拽排序）
 *
 * @param facilities 设施列表（有序，含启用状态）
 * @param reorderable 是否允许长按拖拽排序
 * @param onFacilitiesChange 设施列表变化回调
 */
@Composable
private fun FacilityList(
    facilities: List<Pair<InfrastRoomType, Boolean>>,
    reorderable: Boolean,
    onFacilitiesChange: (List<Pair<InfrastRoomType, Boolean>>) -> Unit
) {

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                // 常规模式缓存设施绘制，排序模式保留原图层策略
                compositingStrategy = if (reorderable) {
                    CompositingStrategy.Auto
                } else {
                    CompositingStrategy.Offscreen
                }
            },
        shape = RoundedCornerShape(4.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        ReorderableColumn(
            list = facilities, onSettle = { fromIndex, toIndex ->
                val newList = facilities.toMutableList().apply {
                    add(toIndex, removeAt(fromIndex))
                }
                onFacilitiesChange(newList)
            }, modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)
        ) { index, entry, isDragging ->
            key(entry.first) {
                ReorderableItem {
                    val (facility, enabled) = entry
                    val toggle = {
                        onFacilitiesChange(
                            facilities.map {
                                if (it.first == facility) it.first to !it.second else it
                            }
                        )
                    }
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (reorderable) Modifier.longPressDraggableHandle() else Modifier),
                        colors = CardDefaults.cardColors(
                            containerColor = when {
                                isDragging -> MaterialTheme.colorScheme.surfaceVariant
                                enabled -> MaterialTheme.colorScheme.surface
                                else -> MaterialTheme.colorScheme.surface.copy(alpha = 0.5f)
                            }
                        ),
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (isDragging) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outlineVariant
                        ),
                        elevation = CardDefaults.cardElevation(
                            defaultElevation = if (isDragging) 8.dp else 0.dp
                        ),
                        shape = MaterialTheme.shapes.extraSmall
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(onClick = toggle)
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = enabled,
                                onCheckedChange = { toggle() },
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            // 顺序即换班优先级，仅可排序时才有意义
                            if (reorderable) {
                                Text(
                                    text = "${index + 1}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.width(18.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                            }
                            Text(
                                text = infrastRoomTypeLabel(facility),
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (enabled) MaterialTheme.colorScheme.onSurface
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            if (reorderable) {
                                Icon(
                                    Icons.Default.Menu,
                                    contentDescription = stringResource(R.string.panel_infrast_facility_drag_reorder),
                                    modifier = Modifier
                                        .draggableHandle()
                                        .size(28.dp)
                                        .padding(5.dp),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 宿舍信赖模式（仅Normal模式显示）
 */
@Composable
private fun DormTrustEnabledSection(
    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = config.dormTrustEnabled,
            onCheckedChange = { onConfigChange(config.copy(dormTrustEnabled = it)) },
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.panel_infrast_dorm_trust),
            style = MaterialTheme.typography.bodyMedium
        )
    }
}

/**
 * 不将已进驻干员放入宿舍（仅Normal模式显示）
 */
@Composable
private fun DormFilterNotStationedSection(
    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit
) {
    var tipExpanded by remember { mutableStateOf(false) }

    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Checkbox(
                checked = config.dormFilterNotStationedEnabled,
                onCheckedChange = { onConfigChange(config.copy(dormFilterNotStationedEnabled = it)) },
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = stringResource(R.string.panel_infrast_dorm_filter_not_stationed),
                style = MaterialTheme.typography.bodyMedium
            )
            ExpandableTipIcon(
                expanded = tipExpanded, onExpandedChange = { tipExpanded = it })
        }
        ExpandableTipContent(
            visible = tipExpanded,
            tipText = stringResource(R.string.panel_infrast_dorm_filter_not_stationed_tip)
        )
    }
}

/**
 * 制造站搓玉自动补货
 */
@Composable
private fun OriginiumShardAutoReplenishmentSection(
    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top
    ) {
        Checkbox(
            checked = config.originiumShardAutoReplenishment,
            onCheckedChange = { onConfigChange(config.copy(originiumShardAutoReplenishment = it)) },
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.panel_infrast_originium_shard_auto_replenishment),
            style = MaterialTheme.typography.bodyMedium,
            lineHeight = MaterialTheme.typography.bodyMedium.lineHeight
        )
    }
}

/**
 * 会客室留言板领取信用
 */
@Composable
private fun ReceptionMessageBoardReceiveSection(
    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top
    ) {
        Checkbox(
            checked = config.receptionMessageBoard,
            onCheckedChange = { onConfigChange(config.copy(receptionMessageBoard = it)) },
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.panel_infrast_reception_message_board),
            style = MaterialTheme.typography.bodyMedium,
            lineHeight = MaterialTheme.typography.bodyMedium.lineHeight
        )
    }
}

/**
 * 会客室线索交流
 */
@Composable
private fun ReceptionClueExchangeSection(
    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top
    ) {
        Checkbox(
            checked = config.receptionClueExchange,
            onCheckedChange = { onConfigChange(config.copy(receptionClueExchange = it)) },
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.panel_infrast_reception_clue_exchange),
            style = MaterialTheme.typography.bodyMedium,
            lineHeight = MaterialTheme.typography.bodyMedium.lineHeight
        )
    }
}

/**
 * 会客室赠送线索
 */
@Composable
private fun ReceptionSendClueSection(
    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top
    ) {
        Checkbox(
            checked = config.receptionSendClue,
            onCheckedChange = { onConfigChange(config.copy(receptionSendClue = it)) },
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.panel_infrast_reception_send_clue),
            style = MaterialTheme.typography.bodyMedium,
            lineHeight = MaterialTheme.typography.bodyMedium.lineHeight
        )
    }
}

/**
 * 继续专精
 */
@Composable
private fun ContinueTrainingSection(
    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top
    ) {
        Checkbox(
            checked = config.continueTraining,
            onCheckedChange = { onConfigChange(config.copy(continueTraining = it)) },
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.panel_infrast_continue_training),
            style = MaterialTheme.typography.bodyMedium,
            lineHeight = MaterialTheme.typography.bodyMedium.lineHeight
        )
    }
}

private fun queryFileName(context: Context, uri: Uri): String? = Misc.queryFileName(context, uri)

/** 菲亚梅塔心情恢复开关（仅 Normal 模式显示），关闭时 core 跳过宿舍前置轮 */
@Composable
private fun FiammettaRecoverySection(
    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit
) {
    var tipExpanded by remember { mutableStateOf(false) }

    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Checkbox(
                checked = config.fiammettaRecoveryEnabled,
                onCheckedChange = { onConfigChange(config.copy(fiammettaRecoveryEnabled = it)) },
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = stringResource(R.string.panel_infrast_fiammetta_recovery),
                style = MaterialTheme.typography.bodyMedium
            )
            ExpandableTipIcon(
                expanded = tipExpanded, onExpandedChange = { tipExpanded = it })
        }
        ExpandableTipContent(
            visible = tipExpanded,
            tipText = stringResource(R.string.panel_infrast_fiammetta_recovery_tip)
        )
    }
}

/**
 * 菲亚梅塔恢复目标（仅 Normal 模式显示）
 * 选 1～3 个，选满后再选顶掉最早选的
 */
@Composable
private fun FiammettaTargetsSection(
    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit,
    modifier: Modifier = Modifier
) {
    var tipExpanded by remember { mutableStateOf(false) }
    val selected = config.fiammettaTargets

    Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.panel_infrast_fiammetta_targets_title),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            ExpandableTipIcon(
                expanded = tipExpanded, onExpandedChange = { tipExpanded = it })
        }

        ExpandableTipContent(
            visible = tipExpanded,
            tipText = stringResource(R.string.panel_infrast_fiammetta_targets_tip)
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            UiUsageConstants.fiammettaTargetValues.forEach { name ->
                val checked = name in selected
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .clickable {
                            val next = when {
                                // 至少保留 1 个，core 对空名单会回退默认三人
                                checked && selected.size <= 1 -> return@clickable
                                checked -> selected - name
                                selected.size >= UiUsageConstants.MAX_FIAMMETTA_TARGETS ->
                                    selected.drop(1) + name

                                else -> selected + name
                            }
                            onConfigChange(config.copy(fiammettaTargets = next))
                        },
                    color = if (checked) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Text(
                        text = fiammettaTargetLabel(name),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (checked) MaterialTheme.colorScheme.onPrimary
                        else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun fiammettaTargetLabel(name: String): String = when (name) {
    "清流" -> stringResource(R.string.panel_infrast_fiammetta_target_purestream)
    "可露希尔" -> stringResource(R.string.panel_infrast_fiammetta_target_closure)
    "但书" -> stringResource(R.string.panel_infrast_fiammetta_target_proviso)
    "巫恋" -> stringResource(R.string.panel_infrast_fiammetta_target_shamare)
    "龙舌兰" -> stringResource(R.string.panel_infrast_fiammetta_target_tequila)
    "歌蕾蒂娅" -> stringResource(R.string.panel_infrast_fiammetta_target_gladiia)
    "琴柳" -> stringResource(R.string.panel_infrast_fiammetta_target_saileach)
    "承曦格雷伊" -> stringResource(R.string.panel_infrast_fiammetta_target_greyy2)
    "温蒂" -> stringResource(R.string.panel_infrast_fiammetta_target_weedy)
    "槐琥" -> stringResource(R.string.panel_infrast_fiammetta_target_waai_fu)
    "至简" -> stringResource(R.string.panel_infrast_fiammetta_target_minimalist)
    "旅骨" -> stringResource(R.string.panel_infrast_fiammetta_target_hbound)
    else -> name
}

/**
 * 跨设施组合（仅 Normal 模式显示）
 */
@Composable
private fun CrossFacilityTeamsSection(
    config: InfrastConfig, onConfigChange: (InfrastConfig) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CheckBoxWithExpandableTip(
            checked = config.usePinusSylvestris,
            onCheckedChange = { onConfigChange(config.copy(usePinusSylvestris = it)) },
            label = stringResource(R.string.panel_infrast_use_pinus_sylvestris),
            tipText = stringResource(R.string.panel_infrast_use_pinus_sylvestris_tip)
        )
        CheckBoxWithExpandableTip(
            checked = config.usePerceptionInformation,
            onCheckedChange = { onConfigChange(config.copy(usePerceptionInformation = it)) },
            label = stringResource(R.string.panel_infrast_use_perception_information),
            tipText = stringResource(R.string.panel_infrast_use_perception_information_tip)
        )
        CheckBoxWithExpandableTip(
            checked = config.useWorldlyPlight,
            onCheckedChange = { onConfigChange(config.copy(useWorldlyPlight = it)) },
            label = stringResource(R.string.panel_infrast_use_worldly_plight),
            tipText = stringResource(R.string.panel_infrast_use_worldly_plight_tip)
        )
        CheckBoxWithExpandableTip(
            checked = config.useAbyssalHunter,
            onCheckedChange = { onConfigChange(config.copy(useAbyssalHunter = it)) },
            label = stringResource(R.string.panel_infrast_use_abyssal_hunter),
            tipText = stringResource(R.string.panel_infrast_use_abyssal_hunter_tip)
        )
    }
}
