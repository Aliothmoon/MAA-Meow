package com.aliothmoon.maameow.domain.service

import android.app.Notification
import android.service.notification.StatusBarNotification
import com.aliothmoon.maameow.domain.notification.LiveNotifyIds
import com.aliothmoon.maameow.domain.notification.LiveRunGate
import com.aliothmoon.maameow.maa.callback.TaskRunInfo
import com.aliothmoon.maameow.maa.callback.TaskRunStatus
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskExecutionServiceRestartTest {

    @Test
    fun freshProcessTokenIsSystemRestart() {
        assertTrue(TaskExecutionService.isSystemRestart(LiveRunGate().current()))
    }

    @Test
    fun tokenAfterBeginRunIsNotSystemRestart() {
        val gate = LiveRunGate()
        val runToken = gate.beginRun()
        assertFalse(TaskExecutionService.isSystemRestart(runToken))
        assertFalse(TaskExecutionService.isSystemRestart(gate.current()))
    }

    @Test
    fun allTasksFinishedMatchesOnlyWhenEveryTaskReachedTerminalStatus() {
        assertFalse(TaskExecutionService.isAllTasksFinished(emptyList()))
        assertFalse(
            TaskExecutionService.isAllTasksFinished(
                listOf(
                    TaskRunInfo(1, "Fight", TaskRunStatus.COMPLETED),
                    TaskRunInfo(2, "Recruit", TaskRunStatus.PENDING),
                )
            )
        )
        assertFalse(
            TaskExecutionService.isAllTasksFinished(
                listOf(TaskRunInfo(1, "Fight", TaskRunStatus.IN_PROGRESS))
            )
        )
        assertTrue(
            TaskExecutionService.isAllTasksFinished(
                listOf(TaskRunInfo(1, "Copilot", TaskRunStatus.COMPLETED))
            )
        )
        assertTrue(
            TaskExecutionService.isAllTasksFinished(
                listOf(
                    TaskRunInfo(1, "Fight", TaskRunStatus.COMPLETED),
                    TaskRunInfo(2, "Infrast", TaskRunStatus.ERROR),
                )
            )
        )
    }

    @Test
    fun hasOrphanForegroundNotificationDetectsOnlyProgressIdWithFgsFlag() {
        fun sbn(id: Int, flags: Int): StatusBarNotification {
            val notif = mockk<Notification>(relaxed = true)
            notif.flags = flags
            return mockk {
                every { this@mockk.id } returns id
                every { notification } returns notif
            }
        }

        assertFalse(TaskExecutionService.hasOrphanForegroundNotification(null))
        assertFalse(TaskExecutionService.hasOrphanForegroundNotification(emptyArray()))
        assertFalse(
            TaskExecutionService.hasOrphanForegroundNotification(
                arrayOf(sbn(LiveNotifyIds.RESULT, Notification.FLAG_FOREGROUND_SERVICE))
            )
        )
        assertFalse(
            TaskExecutionService.hasOrphanForegroundNotification(
                arrayOf(sbn(LiveNotifyIds.PROGRESS, Notification.FLAG_ONGOING_EVENT))
            )
        )
        assertTrue(
            TaskExecutionService.hasOrphanForegroundNotification(
                arrayOf(
                    sbn(LiveNotifyIds.RESULT, Notification.FLAG_AUTO_CANCEL),
                    sbn(
                        LiveNotifyIds.PROGRESS,
                        Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE,
                    ),
                )
            )
        )
    }
}
