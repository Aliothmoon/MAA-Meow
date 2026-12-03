package com.aliothmoon.maameow.remote.worker

import com.aliothmoon.maameow.maa.AsstMsg
import com.aliothmoon.maameow.remote.CoreEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreEventLogTest {

    @Test
    fun `seq is monotonic and since returns newer events`() {
        val log = CoreEventLog(capacity = 8)
        repeat(5) { log.append(AsstMsg.SubTaskStart.value, "{}") }
        assertEquals(5L, log.lastSeq())
        assertEquals(listOf(4L, 5L), log.since(3).map { it.seq })
        assertTrue(log.since(5).isEmpty())
    }

    @Test
    fun `seq keeps counting across worker exits`() {
        val log = CoreEventLog()
        log.append(AsstMsg.SubTaskStart.value, "{}")
        log.append(CoreEvent.WORKER_EXITED, """{"pid":1}""")
        val next = log.append(AsstMsg.SubTaskStart.value, "{}")
        assertEquals(3L, next.seq)
    }

    @Test
    fun `overflow drops ordinary callbacks before terminal and exit records`() {
        val log = CoreEventLog(capacity = 4)
        log.append(AsstMsg.SubTaskStart.value, "a")
        log.append(AsstMsg.AllTasksCompleted.value, "done")
        log.append(CoreEvent.WORKER_EXITED, "exit")
        repeat(10) { log.append(AsstMsg.SubTaskStart.value, "x$it") }
        val kept = log.since(0)
        assertEquals(4, kept.size)
        assertEquals(listOf(2L, 3L), kept.take(2).map { it.seq })
        assertEquals(listOf("x8", "x9"), kept.drop(2).map { it.json })
    }

    @Test
    fun `terminal messages are recognised`() {
        assertTrue(CoreEventLog.isTerminal(AsstMsg.TaskChainStopped.value))
        assertTrue(CoreEventLog.isTerminal(AsstMsg.InitFailed.value))
        assertTrue(!CoreEventLog.isTerminal(AsstMsg.SubTaskStart.value))
    }
}
