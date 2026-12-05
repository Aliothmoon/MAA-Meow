package com.aliothmoon.maameow.maa

import com.aliothmoon.maameow.third.wrappers.InputManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchInjectionSessionTest {

    @Test
    fun normalSwipe_setsNoCancelFlagAndLeavesVerifierClean() {
        val fake = FakeInputVerifierTransport()
        val session = TouchInjectionSession(fake)

        assertTrue(session.apply(TouchPointerSequence.Kind.Down, 100, 200, 0, 0))
        assertTrue(session.apply(TouchPointerSequence.Kind.Move, 150, 250, 0, 0))
        assertTrue(session.apply(TouchPointerSequence.Kind.Up, 200, 300, 0, 0))

        assertTrue(fake.verifierPointers(0).isEmpty())
        assertEquals(0, session.activeDisplayCountForTest())
        assertEquals(
            listOf(
                TouchPointerSequence.ACTION_DOWN,
                TouchPointerSequence.ACTION_MOVE,
                TouchPointerSequence.ACTION_UP,
            ),
            fake.events.map { it.actionMasked },
        )
        assertTrue(fake.events[0].waitForFinish)
        assertFalse(fake.events[1].waitForFinish)
        assertFalse(fake.events[2].waitForFinish)
        assertEquals(TouchDiagnostics(), session.consumeDiagnostics(0))
    }

    @Test
    fun cancelGesture_carriesFlagCanceledAndClearsVerifier() {
        val fake = FakeInputVerifierTransport()
        val session = TouchInjectionSession(fake)

        assertTrue(session.apply(TouchPointerSequence.Kind.Down, 100, 200, 0, 0))
        assertEquals(setOf(0), fake.verifierPointers(0))

        session.cancel(0)

        assertTrue(fake.verifierPointers(0).isEmpty())
        assertEquals(0, session.activeDisplayCountForTest())
        val cancelEvent = fake.events.last()
        assertEquals(TouchPointerSequence.ACTION_CANCEL, cancelEvent.actionMasked)
        assertEquals(TouchInjectionSession.FLAG_CANCELED, cancelEvent.flags)
        assertFalse(cancelEvent.waitForFinish)
    }

    @Test
    fun caseA1_preexistingStuckSinglePointer_selfHealsWithoutDumpsys() {
        val fake = FakeInputVerifierTransport()
        fake.poisonVerifier(displayId = 0, 0)
        val session = TouchInjectionSession(fake)
        session.resetDiagnostics(0)

        assertTrue(session.apply(TouchPointerSequence.Kind.Down, 540, 1800, 0, 0))
        assertTrue(session.apply(TouchPointerSequence.Kind.Move, 540, 1200, 0, 0))
        assertTrue(session.apply(TouchPointerSequence.Kind.Up, 540, 900, 0, 0))

        assertEquals(0, fake.dumpsysCalls)
        assertTrue(fake.verifierPointers(0).isEmpty())
        assertEquals(
            listOf(
                TouchPointerSequence.ACTION_DOWN,
                TouchPointerSequence.ACTION_CANCEL,
                TouchPointerSequence.ACTION_DOWN,
                TouchPointerSequence.ACTION_MOVE,
                TouchPointerSequence.ACTION_UP,
            ),
            fake.events.map { it.actionMasked },
        )
        assertEquals(TouchInjectionSession.FLAG_CANCELED, fake.events[1].flags)
        val diag = session.consumeDiagnostics(0)
        assertTrue(diag.recovered)
        assertEquals("cancel_single", diag.recoveryKind)
        assertEquals(InputManager.FAILURE_RETURNED_FALSE, diag.lastFailureReason)
    }

    @Test
    fun caseA2_preexistingMultiPointerStuck_recoversViaDumpsys() {
        val fake = FakeInputVerifierTransport()
        fake.poisonVerifier(displayId = 0, 0, 1)
        val session = TouchInjectionSession(fake)
        session.resetDiagnostics(0)

        assertTrue(session.apply(TouchPointerSequence.Kind.Down, 300, 400, 0, 0))
        assertTrue(session.apply(TouchPointerSequence.Kind.Up, 300, 400, 0, 0))

        assertEquals(1, fake.dumpsysCalls)
        assertTrue(fake.verifierPointers(0).isEmpty())
        assertEquals(
            listOf(
                TouchPointerSequence.ACTION_DOWN,
                TouchPointerSequence.ACTION_CANCEL,
                TouchPointerSequence.ACTION_CANCEL,
                TouchPointerSequence.ACTION_DOWN,
                TouchPointerSequence.ACTION_UP,
            ),
            fake.events.map { it.actionMasked },
        )
        assertEquals(listOf(0, 1), fake.events[2].pointerIds)
        assertEquals(TouchInjectionSession.FLAG_CANCELED, fake.events[2].flags)
        val diag = session.consumeDiagnostics(0)
        assertTrue(diag.recovered)
        assertEquals("cancel_dumpsys", diag.recoveryKind)
    }

    @Test
    fun caseB_persistentDispatchDrop_cleansUpVerifierSoItNeverRemainsPoisoned() {
        val fake = FakeInputVerifierTransport()
        fake.dropDownAtDispatchRemaining = 2
        val session = TouchInjectionSession(fake)
        session.resetDiagnostics(0)

        assertFalse(session.apply(TouchPointerSequence.Kind.Down, 500, 500, 0, 0))
        assertTrue(fake.verifierPointers(0).isEmpty())
        assertEquals(0, session.activeDisplayCountForTest())
        assertEquals(
            listOf(
                TouchPointerSequence.ACTION_DOWN,
                TouchPointerSequence.ACTION_CANCEL,
                TouchPointerSequence.ACTION_DOWN,
                TouchPointerSequence.ACTION_CANCEL,
            ),
            fake.events.map { it.actionMasked },
        )
        session.resetDiagnostics(0)
        assertTrue(session.apply(TouchPointerSequence.Kind.Down, 500, 500, 0, 0))
        assertTrue(session.apply(TouchPointerSequence.Kind.Up, 500, 500, 0, 0))
        val diag = session.consumeDiagnostics(0)
        assertFalse(diag.recovered)
        assertNull(diag.lastFailureReason)
    }

    @Test
    fun caseB_slowTimeoutDown_cleansVerifierWithoutSecondBlockingRetry() {
        val fake = FakeInputVerifierTransport()
        fake.dropDownAtDispatchRemaining = 1
        fake.downElapsedMs = TouchInjectionSession.RETRY_MAX_ELAPSED_MS + 500L
        val session = TouchInjectionSession(fake)

        assertFalse(session.apply(TouchPointerSequence.Kind.Down, 100, 100, 0, 0))
        assertEquals(
            listOf(TouchPointerSequence.ACTION_DOWN, TouchPointerSequence.ACTION_CANCEL),
            fake.events.map { it.actionMasked },
        )
        assertTrue(fake.verifierPointers(0).isEmpty())
    }

    @Test
    fun caseC_rejectedBeforeVerifierWithEmptyVerifier_skipsBlindRetry() {
        val fake = FakeInputVerifierTransport()
        fake.rejectBeforeVerifier = true
        val session = TouchInjectionSession(fake)

        assertFalse(session.apply(TouchPointerSequence.Kind.Down, 100, 100, 0, 0))
        assertEquals(
            listOf(TouchPointerSequence.ACTION_DOWN, TouchPointerSequence.ACTION_CANCEL),
            fake.events.map { it.actionMasked },
        )
        assertEquals(1, fake.dumpsysCalls)
        assertTrue(fake.verifierPointers(0).isEmpty())
    }

    @Test
    fun caseD_securityException_skipsCancelAndDumpsys() {
        val fake = FakeInputVerifierTransport()
        fake.fixedFailureReason = InputManager.FAILURE_SECURITY_INJECT_EVENTS
        val session = TouchInjectionSession(fake)
        session.resetDiagnostics(0)

        assertFalse(session.apply(TouchPointerSequence.Kind.Down, 100, 100, 0, 0))
        assertEquals(listOf(TouchPointerSequence.ACTION_DOWN), fake.events.map { it.actionMasked })
        assertEquals(0, fake.dumpsysCalls)
        assertEquals(
            InputManager.FAILURE_SECURITY_INJECT_EVENTS,
            session.consumeDiagnostics(0).lastFailureReason,
        )
    }

    @Test
    fun pointerDownDispatchDrop_reconcilesVerifierAndClearsSlots() {
        val fake = FakeInputVerifierTransport()
        val session = TouchInjectionSession(fake)

        assertTrue(session.apply(TouchPointerSequence.Kind.Down, 100, 100, 0, 0))
        fake.dropPointerDownAtDispatchRemaining = 1

        assertFalse(session.apply(TouchPointerSequence.Kind.Down, 200, 200, 1, 0))
        assertTrue(fake.verifierPointers(0).isEmpty())
        assertEquals(0, session.activeDisplayCountForTest())
        val last = fake.events.last()
        assertEquals(TouchPointerSequence.ACTION_CANCEL, last.actionMasked)
        assertEquals(listOf(0, 1), last.pointerIds)
        assertEquals(TouchInjectionSession.FLAG_CANCELED, last.flags)
    }

    @Test
    fun perDisplayState_isStrictlyIsolated() {
        val fake = FakeInputVerifierTransport()
        val session = TouchInjectionSession(fake)

        assertTrue(session.apply(TouchPointerSequence.Kind.Down, 100, 100, 0, 5))
        assertTrue(session.apply(TouchPointerSequence.Kind.Down, 200, 200, 0, 0))
        assertEquals(setOf(0), fake.verifierPointers(5))
        assertEquals(setOf(0), fake.verifierPointers(0))
        assertEquals(2, session.activeDisplayCountForTest())
        session.cancel(0)
        assertTrue(fake.verifierPointers(0).isEmpty())
        assertEquals(setOf(0), fake.verifierPointers(5))
        assertTrue(session.apply(TouchPointerSequence.Kind.Up, 100, 100, 0, 5))
        assertTrue(fake.verifierPointers(5).isEmpty())
        assertEquals(0, session.activeDisplayCountForTest())
    }

    @Test
    fun repeatedFailures_coalesceWarnLogsAndNeverLeakCoordinates() {
        val fake = FakeInputVerifierTransport()
        fake.rejectBeforeVerifier = true
        val session = TouchInjectionSession(fake)

        repeat(6) { idx ->
            fake.nowMs += 100L
            assertFalse(session.apply(TouchPointerSequence.Kind.Down, 321 + idx, 987 + idx, 0, 0))
        }
        assertEquals(1, fake.warnLogs.size)
        assertEquals(1, fake.dumpsysCalls)
        for (log in fake.warnLogs + fake.infoLogs) {
            assertFalse("log leaked x coord: $log", log.contains("321"))
            assertFalse("log leaked y coord: $log", log.contains("987"))
        }
    }

    private data class RecordedEvent(
        val displayId: Int,
        val actionMasked: Int,
        val pointerIds: List<Int>,
        val flags: Int,
        val waitForFinish: Boolean,
    )

    private class FakeInputVerifierTransport : TouchTransport {
        val events = mutableListOf<RecordedEvent>()
        val warnLogs = mutableListOf<String>()
        val infoLogs = mutableListOf<String>()
        var nowMs = 1_000L
        var dumpsysCalls = 0
        var dropDownAtDispatchRemaining = 0
        var dropPointerDownAtDispatchRemaining = 0
        var downElapsedMs = 2L
        var rejectBeforeVerifier = false
        var fixedFailureReason: String? = null

        private val verifierByDisplay = HashMap<Int, MutableSet<Int>>()

        fun poisonVerifier(displayId: Int, vararg pointerIds: Int) {
            verifierByDisplay.getOrPut(displayId) { LinkedHashSet() }.addAll(pointerIds.toList())
        }

        fun verifierPointers(displayId: Int): Set<Int> =
            verifierByDisplay[displayId]?.toSet() ?: emptySet()

        override fun injectMotion(
            displayId: Int,
            downTimeMs: Long,
            eventTimeMs: Long,
            actionMasked: Int,
            changingIndex: Int,
            pointers: List<TouchPointerSequence.Pointer>,
            flags: Int,
            waitForFinish: Boolean,
        ): InjectResult {
            val ids = pointers.map { it.contact }
            events += RecordedEvent(displayId, actionMasked, ids, flags, waitForFinish)

            fixedFailureReason?.let {
                return InjectResult(ok = false, failureReason = it, elapsedMs = 1L)
            }
            if (rejectBeforeVerifier && actionMasked == TouchPointerSequence.ACTION_DOWN) {
                return InjectResult(
                    ok = false,
                    failureReason = InputManager.FAILURE_RETURNED_FALSE,
                    elapsedMs = 1L,
                )
            }

            val verifierOk = processVerifier(displayId, actionMasked, changingIndex, ids, flags)
            if (!verifierOk) {
                return InjectResult(
                    ok = false,
                    failureReason = InputManager.FAILURE_RETURNED_FALSE,
                    elapsedMs = 1L,
                )
            }

            if (!waitForFinish) {
                return InjectResult(ok = true, elapsedMs = 1L)
            }

            if (actionMasked == TouchPointerSequence.ACTION_DOWN && dropDownAtDispatchRemaining > 0) {
                dropDownAtDispatchRemaining--
                return InjectResult(
                    ok = false,
                    failureReason = InputManager.FAILURE_RETURNED_FALSE,
                    elapsedMs = downElapsedMs,
                )
            }
            if (actionMasked == TouchPointerSequence.ACTION_POINTER_DOWN && dropPointerDownAtDispatchRemaining > 0) {
                dropPointerDownAtDispatchRemaining--
                return InjectResult(
                    ok = false,
                    failureReason = InputManager.FAILURE_RETURNED_FALSE,
                    elapsedMs = 2L,
                )
            }
            return InjectResult(ok = true, elapsedMs = 2L)
        }

        private fun processVerifier(
            displayId: Int,
            actionMasked: Int,
            changingIndex: Int,
            ids: List<Int>,
            flags: Int,
        ): Boolean {
            val active = verifierByDisplay[displayId]
            return when (actionMasked) {
                TouchPointerSequence.ACTION_DOWN -> {
                    if (ids.size != 1) return false
                    if (active != null && active.isNotEmpty()) return false
                    verifierByDisplay[displayId] = linkedSetOf(ids[0])
                    true
                }

                TouchPointerSequence.ACTION_POINTER_DOWN -> {
                    if (active == null || active.size != ids.size - 1) return false
                    val newId = ids.getOrNull(changingIndex) ?: return false
                    if (newId in active) return false
                    active.add(newId)
                    true
                }

                TouchPointerSequence.ACTION_MOVE -> {
                    active != null && active.size == ids.size && active.containsAll(ids)
                }

                TouchPointerSequence.ACTION_POINTER_UP -> {
                    if (active == null || active.size != ids.size || !active.containsAll(ids)) return false
                    val upId = ids.getOrNull(changingIndex) ?: return false
                    active.remove(upId)
                    true
                }

                TouchPointerSequence.ACTION_UP -> {
                    if (ids.size != 1 || active == null || active.size != 1 || ids[0] !in active) return false
                    verifierByDisplay.remove(displayId)
                    true
                }

                TouchPointerSequence.ACTION_CANCEL -> {
                    if ((flags and TouchInjectionSession.FLAG_CANCELED) == 0) return false
                    if (active == null || active.size != ids.size || !active.containsAll(ids)) return false
                    verifierByDisplay.remove(displayId)
                    true
                }

                else -> true
            }
        }

        override fun queryStuckPointers(displayId: Int): List<Int> {
            dumpsysCalls++
            return verifierPointers(displayId).sorted()
        }

        override fun uptimeMillis(): Long = nowMs

        override fun logWarn(message: String) {
            warnLogs += message
        }

        override fun logInfo(message: String) {
            infoLogs += message
        }
    }
}
