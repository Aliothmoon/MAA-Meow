package com.aliothmoon.maameow.data.model

import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.resource.ServerTimezone
import com.aliothmoon.maameow.maa.task.MaaTaskParams
import com.aliothmoon.maameow.maa.task.MaaTaskType
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDate
import java.time.YearMonth

/**
 * 领取奖励配置
 */
@Serializable
data class AwardConfig(
    val award: Boolean = true,  // 领取每日/每周任务奖励
    val mail: Boolean = false,  // 领取所有邮件奖励
    val freeGacha: Boolean = false,  // 进行每日免费单抽
    val orundum: Boolean = false,  // 领取幸运墙合成玉
    val mining: Boolean = false,  // 领取挖矿合成玉
    val specialAccess: Boolean = false,  // 领取周年特殊月卡
    val signInEvent: Boolean = false,  // 领取限时签到活动奖励

    // 每月兑换：LastDate 是最近一次兑换完成的游戏日，同一游戏月内不再下发
    val greenTicketStore: Boolean = false,
    val greenTicketFloor1: Boolean = true,
    val greenTicketFloor2HeadhuntingPermit: Boolean = true,
    val greenTicketFloor2RecruitmentPermit: Boolean = true,
    val greenTicketStoreLastDate: String = "",
    val yellowTicketStore: Boolean = false,
    val yellowTicketHeadhuntingPermit: Boolean = true,
    val yellowTicketModuleDataBlock: Boolean = true,
    val yellowTicketStoreLastDate: String = "",
    val redTicketStore: Boolean = false,
    val redTicketStoreLastDate: String = "",
) : TaskParamProvider {
    override fun toTaskParams(ctx: TaskParamContext): List<MaaTaskParams> {
        val today = ServerTimezone.getYjDate(ctx.clientType)
        val due = MonthlyExchangeStore.entries.filter { store ->
            if (!isExchangeEnabled(store)) return@filter false
            val done = isExchangedInMonthOf(store, today)
            if (done) {
                ctx.appendLog(uiTextOf(R.string.runlog_award_exchange_skipped, uiTextOf(store.nameRes)), LogLevel.TRACE)
            }
            !done
        }
        // 第一层当月买空才解锁第二层
        val greenFloor1 = MonthlyExchangeStore.GREEN_TICKET in due && greenTicketFloor1
        val yellow = MonthlyExchangeStore.YELLOW_TICKET in due
        val paramsJson = buildJsonObject {
            put("award", award)
            put("mail", mail)
            put("recruit", freeGacha)
            put("orundum", orundum)
            put("mining", mining)
            put("specialaccess", specialAccess)
            put("signinevent", signInEvent)
            put("green_ticket_floor1", greenFloor1)
            put("green_ticket_floor2_headhunting_permit", greenFloor1 && greenTicketFloor2HeadhuntingPermit)
            put("green_ticket_floor2_recruitment_permit", greenFloor1 && greenTicketFloor2RecruitmentPermit)
            put("yellow_ticket_headhunting_permit", yellow && yellowTicketHeadhuntingPermit)
            put("yellow_ticket_module_data_block", yellow && yellowTicketModuleDataBlock)
            put("red_ticket_module_data_block", MonthlyExchangeStore.RED_TICKET in due)
        }
        return listOf(MaaTaskParams(MaaTaskType.AWARD, paramsJson.toString()))
    }

    private fun isExchangeEnabled(store: MonthlyExchangeStore): Boolean = when (store) {
        MonthlyExchangeStore.GREEN_TICKET -> greenTicketStore
        MonthlyExchangeStore.YELLOW_TICKET -> yellowTicketStore
        MonthlyExchangeStore.RED_TICKET -> redTicketStore
    }

    fun isExchangedInMonthOf(store: MonthlyExchangeStore, today: LocalDate): Boolean {
        val lastDate = when (store) {
            MonthlyExchangeStore.GREEN_TICKET -> greenTicketStoreLastDate
            MonthlyExchangeStore.YELLOW_TICKET -> yellowTicketStoreLastDate
            MonthlyExchangeStore.RED_TICKET -> redTicketStoreLastDate
        }
        val last = runCatching { LocalDate.parse(lastDate) }.getOrNull() ?: return false
        return YearMonth.from(last) == YearMonth.from(today)
    }

    /** 记录兑换完成的游戏日，空串为清除 */
    fun withExchangeDate(store: MonthlyExchangeStore, date: String): AwardConfig = when (store) {
        MonthlyExchangeStore.GREEN_TICKET -> copy(greenTicketStoreLastDate = date)
        MonthlyExchangeStore.YELLOW_TICKET -> copy(yellowTicketStoreLastDate = date)
        MonthlyExchangeStore.RED_TICKET -> copy(redTicketStoreLastDate = date)
    }

    /** 副本多半给另一个账号用，不沿用本月已兑换 */
    override fun withoutRunRecords(): AwardConfig =
        MonthlyExchangeStore.entries.fold(this) { config, store -> config.withExchangeDate(store, "") }
}