package com.aliothmoon.maameow.domain.service

import android.content.Context
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.notification.NotificationSettingsManager
import com.aliothmoon.maameow.domain.models.NotificationKind
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test

/** 运行中的外推对齐 WPF：标题随出错切换，事件带会话日志 */
class MaaNotificationCenterExternalTest {

    private val context = mockk<Context> {
        every { applicationContext } returns this
        every { getString(R.string.notification_event_all_tasks_completed) } returns "done"
        every { getString(R.string.notification_event_all_tasks_completed_with_errors) } returns "done-with-errors"
        every { getString(R.string.notification_event_task_error) } returns "error"
        every { getString(R.string.notification_external_task_error_text, *anyVararg()) } returns "Fight failed"
    }
    private val external = mockk<ExternalNotificationService>(relaxed = true)
    private val settings = mockk<NotificationSettingsManager> {
        every { sendOnComplete } returns MutableStateFlow(true)
        every { sendOnError } returns MutableStateFlow(true)
    }
    private val center = MaaNotificationCenter(
        context = context,
        eventNotifier = mockk(relaxed = true),
        externalService = external,
        settings = settings,
        liveCoordinator = mockk(relaxed = true),
        frameSnapshotter = mockk(relaxed = true),
    )

    @Test
    fun completedWithErrors_titleMatchesErrorChip() {
        center.notifyAllTasksCompleted("summary", hasErrors = true, screenshot = null)
        verify { external.sendWithLogs("done-with-errors", "summary", NotificationKind.TASK_COMPLETE_WITH_ERRORS, null) }
    }

    @Test
    fun taskError_carriesSessionLogs() {
        center.notifyTaskError("Fight")
        verify { external.sendWithLogs("error", "Fight failed", NotificationKind.TASK_ERROR) }
        verify(exactly = 0) { external.send(any(), any(), any()) }
    }

    @Test
    fun handover_isDistinctFromCompletion() {
        center.notifyHandoverRequired("title", "content")
        verify { external.sendWithLogs("title", "content", NotificationKind.HANDOVER_REQUIRED) }
    }

    @Test
    fun handover_respectsCompletionPreference() {
        every { settings.sendOnComplete } returns MutableStateFlow(false)
        center.notifyHandoverRequired("title", "content")
        verify(exactly = 0) { external.sendWithLogs(any(), any(), any(), any()) }
        verify(exactly = 0) { external.send(any(), any(), any()) }
    }
}
