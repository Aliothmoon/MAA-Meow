package com.aliothmoon.maameow.remote.worker

import com.aliothmoon.maameow.maa.AsstMsg
import com.aliothmoon.maameow.remote.CoreEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreEventLogTest {

    @Test
    fun `seq is monotonic and since returns newer events`() {
        val log = CoreEventLog()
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
        val log = CoreEventLog()
        log.append(AsstMsg.SubTaskStart.value, "a")
        log.append(AsstMsg.AllTasksCompleted.value, "done")
        log.append(CoreEvent.WORKER_EXITED, "exit")
        repeat(CoreEventLog.CAPACITY + 10) { log.append(AsstMsg.SubTaskStart.value, "x$it") }
        val kept = log.since(0)
        assertEquals(CoreEventLog.CAPACITY, kept.size)
        assertEquals(listOf(2L, 3L), kept.take(2).map { it.seq })
        assertEquals("x${CoreEventLog.CAPACITY + 9}", kept.last().json)
    }

    @Test
    fun `sticky records are capped so ordinary callbacks still fit after many runs`() {
        val log = CoreEventLog()
        repeat(CoreEventLog.CAPACITY * 2) { log.append(AsstMsg.AllTasksCompleted.value, "done$it") }
        repeat(10) { log.append(AsstMsg.SubTaskStart.value, "x$it") }
        val kept = log.since(0)
        assertEquals(CoreEventLog.MAX_STICKY, kept.count { it.msg == AsstMsg.AllTasksCompleted.value })
        assertEquals((0 until 10).map { "x$it" }, kept.filter { it.msg == AsstMsg.SubTaskStart.value }.map { it.json })
        assertEquals("done${CoreEventLog.CAPACITY * 2 - 1}", kept.last { it.msg == AsstMsg.AllTasksCompleted.value }.json)
    }

    @Test
    fun `oversized callback keeps short fields and fits a binder reply`() {
        val log = CoreEventLog()
        val details = "y".repeat(CoreEventLog.MAX_JSON_CHARS)
        val event = log.append(AsstMsg.SubTaskExtraInfo.value, """{"taskchain":"Fight","what":"X","details":{"a":"$details"}}""")
        assertTrue(event.json.length < 4096)
        assertTrue(event.json, event.json.contains(""""taskchain":"Fight"""") && event.json.contains(""""truncated""""))
        assertTrue(!event.json.contains("details"))
    }

    @Test
    fun `since pages large backlogs and always returns at least one event`() {
        val log = CoreEventLog()
        val big = "x".repeat((CoreEventLog.PAGE_BYTES / 2 / 3).toInt())
        repeat(10) { log.append(AsstMsg.SubTaskExtraInfo.value, big) }
        log.append(AsstMsg.SubTaskExtraInfo.value, "y".repeat(CoreEventLog.PAGE_BYTES.toInt()))

        val pages = generateSequence(log.since(0)) { prev -> log.since(prev.last().seq).takeIf { it.isNotEmpty() } }.toList()

        assertTrue(pages.all { it.size in 1..3 })
        assertEquals((1L..11L).toList(), pages.flatten().map { it.seq })
        assertEquals(1, pages.last().size)
    }

    @Test
    fun `terminal messages are recognised`() {
        assertTrue(CoreEventLog.isTerminal(AsstMsg.TaskChainStopped.value))
        assertTrue(CoreEventLog.isTerminal(AsstMsg.InitFailed.value))
        assertTrue(!CoreEventLog.isTerminal(AsstMsg.SubTaskStart.value))
    }
}
