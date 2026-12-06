package com.aliothmoon.maameow.core

import com.aliothmoon.maameow.remote.CoreEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EventSequencerTest {

    private val delivered = mutableListOf<Long>()
    private val sequencer = EventSequencer(Any()) { delivered += it.seq }

    /** 模拟提权侧事件环：按 seq 存，since 之后每页最多 [pageSize] 条 */
    private class Ring(vararg seqs: Long, val pageSize: Int = Int.MAX_VALUE) {
        val events = seqs.map(::event)
        var calls = 0
        fun fetch(since: Long): List<CoreEvent> {
            calls++
            return events.filter { it.seq > since }.take(pageSize)
        }
    }

    @Test
    fun `contiguous events are delivered without fetching`() {
        val ring = Ring()
        (1L..3L).forEach { sequencer.onEvent(event(it), ring::fetch) }

        assertEquals(listOf(1L, 2L, 3L), delivered)
        assertEquals(0, ring.calls)
    }

    @Test
    fun `a gap is filled before the newer event`() {
        val ring = Ring(1, 2, 3, 4)
        sequencer.onEvent(event(1), ring::fetch)
        sequencer.onEvent(event(4), ring::fetch)

        assertEquals(listOf(1L, 2L, 3L, 4L), delivered)
    }

    @Test
    fun `a gap the ring already dropped is skipped`() {
        val ring = Ring(1, 7, 9, 10)
        sequencer.onEvent(event(1), ring::fetch)
        sequencer.onEvent(event(9), ring::fetch)
        sequencer.onEvent(event(10), ring::fetch)

        assertEquals(listOf(1L, 7L, 9L, 10L), delivered)
    }

    @Test
    fun `an event is held when the gap cannot be fetched, then caught up in order`() {
        sequencer.onEvent(event(1)) { null }
        sequencer.onEvent(event(4)) { null }
        assertEquals(listOf(1L), delivered)
        assertEquals(1L, sequencer.last())

        val ring = Ring(1, 2, 3, 4, 5)
        assertTrue(sequencer.catchUp(Long.MAX_VALUE, ring::fetch))
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), delivered)
    }

    @Test
    fun `catch-up walks every page`() {
        val ring = Ring(1, 2, 3, 4, 5, 6, 7, pageSize = 2)
        assertTrue(sequencer.catchUp(Long.MAX_VALUE, ring::fetch))

        assertEquals((1L..7L).toList(), delivered)
        assertEquals(5, ring.calls)
    }

    @Test
    fun `catch-up stops at before and reports a failed fetch`() {
        val ring = Ring(1, 2, 3, 4, 5, pageSize = 2)
        assertTrue(sequencer.catchUp(4, ring::fetch))
        assertEquals(listOf(1L, 2L, 3L), delivered)

        assertFalse(sequencer.catchUp(Long.MAX_VALUE) { null })
        assertEquals(3L, sequencer.last())
    }

    @Test
    fun `stale and duplicate events are dropped`() {
        val ring = Ring()
        listOf(1L, 2L, 2L, 1L).forEach { sequencer.onEvent(event(it), ring::fetch) }

        assertEquals(listOf(1L, 2L), delivered)
    }

    @Test
    fun `events up to the reset point are not replayed`() {
        sequencer.resetTo(5)
        sequencer.onEvent(event(5)) { null }
        sequencer.onEvent(event(6)) { null }

        assertEquals(listOf(6L), delivered)
    }

    @Test
    fun `a page that does not advance ends the catch-up`() {
        sequencer.resetTo(3)
        var calls = 0
        assertTrue(sequencer.catchUp(Long.MAX_VALUE) { calls++; listOf(event(2), event(3)) })

        assertEquals(1, calls)
        assertTrue(delivered.isEmpty())
    }

    private companion object {
        fun event(seq: Long) = CoreEvent(seq, 20001, "{}")
    }
}
