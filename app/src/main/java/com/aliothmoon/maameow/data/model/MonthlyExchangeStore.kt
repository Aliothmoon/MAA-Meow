package com.aliothmoon.maameow.data.model

import androidx.annotation.StringRes
import com.aliothmoon.maameow.R

/** 领取奖励里可每月兑换的采购中心商店 */
enum class MonthlyExchangeStore(@get:StringRes val nameRes: Int) {
    GREEN_TICKET(R.string.award_store_green_ticket),
    YELLOW_TICKET(R.string.award_store_yellow_ticket),
    RED_TICKET(R.string.award_store_red_ticket),
}
