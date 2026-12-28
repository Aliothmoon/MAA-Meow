package com.aliothmoon.maameow.maa.callback

import android.content.res.Resources
import android.os.LocaleList
import com.alibaba.fastjson2.JSONArray
import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.LogLevel
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.Locale

/** 肉鸽与卫戍协议的回调日志 */
class SubTaskHandlerRoguelikeTest {
    private val resources = mockk<Resources>()
    private val logger = mockk<MaaSessionLogger>(relaxed = true)
    private val handler = subTaskHandler(contextWith(resources), logger)

    @Before
    fun setUp() = MaaStringRes.clearCacheForTest()

    @After
    fun tearDown() = MaaStringRes.clearCacheForTest()

    private fun extra(what: String, details: JSONObject, taskchain: String = "Roguelike") =
        handler.onSubTaskExtraInfo(JSONObject.of("taskchain", taskchain, "what", what, "details", details))

    // ==================== 肉鸽事件 ====================

    /** 肉鸽事件回调：事件名、选项清单与上游 v6.19.0-beta.1 新增的实际选择，对齐 WPF RoguelikeSettingsUserControlModel */
    private fun stubEventStrings() {
        every { resources.getIdentifier(any(), "string", TEST_PKG) } returns 0
        stubTemplate("maa_roguelike_event", 1, "事件:")
        stubTemplate("maa_roguelike_encounter_options", 2, "识别到 {0} 个选项:")
        stubTemplate("maa_roguelike_encounter_enabled_option", 3, "可选选项: {0}")
        stubTemplate("maa_roguelike_encounter_disabled_option", 4, "不可选选项: {0}")
        stubTemplate("maa_roguelike_event_selected", 5, "已选择: {0}")
        stubTemplate("maa_roguelike_event_selected_with_reason", 6, "已选择: {0}（{1}）")
        stubTemplate("maa_roguelike_event_selected_fallback", 7, "目标选项不可用，兜底选择: {0}")
    }

    private fun stubTemplate(name: String, id: Int, template: String) {
        every { resources.getIdentifier(name, "string", TEST_PKG) } returns id
        every { resources.getString(id) } returns template
        every { resources.getString(id, *anyVararg()) } answers {
            secondArg<Array<Any>>().foldIndexed(template) { i, acc, arg -> acc.replace("{$i}", arg.toString()) }
        }
    }

    @Test
    fun event_logsName() {
        stubEventStrings()
        extra("RoguelikeEvent", JSONObject.of("name", "秘境行商"))
        verify { logger.append("事件: 秘境行商", LogLevel.INFO) }
    }

    @Test
    fun encounterOptions_listsEnabledAndDisabled() {
        stubEventStrings()
        val options = JSONArray.of(
            JSONObject.of("text", "接受交易", "enabled", true),
            JSONObject.of("text", "强行夺取", "enabled", false),
        )
        extra("RoguelikeEncounterOptions", JSONObject.of("options", options))
        verify {
            logger.append("识别到 2 个选项:\n可选选项: 接受交易\n不可选选项: 强行夺取", LogLevel.INFO)
        }
    }

    @Test
    fun selected_withRuleDescription_showsReason() {
        stubEventStrings()
        extra(
            "RoguelikeEventSelected",
            JSONObject.of("option_text", "接受交易", "rule_description", "优先拿源石锭", "used_fallback", false),
        )
        verify { logger.append("已选择: 接受交易（优先拿源石锭）", LogLevel.INFO) }
    }

    @Test
    fun selected_withoutRuleDescription_showsOptionOnly() {
        stubEventStrings()
        extra("RoguelikeEventSelected", JSONObject.of("option_text", "离开", "rule_description", ""))
        verify { logger.append("已选择: 离开", LogLevel.INFO) }
    }

    @Test
    fun selected_fallback_ignoresReason() {
        stubEventStrings()
        extra(
            "RoguelikeEventSelected",
            JSONObject.of("option_text", "离开", "rule_description", "优先拿源石锭", "used_fallback", true),
        )
        verify { logger.append("目标选项不可用，兜底选择: 离开", LogLevel.INFO) }
    }

    // ==================== 黑流树海节点 ====================

    private fun routingNode(locale: Locale, nodeName: String): String {
        val locales = mockk<LocaleList> { every { get(0) } returns locale }
        every { resources.configuration } returns mockk { every { this@mockk.locales } returns locales }
        every { resources.getString(any()) } answers { "res:${firstArg<Int>()}" }
        // 第 5 个参数是节点名
        every { resources.getString(R.string.blackflow_routing_decision, *anyVararg()) } answers {
            secondArg<Array<Any>>()[4].toString()
        }
        val logged = slot<String>()
        every { logger.append(capture(logged), LogLevel.INFO, any()) } returns Unit
        extra("BlackFlowRoutingDecision", JSONObject.of("node_name", nodeName, "node_type", "scrap_shop"))
        return logged.captured
    }

    /** core 只给简体中文节点名，韩文与英文界面不能直接显示 */
    @Test
    fun blackFlowNode_usesCoreNameOnlyInChinese() {
        val byType = "res:${R.string.blackflow_node_scrap_shop}"
        assertEquals("秘境行商", routingNode(Locale.SIMPLIFIED_CHINESE, "秘境行商"))
        assertEquals(byType, routingNode(Locale.SIMPLIFIED_CHINESE, ""))
        assertEquals(byType, routingNode(Locale.KOREAN, "秘境行商"))
        assertEquals(byType, routingNode(Locale.ENGLISH, "秘境行商"))
    }

    // ==================== 肉鸽节点 ====================

    /** 肉鸽节点日志，上游 v6.21.2 补上萨卡兹「已深化 / 可重建」变体，对齐 WPF AsstProxy */
    private fun stubStageStrings() {
        every { resources.getIdentifier(any(), "string", TEST_PKG) } returns 0
        resources.stubMaaString("maa_trader", 1, "节点: 诡意行商")
        resources.stubMaaString("maa_safe_house", 2, "节点: 安全的角落")
        resources.stubMaaString("maa_filter_truth", 3, "节点: 去伪存真")
    }

    private fun start(task: String) = handler.onSubTaskStart(
        JSONObject.of(
            "taskchain", "Roguelike",
            "subtask", "ProcessTask",
            "details", JSONObject.of("task", task, "exec_times", 1),
        )
    )

    @Test
    fun trader_allVariants() {
        stubStageStrings()
        listOf("StageTrader", "StageTraderHD", "StageTraderCR").forEach(::start)
        verify(exactly = 3) { logger.append("节点: 诡意行商", LogLevel.INFO) }
    }

    @Test
    fun safeHouse_allVariants() {
        stubStageStrings()
        listOf("StageSafeHouse", "StageSafeHouseHD", "StageSafeHouseCR").forEach(::start)
        verify(exactly = 3) { logger.append("节点: 安全的角落", LogLevel.INFO) }
    }

    @Test
    fun filterTruth_allVariants() {
        stubStageStrings()
        listOf("StageFilterTruth", "StageFilterTruthHD", "StageFilterTruthCR").forEach(::start)
        verify(exactly = 3) { logger.append("节点: 去伪存真", LogLevel.INFO) }
    }

    // ==================== 黑流零件箱清理 ====================

    /** 上游 v6.18.0-beta.1 黑流零件箱清理回调，对齐 WPF RoguelikeSettingsUserControlModel */
    private fun stubInventoryCleanup() {
        every { resources.getString(R.string.blackflow_inventory_cleanup_started) } returns "零件箱超载，开始清理"
        every { resources.getString(R.string.blackflow_inventory_cleanup_discarded, *anyVararg()) } answers {
            "已丢弃零件：${secondArg<Array<Any>>()[0]}"
        }
        every { resources.getString(R.string.blackflow_inventory_cleanup_completed) } returns "零件箱清理完成"
        every { resources.getString(R.string.blackflow_inventory_cleanup_failed) } returns "零件箱清理失败"
    }

    private fun cleanup(details: JSONObject) = extra("BlackFlowInventoryCleanup", details)

    @Test
    fun started_logsWarning() {
        stubInventoryCleanup()
        cleanup(JSONObject.of("status", "started"))
        verify { logger.append("零件箱超载，开始清理", LogLevel.WARNING) }
    }

    @Test
    fun discarded_logsPartName() {
        stubInventoryCleanup()
        cleanup(JSONObject.of("status", "discarded", "name", "轴承"))
        verify { logger.append("已丢弃零件：轴承", LogLevel.INFO) }
    }

    @Test
    fun completed_logsSuccess() {
        stubInventoryCleanup()
        cleanup(JSONObject.of("status", "completed"))
        verify { logger.append("零件箱清理完成", LogLevel.SUCCESS) }
    }

    @Test
    fun failed_logsError() {
        stubInventoryCleanup()
        cleanup(JSONObject.of("status", "failed"))
        verify { logger.append("零件箱清理失败", LogLevel.ERROR) }
    }

    @Test
    fun unknownStatus_logsNothing() {
        stubInventoryCleanup()
        cleanup(JSONObject.of("status", "something_new"))
        verify(exactly = 0) { logger.append(any<String>(), any()) }
    }

    // ==================== 黑流策略结果 ====================

    /** 上游 v6.23.2 秘境行商交易中止改走策略结果，对齐 WPF RoguelikeTaskUserControlModel */
    @Test
    fun scrapTradeAborted_logsOutcomeAndReasonAsWarning() {
        every { resources.getString(R.string.blackflow_outcome_scrap_trade_aborted) } returns "秘境行商交易中止"
        every {
            resources.getString(R.string.blackflow_termination_scrap_trade_purchase_failed)
        } returns "购买确认框没有出现"
        every { resources.getString(R.string.blackflow_strategy_result, *anyVararg()) } answers {
            val args = secondArg<Array<Any>>()
            "肉鸽策略结束：${args[0]}（${args[1]}）"
        }

        extra(
            "BlackFlowStrategyResult",
            JSONObject.of(
                "succeeded", false,
                "outcome", "scrap_trade_aborted",
                "termination_reason", "scrap_trade_purchase_failed",
            ),
        )
        verify { logger.append("肉鸽策略结束：秘境行商交易中止（购买确认框没有出现）", LogLevel.WARNING) }
    }

    // ==================== 卫戍协议 ====================

    /** 卫戍协议极速模拟刷角标 SubTaskExtraInfo 回调日志，对齐 WPF AsstProxy */
    private fun stubStronghold() {
        every { resources.getIdentifier("maa_stronghold_strategy_log", "string", TEST_PKG) } returns R.string.maa_stronghold_strategy_log
        every { resources.getIdentifier("maa_stronghold_settlement_log", "string", TEST_PKG) } returns R.string.maa_stronghold_settlement_log
        every { resources.getIdentifier("maa_stronghold_cleared", "string", TEST_PKG) } returns R.string.maa_stronghold_cleared
        every { resources.getIdentifier("maa_stronghold_failed", "string", TEST_PKG) } returns R.string.maa_stronghold_failed
        every { resources.getIdentifier("maa_stronghold_strategies_completed", "string", TEST_PKG) } returns R.string.maa_stronghold_strategies_completed

        every { resources.getString(R.string.maa_stronghold_strategy_log, *anyVararg()) } answers {
            val a = secondArg<Array<Any>>()
            "${a[0]}：通过 ${a[1]}/${a[2]}"
        }
        every { resources.getString(R.string.maa_stronghold_settlement_log, *anyVararg()) } answers {
            val a = secondArg<Array<Any>>()
            "${a[0]}，已通关 ${a[1]}/${a[2]}"
        }
        every { resources.getString(R.string.maa_stronghold_cleared) } returns "本局通关"
        every { resources.getString(R.string.maa_stronghold_failed) } returns "本局失败"
        every { resources.getString(R.string.maa_stronghold_strategies_completed, *anyVararg()) } answers {
            "所有策略均已通过 ${secondArg<Array<Any>>()[0]} 次，任务结束"
        }
    }

    private fun stronghold(what: String, details: JSONObject) = extra(what, details, taskchain = "StrongholdProtocol")

    @Test
    fun strategy_logsInfo() {
        stubStronghold()
        stronghold("StrongholdStrategy", JSONObject.of("name", "歌利亚", "passed", 2, "target", 3))
        verify { logger.append("歌利亚：通过 2/3", LogLevel.INFO) }
    }

    @Test
    fun settlement_cleared_logsSuccess() {
        stubStronghold()
        stronghold("StrongholdSettlement", JSONObject.of("cleared", true, "progress", 5, "total", 60))
        verify { logger.append("本局通关，已通关 5/60", LogLevel.SUCCESS) }
    }

    @Test
    fun settlement_failed_logsWarning() {
        stubStronghold()
        stronghold("StrongholdSettlement", JSONObject.of("cleared", false, "progress", 5, "total", 60))
        verify { logger.append("本局失败，已通关 5/60", LogLevel.WARNING) }
    }

    @Test
    fun strategiesCompleted_logsSuccess() {
        stubStronghold()
        stronghold("StrongholdStrategiesCompleted", JSONObject.of("target", 6))
        verify { logger.append("所有策略均已通过 6 次，任务结束", LogLevel.SUCCESS) }
    }
}
