package com.aliothmoon.maameow.maa.callback

import android.content.Context
import android.content.res.Resources
import com.alibaba.fastjson2.JSONArray
import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.DepotMaintainConfig
import com.aliothmoon.maameow.data.model.FightConfig
import com.aliothmoon.maameow.data.model.LogLevel
import com.aliothmoon.maameow.data.model.TaskChainNode
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.data.repository.DepotRepository
import com.aliothmoon.maameow.data.resource.ResourceDataManager
import com.aliothmoon.maameow.domain.service.FightDropsRefresher
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

internal const val TEST_PKG = "com.aliothmoon.maameow"

internal fun contextWith(res: Resources): Context = mockk {
    every { resources } returns res
    every { packageName } returns TEST_PKG
}

/** SubTaskHandler 测试夹具：未指定的依赖一律 relaxed */
internal fun subTaskHandler(
    context: Context,
    sessionLogger: MaaSessionLogger,
    statusTracker: TaskChainStatusTracker = mockk(relaxed = true),
    resourceDataManager: ResourceDataManager = mockk(relaxed = true),
    toolboxResultCollector: ToolboxResultCollector = mockk(relaxed = true),
    chainState: TaskChainState = mockk(relaxed = true),
    depotRepository: DepotRepository = mockk(relaxed = true),
) = SubTaskHandler(
    applicationContext = context,
    statusTracker = statusTracker,
    sessionLogger = sessionLogger,
    copilotRuntimeStateStore = mockk(relaxed = true),
    resourceDataManager = resourceDataManager,
    toolboxResultCollector = toolboxResultCollector,
    notificationCenter = mockk(relaxed = true),
    chainState = chainState,
    activityManager = mockk(relaxed = true),
    achievementRepository = mockk(relaxed = true),
    depotRepository = depotRepository,
)

/** maa_* 字符串：按名字解析到 [id]，取出 [text] */
internal fun Resources.stubMaaString(name: String, id: Int, text: String) {
    every { getIdentifier(name, "string", TEST_PKG) } returns id
    every { getString(id) } returns text
}

/** maa_* 格式化字符串：[prefix] 拼第一个参数 */
internal fun Resources.stubMaaFormat(name: String, id: Int, prefix: String) {
    every { getIdentifier(name, "string", TEST_PKG) } returns id
    every { getString(id, *anyVararg()) } answers {
        prefix + secondArg<Array<Any>>()[0]
    }
}

class SubTaskHandlerTest {
    private val resources = mockk<Resources>()
    private val context = contextWith(resources)
    private val logger = mockk<MaaSessionLogger>(relaxed = true)
    private val stateHolder = mockk<MaaExecutionStateHolder>(relaxed = true)
    private val handler = subTaskHandler(context, logger)

    @Before
    fun setUp() {
        MaaStringRes.clearCacheForTest()
        every { resources.getIdentifier(any(), "string", TEST_PKG) } returns 0
    }

    @After
    fun tearDown() {
        stopKoin()
        MaaStringRes.clearCacheForTest()
    }

    // ==================== SubTaskError ====================

    /** core 的 basic_info_with_what 把 what 放在顶层，与 details 同级 */
    private fun stubSubTaskError() {
        startKoin { modules(module { single { stateHolder } }) }
        resources.stubMaaFormat("maa_copilot_user_additional_name_invalid", 1, "名称无效：")
        resources.stubMaaFormat("maa_depot_template_load_error", 2, "模板加载失败：")
        resources.stubMaaFormat("maa_unknown_task_in_chain", 5, "未定义任务：")
        resources.stubMaaString("maa_copilot_operbox_data_parse_failed", 3, "干员识别数据解析失败")
        resources.stubMaaString("maa_infrast_facility_layout_recognition_failed", 4, "布局识别失败")
        every { resources.getString(R.string.copilot_file_read_error) } returns "读取文件失败！"
        every { resources.getString(R.string.copilot_unsupported_stage, *anyVararg()) } answers {
            "不支持的关卡 " + secondArg<Array<Any>>()[0]
        }
    }

    private fun subTaskError(subtask: String, what: String, details: JSONObject = JSONObject()) {
        handler.onSubTaskError(
            JSONObject.of(
                "taskchain", "Copilot",
                "taskid", 0,
                "class", "asst::$subtask",
                "subtask", subtask,
                "what", what,
                "details", details,
            )
        )
    }

    @Test
    fun copilotUserAdditionalInvalid_readsTopLevelWhat() {
        stubSubTaskError()
        subTaskError("CopilotTask", "UserAdditionalOperInvalid", JSONObject.of("name", "阿米驴"))
        verify { logger.append("名称无效：阿米驴", LogLevel.ERROR) }
    }

    @Test
    fun copilotSetParamsErrors_areReported() {
        stubSubTaskError()
        subTaskError("CopilotTask", "CopilotFileReadError")
        subTaskError("CopilotTask", "CopilotStageNotSupported", JSONObject.of("stage_name", "act99side_01"))
        subTaskError("CopilotTask", "OperboxDataParseFailed")

        verify { logger.append("读取文件失败！", LogLevel.ERROR) }
        verify { logger.append("不支持的关卡 act99side_01", LogLevel.ERROR) }
        verify { logger.append("干员识别数据解析失败", LogLevel.ERROR) }
    }

    @Test
    fun depotTemplateLoadError_listsNonEmptyItemIds() {
        stubSubTaskError()
        subTaskError(
            "DepotRecognitionTask",
            "DepotTemplateLoadError",
            JSONObject.of("item_ids", JSONArray.of("30012", "", "31063")),
        )
        verify { logger.append("模板加载失败：30012, 31063", LogLevel.ERROR) }
        verify(exactly = 1) { stateHolder.requestStopFromCallback() }
    }

    @Test
    fun unknownTask_listsTasks_andStopsRun() {
        stubSubTaskError()
        subTaskError("ProcessTask", "UnknownTask", JSONObject.of("tasks", JSONArray.of("Foo@Bar", "", "Baz")))
        verify { logger.append("未定义任务：Foo@Bar, Baz", LogLevel.ERROR) }
        verify(exactly = 1) { stateHolder.requestStopFromCallback() }
    }

    @Test
    fun otherProcessTaskError_doesNotStopRun() {
        stubSubTaskError()
        subTaskError("ProcessTask", "SomethingElse")
        verify(exactly = 0) { stateHolder.requestStopFromCallback() }
    }

    @Test
    fun infrastLayoutFailure_readsTopLevelWhat() {
        stubSubTaskError()
        subTaskError("InfrastInfoTask", "FacilityLayoutRecognitionFailed", JSONObject.of("attempts", 3))
        verify { logger.append("布局识别失败", LogLevel.ERROR) }
    }

    // ==================== 代理指挥被锁 ====================

    /** 代理指挥被锁：普通关卡 UsePrts 点满仍未勾上，剿灭命中 UnableToAgent2 */
    private fun stubPrtsLocked() {
        every { resources.getString(R.string.fight_prts_locked) } returns STAGE_LOCKED
        every { resources.getString(R.string.fight_annihilation_prts_locked) } returns ANNIHILATION_LOCKED
    }

    // 字段取自真机 asst.log
    private fun prtsError(preTask: String) = handler.onSubTaskError(
        JSONObject.of(
            "taskchain", "Fight",
            "class", "asst::ProcessTask",
            "subtask", "ProcessTask",
            "pre_task", preTask,
            "details", JSONObject(),
        )
    )

    private fun prtsStart(task: String, preTask: String) = handler.onSubTaskStart(
        JSONObject.of(
            "taskchain", "Fight",
            "class", "asst::ProcessTask",
            "subtask", "ProcessTask",
            "pre_task", preTask,
            "details", JSONObject.of("task", task, "exec_times", 1),
        )
    )

    @Test
    fun usePrtsExhausted_reportsLocked() {
        stubPrtsLocked()
        prtsError("Fight@UsePrts")
        prtsError("UsePrts")
        verify(exactly = 2) { logger.append(STAGE_LOCKED, LogLevel.ERROR) }
    }

    @Test
    fun stageQueueUsePrts_leftToCore() {
        stubPrtsLocked()
        prtsError("StageQueue@UsePrts")
        verify(exactly = 0) { logger.append(STAGE_LOCKED, any()) }
    }

    @Test
    fun otherProcessTaskError_noHint() {
        stubPrtsLocked()
        prtsError("Fight@GoLastBattle")
        verify(exactly = 0) { logger.append(STAGE_LOCKED, any()) }
    }

    @Test
    fun annihilationUnableToAgent_reportsLocked() {
        stubPrtsLocked()
        prtsStart("UnableToAgent2", "Annihilation")
        verify(exactly = 1) { logger.append(ANNIHILATION_LOCKED, LogLevel.ERROR) }
    }

    @Test
    fun resourceStageFallback_noHint() {
        stubPrtsLocked()
        prtsStart("UnableToAgent2", "CE-6")
        verify(exactly = 0) { logger.append(ANNIHILATION_LOCKED, any()) }
    }

    // ==================== why 本地化 ====================

    /** 上游 v6.17.0-beta.9 起 core 的 why 是英文，日志不能再原样透出 */
    private fun stubWhyStrings() {
        resources.stubMaaString("maa_has_returned", 1, "已返回")
        resources.stubMaaString("maa_give_up_uploading_penguins", 2, "放弃上传企鹅物流")
        resources.stubMaaString("maa_identify_the_mistakes", 3, "识别错误")
        resources.stubMaaString("maa_recruit_refresh_limit_reached", 4, "刷新次数达到上限")
        resources.stubMaaString("maa_penguin_upload_unknown_stage", 5, "未识别关卡")
    }

    @Test
    fun autoRecruitWhy_isLocalized() {
        stubWhyStrings()
        handler.onSubTaskError(
            JSONObject.of("subtask", "AutoRecruitTask", "why", "recognition error")
        )

        verify { logger.append("识别错误, 已返回", LogLevel.ERROR) }
    }

    @Test
    fun recruitRefreshLimitWhy_isLocalized() {
        stubWhyStrings()
        handler.onSubTaskError(
            JSONObject.of("subtask", "AutoRecruitTask", "why", "refresh count reached the limit")
        )

        verify { logger.append("刷新次数达到上限, 已返回", LogLevel.ERROR) }
    }

    @Test
    fun penguinUploadWhy_isLocalized() {
        stubWhyStrings()
        handler.onSubTaskError(
            JSONObject.of("subtask", "ReportToPenguinStats", "why", "UnknownStage")
        )

        verify { logger.append("未识别关卡, 放弃上传企鹅物流", LogLevel.WARNING) }
    }

    @Test
    fun unmappedWhy_fallsBackToRawValue() {
        stubWhyStrings()
        handler.onSubTaskError(
            JSONObject.of("subtask", "ReportToPenguinStats", "why", "SomeNewReason")
        )

        verify { logger.append("SomeNewReason, 放弃上传企鹅物流", LogLevel.WARNING) }
    }

    // ==================== 切换主题 ====================

    private fun stubSwitchTheme() {
        resources.stubMaaFormat("maa_switch_theme_succeeded", 1, "已更换游戏主题：")
        resources.stubMaaFormat("maa_switch_theme_already_set", 2, "当前已是主题：")
        resources.stubMaaFormat("maa_switch_theme_locked", 3, "主题尚未解锁：")
        resources.stubMaaFormat("maa_switch_theme_not_found", 4, "未找到主题：")
        resources.stubMaaString("maa_switch_theme_skipped", 5, "没有候选主题，跳过")
    }

    private fun themeCompleted(taskId: Int, task: String, text: String? = null) {
        handler.onSubTaskCompleted(
            JSONObject.of(
                "taskid", taskId,
                "taskchain", "SwitchTheme",
                "subtask", "ProcessTask",
                "details", JSONObject.of("task", task, "result", JSONObject.of("text", text)),
            )
        )
    }

    @Test
    fun selectedTheme_isReportedOnlyAfterConfirmation() {
        stubSwitchTheme()
        themeCompleted(1, "SwitchThemeByNameSelectTheme", "银凇")
        verify(exactly = 0) { logger.append(any(), any()) }

        themeCompleted(1, "SwitchThemeByNameConfirmTheme")
        verify(exactly = 1) { logger.append("已更换游戏主题：银凇", LogLevel.SUCCESS) }
    }

    @Test
    fun alreadySet_andLockedHaveDistinctResults() {
        stubSwitchTheme()
        themeCompleted(1, "SwitchThemeByNameSelectTheme", "银凇")
        themeCompleted(1, "SwitchThemeByNameAlreadySet")
        themeCompleted(2, "SwitchThemeByNameSelectTheme", "夜间")
        themeCompleted(2, "SwitchThemeByNameLockedTheme")

        verify { logger.append("当前已是主题：银凇", LogLevel.SUCCESS) }
        verify { logger.append("主题尚未解锁：夜间", LogLevel.ERROR) }
        verify(exactly = 0) { logger.append(match { it.startsWith("已更换游戏主题：") }, any()) }
    }

    @Test
    fun extraInfo_reportsSkippedAndNotFound_andClearsSelection() {
        stubSwitchTheme()
        themeCompleted(1, "SwitchThemeByNameSelectTheme", "旧主题")
        handler.onSubTaskExtraInfo(JSONObject.of("taskid", 1, "what", "SwitchThemeSkipped"))
        handler.onSubTaskExtraInfo(JSONObject.of(
            "taskid", 2, "what", "SwitchThemeNotFound", "details", JSONObject.of("theme", "梦乡"),
        ))
        themeCompleted(1, "SwitchThemeByNameConfirmTheme")

        verify { logger.append("没有候选主题，跳过", LogLevel.INFO) }
        verify { logger.append("未找到主题：梦乡", LogLevel.ERROR) }
        verify(exactly = 0) { logger.append("已更换游戏主题：旧主题", any()) }
    }

    @Test
    fun taskIds_keepTheirOwnSelection_andResultsConsumeIt() {
        stubSwitchTheme()
        themeCompleted(1, "SwitchThemeByNameSelectTheme", "银凇")
        themeCompleted(2, "SwitchThemeByNameSelectTheme", "夜间")
        themeCompleted(1, "SwitchThemeByNameConfirmTheme")
        themeCompleted(2, "SwitchThemeByNameAlreadySet")
        themeCompleted(1, "SwitchThemeByNameConfirmTheme")
        themeCompleted(2, "SwitchThemeByNameLockedTheme")

        verify(exactly = 1) { logger.append("已更换游戏主题：银凇", LogLevel.SUCCESS) }
        verify { logger.append("当前已是主题：夜间", LogLevel.SUCCESS) }
        verify { logger.append("已更换游戏主题：", LogLevel.SUCCESS) }
        verify { logger.append("主题尚未解锁：", LogLevel.ERROR) }
    }

    @Test
    fun newSession_discardsUnfinishedSelections() {
        stubSwitchTheme()
        themeCompleted(1, "SwitchThemeByNameSelectTheme", "旧主题")
        handler.resetSessionState()
        themeCompleted(1, "SwitchThemeByNameConfirmTheme")

        verify { logger.append("已更换游戏主题：", LogLevel.SUCCESS) }
    }

    @Test
    fun newTaskStart_discardsAnUnfinishedSelectionWithTheSameId() {
        stubSwitchTheme()
        val chainHandler = TaskChainHandler(
            applicationContext = context,
            sessionLogger = logger,
            statusTracker = TaskChainStatusTracker(),
            notificationCenter = mockk(relaxed = true),
            subTaskHandler = handler,
            taskChainState = mockk(relaxed = true),
            achievementRepository = mockk(relaxed = true),
            achievementReporter = mockk(relaxed = true),
            dropsRefresher = mockk {
                every { onTaskStarted(any()) } returns FightDropsRefresher.RefreshOutcome.Skipped
            },
        )
        themeCompleted(1, "SwitchThemeByNameSelectTheme", "旧主题")
        chainHandler.onTaskChainStart(JSONObject.of("taskid", 1, "taskchain", "SwitchTheme"))
        themeCompleted(1, "SwitchThemeByNameConfirmTheme")

        verify { logger.append("已更换游戏主题：", LogLevel.SUCCESS) }
    }

    @Test
    fun missingDetails_doNotReuseAPreviousNameOrCrash() {
        stubSwitchTheme()
        themeCompleted(1, "SwitchThemeByNameSelectTheme", "旧主题")
        handler.onSubTaskCompleted(JSONObject.of(
            "taskid", 1, "subtask", "ProcessTask", "taskchain", "SwitchTheme",
            "details", JSONObject.of("task", "SwitchThemeByNameSelectTheme"),
        ))
        themeCompleted(1, "SwitchThemeByNameConfirmTheme")
        handler.onSubTaskExtraInfo(JSONObject.of("what", "SwitchThemeNotFound"))

        verify { logger.append("已更换游戏主题：", LogLevel.SUCCESS) }
        verify { logger.append("未找到主题：", LogLevel.ERROR) }
    }

    // ==================== 一图流辅助编队预检 ====================

    /** 一图流数据辅助编队的预检回调，形状同 OperBoxDataConfig::precheck */
    private fun stubFormationPrecheck() {
        resources.stubMaaString("maa_battle_formation_operbox_matched", 1, "预匹配：")
        every { resources.getIdentifier("maa_battle_formation_operbox1_unmatched", "string", TEST_PKG) } returns 2
        every { resources.getString(2, *anyVararg()) } answers {
            val args = secondArg<Array<Any>>()
            "${args[0]} 借 ${args[1]}"
        }
    }

    private fun formationExtraInfo(what: String, details: JSONObject) {
        handler.onSubTaskExtraInfo(
            JSONObject.of(
                "taskchain", "Copilot",
                "taskid", 0,
                "subtask", "BattleFormationTask",
                "what", what,
                "details", details,
            )
        )
    }

    @Test
    fun matchedGroups_areListedOnePerLine() {
        stubFormationPrecheck()
        formationExtraInfo(
            "BattleFormationOperboxMatched",
            JSONObject.of(
                "matched_groups", JSONArray.of(
                    JSONObject.of("group_name", "近卫", "oper_name", "棘刺"),
                    JSONObject.of("group_name", "阿米娅", "oper_name", "阿米娅"),
                )
            ),
        )
        verify { logger.append("预匹配：\n近卫 => 棘刺\n阿米娅 => 阿米娅", LogLevel.INFO) }
    }

    @Test
    fun singleUnmatchedGroup_suggestsSupportUnit() {
        stubFormationPrecheck()
        formationExtraInfo(
            "BattleFormationOperbox1Unmatched",
            JSONObject.of("group_name", "术师", "may_borrow_oper", "艾雅法拉"),
        )
        verify { logger.append("术师 借 艾雅法拉", LogLevel.WARNING) }
    }

    // ==================== 临期药日志 ====================

    /** 按 taskid 取节点，库存保持也算 */
    @Test
    fun expiringMedicineLog_usesTheRunningNodesDays() {
        resources.stubMaaFormat("maa_expiring_medicine_used_days", 1, "临期药天数=")
        val tracker = mockk<TaskChainStatusTracker> {
            every { getNodeId(7) } returns "fight"
            every { getNodeId(8) } returns "depot"
            every { getNodeId(9) } returns null
        }
        val chainState = mockk<TaskChainState>(relaxed = true) {
            every { chain } returns MutableStateFlow(
                listOf(
                    TaskChainNode(
                        id = "fight",
                        name = "Fight",
                        config = FightConfig(useExpiringMedicine = true, medicineExpireDays = 5),
                    ),
                    TaskChainNode(id = "depot", name = "Depot", config = DepotMaintainConfig(useExpiringMedicine = true)),
                )
            )
        }
        val handler = subTaskHandler(context, logger, statusTracker = tracker, chainState = chainState)
        fun useMedicine(taskId: Int) = handler.onSubTaskExtraInfo(
            JSONObject.of(
                "taskchain", "Fight", "taskid", taskId, "what", "UseMedicine",
                "details", JSONObject.of("count", 1, "is_expiring", true),
            )
        )

        useMedicine(7)
        useMedicine(8)
        useMedicine(9)

        verifyOrder {
            logger.append(match { it.startsWith("临期药天数=5 ") }, LogLevel.INFO)
            logger.append(match { it.startsWith("临期药天数=${DepotMaintainConfig.EXPIRING_MEDICINE_DAYS} ") }, LogLevel.INFO)
            logger.append(match { it.startsWith("ExpiringMedicineUsed ") }, LogLevel.INFO)
        }
    }

    private companion object {
        const val STAGE_LOCKED = "代理被锁"
        const val ANNIHILATION_LOCKED = "剿灭被锁"
    }
}
