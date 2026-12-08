package com.aliothmoon.maameow.presentation.view.panel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.toolbox.RecruitCalcResult
import com.aliothmoon.maameow.presentation.components.RecruitOperChip
import com.aliothmoon.maameow.presentation.components.RecruitTimeSelector
import com.aliothmoon.maameow.presentation.viewmodel.ToolboxViewModel
import com.aliothmoon.maameow.utils.i18n.asString
import org.koin.compose.koinInject

@Composable
fun RecruitCalcPanel(
    modifier: Modifier = Modifier,
    viewModel: ToolboxViewModel = koinInject()
) {
    val tags by viewModel.collector.recruitTags.collectAsStateWithLifecycle()
    val results by viewModel.collector.recruitResults.collectAsStateWithLifecycle()
    val statusMessage by viewModel.statusMessage.collectAsStateWithLifecycle()
    val resolvedStatusMessage = statusMessage.asString()
    val config by viewModel.recruitConfig.collectAsStateWithLifecycle()

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(TabPanelPadding),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        // 总开关：自动设置招募时间
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.panel_recruit_calc_auto_time),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Switch(
                    checked = config.autoSetTime,
                    onCheckedChange = {
                        viewModel.onRecruitConfigChange(config.copy(autoSetTime = it))
                    },
                    modifier = Modifier.height(24.dp)
                )
            }
        }

        // 星级配置行
        val starLevels = listOf(3, 4, 5, 6)

        items(starLevels) { level ->
            val checked = when (level) {
                3 -> config.chooseLevel3
                4 -> config.chooseLevel4
                5 -> config.chooseLevel5
                else -> config.chooseLevel6
            }
            val time = when (level) {
                3 -> config.level3Time
                4 -> config.level4Time
                5 -> config.level5Time
                else -> 540
            }
            // 对齐上游 v6.13.0-beta.1：5/6 星时间固定 9:00
            val timeEnabled = level < 5
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(
                    checked = checked,
                    onCheckedChange = {
                        val newConfig = when (level) {
                            3 -> config.copy(chooseLevel3 = it)
                            4 -> config.copy(chooseLevel4 = it)
                            5 -> config.copy(chooseLevel5 = it)
                            else -> config.copy(chooseLevel6 = it)
                        }
                        viewModel.onRecruitConfigChange(newConfig)
                    },
                    modifier = Modifier.padding(end = 8.dp)
                )
                Text(
                    text = stringResource(R.string.panel_recruit_calc_auto_select_tags, level),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )

                if (config.autoSetTime) {
                    RecruitTimeSelector(
                        totalMinutes = time,
                        enabled = timeEnabled,
                        onTimeChange = {
                            val newConfig = when (level) {
                                3 -> config.copy(level3Time = it)
                                4 -> config.copy(level4Time = it)
                                5 -> config.copy(level5Time = it)
                                else -> config
                            }
                            if (timeEnabled) {
                                viewModel.onRecruitConfigChange(newConfig)
                            }
                        }
                    )
                }
            }
        }

        // 检测到的标签
        if (tags.isNotEmpty()) {
            item {
                Spacer(Modifier.height(4.dp))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.panel_recruit_calc_detected_tags),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        tags.forEach { tag ->
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                            ) {
                                Text(
                                    text = tag,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        // 分隔线（有标签或有结果时显示）
        if (tags.isNotEmpty() || results.isNotEmpty()) {
            item {
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 4.dp),
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant
                )
            }
        }

        // 计算结果
        if (results.isNotEmpty()) {
            val sorted = results.sortedByDescending { it.level }
            items(sorted, key = { it.tags.joinToString() }) { result ->
                RecruitResultItem(result)
            }
        }

        // 空提示
        if (tags.isEmpty() && results.isEmpty()) {
            item {
                Text(
                    text = resolvedStatusMessage.ifBlank {
                        stringResource(R.string.panel_recruit_calc_empty_hint)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                )
            }
        }
    }
}

@Composable
private fun RecruitResultItem(result: RecruitCalcResult) {
    val levelColor = when {
        result.level >= 6 -> Color(0xFFFF6B35)
        result.level >= 5 -> Color(0xFFFFD700)
        result.level >= 4 -> Color(0xFF9C7CFF)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val bgColor = when {
        result.level >= 6 -> Color(0xFFFF6B35).copy(alpha = 0.08f)
        result.level >= 5 -> Color(0xFFFFD700).copy(alpha = 0.08f)
        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = bgColor,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
    ) {
        Row(
            modifier = Modifier.padding(8.dp),
            verticalAlignment = Alignment.Top,
        ) {
            // 左侧星级徽标
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = levelColor.copy(alpha = 0.15f),
            ) {
                Text(
                    text = "${result.level}★",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = levelColor,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                )
            }

            Spacer(Modifier.width(8.dp))

            // 右侧内容
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                // 标签组合
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    result.tags.forEach { tag ->
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
                        ) {
                            Text(
                                text = tag,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                // 干员列表：头像 + 名字 + 潜能后缀，未获得的标红
                if (result.operators.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        result.operators.forEach { oper ->
                            RecruitOperChip(
                                name = oper.name,
                                operId = oper.id,
                                owned = oper.owned,
                                potential = oper.potential,
                                avatarSize = 20.dp,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    // 末尾备注：红色 = 未获得，括号内 = 潜能
                    if (result.operators.any { it.owned == false }) {
                        Text(
                            text = stringResource(R.string.recruit_oper_not_owned_legend),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (result.operators.any { it.potential != null }) {
                        Text(
                            text = stringResource(R.string.recruit_oper_potential_legend),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
