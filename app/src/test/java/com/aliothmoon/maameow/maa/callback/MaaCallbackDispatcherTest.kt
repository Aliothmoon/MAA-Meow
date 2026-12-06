package com.aliothmoon.maameow.maa.callback

import com.aliothmoon.maameow.domain.models.NotificationImage
import com.aliothmoon.maameow.domain.service.MaaNotificationCenter
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.maa.AsstMsg
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.Assert.assertEquals
import org.junit.Test

class MaaCallbackDispatcherTest {

    private val stateHolder: MaaExecutionStateHolder = mockk(relaxed = true)
    private val taskChainHandler: TaskChainHandler = mockk(relaxed = true)
    private val subTaskHandler: SubTaskHandler = mockk(relaxed = true)
    private val notificationCenter: MaaNotificationCenter = mockk(relaxed = true)
    private val errors = SetParamsErrorSignal()
    private val screenshot = NotificationImage(byteArrayOf(1, 2, 3))

    private val dispatcher = MaaCallbackDispatcher(
        applicationContext = mockk(relaxed = true),
        sessionLogger = mockk(relaxed = true),
        stateHolder = stateHolder,
        connectionInfoHandler = mockk(relaxed = true),
        taskChainHandler = taskChainHandler,
        subTaskHandler = subTaskHandler,
        notificationCenter = notificationCenter,
        gameDataReporter = mockk(relaxed = true),
        telemetry = mockk(relaxed = true),
        setParamsErrors = errors,
    )

    // ==================== 完成截图 ====================

    private fun completeWhile(state: MaaExecutionState, captured: NotificationImage?) {
        every { stateHolder.currentRunState() } returns state
        every { notificationCenter.captureCompletionScreenshot() } returns captured
        dispatcher.onEvent(AsstMsg.AllTasksCompleted.value, "{}")
    }

    @Test
    fun capturesBeforeReportingIdle() {
        completeWhile(MaaExecutionState.RUNNING, screenshot)
        // IDLE 会触发关游戏、息屏，截图必须在它之前
        verifyOrder {
            notificationCenter.captureCompletionScreenshot()
            stateHolder.reportRunState(MaaExecutionState.IDLE)
            taskChainHandler.onAllTasksCompleted(asStopped = false, screenshot = screenshot)
        }
    }

    @Test
    fun captureFailureStillCompletesWithTextOnly() {
        completeWhile(MaaExecutionState.RUNNING, captured = null)
        verify { taskChainHandler.onAllTasksCompleted(asStopped = false, screenshot = null) }
    }

    @Test
    fun skipsCaptureWhenStopping() {
        completeWhile(MaaExecutionState.STOPPING, screenshot)
        verify(exactly = 0) { notificationCenter.captureCompletionScreenshot() }
        verify { taskChainHandler.onAllTasksCompleted(asStopped = true, screenshot = null) }
    }

    // ==================== SetParams 预检错误 ====================

    @Test
    fun precheckErrorIsHandledBeforeSignalling() {
        val before = errors.current
        every { subTaskHandler.onSubTaskError(any()) } answers {
            assertEquals(before, errors.current)
        }

        dispatcher.onEvent(
            AsstMsg.SubTaskError.value,
            """{"taskid":0,"subtask":"CopilotTask","what":"CopilotFileReadError"}""",
        )

        assertEquals(before + 1, errors.current)
    }

    @Test
    fun runningTaskErrorsAndMissingTaskIdDoNotSignalPrecheckFailure() {
        val before = errors.current

        for (json in listOf("""{"taskid":1}""", "{}", null)) {
            dispatcher.onEvent(AsstMsg.SubTaskError.value, json)
        }

        assertEquals(before, errors.current)
    }
}
