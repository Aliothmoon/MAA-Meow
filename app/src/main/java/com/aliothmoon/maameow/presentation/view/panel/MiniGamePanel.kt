package com.aliothmoon.maameow.presentation.view.panel

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.EventShopPreset
import com.aliothmoon.maameow.data.model.activity.MiniGame
import com.aliothmoon.maameow.data.resource.MiniGameTextRegistry
import com.aliothmoon.maameow.presentation.components.CheckBoxWithLabel
import com.aliothmoon.maameow.presentation.components.ITextField
import com.aliothmoon.maameow.presentation.components.ItemIcon
import com.aliothmoon.maameow.presentation.components.SelectableCardButton
import com.aliothmoon.maameow.presentation.viewmodel.MiniGameDelegate
import com.aliothmoon.maameow.presentation.viewmodel.PixelArtDelegate
import com.aliothmoon.maameow.utils.i18n.asString
import com.aliothmoon.maameow.utils.i18n.resolve

/** 宽度够时左选游戏、右提示与设置 */
private val TWO_PANE_MIN_WIDTH = 520.dp
private val THREE_COLUMN_MIN_WIDTH = 270.dp
private val PANE_SPACING = 10.dp
private const val PICKER_WEIGHT = 0.45f

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MiniGamePanel(
    modifier: Modifier = Modifier,
    delegate: MiniGameDelegate,
    pixelArt: PixelArtDelegate,
) {
    val state by delegate.state.collectAsStateWithLifecycle()
    val miniGames by delegate.miniGames.collectAsStateWithLifecycle()

    val reclamationConfig by delegate.reclamationConfig.collectAsStateWithLifecycle()
    val strongholdConfig by delegate.strongholdProtocolConfig.collectAsStateWithLifecycle()
    val strongholdPriority by delegate.strongholdPriority.collectAsStateWithLifecycle()

    val yellowTicketHeadhunting by delegate.yellowTicketHeadhuntingPermit.collectAsStateWithLifecycle()
    val yellowTicketModule by delegate.yellowTicketModuleDataBlock.collectAsStateWithLifecycle()

    val selected = state.selectedTaskName
    val currentGame = delegate.findGame(selected)
    val isReclamation = delegate.isReclamation(selected)
    val isStrongholdProtocol = delegate.isStrongholdProtocol(selected)
    val isYellowTicketStore = delegate.isYellowTicketStore(selected)
    val isUnsupported = currentGame?.isUnsupported == true
    val tip = if (isYellowTicketStore && !isUnsupported) {
        yellowTicketStoreTip(yellowTicketHeadhunting, yellowTicketModule)
    } else {
        currentGame?.tip.asString().ifBlank { MiniGameTextRegistry.EMPTY_TIP.asString() }
    }
    val currentGameDisplay = currentGame?.display.asString()
    // 生息演算与卫戍协议的说明随设置展示；版本不支持时仍显示警告
    val showTip = tip.isNotBlank() && (isUnsupported || (!isReclamation && !isStrongholdProtocol))
    val hasSettings = delegate.isAutoRaisePotential(selected) || delegate.isEventShop(selected) ||
            isYellowTicketStore || isReclamation || isStrongholdProtocol ||
            delegate.isPixelPaint(selected) || delegate.isSecretFront(selected)

    val tabTitleTextStyle = MaterialTheme.typography.bodySmall.copy(
        lineHeight = 16.sp
    )

    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    // 分组按渲染后的文案：热更内联分组与已知 CategoryKey 文案相同时应合并成一组
    val grouped = remember(miniGames, configuration) {
        miniGames.groupBy { it.category.resolve(context) }
    }

    val pickerItem: LazyListScope.(columns: Int) -> Unit = { columns ->
        item {
            MiniGameGroups(
                grouped = grouped,
                columns = columns,
                selectedTaskName = selected,
                textStyle = tabTitleTextStyle,
                onSelect = delegate::onTaskSelected,
            )
        }
    }

    val tipItem: LazyListScope.() -> Unit = {
        if (showTip) {
            item { MiniGameTipCard(currentGameDisplay, tip, isUnsupported) }
        }
    }

    val settingsItems: LazyListScope.(leadingDivider: Boolean) -> Unit = { leadingDivider ->
        if (leadingDivider && hasSettings) {
            item { HorizontalDivider() }
        }

        // 自动提升潜能：中坚信物不足时是否消耗普通信物
        if (delegate.isAutoRaisePotential(selected)) {
            item {
                CheckBoxWithLabel(
                    checked = state.useNormalToken,
                    onCheckedChange = delegate::onUseNormalTokenChanged,
                    label = stringResource(R.string.panel_mini_game_use_normal_token),
                )
            }
        }

        // 活动商店：勾选或填写的商品不买
        if (delegate.isEventShop(selected)) {
            item { EventShopBlacklistSection(delegate) }
        }

        // 黄票商店：勾选要兑换的商品
        if (isYellowTicketStore) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CheckBoxWithLabel(
                        checked = yellowTicketHeadhunting,
                        onCheckedChange = delegate::onYellowTicketHeadhuntingPermitChanged,
                        label = stringResource(R.string.panel_award_yellow_headhunting),
                    )
                    CheckBoxWithLabel(
                        checked = yellowTicketModule,
                        onCheckedChange = delegate::onYellowTicketModuleDataBlockChanged,
                        label = stringResource(R.string.panel_award_yellow_module),
                    )
                }
            }
        }

        // 生息演算设置，任务下发仍走底部「开始任务」
        if (isReclamation) {
            reclamationSettingsItems(reclamationConfig, delegate::onReclamationConfigChanged)
        }

        if (isStrongholdProtocol) {
            strongholdProtocolSettingsItems(
                strongholdConfig,
                strongholdPriority,
                delegate::onStrongholdProtocolConfigChanged,
            )
        }

        // 像素画配置：选图 + 转换参数，任务下发仍走底部「开始任务」
        if (delegate.isPixelPaint(selected)) {
            item { PixelArtSection(delegate = pixelArt) }
        }

        if (delegate.isSecretFront(selected)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.panel_mini_game_ending),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        MiniGameDelegate.ENDINGS.forEach { ending ->
                            SelectableCardButton(
                                text = ending,
                                selected = state.selectedEnding == ending,
                                onClick = { delegate.onEndingSelected(ending) },
                                textStyle = tabTitleTextStyle,
                            )
                        }
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.panel_mini_game_preferred_events),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        MiniGameDelegate.EVENTS.forEach { (value, display) ->
                            SelectableCardButton(
                                text = display.asString(),
                                selected = state.selectedEvent == value,
                                onClick = { delegate.onEventSelected(value) },
                                textStyle = tabTitleTextStyle,
                            )
                        }
                    }
                }
            }
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .padding(TabPanelPadding)
    ) {
        if (maxWidth >= TWO_PANE_MIN_WIDTH) {
            val pickerWidth = (maxWidth - PANE_SPACING) * PICKER_WEIGHT
            val columns = if (pickerWidth >= THREE_COLUMN_MIN_WIDTH) 3 else 2
            Row(horizontalArrangement = Arrangement.spacedBy(PANE_SPACING)) {
                LazyColumn(
                    modifier = Modifier
                        .weight(PICKER_WEIGHT)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    pickerItem(columns)
                }
                VerticalDivider()
                LazyColumn(
                    modifier = Modifier
                        .weight(1f - PICKER_WEIGHT)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    tipItem()
                    settingsItems(showTip)
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                tipItem()
                pickerItem(3)
                settingsItems(true)
            }
        }
    }
}

@Composable
private fun yellowTicketStoreTip(headhunting: Boolean, module: Boolean): String {
    val tips = buildList {
        if (headhunting) add(stringResource(R.string.mini_game_tip_yellow_ticket_headhunting))
        if (module) add(stringResource(R.string.mini_game_tip_yellow_ticket_module))
    }
    return if (tips.isEmpty()) stringResource(R.string.mini_game_yellow_ticket_need_target)
    else tips.joinToString("\n")
}

@Composable
private fun MiniGameTipCard(title: String, tip: String, isUnsupported: Boolean) {
    val contentColor = if (isUnsupported) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (isUnsupported) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        border = if (isUnsupported) BorderStroke(1.dp, MaterialTheme.colorScheme.error) else null,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            if (title.isNotBlank()) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Bold,
                    color = contentColor,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }
            Text(
                text = tip,
                style = MaterialTheme.typography.bodySmall,
                color = contentColor,
            )
        }
    }
}

/** 按分组的卡片网格，组内顺序与组的先后都保持列表原序 */
@Composable
private fun MiniGameGroups(
    grouped: Map<String, List<MiniGame>>,
    columns: Int,
    selectedTaskName: String,
    textStyle: TextStyle,
    onSelect: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        grouped.forEach { (category, games) ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = category,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                MiniGameGrid(
                    games = games,
                    columns = columns,
                    selectedTaskName = selectedTaskName,
                    textStyle = textStyle,
                    onSelect = onSelect,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EventShopBlacklistSection(delegate: MiniGameDelegate) {
    val presets by delegate.eventShopPresets.collectAsStateWithLifecycle()
    val custom by delegate.eventShopCustom.collectAsStateWithLifecycle()

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(R.string.panel_mini_game_event_shop_blacklist),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            EventShopPreset.entries.forEach { preset ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CheckBoxWithLabel(
                        checked = preset in presets,
                        onCheckedChange = { delegate.onEventShopPresetChanged(preset, it) },
                        label = stringResource(preset.labelRes),
                    )
                    ItemIcon(itemId = preset.itemId, modifier = Modifier.size(22.dp))
                }
            }
        }
        ITextField(
            value = custom,
            onValueChange = delegate::onEventShopCustomChanged,
            label = stringResource(R.string.panel_mini_game_event_shop_custom),
            placeholder = stringResource(R.string.panel_mini_game_event_shop_custom_hint),
        )
    }
}

/** 小游戏卡片网格，每行 [columns] 个，不足补占位保持等宽 */
@Composable
private fun MiniGameGrid(
    games: List<MiniGame>,
    columns: Int,
    selectedTaskName: String,
    textStyle: TextStyle,
    onSelect: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        games.chunked(columns).forEach { rowGames ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                rowGames.forEach { game ->
                    SelectableCardButton(
                        text = game.display.asString(),
                        selected = selectedTaskName == game.value,
                        isError = game.isUnsupported,
                        onClick = { onSelect(game.value) },
                        textStyle = textStyle,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 36.dp),
                    )
                }
                repeat(columns - rowGames.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}
