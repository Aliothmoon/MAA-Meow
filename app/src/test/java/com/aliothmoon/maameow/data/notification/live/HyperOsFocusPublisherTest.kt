package com.aliothmoon.maameow.data.notification.live

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import com.aliothmoon.maameow.domain.notification.LiveCategory
import com.aliothmoon.maameow.domain.notification.LiveNotifyIds
import com.aliothmoon.maameow.domain.notification.LiveSession
import io.mockk.clearStaticMockk
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class HyperOsFocusPublisherTest {

    private lateinit var notificationManager: NotificationManager
    private lateinit var xmsfGate: XmsfNetworkGate
    private lateinit var factory: LiveNotificationFactory
    private lateinit var publisher: HyperOsFocusPublisher

    @Before
    fun setUp() {
        notificationManager = mockk(relaxed = true)
        xmsfGate = mockk(relaxed = true)
        factory = mockk {
            every {
                build(
                    session = any(),
                    requestPromoted = any(),
                    extras = any(),
                    hyperIsland = any(),
                )
            } returns mockk<Notification>(relaxed = true)
        }
        val appContext = mockk<Context>(relaxed = true) {
            every { getSystemService(Context.NOTIFICATION_SERVICE) } returns notificationManager
        }
        every { appContext.applicationContext } returns appContext

        val compat = mockk<NotificationManagerCompat> {
            every { areNotificationsEnabled() } returns true
        }
        clearStaticMockk(NotificationManagerCompat::class)
        every { NotificationManagerCompat.from(any()) } returns compat

        publisher = HyperOsFocusPublisher(
            context = appContext,
            factory = factory,
            sequenceStore = mockk(relaxed = true),
            xmsfGate = xmsfGate,
            promotedDetector = mockk(relaxed = true),
            style = mockk(relaxed = true),
            trackerIcons = mockk(relaxed = true),
        )
    }

    private fun progressSession(text: String) = LiveSession(
        sessionId = LiveNotifyIds.PROGRESS_SESSION,
        category = LiveCategory.PROGRESS,
        title = "自动战斗",
        text = text,
        capsuleText = "1/1",
        progressCurrent = 1000,
        progressMax = 1000,
        progressLabel = "1/1",
        ongoing = true,
        firstFloat = false,
    )

    private fun resultSession() = LiveSession(
        sessionId = LiveNotifyIds.RESULT_SESSION,
        category = LiveCategory.RESULT,
        title = "任务完成",
        text = "全部完成",
        capsuleText = "完成",
        ongoing = false,
        firstFloat = true,
        timeoutSec = 15,
    )

    @Test
    fun flushProgressWaitsForInFlightNotifyAndDropsQueuedStalePublish() {
        val enteredNotify = CountDownLatch(1)
        val allowNotifyFinish = CountDownLatch(1)
        val flushedLatch = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val notifyCount = AtomicInteger(0)
        val stopForegroundCalled = AtomicBoolean(false)

        every { notificationManager.notify(LiveNotifyIds.PROGRESS, any()) } answers {
            if (notifyCount.incrementAndGet() == 1) {
                events.add("notify_enter")
                enteredNotify.countDown()
                assertTrue(allowNotifyFinish.await(5, TimeUnit.SECONDS))
                events.add("notify_exit")
            } else {
                events.add("notify_stale")
            }
        }

        publisher.publish(progressSession("in-flight"))
        assertTrue(enteredNotify.await(5, TimeUnit.SECONDS))

        // 第二条进度在 cancel 前入队，应在 cancel 递代后被拦截
        publisher.publish(progressSession("queued-stale"))
        publisher.cancel(LiveNotifyIds.PROGRESS_SESSION)
        publisher.flushProgress {
            stopForegroundCalled.set(true)
            events.add("stop_foreground")
            flushedLatch.countDown()
        }

        assertFalse("在途 notify 返回前不能提前 stopForeground", stopForegroundCalled.get())

        allowNotifyFinish.countDown()
        assertTrue(flushedLatch.await(5, TimeUnit.SECONDS))

        assertTrue(stopForegroundCalled.get())
        assertEquals(1, notifyCount.get())
        assertEquals(listOf("notify_enter", "notify_exit", "stop_foreground"), events)
        // 同步 cancel + 队尾补偿 cancel
        verify(exactly = 2) { notificationManager.cancel(LiveNotifyIds.PROGRESS) }
    }

    @Test
    fun cancelDuringInFlightAcquireStillReleasesXmsfGate() {
        val enteredAcquire = CountDownLatch(1)
        val allowAcquireFinish = CountDownLatch(1)
        val prepareDone = CountDownLatch(1)

        every { xmsfGate.acquire() } answers {
            enteredAcquire.countDown()
            assertTrue(allowAcquireFinish.await(5, TimeUnit.SECONDS))
        }
        every { xmsfGate.release() } just runs

        val worker = Thread {
            publisher.prepareProgress()
            prepareDone.countDown()
        }
        worker.start()

        assertTrue(enteredAcquire.await(5, TimeUnit.SECONDS))
        publisher.cancel(LiveNotifyIds.PROGRESS_SESSION)
        // acquire 尚未返回前不能提前 release（避免 XmsfNetworkGate holds<=0 扑空）
        verify(exactly = 0) { xmsfGate.release() }

        allowAcquireFinish.countDown()
        assertTrue(prepareDone.await(5, TimeUnit.SECONDS))

        verify(exactly = 1) { xmsfGate.acquire() }
        verify(exactly = 1) { xmsfGate.release() }
    }

    @Test
    fun queuedPublishAfterCancelDoesNotReacquireXmsfGate() {
        val enteredNotify = CountDownLatch(1)
        val allowNotifyFinish = CountDownLatch(1)
        val flushedLatch = CountDownLatch(1)

        every { notificationManager.notify(LiveNotifyIds.PROGRESS, any()) } answers {
            enteredNotify.countDown()
            assertTrue(allowNotifyFinish.await(5, TimeUnit.SECONDS))
        }

        publisher.publish(progressSession("first"))
        assertTrue(enteredNotify.await(5, TimeUnit.SECONDS))

        publisher.publish(progressSession("second-should-skip"))
        publisher.cancel(LiveNotifyIds.PROGRESS_SESSION)
        allowNotifyFinish.countDown()

        publisher.flushProgress { flushedLatch.countDown() }
        assertTrue(flushedLatch.await(5, TimeUnit.SECONDS))

        verify(exactly = 1) { xmsfGate.acquire() }
        verify(exactly = 1) { xmsfGate.release() }
        verify(exactly = 1) { notificationManager.notify(LiveNotifyIds.PROGRESS, any()) }
    }

    @Test
    fun flushProgressNotBlockedBySlowResultPulse() {
        val enteredPulse = CountDownLatch(1)
        val releasePulse = CountDownLatch(1)
        val flushedLatch = CountDownLatch(1)

        every { xmsfGate.pulse(any()) } answers {
            enteredPulse.countDown()
            releasePulse.await(5, TimeUnit.SECONDS)
            firstArg<() -> Unit>().invoke()
        }

        publisher.publish(resultSession())
        assertTrue(enteredPulse.await(5, TimeUnit.SECONDS))

        publisher.flushProgress { flushedLatch.countDown() }
        try {
            assertTrue(
                "进度排空屏障不应被结果通知的 xmsf pulse 阻塞",
                flushedLatch.await(1, TimeUnit.SECONDS),
            )
        } finally {
            releasePulse.countDown()
        }
    }

    @Test
    fun publishForegroundInvalidatesPendingTailCancelOfPreviousRun() {
        val enteredNotify = CountDownLatch(1)
        val allowNotifyFinish = CountDownLatch(1)
        val flushedLatch = CountDownLatch(1)
        val notifyCalls = AtomicInteger(0)

        every { notificationManager.notify(LiveNotifyIds.PROGRESS, any()) } answers {
            if (notifyCalls.incrementAndGet() == 1) {
                enteredNotify.countDown()
                assertTrue(allowNotifyFinish.await(5, TimeUnit.SECONDS))
            }
        }

        // 旧轮在途 notify 期间撤销并挂上队尾补偿 cancel
        publisher.publish(progressSession("old-run"))
        assertTrue(enteredNotify.await(5, TimeUnit.SECONDS))
        publisher.cancel(LiveNotifyIds.PROGRESS_SESSION)

        // 新轮同步首发，递代令旧轮队尾 cancel 失效
        publisher.publishForeground(progressSession("new-run"))
        allowNotifyFinish.countDown()

        publisher.flushProgress { flushedLatch.countDown() }
        assertTrue(flushedLatch.await(5, TimeUnit.SECONDS))

        // 只应有 cancel 时的同步取消，队尾补偿取消被新轮代数拦截
        verify(exactly = 1) { notificationManager.cancel(LiveNotifyIds.PROGRESS) }
        verify(exactly = 2) { notificationManager.notify(LiveNotifyIds.PROGRESS, any()) }
    }

    companion object {
        // 静态 mock 每个用例重挂一次要 0.2 秒左右，整类只挂一次
        @JvmStatic
        @BeforeClass
        fun mockStatics() = mockkStatic(NotificationManagerCompat::class)

        @JvmStatic
        @AfterClass
        fun unmockStatics() = unmockkStatic(NotificationManagerCompat::class)
    }
}
