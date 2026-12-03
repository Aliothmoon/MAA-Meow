package com.aliothmoon.maameow.telemetry

import com.aliothmoon.maameow.domain.models.WorkerExit
import io.sentry.SentryEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class TelemetryCoreExitTest {

    private fun tags(exit: WorkerExit): Pair<String?, String?> {
        val event = SentryEvent()
        TelemetryCoreExit.applyTo(event, exit)
        return event.getTag(TelemetryCoreExit.REASON_TAG) to event.getTag(TelemetryCoreExit.STATUS_TAG)
    }

    @Test
    fun `区分信号、退出码与看门狗强杀`() {
        assertEquals("signaled" to "SIGSEGV", tags(WorkerExit(signaled = true, value = 11, reason = 0)))
        assertEquals("exit" to "1", tags(WorkerExit(signaled = false, value = 1, reason = 0)))
        assertEquals("crash_hang" to "SIGKILL", tags(WorkerExit(signaled = true, value = 9, reason = WorkerExit.REASON_CRASH_HANG)))
        assertEquals("hang" to "SIGKILL", tags(WorkerExit(signaled = true, value = 9, reason = WorkerExit.REASON_HANG)))
        assertEquals("signaled" to "sig_33", tags(WorkerExit(signaled = true, value = 33, reason = 0)))
    }

    @Test
    fun `本地运行日志的说法`() {
        assertEquals("terminated by signal 6 (SIGABRT)", WorkerExit(true, 6, 0).describe())
        assertEquals("exit code 1 (uncaught exception)", WorkerExit(false, 1, 0).describe())
        assertEquals("killed: heartbeat timeout", WorkerExit(true, 9, WorkerExit.REASON_HANG).describe())
    }
}
