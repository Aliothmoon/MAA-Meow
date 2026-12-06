package com.aliothmoon.maameow.presentation.view.panel.fight

import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DragIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.FightConfig
import com.aliothmoon.maameow.data.model.StageResetMode
import com.aliothmoon.maameow.data.model.moveStage
import com.aliothmoon.maameow.data.model.stageOrder
import com.aliothmoon.maameow.data.repository.DepotRepository
import com.aliothmoon.maameow.data.resource.ActivityManager
import com.aliothmoon.maameow.data.resource.ItemHelper
import com.aliothmoon.maameow.data.resource.StageGroup
import com.aliothmoon.maameow.data.resource.StageInfo
import com.aliothmoon.maameow.domain.enums.UiUsageConstants
import com.aliothmoon.maameow.presentation.LocalInputFocusManager
import com.aliothmoon.maameow.presentation.components.CheckBoxWithExpandableTip
import com.aliothmoon.maameow.presentation.components.CheckBoxWithLabel
import com.aliothmoon.maameow.presentation.components.GuideAnchor
import com.aliothmoon.maameow.presentation.components.INumericField
import com.aliothmoon.maameow.presentation.components.LocalGuideHighlight
import com.aliothmoon.maameow.presentation.components.WeeklyScheduleSection
import com.aliothmoon.maameow.presentation.components.guideHighlight
import com.aliothmoon.maameow.presentation.components.rememberStagedBeyondViewportCount
import com.aliothmoon.maameow.presentation.components.tip.ExpandableTipContent
import com.aliothmoon.maameow.presentation.components.tip.ExpandableTipIcon
import com.aliothmoon.maameow.presentation.view.panel.common.GroupedStageButtonGroup
import com.aliothmoon.maameow.presentation.view.panel.common.StageBadge
import com.aliothmoon.maameow.presentation.view.panel.common.StageInputField
import com.aliothmoon.maameow.presentation.view.panel.common.StageRow
import com.aliothmoon.maameow.presentation.view.panel.common.stageDisplayName
import com.aliothmoon.maameow.theme.MaaAnimatedVisibility
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import org.koin.compose.koinInject
import sh.calvin.reorderable.ReorderableColumn
import sh.calvin.reorderable.ReorderableListItemScope


@Composable
fun FightConfigPanel(
    config: FightConfig,
    clientType: String,
    onConfigChange: (FightConfig) -> Unit,
    modifier: Modifier = Modifier,
    onStageMove: ((order: List<String>, from: Int, to: Int) -> Unit)? = null,
    activityManager: ActivityManager = koinInject(),
    itemHelper: ItemHelper = koinInject(),
    depotRepository: DepotRepository = koinInject()
) {
    // 资源收集
    val resourceCollectionInfo by activityManager.resourceCollection.collectAsStateWithLifecycle()
    val isResourceCollectionOpen = resourceCollectionInfo?.isOpen == true

    val dropItemsList by itemHelper.dropItems.collectAsStateWithLifecycle()
    val activityStages by activityManager.activityStages.collectAsStateWithLifecycle()
    val depotSnapshot by depotRepository.snapshot.collectAsStateWithLifecycle()
    val stageTips = remember(activityStages, depotSnapshot) {
        activityManager.getStageTips(
            inventory = depotSnapshot.items,
            hasSyncedInventory = depotSnapshot.hasSynced
        )
    }
    val resourceCollectionTipShown = remember(activityStages, resourceCollectionInfo) {
        activityManager.isResourceCollectionTipShown()
    }
    val todayName = remember(activityStages) { activityManager.getYjDayOfWeekName() }

    // 分组列表 -- 依赖 hideUnavailableStage 和活动关卡数据
    val stageGroups = remember(activityStages, config.hideUnavailableStage) {
        activityManager.getMergedStageGroups(config.hideUnavailableStage)
    }


    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(PaddingValues(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 4.dp)),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        val pagerState = rememberPagerState(
            initialPage = 0,
            pageCount = { 2 }
        )
        val coroutineScope = rememberCoroutineScope()
        val inputFocus = LocalInputFocusManager.current
        val generalListState = rememberLazyListState()
        val advancedListState = rememberLazyListState()

        // 演示：目标在另一页时描页签，在本页时滚到页末区块
        val guide = LocalGuideHighlight.current?.anchor
        val stageGuide = guide == GuideAnchor.STAGE_ITEM
        val weeklyGuide = guide == GuideAnchor.WEEKLY_SWITCH || guide == GuideAnchor.WEEKLY_DAY
        LaunchedEffect(stageGuide, pagerState.currentPage) {
            if (stageGuide && pagerState.currentPage == 0) generalListState.scrollToLast()
        }
        // 按 anchor 重跑，星期展开完再滚一次
        LaunchedEffect(guide, pagerState.currentPage) {
            if (!weeklyGuide || pagerState.currentPage != 1) return@LaunchedEffect
            advancedListState.scrollToLast()
            delay(280.milliseconds)
            advancedListState.scrollToLast()
        }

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
                modifier = Modifier
                    .guideHighlight(stageGuide && pagerState.currentPage != 0, corner = 4.dp)
                    .clickable(interactionSource = null, indication = null) {
                    inputFocus.clear()
                    coroutineScope.launch {
                        pagerState.animateScrollToPage(0)
                    }
                }
            )
            Text(
                text = stringResource(R.string.common_tab_advanced),
                style = MaterialTheme.typography.bodyMedium,
                color = if (pagerState.currentPage == 1) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = if (pagerState.currentPage == 1) FontWeight.Bold else FontWeight.Normal,
                modifier = Modifier
                    .guideHighlight(weeklyGuide && pagerState.currentPage != 1, corner = 4.dp)
                    .clickable(interactionSource = null, indication = null) {
                    inputFocus.clear()
                    coroutineScope.launch {
                        pagerState.animateScrollToPage(1)
                    }
                }
            )
        }

        HorizontalDivider(
            modifier = Modifier.padding(
                top = 2.dp,
                bottom = 4.dp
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
            LazyColumn(
                state = if (page == 0) generalListState else advancedListState,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                when (page) {
                    // 常规设置 Tab
                    0 -> {
                        // 今日开放关卡提示
                        item {
                            TodayStagesHint(
                                stageGroups = stageGroups,
                                isResourceCollectionOpen = isResourceCollectionOpen,
                                resourceCollectionTipShown = resourceCollectionTipShown,
                                stageTips = stageTips,
                                todayName = todayName
                            )
                        }
                        item {
                            // 理智药/源石/次数
                            MedicineAndStoneSection(config, onConfigChange)
                        }
                        item {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant,
                                thickness = 0.5.dp
                            )
                        }
                        item {
                            // 指定材料掉落
                            SpecifiedDropsSection(
                                config, onConfigChange,
                                dropItemsList
                            )
                        }
                        item {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant,
                                thickness = 0.5.dp
                            )
                        }
                        // 代理倍率（HideSeries=false 时显示）
                        if (!config.hideSeries) {
                            item {
                                SeriesSection(config, onConfigChange)
                            }
                            item {
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outlineVariant,
                                    thickness = 0.5.dp
                                )
                            }
                        }
                        item {
                            GroupedStageSelectionSection(
                                config = config,
                                onConfigChange = onConfigChange,
                                stageGroups = stageGroups,
                                activityManager = activityManager,
                                onStageMove = onStageMove,
                            )
                        }
                    }

                    // 高级设置 Tab
                    else -> {
                        item {
                            // 自定义剿灭
                            CustomAnnihilationSection(config, onConfigChange)
                        }
                        item {
                            // 博朗台模式
                            CheckBoxWithExpandableTip(
                                checked = config.isDrGrandet,
                                onCheckedChange = { onConfigChange(config.copy(isDrGrandet = it)) },
                                label = stringResource(R.string.panel_fight_dr_grandet),
                                tipText = stringResource(R.string.panel_fight_dr_grandet_tip)
                            )
                        }
                        item {
                            // 自定义关卡代码
                            CheckBoxWithExpandableTip(
                                checked = config.customStageCode,
                                onCheckedChange = { onConfigChange(config.copy(customStageCode = it)) },
                                label = stringResource(R.string.panel_fight_custom_stage_code),
                                tipText = stringResource(R.string.panel_fight_custom_stage_code_tip)
                            )
                        }
                        item {
                            // 使用备选关卡
                            CheckBoxWithExpandableTip(
                                checked = config.useAlternateStage,
                                onCheckedChange = {
                                    onConfigChange(
                                        config.copy(
                                            useAlternateStage = it,
                                            // 启用备选关卡时，自动禁用隐藏不可用关卡，重置策略设为 IGNORE
                                            hideUnavailableStage = if (it) false else config.hideUnavailableStage,
                                            stageResetMode = if (it) StageResetMode.IGNORE else config.stageResetMode
                                        )
                                    )
                                },
                                label = stringResource(R.string.panel_fight_use_alternate_stage),
                                tipText = stringResource(R.string.panel_fight_use_alternate_stage_tip)
                            )
                        }
                        // TODO 暂时关闭 源石使用
//                        item {
//                            // 允许保存源石使用
//                            AllowUseStoneSaveSection(config, onConfigChange)
//                        }
                        item {
                            Column {
                                // 使用即将过期的理智药
                                CheckBoxWithExpandableTip(
                                    checked = config.useExpiringMedicine,
                                    onCheckedChange = {
                                        onConfigChange(
                                            config.copy(
                                                useExpiringMedicine = it
                                            )
                                        )
                                    },
                                    label = stringResource(R.string.panel_fight_use_expiring_medicine),
                                    tipText = stringResource(R.string.panel_fight_use_expiring_medicine_tip)
                                )
                                MaaAnimatedVisibility(
                                    visible = config.useExpiringMedicine,
                                    enter = expandVertically(),
                                    exit = shrinkVertically()
                                ) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            INumericField(
                                                value = config.medicineExpireDays,
                                                onValueChange = {
                                                    onConfigChange(config.copy(medicineExpireDays = it))
                                                },
                                                label = stringResource(R.string.panel_fight_medicine_expire_days),
                                                minimum = FightConfig.MEDICINE_EXPIRE_DAYS_MIN,
                                                maximum = FightConfig.MEDICINE_EXPIRE_DAYS_MAX,
                                                modifier = Modifier
                                                    .fillMaxWidth(0.5f)
                                                    .height(56.dp)
                                            )
                                            Text(
                                                text = stringResource(R.string.panel_fight_medicine_expire_days_tip),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        CheckBoxWithExpandableTip(
                                            checked = config.useExpireMedicineForActivity,
                                            onCheckedChange = {
                                                onConfigChange(
                                                    config.copy(
                                                        useExpireMedicineForActivity = it
                                                    )
                                                )
                                            },
                                            label = stringResource(R.string.panel_fight_use_expire_medicine_for_activity),
                                            tipText = stringResource(R.string.panel_fight_use_expire_medicine_for_activity_tip)
                                        )
                                        val summaries =
                                            remember { activityManager.getOpenActivitySummaries() }
                                        val daysLeftLabel =
                                            stringResource(R.string.panel_fight_activity_days_left_open)
                                        val lessThanOneDay =
                                            stringResource(R.string.panel_fight_activity_less_than_one_day)
                                        if (summaries.isNotEmpty()) {
                                            summaries.forEach { s ->
                                                val dayText =
                                                    if (s.daysLeft > 0) "${s.daysLeft}+" else lessThanOneDay
                                                Text(
                                                    text = "｢${s.name}｣ $daysLeftLabel$dayText",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = if (s.isExpiringSoon) MaterialTheme.colorScheme.error
                                                    else MaterialTheme.colorScheme.tertiary
                                                )
                                            }
                                        } else {
                                            Text(
                                                text = stringResource(R.string.panel_fight_no_activity),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.outline
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        item {
                            // 隐藏不可用关卡
                            CheckBoxWithExpandableTip(
                                checked = config.hideUnavailableStage,
                                onCheckedChange = {
                                    onConfigChange(
                                        config.copy(
                                            hideUnavailableStage = it,
                                            // 启用隐藏不可用关卡时，自动禁用使用备选关卡，重置策略设为 CURRENT
                                            useAlternateStage = if (it) false else config.useAlternateStage,
                                            stageResetMode = if (it) StageResetMode.CURRENT else config.stageResetMode
                                        )
                                    )
                                },
                                label = stringResource(R.string.panel_fight_hide_unavailable_stage),
                                tipText = stringResource(R.string.panel_fight_hide_unavailable_stage_tip)
                            )
                        }
                        item {
                            // 未开放关卡重置策略
                            StageResetModeSection(config, onConfigChange)
                        }
                        item {
                            // 隐藏代理倍率
                            CheckBoxWithLabel(
                                checked = config.hideSeries,
                                onCheckedChange = { onConfigChange(config.copy(hideSeries = it)) },
                                label = stringResource(R.string.panel_fight_hide_series)
                            )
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

/**
 * 代理倍率选择区域
 * 使用 RadioButton 单选按钮组，FlowRow 自动换行
 */
@Composable
private fun SeriesSection(
    config: FightConfig,
    onConfigChange: (FightConfig) -> Unit
) {
    var tipExpanded by remember { mutableStateOf(false) }
    val seriesTipText = stringResource(R.string.panel_fight_series_tip)

    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.panel_fight_series_title),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            ExpandableTipIcon(
                expanded = tipExpanded,
                onExpandedChange = { tipExpanded = it }
            )
        }

        ExpandableTipContent(
            visible = tipExpanded,
            tipText = seriesTipText
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            UiUsageConstants.seriesOptions.forEach { value ->
                val displayLabel = when (value) {
                    -1 -> stringResource(R.string.panel_fight_series_no_switch)
                    0 -> "AUTO"
                    else -> value.toString()
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .width(72.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onConfigChange(config.copy(series = value)) }
                ) {
                    RadioButton(
                        selected = config.series == value,
                        onClick = { onConfigChange(config.copy(series = value)) },
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = displayLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

/**
 * 未开放关卡重置策略选择
 * 迁移自 WPF FightStageResetMode 下拉框
 */
@Composable
private fun StageResetModeSection(
    config: FightConfig,
    onConfigChange: (FightConfig) -> Unit
) {
    val options = listOf(
        StageResetMode.CURRENT to stringResource(R.string.panel_fight_stage_reset_current),
        StageResetMode.IGNORE to stringResource(R.string.panel_fight_stage_reset_ignore)
    )

    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = stringResource(R.string.panel_fight_stage_reset_title),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            options.forEach { (mode, label) ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .width(100.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onConfigChange(config.copy(stageResetMode = mode)) }
                ) {
                    RadioButton(
                        selected = config.stageResetMode == mode,
                        onClick = { onConfigChange(config.copy(stageResetMode = mode)) },
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

/**
 * 分组关卡选择区域（新版）
 * 支持活动关卡和常驻关卡分组显示
 *
 * @param stageGroups 分组后的关卡列表
 */
@Composable
private fun GroupedStageSelectionSection(
    config: FightConfig,
    onConfigChange: (FightConfig) -> Unit,
    stageGroups: List<StageGroup>,
    activityManager: ActivityManager,
    onStageMove: ((List<String>, Int, Int) -> Unit)?,
) {
    // (i) 仅放选关机制/手动输入说明，默认折叠；实时状态（当前执行/告警）见下方状态卡片
    var tipExpanded by remember { mutableStateOf(false) }
    val inputFocus = LocalInputFocusManager.current
    val stages = if (config.useAlternateStage) config.stageOrder() else listOf(config.stage1)
    val move = onStageMove?.takeIf { config.useAlternateStage && stages.size > 1 }
    // 拖完顺序没变或写入被拒时列表不会重建，库留下的位移要靠换 key 清掉
    var reorderReset by remember { mutableIntStateOf(0) }
    var collapseSignal by remember { mutableIntStateOf(0) }
    val expandedRows = remember { mutableStateMapOf<Int, Unit>() }
    val stageRowShape = RoundedCornerShape(6.dp)

    // 扁平的关卡代码列表（用于输入框模式）
    val stageCodes = remember(stageGroups) {
        stageGroups.flatMap { group -> group.stages.map { it.code } }
    }

    // 首选关卡今日是否开放：经 activityManager.isStageOpen（getStageInfo 兜底）判定，对齐 WPF
    // StageManager.IsStageOpen —— 主线关卡等不在候选列表中的关卡按常规关卡处理，视为开放；空关卡视为开放
    val stage1Open = config.stage1.isBlank() || activityManager.isStageOpen(config.stage1)
    val stage1Display = stageDisplayName(config.stage1, stageGroups)

    // 当前执行关卡：直接复用 config.getActiveStage(activityManager)，与实际下发 core 的选关完全一致
    // （对齐 WPF：tip 与 SerializeTask 共用 GetFightStage，避免「显示」与「执行」分叉）
    // null = 候选全部未开放，任务将跳过
    val executingStage: String? = remember(
        config.stage1, config.alternateStages, config.useAlternateStage,
        config.customStageCode, config.stageResetMode, stageGroups, activityManager
    ) {
        config.getActiveStage(activityManager)
    }
    // 显示套上剿灭替换，与 getExecutingStage 下发的同一关
    val executingDisplay = executingStage?.let {
        stageDisplayName(config.resolveAnnihilation(it), stageGroups)
    }

    // 备选关卡是否会被常驻/当前关卡静默阻断（对齐 WPF PermanentStageBlocksStages）。
    // getActiveStage 选关为「从上往下取第一个今日开放」，常驻关卡每天都开放、stage1 为空（当前/上次）
    // 时更会直接返回 ""，两种情况下其后配置的备选关卡都永远不会被执行，需提示用户。
    val alternatesBlocked = remember(
        config.stage1, config.alternateStages,
        config.useAlternateStage, executingStage
    ) {
        if (!config.useAlternateStage) return@remember false
        val alternates = config.alternateStages
        // 当前/上次：getActiveStage 在 stage1 为空时直接返回 ""，备选整体失效
        if (config.stage1.isEmpty()) return@remember alternates.any { it.isNotEmpty() }
        val executing = executingStage ?: return@remember false
        // 执行关卡为常驻关卡时，其后配置的备选关卡永远不会被选中
        if (!activityManager.isPermanentStage(executing)) return@remember false
        val candidates = config.stageOrder().filter { it.isNotEmpty() }
        candidates.indexOf(executing) in 0 until candidates.lastIndex
    }

    val stagePlanTipText = buildString {
        append(stringResource(R.string.panel_fight_stage_plan_tip))
        if (move != null) {
            append("\n\n")
            append(stringResource(R.string.panel_fight_stage_reorder_tip))
        }
        if (config.customStageCode) {
            append("\n\n")
            append(stringResource(R.string.panel_fight_stage_selection_tip))
        }
    }

    // 选关告警，互斥优先级：备选被阻断 > 无可用关卡 > 首选不开放(有备选)，
    // 保证「将使用备选」与「备选不会执行」「无可用关卡」不会同时出现
    val stageWarning = when {
        alternatesBlocked ->
            stringResource(R.string.panel_fight_permanent_stage_blocks_alternate)

        config.stage1.isNotBlank() && executingStage == null ->
            stringResource(R.string.panel_fight_stage_all_closed, stage1Display)

        !stage1Open && config.stage1.isNotBlank() && config.useAlternateStage ->
            stringResource(R.string.panel_fight_primary_stage_closed_with_alternate, stage1Display)

        else -> null
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.panel_fight_stage_selection_title),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                ExpandableTipIcon(expanded = tipExpanded, onExpandedChange = { tipExpanded = it })
            }
            ExpandableTipContent(
                visible = tipExpanded,
                tipText = stagePlanTipText
            )
        }

        // 选关状态卡片：当前执行关卡 + 告警，整合展示
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.secondaryContainer,
            shape = RoundedCornerShape(6.dp)
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = stringResource(R.string.panel_fight_current_execution_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    StageBadge(
                        text = executingDisplay
                            ?: stringResource(R.string.panel_fight_no_executable_stage)
                    )
                }
                if (stageWarning != null) {
                    Text(
                        text = "· $stageWarning",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }

        key(reorderReset) {
            ReorderableColumn(
                list = stages,
                onSettle = { from, to ->
                    if (config.moveStage(stages, from, to) == config) reorderReset++
                    else move?.invoke(stages, from, to)
                },
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) { index, stage, isDragging ->
                ReorderableItem {
                    val primary = index == 0
                    val label = if (primary) stringResource(R.string.panel_fight_primary_stage_label)
                    else stringResource(R.string.panel_fight_alternate_stage_label, index)
                    val onSelect: (String) -> Unit = { value ->
                        val updated = if (primary) {
                            config.copy(stage1 = value)
                        } else {
                            val alternates = config.alternateStages.toMutableList().apply { set(index - 1, value) }
                            config.copy(alternateStages = alternates)
                        }
                        onConfigChange(updated)
                    }
                    val onRemove: (() -> Unit)? = if (primary) null else {
                        {
                            val alternates = config.alternateStages.toMutableList().apply { removeAt(index - 1) }
                            onConfigChange(config.copy(alternateStages = alternates))
                        }
                    }
                    val dragHandle: (@Composable () -> Unit)? = move?.let { m ->
                        {
                            val name = stageDisplayName(config.resolveAnnihilation(stage), stageGroups)
                            val up = stringResource(R.string.panel_fight_stage_reorder_move_up, label, name)
                            val down = stringResource(R.string.panel_fight_stage_reorder_move_down, label, name)
                            StageDragHandle(
                                // 上方有展开行时只收起不拖，免得行脱离手指
                                enabled = expandedRows.keys.none { it < index },
                                moveUp = if (index > 0) up to { m(stages, index, index - 1) } else null,
                                moveDown = if (index < stages.lastIndex) down to { m(stages, index, index + 1) } else null,
                                onPress = {
                                    // 拖动前提交输入，否则列表重建打断拖动
                                    if (config.customStageCode) inputFocus.clear()
                                    if (expandedRows.isNotEmpty()) collapseSignal++
                                },
                            )
                        }
                    }

                    Box(
                        if (isDragging) {
                            Modifier
                                .shadow(4.dp, stageRowShape)
                                .clip(stageRowShape)
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                        } else Modifier
                    ) {
                        if (config.customStageCode) {
                            StageRow(onRemove = onRemove, dragHandle = dragHandle) {
                                StageInputField(
                                    value = stage,
                                    onValueChange = onSelect,
                                    label = label,
                                    placeholder = stringResource(
                                        if (primary) R.string.panel_fight_primary_stage_placeholder
                                        else R.string.panel_fight_alternate_stage_placeholder
                                    ),
                                    stageCodes = stageCodes,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        } else {
                            GroupedStageButtonGroup(
                                label = label,
                                selectedValue = stage,
                                stageGroups = stageGroups,
                                onItemSelected = onSelect,
                                resolveStage = config::resolveAnnihilation,
                                onRemove = onRemove,
                                guided = primary,
                                dragHandle = dragHandle,
                                collapseSignal = collapseSignal,
                                onExpandedChange = { open ->
                                    if (open) expandedRows[index] = Unit else expandedRows.remove(index)
                                },
                            )
                        }
                    }
                }
            }
        }

        if (config.useAlternateStage) {
            // 添加备选关卡
            AddAlternateStageButton(
                onClick = { onConfigChange(config.copy(alternateStages = config.alternateStages + "")) }
            )
        }

    }
}

/** 只有把手能拖，吃掉轻点不触发整行展开 */
@Composable
private fun ReorderableListItemScope.StageDragHandle(
    enabled: Boolean,
    moveUp: Pair<String, () -> Unit>?,
    moveDown: Pair<String, () -> Unit>?,
    onPress: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val currentOnPress by rememberUpdatedState(onPress)
    Icon(
        Icons.Default.DragIndicator,
        contentDescription = stringResource(R.string.panel_mall_drag_reorder),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .size(32.dp)
            .semantics {
                customActions = listOfNotNull(moveUp, moveDown).map { (label, action) ->
                    CustomAccessibilityAction(label) { action(); true }
                }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    currentOnPress()
                    waitForUpOrCancellation()?.consume()
                }
            }
            .draggableHandle(
                enabled = enabled,
                onDragStarted = { haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
            )
            .padding(6.dp),
    )
}

/**
 * 添加备选关卡按钮
 * 对齐 WPF AddStageToPlan
 */
@Composable
private fun AddAlternateStageButton(
    onClick: () -> Unit
) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
        contentPadding = PaddingValues(vertical = 8.dp)
    ) {
        Icon(
            imageVector = Icons.Default.Add,
            contentDescription = null,
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = stringResource(R.string.panel_fight_add_alternate_stage),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold
        )
    }
}

/**
 * 自定义剿灭区域
 * 使用 RadioButton 按钮组替代下拉框
 */
@Composable
private fun CustomAnnihilationSection(
    config: FightConfig,
    onConfigChange: (FightConfig) -> Unit
) {

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CheckBoxWithLabel(
            checked = config.useCustomAnnihilation,
            onCheckedChange = { onConfigChange(config.copy(useCustomAnnihilation = it)) },
            label = stringResource(R.string.panel_fight_use_custom_annihilation)
        )

        // 剿灭关卡选择（启用时显示）
        MaaAnimatedVisibility(
            visible = config.useCustomAnnihilation,
            enter = expandVertically(),
            exit = shrinkVertically()
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.panel_fight_annihilation_title),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    localizedAnnihilationOptions().forEach { (displayName, value) ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onConfigChange(config.copy(annihilationStage = value)) }
                        ) {
                            RadioButton(
                                selected = config.annihilationStage == value,
                                onClick = { onConfigChange(config.copy(annihilationStage = value)) },
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = displayName,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun localizedAnnihilationOptions(): List<Pair<String, String>> =
    StageInfo.ANNIHILATION_CODES.map { stageDisplayName(it, emptyList()) to it }

/** 等首帧布局出来再滚，否则条目数为 0 */
private suspend fun LazyListState.scrollToLast() {
    val count = snapshotFlow { layoutInfo.totalItemsCount }.first { it > 0 }
    animateScrollToItem(count - 1)
}
