package com.aliothmoon.maameow.presentation.view.panel.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.resource.ActivityManager
import com.aliothmoon.maameow.presentation.components.CheckBoxWithExpandableTip

/** 勾选框 + 开放活动剩余天数，理智作战与库存保持共用 */
@Composable
fun ExpireMedicineForActivityOption(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    tipText: String,
    activityManager: ActivityManager,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CheckBoxWithExpandableTip(
            checked = checked,
            onCheckedChange = onCheckedChange,
            label = stringResource(R.string.panel_fight_use_expire_medicine_for_activity),
            tipText = tipText,
        )
        val activityStages by activityManager.activityStages.collectAsStateWithLifecycle()
        val summaries = remember(activityStages) { activityManager.getOpenActivitySummaries() }
        if (summaries.isEmpty()) {
            Text(
                text = stringResource(R.string.panel_fight_no_activity),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline,
            )
        } else {
            val daysLeftLabel = stringResource(R.string.panel_fight_activity_days_left_open)
            val lessThanOneDay = stringResource(R.string.panel_fight_activity_less_than_one_day)
            summaries.forEach { s ->
                val dayText = if (s.daysLeft > 0) "${s.daysLeft}+" else lessThanOneDay
                Text(
                    text = "｢${s.name}｣ $daysLeftLabel$dayText",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (s.isExpiringSoon) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.tertiary,
                )
            }
        }
    }
}
