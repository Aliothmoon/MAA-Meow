package com.aliothmoon.maameow.domain.notification

import android.app.Notification
import android.os.Handler
import android.os.Looper
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import io.mockk.clearConstructorMockk
import io.mockk.clearStaticMockk
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.AfterClass
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class LiveSessionCoordinatorTest {

    @Before
    fun setUp() {
        clearStaticMockk(Looper::class)
        clearConstructorMockk(Handler::class)
        every { Looper.getMainLooper() } returns mockk(relaxed = true)
        every { anyConstructed<Handler>().postDelayed(any(), any()) } returns true
        every { anyConstructed<Handler>().removeCallbacks(any<Runnable>()) } just runs
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun mockStatics() {
            mockkStatic(Looper::class)
            mockkConstructor(Handler::class)
        }

        @JvmStatic
        @AfterClass
        fun unmockStatics() {
            unmockkConstructor(Handler::class)
            unmockkStatic(Looper::class)
        }
    }

    private fun progress(text: String = "run") = LiveSession(
        sessionId = LiveNotifyIds.PROGRESS_SESSION,
        category = LiveCategory.PROGRESS,
        title = "t",
        text = text,
        capsuleText = "cap",
        ongoing = true,
        firstFloat = true,
    )

    private fun coordinatorWith(publisher: LiveUpdatePublisher): LiveSessionCoordinator {
        val settings = mockk<AppSettingsManager>(relaxed = true) {
            every { eventNotificationLevel } returns MutableStateFlow(
                AppSettingsManager.EventNotificationLevel.DEFAULT
            )
        }
        return LiveSessionCoordinator(publisher, settings)
    }

    @Test
    fun progressCannotReviveAfterCancelInSameRun() {
        val publisher = mockk<LiveUpdatePublisher>(relaxed = true) {
            every { publishForeground(any()) } returns mockk<Notification>(relaxed = true)
        }
        val coordinator = coordinatorWith(publisher)

        val token = coordinator.beginRun()
        assertNotNull(coordinator.postProgressForeground(token, progress("init")))
        coordinator.cancelProgress(token)

        coordinator.publishProgress(token, progress("late-update"))
        coordinator.republishProgress(token)
        assertNull(coordinator.postProgressForeground(token, progress("late-fgs")))

        verify(exactly = 0) { publisher.publish(any()) }
        verify(exactly = 1) { publisher.publishForeground(any()) }
    }

    @Test
    fun nextRunAllowsProgressAgainAndFlushDelegatesToPublisher() {
        var flushed = false
        val publisher = mockk<LiveUpdatePublisher>(relaxed = true) {
            every { flushProgress(any()) } answers {
                firstArg<() -> Unit>().invoke()
            }
        }
        val coordinator = coordinatorWith(publisher)

        val first = coordinator.beginRun()
        coordinator.cancelProgress(first)
        coordinator.flushProgress { flushed = true }
        assertTrue(flushed)

        val second = coordinator.beginRun()
        coordinator.publishProgress(second, progress("second-run"))
        verify(exactly = 1) { publisher.publish(match { it.text == "second-run" }) }
    }

    @Test
    fun fallbackPlainBuildDelegatesToBuildPlain() {
        val plainNotification = mockk<Notification>(relaxed = true)
        val publisher = mockk<LiveUpdatePublisher>(relaxed = true) {
            every { buildPlain(any()) } returns plainNotification
        }
        val coordinator = coordinatorWith(publisher)

        assertSame(plainNotification, coordinator.fallbackPlainBuild(progress("reclaim")))
        verify(exactly = 1) { publisher.buildPlain(any()) }
    }
}
