package com.aliothmoon.maameow.maa

import com.aliothmoon.maameow.third.wrappers.InputManager

data class TouchDiagnostics(
    val recovered: Boolean = false,
    val recoveryKind: String? = null,
    val lastFailureReason: String? = null,
)

internal data class InjectResult(
    val ok: Boolean,
    val failureReason: String? = null,
    val elapsedMs: Long = 0L,
)

internal interface TouchTransport {
    fun injectMotion(
        displayId: Int,
        downTimeMs: Long,
        eventTimeMs: Long,
        actionMasked: Int,
        changingIndex: Int,
        pointers: List<TouchPointerSequence.Pointer>,
        flags: Int,
        waitForFinish: Boolean,
    ): InjectResult

    fun queryStuckPointers(displayId: Int): List<Int>
    fun uptimeMillis(): Long
    fun logWarn(message: String)
    fun logInfo(message: String)
}

/** 按屏维护触控槽位；兼容 Android 14+ InputVerifier（FLAG_CANCELED、卡死指针自愈与失败清理） */
internal class TouchInjectionSession(
    private val transport: TouchTransport,
) {
    private class DisplayState(
        var slots: List<TouchPointerSequence.Pointer> = emptyList(),
        var gestureDownTimeMs: Long = 0L,
    )

    private class MutableDiagnostics {
        var recovered: Boolean = false
        var recoveryKind: String? = null
        var lastFailureReason: String? = null

        fun snapshot(): TouchDiagnostics = TouchDiagnostics(
            recovered = recovered,
            recoveryKind = recoveryKind,
            lastFailureReason = lastFailureReason,
        )
    }

    private val displayStates = HashMap<Int, DisplayState>()
    private val diagnosticsByDisplay = HashMap<Int, MutableDiagnostics>()
    private val lastDumpsysMsByDisplay = HashMap<Int, Long>()
    private val lastLogMsByKey = HashMap<String, Long>()

    @Synchronized
    fun resetDiagnostics(displayId: Int) {
        diagnosticsByDisplay.remove(displayId)
    }

    @Synchronized
    fun consumeDiagnostics(displayId: Int): TouchDiagnostics =
        diagnosticsByDisplay.remove(displayId)?.snapshot() ?: TouchDiagnostics()

    @Synchronized
    fun apply(
        kind: TouchPointerSequence.Kind,
        x: Int,
        y: Int,
        contact: Int,
        displayId: Int,
    ): Boolean {
        val currentSlots = displayStates[displayId]?.slots ?: emptyList()
        val step = TouchPointerSequence.plan(kind, currentSlots, contact, x.toFloat(), y.toFloat())
        return injectStep(step, displayId)
    }

    @Synchronized
    fun cancel(displayId: Int) {
        cancelGesture(displayId)
    }

    internal fun activeDisplayCountForTest(): Int = displayStates.size

    private fun injectStep(step: TouchPointerSequence.Step, displayId: Int): Boolean {
        if (!step.ok) return false
        if (step.cancelFirst) {
            cancelGesture(displayId)
        }

        val state = displayStates[displayId]
        val oldSlots = state?.slots ?: emptyList()
        val now = transport.uptimeMillis()
        val downTimeMs = if (oldSlots.isEmpty()) now else state!!.gestureDownTimeMs

        val masked = step.actionMasked
        val index = step.changingIndex
        val pointers = step.pointers
        val isDown = masked == TouchPointerSequence.ACTION_DOWN ||
            masked == TouchPointerSequence.ACTION_POINTER_DOWN
        val nextSlots = when (masked) {
            TouchPointerSequence.ACTION_UP -> emptyList()
            TouchPointerSequence.ACTION_POINTER_UP -> without(pointers, index)
            else -> pointers
        }

        // DOWN/POINTER_DOWN 用 WAIT_FOR_FINISH 确认送达；MOVE/UP 用 ASYNC 防派发丢弃反致槽位失步
        val first = transport.injectMotion(
            displayId = displayId,
            downTimeMs = downTimeMs,
            eventTimeMs = now,
            actionMasked = masked,
            changingIndex = index,
            pointers = pointers,
            flags = 0,
            waitForFinish = isDown,
        )
        if (first.ok) {
            setSlots(displayId, nextSlots, downTimeMs)
            return true
        }

        val failureReason = first.failureReason
        recordFailure(displayId, failureReason)

        if (failureReason != InputManager.FAILURE_RETURNED_FALSE) {
            logWarnRateLimited(
                displayId,
                "FAIL_NON_DISPATCH",
                "display=$displayId action=${actionName(masked)} failed reason=${failureReason ?: "unknown"}",
            )
            return false
        }

        return when (masked) {
            TouchPointerSequence.ACTION_DOWN ->
                recoverAndRetryDown(displayId, pointers, nextSlots, first.elapsedMs)

            TouchPointerSequence.ACTION_POINTER_DOWN ->
                recoverFailedPointerDown(displayId, pointers, oldSlots, downTimeMs)

            TouchPointerSequence.ACTION_UP, TouchPointerSequence.ACTION_POINTER_UP -> {
                val cancelRes = sendCancel(displayId, pointers, downTimeMs)
                displayStates.remove(displayId)
                logWarnRateLimited(
                    displayId,
                    "UP_DESYNC",
                    "display=$displayId action=${actionName(masked)} returned_false (async verifier desync), " +
                        "cleanupCancelOk=${cancelRes.ok}",
                )
                false
            }

            else -> {
                logWarnRateLimited(
                    displayId,
                    "MOVE_REJECT",
                    "display=$displayId action=${actionName(masked)} returned_false (async verifier desync)",
                )
                false
            }
        }
    }

    private fun recoverAndRetryDown(
        displayId: Int,
        pointers: List<TouchPointerSequence.Pointer>,
        nextSlots: List<TouchPointerSequence.Pointer>,
        firstElapsedMs: Long,
    ): Boolean {
        val now = transport.uptimeMillis()
        val fastCancel = sendCancel(displayId, pointers, now)
        if (fastCancel.ok) {
            if (firstElapsedMs >= RETRY_MAX_ELAPSED_MS) {
                logWarnRateLimited(
                    displayId,
                    "DOWN_TIMEOUT_CLEAN",
                    "display=$displayId action=DOWN timedOutOrSlow(${firstElapsedMs}ms), cleaned verifier via cancel",
                )
                return false
            }
            return retryDownAfterCancel(displayId, pointers, nextSlots, recoveryKind = "cancel_single")
        }

        if (fastCancel.failureReason != InputManager.FAILURE_RETURNED_FALSE) {
            logWarnRateLimited(
                displayId,
                "DOWN_CANCEL_ERR",
                "display=$displayId action=DOWN returned_false, cancel failed reason=${fastCancel.failureReason}",
            )
            return false
        }

        val stuckIds = queryStuckPointersRateLimited(displayId)
        val requestedId = pointers.first().contact
        if (stuckIds.isEmpty() || (stuckIds.size == 1 && stuckIds[0] == requestedId)) {
            logWarnRateLimited(
                displayId,
                "DOWN_NO_STUCK",
                "display=$displayId action=DOWN returned_false, fastCancel=false, stuckPointers=${stuckIds.size}",
            )
            return false
        }

        val stuckPointers = stuckIds.map { TouchPointerSequence.Pointer(it, 0f, 0f) }
        val dumpsysCancel = sendCancel(displayId, stuckPointers, transport.uptimeMillis())
        if (!dumpsysCancel.ok) {
            logWarnRateLimited(
                displayId,
                "DOWN_DUMPSYS_CANCEL_FAIL",
                "display=$displayId action=DOWN dumpsys stuck=${stuckIds} cancel failed reason=${dumpsysCancel.failureReason}",
            )
            return false
        }

        if (firstElapsedMs >= RETRY_MAX_ELAPSED_MS) {
            logWarnRateLimited(
                displayId,
                "DOWN_DUMPSYS_CLEAN_ONLY",
                "display=$displayId action=DOWN slow(${firstElapsedMs}ms), cleared stuck=$stuckIds without retry",
            )
            return false
        }

        return retryDownAfterCancel(
            displayId = displayId,
            pointers = pointers,
            nextSlots = nextSlots,
            recoveryKind = "cancel_dumpsys",
            stuckDetail = "stuck=$stuckIds",
        )
    }

    private fun retryDownAfterCancel(
        displayId: Int,
        pointers: List<TouchPointerSequence.Pointer>,
        nextSlots: List<TouchPointerSequence.Pointer>,
        recoveryKind: String,
        stuckDetail: String? = null,
    ): Boolean {
        val retryTime = transport.uptimeMillis()
        val retry = transport.injectMotion(
            displayId = displayId,
            downTimeMs = retryTime,
            eventTimeMs = retryTime,
            actionMasked = TouchPointerSequence.ACTION_DOWN,
            changingIndex = 0,
            pointers = pointers,
            flags = 0,
            waitForFinish = true,
        )
        if (retry.ok) {
            setSlots(displayId, nextSlots, retryTime)
            recordRecovery(displayId, recoveryKind)
            val extra = if (stuckDetail != null) " ($stuckDetail)" else ""
            logInfoRateLimited(
                displayId,
                "RECOVERED_$recoveryKind",
                "display=$displayId action=DOWN recovered via $recoveryKind$extra",
            )
            return true
        }

        recordFailure(displayId, retry.failureReason)
        // 重试仍失败时补发 CANCEL，避免 verifier 残留卡死指针
        val cleanupOk = if (retry.failureReason == InputManager.FAILURE_RETURNED_FALSE) {
            sendCancel(displayId, pointers, retryTime).ok
        } else {
            false
        }
        val extra = if (stuckDetail != null) " $stuckDetail" else ""
        logWarnRateLimited(
            displayId,
            "DOWN_RETRY_FAIL",
            "display=$displayId action=DOWN retry failed after $recoveryKind$extra " +
                "reason=${retry.failureReason ?: "unknown"} cleanupCancelOk=$cleanupOk",
        )
        return false
    }

    private fun recoverFailedPointerDown(
        displayId: Int,
        pointers: List<TouchPointerSequence.Pointer>,
        oldSlots: List<TouchPointerSequence.Pointer>,
        downTimeMs: Long,
    ): Boolean {
        val cancelNew = sendCancel(displayId, pointers, downTimeMs)
        var cancelOldOk = false
        var cancelDumpsysOk = false
        if (!cancelNew.ok && cancelNew.failureReason == InputManager.FAILURE_RETURNED_FALSE) {
            if (oldSlots.isNotEmpty()) {
                cancelOldOk = sendCancel(displayId, oldSlots, downTimeMs).ok
            }
            if (!cancelOldOk) {
                val stuckIds = queryStuckPointersRateLimited(displayId)
                if (stuckIds.isNotEmpty()) {
                    val stuckPointers = stuckIds.map { TouchPointerSequence.Pointer(it, 0f, 0f) }
                    cancelDumpsysOk = sendCancel(displayId, stuckPointers, downTimeMs).ok
                }
            }
        }
        displayStates.remove(displayId)
        logWarnRateLimited(
            displayId,
            "POINTER_DOWN_FAIL",
            "display=$displayId action=POINTER_DOWN returned_false, reconciled " +
                "cancelNewOk=${cancelNew.ok} cancelOldOk=$cancelOldOk cancelDumpsysOk=$cancelDumpsysOk",
        )
        return false
    }

    private fun cancelGesture(displayId: Int) {
        val state = displayStates.remove(displayId) ?: return
        if (state.slots.isEmpty()) return
        val res = sendCancel(displayId, state.slots, state.gestureDownTimeMs)
        if (!res.ok) {
            logWarnRateLimited(
                displayId,
                "CANCEL_FAIL",
                "display=$displayId action=CANCEL failed reason=${res.failureReason ?: "unknown"}",
            )
        }
    }

    private fun sendCancel(
        displayId: Int,
        pointers: List<TouchPointerSequence.Pointer>,
        downTimeMs: Long,
    ): InjectResult {
        val now = transport.uptimeMillis()
        val effectiveDownTime = if (downTimeMs > 0L) downTimeMs else now
        return transport.injectMotion(
            displayId = displayId,
            downTimeMs = effectiveDownTime,
            eventTimeMs = now,
            actionMasked = TouchPointerSequence.ACTION_CANCEL,
            changingIndex = 0,
            pointers = pointers,
            flags = FLAG_CANCELED,
            waitForFinish = false,
        )
    }

    private fun queryStuckPointersRateLimited(displayId: Int): List<Int> {
        val now = transport.uptimeMillis()
        val last = lastDumpsysMsByDisplay[displayId]
        if (last != null && now - last < DUMPSYS_COOLDOWN_MS) {
            return emptyList()
        }
        lastDumpsysMsByDisplay[displayId] = now
        return transport.queryStuckPointers(displayId)
    }

    private fun setSlots(
        displayId: Int,
        nextSlots: List<TouchPointerSequence.Pointer>,
        downTimeMs: Long,
    ) {
        if (nextSlots.isEmpty()) {
            displayStates.remove(displayId)
            return
        }
        val state = displayStates.getOrPut(displayId) { DisplayState() }
        state.slots = nextSlots
        state.gestureDownTimeMs = downTimeMs
    }

    private fun recordFailure(displayId: Int, reason: String?) {
        if (reason.isNullOrBlank()) return
        diagnosticsByDisplay.getOrPut(displayId) { MutableDiagnostics() }.lastFailureReason = reason
    }

    private fun recordRecovery(displayId: Int, kind: String) {
        val diag = diagnosticsByDisplay.getOrPut(displayId) { MutableDiagnostics() }
        diag.recovered = true
        diag.recoveryKind = kind
    }

    private fun logWarnRateLimited(displayId: Int, category: String, message: String) {
        if (shouldLog(displayId, "W:$category")) {
            transport.logWarn(message)
        }
    }

    private fun logInfoRateLimited(displayId: Int, category: String, message: String) {
        if (shouldLog(displayId, "I:$category")) {
            transport.logInfo(message)
        }
    }

    private fun shouldLog(displayId: Int, category: String): Boolean {
        val now = transport.uptimeMillis()
        val key = "$displayId:$category"
        val last = lastLogMsByKey[key]
        if (last != null && now - last < LOG_COOLDOWN_MS) {
            return false
        }
        lastLogMsByKey[key] = now
        return true
    }

    private fun without(
        pointers: List<TouchPointerSequence.Pointer>,
        index: Int,
    ): List<TouchPointerSequence.Pointer> =
        ArrayList<TouchPointerSequence.Pointer>(pointers.size - 1).apply {
            for (i in pointers.indices) {
                if (i != index) add(pointers[i])
            }
        }

    private fun actionName(masked: Int): String = when (masked) {
        TouchPointerSequence.ACTION_DOWN -> "DOWN"
        TouchPointerSequence.ACTION_UP -> "UP"
        TouchPointerSequence.ACTION_MOVE -> "MOVE"
        TouchPointerSequence.ACTION_CANCEL -> "CANCEL"
        TouchPointerSequence.ACTION_POINTER_DOWN -> "POINTER_DOWN"
        TouchPointerSequence.ACTION_POINTER_UP -> "POINTER_UP"
        else -> "ACTION_$masked"
    }

    companion object {
        const val FLAG_CANCELED = 0x20 // MotionEvent.FLAG_CANCELED (API 33+)
        const val RETRY_MAX_ELAPSED_MS = 2_000L
        const val DUMPSYS_COOLDOWN_MS = 2_000L
        const val LOG_COOLDOWN_MS = 3_000L // 节流防多步失败刷日志泄露解锁步数
    }
}
