package com.aliothmoon.maameow.presentation.view.panel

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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.RecruitConfig
import com.aliothmoon.maameow.data.resource.ResourceDataManager
import com.aliothmoon.maameow.presentation.LocalInputFocusManager
import com.aliothmoon.maameow.presentation.components.CheckBoxWithLabel
import com.aliothmoon.maameow.presentation.components.INumericField
import com.aliothmoon.maameow.presentation.components.RecruitTimeSelector
import com.aliothmoon.maameow.presentation.components.rememberStagedBeyondViewportCount
import com.aliothmoon.maameow.presentation.components.tip.ExpandableTipContent
import com.aliothmoon.maameow.presentation.components.tip.ExpandableTipIcon
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/**
 * 自动公招配置面板
 *
 *
 * WPF源文件: RecruitSettingsUserControl.xaml
 * WPF ViewModel: RecruitSettingsUserControlModel.cs
 */
@Composable
fun RecruitConfigPanel(
    config: RecruitConfig,
    onConfigChange: (RecruitConfig) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(PaddingValues(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 4.dp)),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        val pagerState = rememberPagerState(
            initialPage = 0,
            pageCount = { 2 }
        )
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
                }
            )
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
                }
            )
        }
        HorizontalDivider(
            modifier = modifier.padding(
                top = 2.dp,
                bottom = 4.dp
            )
        )

        HorizontalPager(
            pageSize = PageSize.Fill,
            state = pagerState,
            beyondViewportPageCount = rememberStagedBeyondViewportCount(pagerState, 1),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),  // 使用 weight(1f) 让 Pager 占据剩余空间
            userScrollEnabled = true
        ) { page ->
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(if (page == 0) 8.dp else 12.dp),
                modifier = Modifier
                    .fillMaxSize()  // LazyColumn 填充 Pager 的全部空间
            ) {
                when (page) {
                    0 -> {
                        item {
                            UseExpeditedSection(config, onConfigChange)
                        }
                        item {
                            Spacer(modifier = Modifier.height(4.dp))
                            RecruitMaxTimesSection(config, onConfigChange)
                        }
                    }

                    else -> {
                        item(key = "smart_recruit", contentType = "checkbox") {
                            SmartRecruitSection(config, onConfigChange)
                        }
                        item(key = "select_strategy", contentType = "strategy") {
                            SelectExtraTagsSection(config, onConfigChange)
                        }
                        item(key = "first_tags", contentType = "tags") {
                            AutoRecruitFirstListSection(config, onConfigChange)
                        }
                        item(key = "refresh", contentType = "checkbox") {
                            RefreshLevel3Section(config, onConfigChange)
                        }
                        item(key = "force_refresh", contentType = "checkbox") {
                            ForceRefreshSection(config, onConfigChange)
                        }
                        item(key = "preserve_tags", contentType = "tags") {
                            PreserveTagSection(config, onConfigChange)
                        }
                        item(key = "divider", contentType = "divider") {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant,
                                thickness = 1.dp
                            )
                        }
                        item(key = "choose3", contentType = "confirmation") {
                            ChooseLevel3Section(config, onConfigChange)
                        }
                        item(key = "choose4", contentType = "confirmation") {
                            ChooseLevel4Section(config, onConfigChange)
                        }
                        item(key = "choose5", contentType = "confirmation") {
                            ChooseLevel5Section(config, onConfigChange)
                        }
                    }
                }

            }
        }
    }
}


@Composable
private fun UseExpeditedSection(
    config: RecruitConfig,
    onConfigChange: (RecruitConfig) -> Unit
) {
    var tipExpanded by remember { mutableStateOf(false) }

    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(
                checked = config.useExpedited,
                onCheckedChange = { onConfigChange(config.copy(useExpedited = it)) },
                modifier = Modifier.size(20.dp)
            )

            Text(
                text = stringResource(R.string.panel_recruit_use_expedited),
                style = MaterialTheme.typography.bodyMedium
            )

            ExpandableTipIcon(
                expanded = tipExpanded,
                onExpandedChange = { tipExpanded = it }
            )
        }
        ExpandableTipContent(
            visible = tipExpanded,
            tipText = stringResource(R.string.panel_recruit_use_expedited_tip)
        )
    }
}


@Composable
private fun RecruitMaxTimesSection(
    config: RecruitConfig,
    onConfigChange: (RecruitConfig) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = stringResource(R.string.panel_recruit_max_times_title),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )

        INumericField(
            value = config.maxRecruitTimes,
            onValueChange = { onConfigChange(config.copy(maxRecruitTimes = it)) },
            minimum = 0,
            modifier = Modifier
                .fillMaxWidth(0.5f)
                .height(56.dp)
        )

        Text(
            text = stringResource(R.string.panel_recruit_max_times_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}


/**
 * 自动公招选择策略
 * WPF: ComboBox with AutoRecruitSelectExtraTagsList
 * 改用 RadioButton 单选按钮组
 */
@Composable
private fun SelectExtraTagsSection(
    config: RecruitConfig,
    onConfigChange: (RecruitConfig) -> Unit
) {
    // 选项列表（AutoRecruitSelectExtraTagsList）
    val options = listOf(
        "0" to stringResource(R.string.panel_recruit_extra_tags_none),
        "1" to stringResource(R.string.panel_recruit_extra_tags_select),
        "2" to stringResource(R.string.panel_recruit_extra_tags_rare_only)
    )

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            modifier = Modifier.padding(vertical = 2.dp),
            text = stringResource(R.string.panel_recruit_extra_tags_strategy),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )

        Column(
            modifier = Modifier.padding(vertical = 2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            options.forEach { (value, label) ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onConfigChange(config.copy(selectExtraTags = value)) }
                ) {
                    RadioButton(
                        selected = config.selectExtraTags == value,
                        onClick = { onConfigChange(config.copy(selectExtraTags = value)) },
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }
    }
}

/**
 * 3星Tag倾向（多选）
 */
@Composable
private fun AutoRecruitFirstListSection(
    config: RecruitConfig,
    onConfigChange: (RecruitConfig) -> Unit,
    resourceDataManager: ResourceDataManager = koinInject()
) {
    val recruitTags by resourceDataManager.recruitTags.collectAsStateWithLifecycle()

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        var tipExpanded by remember { mutableStateOf(false) }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.panel_recruit_level3_preference),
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
            tipText = stringResource(R.string.panel_recruit_level3_preference_tip)
        )

        // 多选标签面板 - 使用 FlowRow 自动换行布局
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(
                modifier = Modifier.padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    ResourceDataManager.AUTO_RECRUIT_TAG_KEYS.mapNotNull { key ->
                        recruitTags[key]
                    }.forEach { (display, client) ->
                        val isSelected = config.autoRecruitFirstList.contains(client)
                        FilterChip(
                            selected = isSelected,
                            onClick = {
                                val newList = if (isSelected) {
                                    config.autoRecruitFirstList - client
                                } else {
                                    config.autoRecruitFirstList + client
                                }
                                onConfigChange(config.copy(autoRecruitFirstList = newList))
                            },
                            label = {
                                Text(
                                    text = display,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1
                                )
                            },
                            leadingIcon = if (isSelected) {
                                {
                                    Icon(
                                        imageVector = Icons.Default.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            } else null,
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                                labelColor = MaterialTheme.colorScheme.onSurface,
                                selectedContainerColor = MaterialTheme.colorScheme.primary,
                                selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                                selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            border = null,
                            modifier = Modifier.height(28.dp)
                        )
                    }
                }

                // 已选择计数
                if (config.autoRecruitFirstList.isNotEmpty()) {
                    Text(
                        text = stringResource(
                            R.string.panel_recruit_selected_count,
                            config.autoRecruitFirstList.size
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

/**
 * 刷新三星Tags
 * WPF: CheckBox with RefreshLevel3 binding
 */
@Composable
private fun RefreshLevel3Section(
    config: RecruitConfig,
    onConfigChange: (RecruitConfig) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = config.refreshLevel3,
            onCheckedChange = { onConfigChange(config.copy(refreshLevel3 = it)) },
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.panel_recruit_refresh_level3),
            style = MaterialTheme.typography.bodyMedium
        )
    }
}

/**
 * 智能公招：按当前配置档干员箱优先未拥有/高星/低潜
 */
@Composable
private fun SmartRecruitSection(
    config: RecruitConfig,
    onConfigChange: (RecruitConfig) -> Unit
) {
    var tipExpanded by remember { mutableStateOf(false) }
    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Checkbox(
                checked = config.smartRecruit,
                onCheckedChange = { onConfigChange(config.copy(smartRecruit = it)) },
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = stringResource(R.string.panel_recruit_smart_recruit),
                style = MaterialTheme.typography.bodyMedium
            )
            ExpandableTipIcon(
                expanded = tipExpanded,
                onExpandedChange = { tipExpanded = it }
            )
        }
        ExpandableTipContent(
            visible = tipExpanded,
            tipText = stringResource(R.string.panel_recruit_smart_recruit_tip)
        )
    }
}

/**
 * 无招聘许可时继续尝试刷新Tags（依赖RefreshLevel3）
 * WPF: CheckBox with ForceRefresh binding, enabled by RefreshLevel3
 */
@Composable
private fun ForceRefreshSection(
    config: RecruitConfig,
    onConfigChange: (RecruitConfig) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (config.refreshLevel3) 1f else 0.5f),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = config.forceRefresh,
            onCheckedChange = { if (config.refreshLevel3) onConfigChange(config.copy(forceRefresh = it)) },
            enabled = config.refreshLevel3,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.panel_recruit_force_refresh),
            style = MaterialTheme.typography.bodyMedium
        )
    }
}

/**
 * 保留指定词条
 * 对应 WPF: PreserveTagEnabled / PreserveTagList (#16586)
 *
 * 注意 name-space：数据源同为 recruitTags，但本节存储的是「中文规范名」(map 的 key)，
 * 而非 AutoRecruitFirstListSection 的「客户端名」(pair.second / client)。
 * 原因：core 对 preserve_tags 按中文 TagId 直接比较（find_first_of(tag_ids, preserve_tags)），
 * first_tags 才是按本地化名做子串匹配。对齐 WPF：
 *   - _autoRecruitTagShowList(first)   → Value = tag.Client
 *   - _autoRecruitSkipTagShowList(skip) → Value = tag.Key
 * 默认值 "支援机械" 即中文规范 key（WPF LegacyRobotTag），非中文客户端同样生效。
 * 启用后使用 preserve_tags 参数，不再输出 skip_robot。
 */
@Composable
private fun PreserveTagSection(
    config: RecruitConfig,
    onConfigChange: (RecruitConfig) -> Unit,
    resourceDataManager: ResourceDataManager = koinInject()
) {
    var tipExpanded by remember { mutableStateOf(false) }
    val recruitTags by resourceDataManager.recruitTags.collectAsStateWithLifecycle()

    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Checkbox(
                checked = config.preserveTagEnabled,
                onCheckedChange = { onConfigChange(config.copy(preserveTagEnabled = it)) },
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = stringResource(R.string.panel_recruit_preserve_tag_enabled),
                style = MaterialTheme.typography.bodyMedium
            )
            ExpandableTipIcon(
                expanded = tipExpanded,
                onExpandedChange = { tipExpanded = it }
            )
        }
        ExpandableTipContent(
            visible = tipExpanded,
            tipText = stringResource(R.string.panel_recruit_preserve_tag_enabled_tip)
        )

        if (config.preserveTagEnabled) {
            Spacer(modifier = Modifier.height(4.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(6.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(
                    modifier = Modifier.padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        recruitTags.forEach { (tagKey, pair) ->
                            val display = pair.first
                            // 存中文规范名 tagKey（map 的 key），对齐 core preserve_tags 与 WPF
                            val isSelected = config.preserveTagList.contains(tagKey)
                            FilterChip(
                                selected = isSelected,
                                onClick = {
                                    val newList = if (isSelected) {
                                        config.preserveTagList - tagKey
                                    } else {
                                        config.preserveTagList + tagKey
                                    }
                                    onConfigChange(config.copy(preserveTagList = newList))
                                },
                                label = {
                                    Text(
                                        text = display,
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1
                                    )
                                },
                                leadingIcon = if (isSelected) {
                                    {
                                        Icon(
                                            imageVector = Icons.Default.Check,
                                            contentDescription = null,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                } else null,
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                                    labelColor = MaterialTheme.colorScheme.onSurface,
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                                    selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimary
                                ),
                                border = null,
                                modifier = Modifier.height(28.dp)
                            )
                        }
                    }

                    if (config.preserveTagList.isNotEmpty()) {
                        Text(
                            text = stringResource(
                                R.string.panel_recruit_selected_count,
                                config.preserveTagList.size
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}

/**
 * 自动选择三星 + 时长设置
 * WPF: CheckBox + 两个NumericUpDown (Hour + Min)
 */
@Composable
private fun ChooseLevel3Section(
    config: RecruitConfig,
    onConfigChange: (RecruitConfig) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // 复选框
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(
                checked = config.chooseLevel3,
                onCheckedChange = { onConfigChange(config.copy(chooseLevel3 = it)) },
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.panel_recruit_choose_level3),
                style = MaterialTheme.typography.bodyMedium
            )
        }

        // 时长选择器
        RecruitTimeSelector(
            enabled = config.chooseLevel3,
            totalMinutes = config.chooseLevel3Hour * 60 + config.chooseLevel3Min,
            onTimeChange = { total ->
                onConfigChange(
                    config.copy(
                        chooseLevel3Hour = total / 60,
                        chooseLevel3Min = total % 60
                    )
                )
            }
        )

        Level3PermitReserveSection(config, onConfigChange)
    }
}

/**
 * 3 星保留招聘许可
 * 对应 WPF: Level3RecruitmentPermitReserveEnabled / Level3RecruitmentPermitReserve
 * 整组跟随「自动选择三星」启用，数量框勾选后才出现
 */
@Composable
private fun Level3PermitReserveSection(
    config: RecruitConfig,
    onConfigChange: (RecruitConfig) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CheckBoxWithLabel(
            checked = config.level3PermitReserveEnabled,
            onCheckedChange = { onConfigChange(config.copy(level3PermitReserveEnabled = it)) },
            label = stringResource(R.string.panel_recruit_level3_permit_reserve),
            enabled = config.chooseLevel3,
            subtitle = stringResource(R.string.panel_recruit_level3_permit_reserve_tip),
        )

        if (config.level3PermitReserveEnabled) {
            INumericField(
                value = config.level3PermitReserve,
                onValueChange = { onConfigChange(config.copy(level3PermitReserve = it)) },
                minimum = RecruitConfig.LEVEL3_PERMIT_RESERVE_MIN,
                maximum = RecruitConfig.LEVEL3_PERMIT_RESERVE_MAX,
                enabled = config.chooseLevel3,
                modifier = Modifier
                    .fillMaxWidth(0.5f)
                    .height(56.dp)
            )
        }
    }
}

/**
 * 自动选择四星 + 时长设置
 * WPF: CheckBox + 两个NumericUpDown (Hour + Min)
 */
@Composable
private fun ChooseLevel4Section(
    config: RecruitConfig,
    onConfigChange: (RecruitConfig) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(
                checked = config.chooseLevel4,
                onCheckedChange = { onConfigChange(config.copy(chooseLevel4 = it)) },
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.panel_recruit_choose_level4),
                style = MaterialTheme.typography.bodyMedium
            )
        }

        RecruitTimeSelector(
            enabled = config.chooseLevel4,
            totalMinutes = config.chooseLevel4Hour * 60 + config.chooseLevel4Min,
            onTimeChange = { total ->
                onConfigChange(
                    config.copy(
                        chooseLevel4Hour = total / 60,
                        chooseLevel4Min = total % 60
                    )
                )
            }
        )
    }
}

/**
 * 自动选择五星 + 时长设置
 * WPF: CheckBox + 两个NumericUpDown (Hour + Min)
 */
@Composable
private fun ChooseLevel5Section(
    config: RecruitConfig,
    onConfigChange: (RecruitConfig) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(
                checked = config.chooseLevel5,
                onCheckedChange = { onConfigChange(config.copy(chooseLevel5 = it)) },
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.panel_recruit_choose_level5),
                style = MaterialTheme.typography.bodyMedium
            )
        }

        // 对齐上游 v6.13.0-beta.1：5 星时间锁死 9:00，不再允许编辑
        RecruitTimeSelector(
            enabled = false,
            totalMinutes = 540,
            onTimeChange = {}
        )
    }
}
