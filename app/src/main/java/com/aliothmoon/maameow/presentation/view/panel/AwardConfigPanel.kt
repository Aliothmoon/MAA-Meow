package com.aliothmoon.maameow.presentation.view.panel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.AwardConfig
import com.aliothmoon.maameow.presentation.components.AdaptiveTaskPromptDialog
import com.aliothmoon.maameow.presentation.components.CheckBoxWithExpandableTip
import com.aliothmoon.maameow.presentation.components.CheckBoxWithLabel
import com.aliothmoon.maameow.presentation.components.tip.ExpandableTipContent
import com.aliothmoon.maameow.presentation.components.tip.ExpandableTipIcon

/**
 * 领取配置面板 - 迁移自 WPF AwardSettingsUserControl.xaml
 */
@Composable
fun AwardConfigPanel(
    config: AwardConfig,
    onConfigChange: (AwardConfig) -> Unit
) {
    var freeGachaTipExpanded by remember { mutableStateOf(false) }
    var showYellowStoreWarning by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(start = 12.dp, top = 2.dp, bottom = 4.dp, end = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        CheckBoxWithLabel(
            checked = config.award,
            onCheckedChange = { onConfigChange(config.copy(award = it)) },
            label = stringResource(R.string.panel_award_daily_weekly)
        )

        CheckBoxWithLabel(
            checked = config.mail,
            onCheckedChange = { onConfigChange(config.copy(mail = it)) },
            label = stringResource(R.string.panel_award_mail)
        )

        // 免费单抽（带提示）
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CheckBoxWithLabel(
                    checked = config.freeGacha,
                    onCheckedChange = { onConfigChange(config.copy(freeGacha = it)) },
                    label = stringResource(R.string.panel_award_free_gacha)
                )
                Spacer(modifier = Modifier.width(4.dp))
                ExpandableTipIcon(
                    expanded = freeGachaTipExpanded,
                    onExpandedChange = { freeGachaTipExpanded = it }
                )
            }
            ExpandableTipContent(
                visible = freeGachaTipExpanded,
                tipText = stringResource(R.string.panel_award_free_gacha_tip)
            )
        }

        CheckBoxWithLabel(
            checked = config.orundum,
            onCheckedChange = { onConfigChange(config.copy(orundum = it)) },
            label = stringResource(R.string.panel_award_orundum)
        )

        CheckBoxWithLabel(
            checked = config.mining,
            onCheckedChange = { onConfigChange(config.copy(mining = it)) },
            label = stringResource(R.string.panel_award_mining)
        )

        CheckBoxWithLabel(
            checked = config.specialAccess,
            onCheckedChange = { onConfigChange(config.copy(specialAccess = it)) },
            label = stringResource(R.string.panel_award_special_access)
        )

        CheckBoxWithExpandableTip(
            checked = config.signInEvent,
            onCheckedChange = { onConfigChange(config.copy(signInEvent = it)) },
            label = stringResource(R.string.panel_award_sign_in_event),
            tipText = stringResource(R.string.panel_award_sign_in_event_tip)
        )

        // 改了购买目标就清掉本月完成记录，新增的本月还能买到
        MonthlyStoreSection(
            checked = config.greenTicketStore,
            onCheckedChange = { onConfigChange(config.copy(greenTicketStore = it)) },
            label = stringResource(R.string.panel_award_green_store),
        ) {
            CheckBoxWithLabel(
                checked = config.greenTicketFloor1,
                onCheckedChange = {
                    onConfigChange(config.copy(greenTicketFloor1 = it, greenTicketStoreLastDate = ""))
                },
                label = stringResource(R.string.panel_award_green_floor1)
            )
            CheckBoxWithLabel(
                checked = config.greenTicketFloor2HeadhuntingPermit,
                onCheckedChange = {
                    onConfigChange(
                        config.copy(greenTicketFloor2HeadhuntingPermit = it, greenTicketStoreLastDate = "")
                    )
                },
                label = stringResource(R.string.panel_award_green_floor2_headhunting),
                enabled = config.greenTicketFloor1
            )
            CheckBoxWithLabel(
                checked = config.greenTicketFloor2RecruitmentPermit,
                onCheckedChange = {
                    onConfigChange(
                        config.copy(greenTicketFloor2RecruitmentPermit = it, greenTicketStoreLastDate = "")
                    )
                },
                label = stringResource(R.string.panel_award_green_floor2_recruitment),
                enabled = config.greenTicketFloor1
            )
        }

        MonthlyStoreSection(
            checked = config.yellowTicketStore,
            onCheckedChange = {
                if (it) showYellowStoreWarning = true
                else onConfigChange(config.copy(yellowTicketStore = false))
            },
            label = stringResource(R.string.panel_award_yellow_store),
        ) {
            CheckBoxWithLabel(
                checked = config.yellowTicketHeadhuntingPermit,
                onCheckedChange = {
                    onConfigChange(config.copy(yellowTicketHeadhuntingPermit = it, yellowTicketStoreLastDate = ""))
                },
                label = stringResource(R.string.panel_award_yellow_headhunting)
            )
            CheckBoxWithLabel(
                checked = config.yellowTicketModuleDataBlock,
                onCheckedChange = {
                    onConfigChange(config.copy(yellowTicketModuleDataBlock = it, yellowTicketStoreLastDate = ""))
                },
                label = stringResource(R.string.panel_award_yellow_module)
            )
        }

        MonthlyStoreSection(
            checked = config.redTicketStore,
            onCheckedChange = { onConfigChange(config.copy(redTicketStore = it)) },
            label = stringResource(R.string.panel_award_red_store),
        )
    }

    AdaptiveTaskPromptDialog(
        visible = showYellowStoreWarning,
        title = stringResource(R.string.common_warning),
        message = stringResource(R.string.panel_award_yellow_store_warning),
        icon = Icons.Filled.Warning,
        iconTint = MaterialTheme.colorScheme.tertiary,
        onDismissRequest = { showYellowStoreWarning = false },
        onConfirm = {
            showYellowStoreWarning = false
            onConfigChange(config.copy(yellowTicketStore = true))
        },
    )
}

/** 每月兑换的一家商店，勾选后展开购买目标 */
@Composable
private fun MonthlyStoreSection(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    label: String,
    targets: (@Composable ColumnScope.() -> Unit)? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CheckBoxWithExpandableTip(
            checked = checked,
            onCheckedChange = onCheckedChange,
            label = label,
            tipText = stringResource(R.string.panel_award_monthly_exchange_tip)
        )
        if (checked && targets != null) {
            Column(
                modifier = Modifier.padding(start = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = targets
            )
        }
    }
}
