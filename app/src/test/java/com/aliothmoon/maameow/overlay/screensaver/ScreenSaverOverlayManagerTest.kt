package com.aliothmoon.maameow.overlay.screensaver

import android.view.WindowManager
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScreenSaverOverlayManagerTest {

    private class FakeView(
        val id: Int,
        var attached: Boolean = true,
    )

    private class FakeWindowHost : ScreenSaverWindowHost<FakeView> {
        val events = mutableListOf<String>()
        val mainQueue = ArrayDeque<() -> Unit>()
        val detachListeners = mutableMapOf<FakeView, MutableList<() -> Unit>>()

        var nextViewId = 1
        var nextAttached = true
        var nowMs = 1_000L
        var showingSnapshot: (() -> Boolean)? = null

        var lastOnUnlock: (() -> Unit)? = null
        var lastOnBrightnessChange: ((Float) -> Unit)? = null

        var addViewError: Exception? = null
        var resetParamsError: Exception? = null
        var removeViewError: Exception? = null

        var removeViewCount = 0
        var brightnessUpdates = mutableListOf<Pair<Int, Float>>()

        override fun createView(
            onUnlock: () -> Unit,
            onBrightnessChange: (Float) -> Unit,
        ): FakeView {
            lastOnUnlock = onUnlock
            lastOnBrightnessChange = onBrightnessChange
            return FakeView(nextViewId++, attached = nextAttached)
        }

        override fun addView(view: FakeView) {
            events += "addView:${view.id}"
            addViewError?.let { throw it }
        }

        override fun setBrightness(view: FakeView, value: Float) {
            brightnessUpdates += view.id to value
            events += "setBrightness:${view.id}:$value"
        }

        override fun resetWindowParams(view: FakeView) {
            events += "resetWindowParams:${view.id}:showing=${showingSnapshot?.invoke()}"
            resetParamsError?.let { throw it }
        }

        override fun removeView(view: FakeView) {
            removeViewCount++
            events += "removeView:${view.id}:showing=${showingSnapshot?.invoke()}"
            removeViewError?.let { throw it }
        }

        override fun isAttachedToWindow(view: FakeView): Boolean = view.attached

        override fun doOnWindowDetached(view: FakeView, action: () -> Unit): () -> Unit {
            val list = detachListeners.getOrPut(view) { mutableListOf() }
            list += action
            return { list.remove(action) }
        }

        override fun postOnMainQueue(action: () -> Unit): Boolean {
            mainQueue.addLast(action)
            return true
        }

        override fun onShown() {
            events += "onShown"
        }

        override fun onHidden() {
            events += "onHidden:showing=${showingSnapshot?.invoke()}"
        }

        override fun elapsedRealtime(): Long = nowMs

        fun fireWindowDetached(view: FakeView) {
            view.attached = false
            val listeners = detachListeners.remove(view).orEmpty().toList()
            listeners.forEach { it() }
        }

        fun drainMainQueue() {
            while (mainQueue.isNotEmpty()) {
                mainQueue.removeFirst().invoke()
            }
        }
    }

    @Test
    fun resetScreenSaverWindowParams_clearsBrightnessOverrideAndKeepScreenOn() {
        val params = mockk<WindowManager.LayoutParams>(relaxed = true)
        @Suppress("DEPRECATION")
        val keptFlags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
        params.flags = keptFlags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        params.screenBrightness = DIM_BRIGHTNESS

        resetScreenSaverWindowParams(params)

        assertEquals(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE, params.screenBrightness)
        assertEquals(0, params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        assertEquals(keptFlags, params.flags)
    }

    @Test
    fun hide_attachedView_resetsParamsRemovesBeforeShowingFalseAndSuspendsUntilPostAfterDetach() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = FakeWindowHost()
        val coordinator = ScreenSaverOverlayCoordinator(host, mainDispatcher = dispatcher)
        host.showingSnapshot = { coordinator.showing.value }

        assertTrue(coordinator.show())
        assertTrue(coordinator.isShowing())
        assertTrue(host.detachListeners.isEmpty())

        var hideFinished = false
        val hideJob = launch {
            coordinator.hide()
            hideFinished = true
        }
        runCurrent()

        assertFalse(coordinator.isShowing())
        assertEquals(
            listOf(
                "addView:1",
                "onShown",
                "onHidden:showing=true",
                "resetWindowParams:1:showing=true",
                "removeView:1:showing=true",
            ),
            host.events,
        )
        assertFalse(hideFinished)

        val trackedView = host.detachListeners.keys.single()
        host.nowMs += 12L
        host.fireWindowDetached(trackedView)
        runCurrent()
        assertFalse(hideFinished)
        assertEquals(1, host.mainQueue.size)

        host.drainMainQueue()
        runCurrent()
        assertTrue(hideFinished)
        assertTrue(hideJob.isCompleted)
    }

    @Test
    fun hide_notYetAttachedView_completesAfterMainQueueDrainWithoutWaitingForTimeout() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = FakeWindowHost().apply { nextAttached = false }
        val coordinator = ScreenSaverOverlayCoordinator(host, mainDispatcher = dispatcher)

        assertTrue(coordinator.show())

        var hideFinished = false
        val hideJob = launch {
            coordinator.hide()
            hideFinished = true
        }
        runCurrent()

        assertFalse(coordinator.isShowing())
        assertTrue(host.detachListeners.isEmpty())
        assertEquals(1, host.mainQueue.size)
        assertFalse(hideFinished)

        host.drainMainQueue()
        runCurrent()
        assertTrue(hideFinished)
        assertTrue(hideJob.isCompleted)
    }

    @Test
    fun hide_waitsForPendingDetachInitiatedByManualUnlock() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = FakeWindowHost()
        val coordinator = ScreenSaverOverlayCoordinator(host, mainDispatcher = dispatcher)

        assertTrue(coordinator.show())
        host.lastOnUnlock!!.invoke()
        assertFalse(coordinator.isShowing())
        assertEquals(1, host.removeViewCount)

        var hideFinished = false
        val hideJob = launch {
            coordinator.hide()
            hideFinished = true
        }
        runCurrent()
        assertEquals(1, host.removeViewCount)
        assertFalse(hideFinished)

        host.fireWindowDetached(host.detachListeners.keys.single())
        host.drainMainQueue()
        runCurrent()
        assertTrue(hideFinished)
        assertTrue(hideJob.isCompleted)
    }

    @Test
    fun hide_concurrentCalls_bothAwaitSameDetach() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = FakeWindowHost()
        val coordinator = ScreenSaverOverlayCoordinator(host, mainDispatcher = dispatcher)

        assertTrue(coordinator.show())

        var firstDone = false
        var secondDone = false
        val j1 = launch {
            coordinator.hide()
            firstDone = true
        }
        val j2 = launch {
            coordinator.hide()
            secondDone = true
        }
        runCurrent()

        assertEquals(1, host.removeViewCount)
        assertFalse(firstDone)
        assertFalse(secondDone)

        host.fireWindowDetached(host.detachListeners.keys.single())
        host.drainMainQueue()
        runCurrent()

        assertTrue(firstDone)
        assertTrue(secondDone)
        assertTrue(j1.isCompleted && j2.isCompleted)
    }

    @Test
    fun hide_detachNeverFires_timesOutAndClearsPendingDetach() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = FakeWindowHost()
        val coordinator = ScreenSaverOverlayCoordinator(
            host = host,
            mainDispatcher = dispatcher,
            detachTimeoutMs = 500L,
        )

        assertTrue(coordinator.show())

        var hideFinished = false
        val hideJob = launch {
            coordinator.hide()
            hideFinished = true
        }
        runCurrent()
        assertFalse(hideFinished)

        advanceTimeBy(499L)
        runCurrent()
        assertFalse(hideFinished)

        advanceTimeBy(1L)
        advanceUntilIdle()
        assertTrue(hideFinished)
        assertTrue(hideJob.isCompleted)

        var secondHideFinished = false
        launch {
            coordinator.hide()
            secondHideFinished = true
        }
        runCurrent()
        assertTrue(secondHideFinished)
    }

    @Test
    fun hide_resetParamsThrows_stillRemovesViewAndCompletes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = FakeWindowHost().apply {
            resetParamsError = IllegalArgumentException("updateViewLayout failed")
        }
        val coordinator = ScreenSaverOverlayCoordinator(host, mainDispatcher = dispatcher)

        assertTrue(coordinator.show())

        var hideFinished = false
        launch {
            coordinator.hide()
            hideFinished = true
        }
        runCurrent()

        assertEquals(1, host.removeViewCount)
        assertFalse(coordinator.isShowing())
        assertFalse(hideFinished)

        host.fireWindowDetached(host.detachListeners.keys.single())
        host.drainMainQueue()
        runCurrent()
        assertTrue(hideFinished)
    }

    @Test
    fun hide_removeViewThrows_unregistersListenerSetsShowingFalseAndCompletesImmediately() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = FakeWindowHost().apply {
            removeViewError = IllegalArgumentException("not attached")
        }
        val coordinator = ScreenSaverOverlayCoordinator(host, mainDispatcher = dispatcher)

        assertTrue(coordinator.show())

        var hideFinished = false
        launch {
            coordinator.hide()
            hideFinished = true
        }
        runCurrent()

        assertFalse(coordinator.isShowing())
        assertTrue(hideFinished)
        assertTrue(host.detachListeners.values.all { it.isEmpty() })
    }

    @Test
    fun brightnessCallbackAfterHideStarts_isIgnored() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = FakeWindowHost()
        val coordinator = ScreenSaverOverlayCoordinator(host, mainDispatcher = dispatcher)

        assertTrue(coordinator.show())
        val onBrightness = host.lastOnBrightnessChange!!
        onBrightness(0.15f)
        assertEquals(listOf(1 to 0.15f), host.brightnessUpdates)

        coordinator.hideInternal()
        onBrightness(DIM_BRIGHTNESS)
        assertEquals(listOf(1 to 0.15f), host.brightnessUpdates)
    }

    @Test
    fun reShowWhileOldViewDetaching_oldDetachDoesNotAffectNewView() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = FakeWindowHost()
        val coordinator = ScreenSaverOverlayCoordinator(host, mainDispatcher = dispatcher)

        assertTrue(coordinator.show())
        coordinator.hideInternal()
        val oldView = host.detachListeners.keys.single()
        assertFalse(coordinator.isShowing())

        assertTrue(coordinator.show())
        assertTrue(coordinator.isShowing())

        host.fireWindowDetached(oldView)
        host.drainMainQueue()
        assertTrue(coordinator.isShowing())

        var newHideFinished = false
        launch {
            coordinator.hide()
            newHideFinished = true
        }
        runCurrent()
        assertFalse(newHideFinished)

        val newView = host.detachListeners.keys.single()
        assertEquals(2, newView.id)
        host.fireWindowDetached(newView)
        host.drainMainQueue()
        runCurrent()
        assertTrue(newHideFinished)
    }

    @Test
    fun show_addViewThrows_doesNotCallRemoveViewAndReturnsFalse() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val host = FakeWindowHost().apply {
            addViewError = SecurityException("no overlay permission")
        }
        val coordinator = ScreenSaverOverlayCoordinator(host, mainDispatcher = dispatcher)

        assertFalse(coordinator.show())
        assertFalse(coordinator.isShowing())
        assertEquals(0, host.removeViewCount)
    }
}
