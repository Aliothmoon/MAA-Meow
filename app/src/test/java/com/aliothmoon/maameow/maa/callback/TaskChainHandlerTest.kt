package com.aliothmoon.maameow.maa.callback

import android.content.Context
import android.content.res.Resources
import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.LogItem
import com.aliothmoon.maameow.data.model.LogKind
import com.aliothmoon.maameow.data.model.LogLevel
import com.aliothmoon.maameow.domain.models.StaleSkippedPlan
import com.aliothmoon.maameow.domain.service.FightDropsRefresher
import com.aliothmoon.maameow.domain.service.MaaNotificationCenter
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import com.aliothmoon.maameow.maa.task.TaskSlot
import com.aliothmoon.maameow.utils.i18n.UiText
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class TaskChainHandlerTest {

    private val resources: Resources = mockk()
    private val context: Context = mockk {
        every { resources } returns this@TaskChainHandlerTest.resources
        every { packageName } returns TEST_PKG
        every { getString(R.string.runlog_depot_plan_stale_skipped, *anyVararg()) } answers {
            secondArg<Array<Any>>().joinToString("|")
        }
    }
    private val sessionLogger: MaaSessionLogger = mockk(relaxed = true)
    private val notificationCenter: MaaNotificationCenter = mockk(relaxed = true)
    private val statusTracker = TaskChainStatusTracker()
    private val subTaskHandler: SubTaskHandler = mockk(relaxed = true) {
        every { lastSanitySnapshot } returns null
    }
    private val dropsRefresher: FightDropsRefresher = mockk(relaxed = true) {
        every { onTaskStarted(any()) } returns FightDropsRefresher.RefreshOutcome.Skipped
        every { reviewSkippedPlans() } returns listOf(StaleSkippedPlan("材料补货", 2, "源岩", 30, 40))
    }

    private val handler = TaskChainHandler(
        applicationContext = context,
        sessionLogger = sessionLogger,
        statusTracker = statusTracker,
        notificationCenter = notificationCenter,
        subTaskHandler = subTaskHandler,
        taskChainState = mockk(relaxed = true),
        achievementRepository = mockk(relaxed = true),
        achievementReporter = mockk(relaxed = true),
        dropsRefresher = dropsRefresher,
    )

    @Before
    fun setUp() {
        MaaStringRes.clearCacheForTest()
        every { resources.getIdentifier(any(), "string", TEST_PKG) } returns 0
    }

    @After
    fun tearDown() = MaaStringRes.clearCacheForTest()

    private fun verifyLogged(content: String, level: LogLevel, kind: LogKind) = verify {
        sessionLogger.append(match<LogItem> { it.content == content && it.level == level && it.kind == kind })
    }

    // ==================== 全部完成 ====================

    /** 上游 v6.19.0-beta.1：出错任务名并入完成标题，不再另起错误清单 */
    private fun stubCompletion() {
        every { resources.getIdentifier("maa_all_tasks_complete", "string", TEST_PKG) } returns 1
        every { resources.getIdentifier("maa_task_completed_with_errors", "string", TEST_PKG) } returns 2
        every { resources.getIdentifier("maa_task_error_summary_title", "string", TEST_PKG) } returns 3
        every { resources.getString(1) } returns "任务已全部完成！"
        every { resources.getString(2, *anyVararg()) } answers {
            "任务已结束，以下任务出现错误:\n${secondArg<Array<Any>>()[0]}"
        }
        every { resources.getString(3) } returns "本轮任务出现以下错误："
    }

    private fun failTasks() {
        statusTracker.register(7, "Fight", TaskSlot("n1"), UiText.Dynamic("理智作战"))
        statusTracker.register(8, "Infrast", TaskSlot("n2"), UiText.Dynamic("基建换班"))
        statusTracker.register(9, "Mall", TaskSlot("n3"), UiText.Dynamic("信用收支"))
        statusTracker.updateStatus(7, TaskRunStatus.ERROR)
        statusTracker.updateStatus(8, TaskRunStatus.ERROR)
        statusTracker.updateStatus(9, TaskRunStatus.COMPLETED)
    }

    @Test
    fun errors_goIntoTitle_withoutSeparateSummary() {
        stubCompletion()
        failTasks()

        handler.onAllTasksCompleted()

        val title = "任务已结束，以下任务出现错误:\n理智作战, 基建换班"
        verify(exactly = 1) { sessionLogger.append(any<LogItem>()) }
        verifyLogged(title, LogLevel.ERROR, LogKind.SUMMARY)
        verify { notificationCenter.notifyAllTasksCompleted(title, true, null) }
    }

    @Test
    fun errors_keepSanityReportInSeparateLog() {
        stubCompletion()
        failTasks()
        every { subTaskHandler.lastSanitySnapshot } returns SubTaskHandler.SanitySnapshot(current = 135, max = 135)
        every { resources.getIdentifier("maa_current_sanity", "string", TEST_PKG) } returns 4
        every { resources.getString(4, *anyVararg()) } returns "当前理智: 135/135"

        handler.onAllTasksCompleted()

        val title = "任务已结束，以下任务出现错误:\n理智作战, 基建换班"
        verify(exactly = 2) { sessionLogger.append(any<LogItem>()) }
        verifyLogged(title, LogLevel.ERROR, LogKind.SUMMARY)
        verifyLogged("当前理智: 135/135", LogLevel.MESSAGE, LogKind.SUMMARY)
        verify { notificationCenter.notifyAllTasksCompleted("$title\n当前理智: 135/135", true, null) }
    }

    @Test
    fun manualStop_keepsPlainTitle_andListsErrorsSeparately() {
        stubCompletion()
        failTasks()

        handler.onAllTasksCompleted(asStopped = true)

        verifyLogged("任务已全部完成！", LogLevel.INFO, LogKind.SUMMARY)
        verifyLogged("本轮任务出现以下错误：\n理智作战\n基建换班", LogLevel.ERROR, LogKind.SUMMARY)
        verify(exactly = 0) { notificationCenter.notifyAllTasksCompleted(any(), any(), any()) }
    }

    @Test
    fun noErrors_logsSuccessTitle() {
        stubCompletion()
        statusTracker.register(7, "Fight", TaskSlot("n1"), UiText.Dynamic("理智作战"))
        statusTracker.updateStatus(7, TaskRunStatus.COMPLETED)

        handler.onAllTasksCompleted()

        verify(exactly = 1) { sessionLogger.append(any<LogItem>()) }
        verifyLogged("任务已全部完成！", LogLevel.SUCCESS, LogKind.SUMMARY)
        verify { notificationCenter.notifyAllTasksCompleted("任务已全部完成！", false, null) }
    }

    // ==================== 仓库复查 ====================

    /** 仓库识别完成时复查库存保持预检跳过的计划，其他任务链不触发 */
    @Test
    fun depotCompletion_logsStalePlansAsWarnings() {
        handler.onTaskChainCompleted(JSONObject.of("taskid", 5, "taskchain", "Depot"))

        verify { sessionLogger.append("材料补货|2|源岩|30|40", LogLevel.WARNING) }
    }

    @Test
    fun otherChains_doNotReview() {
        handler.onTaskChainCompleted(JSONObject.of("taskid", 6, "taskchain", "Fight"))

        verify(exactly = 0) { dropsRefresher.reviewSkippedPlans() }
    }

    // ==================== 任务链出错 ====================

    /**
     * TaskChainError 的文案分支：Core 在 details.details.error 里带 TaskExceptionKind，
     * OutOfMemory 走专门提示，其余沿用「任务出错: 」前缀。
     */
    private fun stubError() {
        every { resources.getIdentifier("maa_task_error", "string", TEST_PKG) } returns 1
        every { resources.getIdentifier("maa_out_of_memory_error", "string", TEST_PKG) } returns 2
        every { resources.getString(1) } returns "任务出错: "
        every { resources.getString(2, *anyVararg()) } answers {
            "${secondArg<Array<Any>>()[0]}任务因内存不足停止"
        }
        every { resources.getIdentifier("maa_task_time", "string", TEST_PKG) } returns 3
        every { resources.getString(3, *anyVararg()) } answers { "(${secondArg<Array<Any>>()[0]})" }
    }

    @Test
    fun registeredPlanName_isUsedForStartCompletionAndError() {
        stubError()
        val items = mutableListOf<LogItem>()
        every { sessionLogger.append(capture(items)) } returns Unit
        statusTracker.register(7, "Fight", logName = UiText.Dynamic("材料补货 #3"))
        val details = JSONObject.of("taskchain", "Fight", "taskid", 7)

        handler.onTaskChainStart(details)
        handler.onTaskChainCompleted(details)
        handler.onTaskChainError(details)

        assertEquals(
            listOf("StartTask材料补货 #3", "CompleteTask材料补货 #3(0h 0m 0s)", "任务出错: 材料补货 #3"),
            items.map { it.content },
        )
        assertEquals(listOf(LogKind.TASK_START, LogKind.TASK_DONE, LogKind.TASK_FAILED), items.map { it.kind })
        assertEquals(List(3) { "材料补货 #3" }, items.map { it.task })
    }

    @Test
    fun outOfMemory_usesDedicatedMessage() {
        stubError()
        handler.onTaskChainError(
            JSONObject.of(
                "taskchain", "Infrast",
                "taskid", 7,
                "details", JSONObject.of("error", "OutOfMemory"),
            )
        )

        verifyLogged("Infrast任务因内存不足停止", LogLevel.ERROR, LogKind.TASK_FAILED)
        verify { notificationCenter.notifyTaskError("Infrast") }
    }

    @Test
    fun otherExceptionKinds_keepGenericPrefix() {
        stubError()
        handler.onTaskChainError(
            JSONObject.of(
                "taskchain", "Fight",
                "taskid", 8,
                "details", JSONObject.of("error", "OpenCV"),
            )
        )

        verifyLogged("任务出错: Fight", LogLevel.ERROR, LogKind.TASK_FAILED)
    }

    @Test
    fun plainRecognitionError_hasNoErrorField() {
        stubError()
        handler.onTaskChainError(JSONObject.of("taskchain", "Recruit", "taskid", 9))

        verifyLogged("任务出错: Recruit", LogLevel.ERROR, LogKind.TASK_FAILED)
    }

    // ==================== 任务用时 ====================

    /** 上游 #18433：任务链完成日志带用时 */
    private fun stubTaskTime() {
        every { resources.getIdentifier("maa_complete_task", "string", TEST_PKG) } returns 1
        every { resources.getString(1) } returns "完成任务: "
        every { resources.getIdentifier("maa_task_time", "string", TEST_PKG) } returns 2
        every { resources.getString(2, *anyVararg()) } answers { "\n(用时 ${secondArg<Array<Any>>()[0]})" }
    }

    private fun chain(taskId: Int) = JSONObject.of("taskid", taskId, "taskchain", "Award")

    @Test
    fun completedChain_appendsElapsedTime() {
        stubTaskTime()
        handler.onTaskChainStart(chain(3))
        handler.onTaskChainCompleted(chain(3))

        verifyLogged("完成任务: Award\n(用时 0h 0m 0s)", LogLevel.SUCCESS, LogKind.TASK_DONE)
    }

    @Test
    fun completedWithoutStart_hasNoTime() {
        stubTaskTime()
        handler.onTaskChainCompleted(chain(4))

        verifyLogged("完成任务: Award", LogLevel.SUCCESS, LogKind.TASK_DONE)
    }

    @Test
    fun durationFormat_keepsHoursPastADay() {
        assertEquals("0h 3m 25s", formatTaskDuration(TimeUnit.SECONDS.toNanos(205)))
        assertEquals("26h 0m 1s", formatTaskDuration(TimeUnit.SECONDS.toNanos(26 * 3600 + 1)))
        assertEquals("0h 0m 0s", formatTaskDuration(-1))
    }
}
