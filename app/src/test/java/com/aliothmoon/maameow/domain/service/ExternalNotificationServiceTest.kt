package com.aliothmoon.maameow.domain.service

import com.aliothmoon.maameow.data.model.LogItem
import com.aliothmoon.maameow.data.model.LogKind
import com.aliothmoon.maameow.data.notification.NotificationSettingsManager
import com.aliothmoon.maameow.data.notification.provider.NotificationProvider
import com.aliothmoon.maameow.data.notification.provider.NotificationSendResult
import com.aliothmoon.maameow.domain.models.NotificationImage
import com.aliothmoon.maameow.domain.models.NotificationKind
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureTimeMillis

class ExternalNotificationServiceTest {

    private val gate = CompletableDeferred<Unit>()
    private val sent = AtomicInteger(0)

    private val provider = object : NotificationProvider {
        override val id = "slow"

        override suspend fun send(title: String, content: String): NotificationSendResult {
            gate.await()
            if (content == SLOW) delay(300)
            sent.incrementAndGet()
            return NotificationSendResult.Success
        }
    }

    private fun service(): ExternalNotificationService {
        val settings = mockk<NotificationSettingsManager> {
            every { enabledProviderIds } returns MutableStateFlow(listOf("slow"))
            every { includeLogDetails } returns MutableStateFlow(false)
        }
        return ExternalNotificationService(settings, mockk(relaxed = true), listOf(provider))
    }

    /** imageChannelEnabled 的 stateIn 常驻，不能算成在途发送 */
    @Test
    fun awaitPendingSends_idle_returnsImmediately() = runBlocking<Unit> {
        val svc = service()
        val elapsed = measureTimeMillis { svc.awaitPendingSends(5_000) }
        assertTrue("waited ${elapsed}ms", elapsed < 1_000)
    }

    @Test
    fun awaitPendingSends_waitsForInFlightSend() = runBlocking<Unit> {
        val svc = service()
        svc.sendWithLogs("t", "c", kind = null)
        launch {
            delay(200)
            gate.complete(Unit)
        }
        svc.awaitPendingSends(5_000)
        assertEquals(1, sent.get())
    }

    /** 等的过程中排上队的也要等，不能只等调用那一刻的快照 */
    @Test
    fun awaitPendingSends_alsoWaitsForSendsQueuedMeanwhile() = runBlocking<Unit> {
        val svc = service()
        svc.send("t", "c", kind = null)
        launch {
            delay(100)
            svc.send("t", SLOW, kind = null)
            delay(100)
            gate.complete(Unit)
        }
        svc.awaitPendingSends(5_000)
        assertEquals(2, sent.get())
    }

    @Test
    fun awaitPendingSends_givesUpAfterTimeout() = runBlocking<Unit> {
        val svc = service()
        svc.send("t", "c", kind = null)
        svc.awaitPendingSends(200)
        assertEquals(0, sent.get())
        gate.complete(Unit)
    }

    /** 完结摘要已是正文，附带日志里不能再出现一次 */
    @Test
    fun sendWithLogs_skipsSummaryLogs() = runBlocking<Unit> {
        val attached = CompletableDeferred<List<LogItem>>()
        val capturing = object : NotificationProvider {
            override val id = "cap"
            override suspend fun send(title: String, content: String) = NotificationSendResult.Success
            override suspend fun send(
                title: String, body: String, logs: List<LogItem>, kind: NotificationKind?, image: NotificationImage?,
            ): NotificationSendResult {
                attached.complete(logs)
                return NotificationSendResult.Success
            }
        }
        val settings = mockk<NotificationSettingsManager> {
            every { enabledProviderIds } returns MutableStateFlow(listOf("cap"))
            every { includeLogDetails } returns MutableStateFlow(true)
        }
        val logger = mockk<MaaSessionLogger> {
            every { logs } returns MutableStateFlow(
                listOf(LogItem(content = "理智作战完成"), LogItem(content = "全部任务完成", kind = LogKind.SUMMARY))
            )
        }
        ExternalNotificationService(settings, logger, listOf(capturing))
            .sendWithLogs("t", "全部任务完成", NotificationKind.TASK_COMPLETE)

        assertEquals(listOf("理智作战完成"), attached.await().map { it.content })
    }

    private companion object {
        const val SLOW = "slow"
    }
}
