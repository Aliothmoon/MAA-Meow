package com.aliothmoon.maameow.maa.callback

import android.content.res.Resources
import com.alibaba.fastjson2.JSONArray
import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.coVerifyEventually
import com.aliothmoon.maameow.data.model.LogLevel
import com.aliothmoon.maameow.data.model.MonthlyExchangeStore
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.data.repository.DepotRepository
import com.aliothmoon.maameow.data.repository.DepotSnapshot
import com.aliothmoon.maameow.data.resource.ResourceDataManager
import com.aliothmoon.maameow.data.resource.ServerTimezone
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import io.mockk.clearMocks
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.After
import org.junit.AfterClass
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.time.LocalDate

/** 基建、商店、材料合成与仓库识别的回调 */
class SubTaskHandlerInfrastMallTest {
    private val resources = mockk<Resources>()
    private val logger = mockk<MaaSessionLogger>(relaxed = true)
    private val manager = mockk<ResourceDataManager> {
        every { getLocalizedCharacterName(any<String>(), any()) } answers {
            if (firstArg<String>() == "Amiya") "阿米娅" else firstArg()
        }
    }
    private val collector = mockk<ToolboxResultCollector>()
    private val depotRepository = mockk<DepotRepository>(relaxed = true)
    private val handler = subTaskHandler(
        contextWith(resources),
        logger,
        resourceDataManager = manager,
        toolboxResultCollector = collector,
        depotRepository = depotRepository,
    )

    @Before
    fun setUp() {
        clearMocks(ServerTimezone)
        MaaStringRes.clearCacheForTest()
    }

    @After
    fun tearDown() {
        stopKoin()
        MaaStringRes.clearCacheForTest()
    }

    // ==================== 自定义排班 ====================

    /** 上游 v6.20.0-beta.1 自定义排班保持原样/候选未命中回调，对齐 WPF AsstProxy */
    private fun stubCustomPlan() {
        val settings = mockk<AppSettingsManager> { every { displayLanguage } returns "zh-cn" }
        startKoin { modules(module { single { settings } }) }
        every { resources.getIdentifier(any(), "string", TEST_PKG) } returns 0
        resources.stubMaaString("maa_this_facility", 1, "当前设施: ")
        resources.stubMaaString("maa_mfg", 2, "制造站")
        resources.stubMaaString("maa_recycle", 3, "回收站")
        resources.stubMaaString("maa_infrast_candidates_working", 4, "候选在班")
        resources.stubMaaString("maa_infrast_room_kept_unchanged", 5, "未配置选人")
        resources.stubMaaString("maa_infrast_facility_kept_unchanged", 6, "整设施原样")
        resources.stubMaaFormat("maa_infrast_rooms_not_configured", 7, "间起未配置：")
        resources.stubMaaFormat("maa_infrast_assistant_working_excluded", 8, "协助者在班：")
        resources.stubMaaFormat("maa_infrast_assistant_not_found", 9, "协助者未命中：")
        resources.stubMaaString("maa_room_groups_match_recog_failed", 10, "编组识别失败")
    }

    private fun infrast(what: String, vararg kv: Any) = handler.onSubTaskExtraInfo(
        JSONObject.of(
            "taskchain", "Infrast", "what", what,
            "details", JSONObject().apply { kv.toList().chunked(2).forEach { (k, v) -> put(k as String, v) } },
        )
    )

    @Test
    fun keptUnchanged_afterEnterFacility_appendsReasonOnly() {
        stubCustomPlan()
        infrast("EnterFacility", "facility", "Mfg", "index", 0)
        infrast("CustomInfrastRoomKeptUnchanged", "facility", "Mfg", "index", 0, "reason", "candidates_working")

        verify(exactly = 1) { logger.append("当前设施: 制造站 01", LogLevel.TRACE) }
        verify { logger.append("候选在班", LogLevel.TRACE) }
    }

    @Test
    fun keptUnchanged_beforeEnterFacility_prependsFacilityLine() {
        stubCustomPlan()
        infrast("CustomInfrastRoomKeptUnchanged", "facility", "Recycle", "index", 1, "reason", "room_no_intent")

        verifyOrder {
            logger.append("当前设施: 回收站 02", LogLevel.TRACE)
            logger.append("未配置选人", LogLevel.TRACE)
        }
    }

    @Test
    fun facilityEmpty_facilityLineWithoutIndex() {
        stubCustomPlan()
        infrast("CustomInfrastRoomKeptUnchanged", "facility", "Recycle", "index", 0, "reason", "facility_empty")

        verifyOrder {
            logger.append("当前设施: 回收站", LogLevel.TRACE)
            logger.append("整设施原样", LogLevel.TRACE)
        }
    }

    @Test
    fun roomsNotConfigured_otherRoomGetsOwnFacilityLine() {
        stubCustomPlan()
        infrast("EnterFacility", "facility", "Mfg", "index", 1)
        infrast("CustomInfrastRoomsNotConfigured", "facility", "Mfg", "index", 2)

        verifyOrder {
            logger.append("当前设施: 制造站 02", LogLevel.TRACE)
            logger.append("当前设施: 制造站 03", LogLevel.TRACE)
            logger.append("间起未配置：03", LogLevel.TRACE)
        }
    }

    @Test
    fun taskChainStart_forgetsLastFacility() {
        stubCustomPlan()
        infrast("EnterFacility", "facility", "Mfg", "index", 0)
        handler.onTaskChainStart(1)
        infrast("CustomInfrastRoomKeptUnchanged", "facility", "Mfg", "index", 0, "reason", "room_no_intent")

        verify(exactly = 2) { logger.append("当前设施: 制造站 01", LogLevel.TRACE) }
    }

    @Test
    fun assistantNotFound_prefersExcludedList() {
        stubCustomPlan()
        infrast(
            "CustomInfrastAssistantNotFound",
            "candidates", JSONArray.of("Amiya", "杜宾"),
            "working_excluded", JSONArray.of("Amiya"),
        )
        verify { logger.append("协助者在班：阿米娅", LogLevel.WARNING) }
    }

    @Test
    fun assistantNotFound_fallsBackToCandidates() {
        stubCustomPlan()
        infrast("CustomInfrastAssistantNotFound", "candidates", JSONArray.of("Amiya", "杜宾"))
        verify { logger.append("协助者未命中：阿米娅, 杜宾", LogLevel.WARNING) }
    }

    @Test
    fun groupsMatchFailed_recognitionFailedHasNoGroupList() {
        stubCustomPlan()
        infrast("CustomInfrastRoomGroupsMatchFailed", "reason", "recognition_failed")
        verify { logger.append("编组识别失败", LogLevel.TRACE) }
    }

    // ==================== 回收站产出 ====================

    private fun stubRecycleProduct() {
        every { resources.getIdentifier(any(), "string", TEST_PKG) } returns 0
        resources.stubMaaString("maa_infrast_recycle_product", 1, "回收站产出")
    }

    private fun drop(id: String, name: String, quantity: Int) =
        JSONObject.of("itemId", id, "itemName", name, "quantity", quantity)

    @Test
    fun drops_listedInOrder_withoutTouchingDepot() {
        stubRecycleProduct()
        handler.onSubTaskExtraInfo(
            JSONObject.of(
                "taskchain", "Infrast",
                "class", "asst::ProcessTask",
                "what", "InfrastRecycleProduct",
                "details", JSONObject.of(
                    "drops", JSONArray.of(drop("30012", "固源岩", 3), drop("3003", "赤金", 12)),
                ),
            )
        )

        verify { logger.append("回收站产出\n固源岩 : 3\n赤金 : 12", LogLevel.TRACE) }
        verify(exactly = 0) { depotRepository.merge(any(), any()) }
    }

    @Test
    fun missingFields_fallBackLikeWpf() {
        stubRecycleProduct()
        handler.onSubTaskExtraInfo(
            JSONObject.of(
                "taskchain", "Infrast",
                "class", "asst::ProcessTask",
                "what", "InfrastRecycleProduct",
                "details", JSONObject.of("drops", JSONArray.of(JSONObject.of("itemId", "30012"))),
            )
        )
        handler.onSubTaskExtraInfo(
            JSONObject.of(
                "taskchain", "Infrast",
                "class", "asst::ProcessTask",
                "what", "InfrastRecycleProduct",
            )
        )

        verify { logger.append("回收站产出\n : 0", LogLevel.TRACE) }
        verify { logger.append("回收站产出", LogLevel.TRACE) }
    }

    // ==================== 信用作战与访友 ====================

    private val chainState = mockk<TaskChainState>(relaxed = true) {
        every { clientType } returns "Official"
        every { lastUsedClientType } returns null
    }
    private val officialDate = LocalDate.of(2077, 1, 2)
    private val enDate = LocalDate.of(2077, 1, 1)
    private val tracker = mockk<TaskChainStatusTracker> {
        every { getNodeId(325) } returns "mall-node-114514"
        every { getNodeId(799) } returns null
    }

    // 这组走 relaxed 资源
    private val mallHandler by lazy {
        subTaskHandler(
            contextWith(mockk(relaxed = true)),
            mockk(relaxed = true),
            statusTracker = tracker,
            chainState = chainState,
        )
    }

    // 固定各服务器日期，断言不受真实时钟跨日影响
    private fun stubServerDates() {
        clearMocks(ServerTimezone)
        every { ServerTimezone.getYjDate("Official") } returns officialDate
        every { ServerTimezone.getYjDate("YoStarEN") } returns enDate
    }

    private fun completed(task: String, taskId: Int = 325, chain: String = "Mall") =
        JSONObject.of("subtask", "ProcessTask", "taskchain", chain, "taskid", taskId,
            "details", JSONObject.of("task", task))

    @Test
    fun successfulCreditFightRecordsItsNodeAndServerDate() {
        stubServerDates()
        mallHandler.onSubTaskCompleted(completed("StageDrops-Stars-3"))
        coVerifyEventually(exactly = 1, timeoutMs = 3000) {
            chainState.recordCreditFightCompleted("mall-node-114514", officialDate.toString())
        }
    }

    @Test
    fun visitCompletionCallbacksRecordServerDate() {
        stubServerDates()
        mallHandler.onSubTaskCompleted(completed("VisitLimited"))
        mallHandler.onSubTaskCompleted(completed("VisitNextBlack"))
        coVerifyEventually(exactly = 2, timeoutMs = 3000) {
            chainState.recordVisitFriendsCompleted("mall-node-114514", officialDate.toString())
        }
        coVerify(exactly = 0) { chainState.recordCreditFightCompleted(any(), any()) }
    }

    @Test
    fun completionDateFollowsRunningSessionNotCurrentProfile() {
        stubServerDates()
        // 美服会话运行中切到了国服 Profile：会话是 YoStarEN，当前 Profile 是 Official
        every { chainState.lastUsedClientType } returns "YoStarEN"
        mallHandler.onSubTaskCompleted(completed("StageDrops-Stars-3"))
        mallHandler.onSubTaskCompleted(completed("VisitLimited"))
        coVerifyEventually(exactly = 1, timeoutMs = 3000) {
            chainState.recordCreditFightCompleted("mall-node-114514", enDate.toString())
            chainState.recordVisitFriendsCompleted("mall-node-114514", enDate.toString())
        }
    }

    @Test
    fun unrelatedVisitCallbacksDoNotRecord() {
        stubServerDates()
        mallHandler.onSubTaskCompleted(completed("VisitLimited", chain = "Fight"))
        mallHandler.onSubTaskCompleted(completed("VisitNextBlack", taskId = 799))
        coVerify(exactly = 0) { chainState.recordVisitFriendsCompleted(any(), any()) }
    }

    @Test
    fun otherTasksAndUnregisteredNodesDoNotRecordCompletion() {
        stubServerDates()
        mallHandler.onSubTaskCompleted(completed("VisitLimited"))
        mallHandler.onSubTaskCompleted(completed("StageDrops-Stars-3", chain = "Fight"))
        mallHandler.onSubTaskCompleted(completed("StageDrops-Stars-3", taskId = 799))
        coVerify(exactly = 0) { chainState.recordCreditFightCompleted(any(), any()) }
    }

    // ==================== 每月兑换 ====================

    @Test
    fun monthlyExchangeCompleted_recordsStoreAndServerDate() {
        stubServerDates()
        mapOf(
            "MonthlyGreenTicketCompleted" to MonthlyExchangeStore.GREEN_TICKET,
            "MonthlyYellowTicketCompleted" to MonthlyExchangeStore.YELLOW_TICKET,
            "MonthlyRedTicketCompleted" to MonthlyExchangeStore.RED_TICKET,
        ).forEach { (task, store) ->
            mallHandler.onSubTaskCompleted(completed(task, chain = "Award"))
            coVerifyEventually(exactly = 1, timeoutMs = 3000) {
                chainState.recordMonthlyExchangeCompleted("mall-node-114514", store, officialDate.toString())
            }
        }
    }

    /** 没换完的不能记成完成，否则当月不再继续 */
    @Test
    fun unfinishedMonthlyExchange_onlyWarns() {
        stubServerDates()
        every { resources.getString(R.string.award_store_yellow_ticket) } returns "黄票商店"
        every { resources.getString(R.string.award_store_red_ticket) } returns "红票商店"
        every { resources.getString(R.string.runlog_award_exchange_underfunded, any()) } answers {
            "${secondArg<Array<Any>>()[0]}：凭证不足"
        }
        every { resources.getString(R.string.runlog_award_exchange_unrecognized, any()) } answers {
            "${secondArg<Array<Any>>()[0]}：未识别"
        }
        listOf(
            "MonthlyRedTicketUnderfunded",
            "MonthlyYellowTicketBalanceUnrecognized",
            "MonthlyYellowTicketSelected",
        ).forEach { handler.onSubTaskCompleted(completed(it, chain = "Award")) }

        verify(exactly = 1) { logger.append("红票商店：凭证不足", LogLevel.WARNING) }
        verify(exactly = 1) { logger.append("黄票商店：未识别", LogLevel.WARNING) }
        verify(exactly = 2) { logger.append(any<String>(), any(), any()) }
        coVerify(exactly = 0) { chainState.recordMonthlyExchangeCompleted(any(), any(), any()) }
    }

    // ==================== 材料合成 ====================

    /** 上游 v6.17.2 材料合成插件的 SubTaskExtraInfo 消息组，对齐 WPF ProcMaterialSynthesisMsg */
    private fun stubMaterialSynthesis() {
        every { resources.getString(R.string.material_synthesis_log_start) } returns "开始自动合成材料"
        every { resources.getString(R.string.material_synthesis_log_done) } returns "材料合成完成"
        every { resources.getString(R.string.material_synthesis_log_material, *anyVararg()) } answers {
            val a = secondArg<Array<Any>>()
            "当前材料：${a[0]}，还需合成 ${a[1]} 个（第 ${a[2]} 层）"
        }
        every {
            resources.getString(R.string.material_synthesis_log_ingredient_unavailable, *anyVararg())
        } answers {
            val a = secondArg<Array<Any>>()
            "${a[0]} 的第 ${a[1]} 种下级材料无法合成"
        }
        every { resources.getString(R.string.material_synthesis_log_failed, *anyVararg()) } answers {
            "材料合成停止：${secondArg<Array<Any>>()[0]}"
        }
        every {
            resources.getString(R.string.material_synthesis_reason_operator_unavailable)
        } returns "没有可用的满心情加工站干员"
        every { resources.getString(R.string.material_synthesis_reason_unknown) } returns "未知错误"
    }

    private fun synthesis(what: String, details: JSONObject? = null) = handler.onSubTaskExtraInfo(
        JSONObject.of("taskchain", "Custom", "what", what, "details", details)
    )

    @Test
    fun start_logsInfo() {
        stubMaterialSynthesis()
        synthesis("MaterialSynthesisStart")
        verify { logger.append("开始自动合成材料", LogLevel.INFO) }
    }

    @Test
    fun material_depthIsOneBased() {
        stubMaterialSynthesis()
        synthesis("MaterialSynthesisMaterial", JSONObject.of("material", "聚酸酯", "count", 3, "depth", 0))
        verify { logger.append("当前材料：聚酸酯，还需合成 3 个（第 1 层）", LogLevel.INFO) }
    }

    @Test
    fun ingredientUnavailable_logsWarning() {
        stubMaterialSynthesis()
        synthesis("MaterialSynthesisIngredientUnavailable", JSONObject.of("material", "聚酸酯", "ingredient", 2))
        verify { logger.append("聚酸酯 的第 2 种下级材料无法合成", LogLevel.WARNING) }
    }

    @Test
    fun completed_logsSuccess() {
        stubMaterialSynthesis()
        synthesis("MaterialSynthesisCompleted")
        verify { logger.append("材料合成完成", LogLevel.SUCCESS) }
    }

    @Test
    fun failed_mapsKnownReason() {
        stubMaterialSynthesis()
        synthesis("MaterialSynthesisFailed", JSONObject.of("result", "operator_unavailable"))
        verify { logger.append("材料合成停止：没有可用的满心情加工站干员", LogLevel.ERROR) }
    }

    @Test
    fun failed_unknownReasonFallsBack() {
        stubMaterialSynthesis()
        synthesis("MaterialSynthesisFailed", JSONObject.of("result", "something_new"))
        verify { logger.append("材料合成停止：未知错误", LogLevel.ERROR) }
    }

    // ==================== 仓库识别变化 ====================

    /** 仓库识别落库后，运行日志只报与上次识别相比的变化数 */
    private fun stubDepotDelta() {
        every { resources.getString(R.string.runlog_depot_delta_summary, *anyVararg()) } answers {
            "仓库有 ${secondArg<Array<Any>>()[1]} 种物品变化"
        }
        every { resources.getString(R.string.runlog_depot_delta_none, *anyVararg()) } returns "仓库无变化"
    }

    private fun depotDone() = handler.onSubTaskExtraInfo(
        JSONObject.of("taskchain", "Depot", "details", JSONObject.of("done", true))
    )

    private fun stored(snapshot: DepotSnapshot?) {
        every { collector.onDepotResult(any()) } returns snapshot
    }

    private fun scans(prev: Map<String, Int>, cur: Map<String, Int>) = stored(
        DepotSnapshot(
            items = cur,
            syncTimeMillis = 2_000L,
            scanItems = cur,
            prevScanItems = prev,
            prevSyncTimeMillis = 1_000L,
        )
    )

    @Test
    fun changes_logsCountOnly() {
        stubDepotDelta()
        scans(prev = mapOf("30012" to 100, "2002" to 50), cur = mapOf("30012" to 80, "2002" to 550, "3003" to 1))

        depotDone()

        verify { logger.append("仓库有 3 种物品变化", LogLevel.TRACE) }
    }

    @Test
    fun noChanges_logsSingleLine() {
        stubDepotDelta()
        scans(prev = mapOf("30012" to 100), cur = mapOf("30012" to 100))

        depotDone()

        verify { logger.append("仓库无变化", LogLevel.TRACE) }
    }

    @Test
    fun noBaseline_logsNothing() {
        stubDepotDelta()
        stored(DepotSnapshot(items = mapOf("30012" to 1), syncTimeMillis = 2_000L, scanItems = mapOf("30012" to 1)))

        depotDone()

        verify(exactly = 0) { logger.append(any<String>(), any(), any()) }
    }

    @Test
    fun notStored_logsNothing() {
        stubDepotDelta()
        stored(null)

        depotDone()

        verify(exactly = 0) { logger.append(any<String>(), any(), any()) }
    }

    companion object {
        // object mock 每个用例重挂一次要 0.2 秒左右，整类只挂一次
        @JvmStatic
        @BeforeClass
        fun mockObjects() = mockkObject(ServerTimezone)

        @JvmStatic
        @AfterClass
        fun unmockObjects() = unmockkObject(ServerTimezone)
    }
}
