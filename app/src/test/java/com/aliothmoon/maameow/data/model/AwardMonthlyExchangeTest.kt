package com.aliothmoon.maameow.data.model

import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.resource.ServerTimezone
import com.aliothmoon.maameow.utils.JsonUtils
import com.aliothmoon.maameow.utils.i18n.UiText
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate

/** 每月兑换采购中心，对齐 WPF AwardTaskUserControlModel */
class AwardMonthlyExchangeTest {

    private val today = LocalDate.of(2077, 2, 1)
    private val allOn = AwardConfig(greenTicketStore = true, yellowTicketStore = true, redTicketStore = true)
    private val log = CollectingPreflightLogSink()

    @Before
    fun fixServerDate() {
        mockkObject(ServerTimezone)
        every { ServerTimezone.getYjDate(any()) } returns today
    }

    @After
    fun restore() = unmockkObject(ServerTimezone)

    /** 下发为 true 的兑换参数 */
    private fun AwardConfig.sent(): Set<String> {
        val params = toTaskParams(testTaskParamContext(logSink = log)).single().params
        return Json.parseToJsonElement(params).jsonObject
            .filterKeys { "_ticket_" in it }
            .filterValues { it.jsonPrimitive.boolean }
            .keys
    }

    @Test
    fun oldConfig_exchangesNothing() {
        val old = JsonUtils.common.decodeFromString<AwardConfig>("""{"award":true,"mail":true}""")
        assertEquals(emptySet<String>(), old.sent())
    }

    @Test
    fun enabledStores_sendEveryTargetByDefault() {
        assertEquals(
            setOf(
                "green_ticket_floor1",
                "green_ticket_floor2_headhunting_permit",
                "green_ticket_floor2_recruitment_permit",
                "yellow_ticket_headhunting_permit",
                "yellow_ticket_module_data_block",
                "red_ticket_module_data_block",
            ),
            allOn.sent(),
        )
        assertTrue(log.entries.isEmpty())
    }

    /** 第一层当月买空才解锁第二层 */
    @Test
    fun secondFloor_needsFirstFloor() {
        assertEquals(emptySet<String>(), AwardConfig(greenTicketStore = true, greenTicketFloor1 = false).sent())
    }

    @Test
    fun exchangedThisMonth_isSkippedWithLog_andRunsAgainNextMonth() {
        val config = allOn
            .withExchangeDate(MonthlyExchangeStore.GREEN_TICKET, "2077-02-28")
            .withExchangeDate(MonthlyExchangeStore.YELLOW_TICKET, "2077-01-31")
            .withExchangeDate(MonthlyExchangeStore.RED_TICKET, "2076-02-01")

        assertEquals(
            setOf(
                "yellow_ticket_headhunting_permit",
                "yellow_ticket_module_data_block",
                "red_ticket_module_data_block",
            ),
            config.sent(),
        )
        val (text, level) = log.entries.single()
        assertEquals(LogLevel.TRACE, level)
        text as UiText.Resource
        assertEquals(R.string.runlog_award_exchange_skipped, text.resId)
        assertEquals(listOf<Any?>(UiText.Resource(R.string.award_store_green_ticket)), text.args.toList())
    }

    /** 副本常给另一个账号用，照搬记录会让那个号整月不兑换 */
    @Test
    fun copy_dropsCompletionRecordsOnly() {
        val done = MonthlyExchangeStore.entries.fold(allOn) { c, store -> c.withExchangeDate(store, today.toString()) }
        MonthlyExchangeStore.entries.forEach { assertTrue(done.isExchangedInMonthOf(it, today)) }

        assertEquals(allOn, done.withoutRunRecords())
        assertFalse(done == allOn)
    }
}
