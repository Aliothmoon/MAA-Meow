package com.aliothmoon.maameow.data.notification.provider

import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.LogItem
import com.aliothmoon.maameow.data.notification.NotificationSettings
import com.aliothmoon.maameow.domain.models.NotificationImage
import com.aliothmoon.maameow.domain.models.NotificationKind
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WxPusherProviderTest {
    private fun provider(token: String = " SPT_example ", reply: (Request) -> Response): WxPusherProvider {
        val client = OkHttpClient.Builder().addInterceptor { reply(it.request()) }.build()
        val manager = settingsManagerOf(NotificationSettings(wxPusherSpt = token))
        return WxPusherProvider(client, manager) { "resource-$it" }
    }

    @Test
    fun invalidTokensNeverMakeARequest() = runBlocking {
        for (token in listOf("", "  ", "AT_example", "SPT_", "SPT_a,SPT_b")) {
            val sender = provider(token) { error("Unexpected request") }
            assertTrue(sender.send("title", "body") is NotificationSendResult.Failed)
        }
    }

    @Test
    fun sendsOnlyFixedStatusAndPersonalToken() = runBlocking {
        val cases = mapOf(
            NotificationKind.TASK_COMPLETE to R.string.notification_event_all_tasks_completed,
            NotificationKind.TASK_COMPLETE_WITH_ERRORS to R.string.notification_event_all_tasks_completed_with_errors,
            NotificationKind.TASK_ERROR to R.string.notification_event_task_error,
            NotificationKind.HANDOVER_REQUIRED to R.string.notification_wxpusher_handover,
            null to R.string.notification_wxpusher_other,
        )
        for ((kind, status) in cases) {
            var captured: Request? = null
            val sender = provider {
                captured = it
                buildResponse(body = """{"code":1000,"success":true,"data":[{"code":1000,"success":true}]}""")
            }
            assertFalse(sender.supportsImage)
            val result = sender.send(
                "device", "details", listOf(LogItem(content = "private")), kind, NotificationImage(byteArrayOf(1)),
            )
            assertEquals(NotificationSendResult.Success, result)
            val request = checkNotNull(captured)
            assertEquals("https://wxpusher.zjiecode.com/api/send/message/simple-push", request.url.toString())
            assertEquals("POST", request.method)
            val buffer = Buffer()
            val body = checkNotNull(request.body)
            assertTrue(body.isOneShot())
            body.writeTo(buffer)
            assertEquals(
                buildJsonObject {
                    put("spt", "SPT_example")
                    put("contentType", 1)
                    put("content", "MAA Meow · resource-$status")
                },
                Json.parseToJsonElement(buffer.readUtf8()),
            )
        }
    }

    @Test
    fun serializesOverlappingRequests() = runBlocking {
        val firstEntered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val count = AtomicInteger()
        val sender = provider {
            if (count.incrementAndGet() == 1) {
                firstEntered.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) throw IOException("timeout")
            }
            buildResponse(body = """{"code":1000,"data":[{"code":1000}]}""")
        }
        val first = async(start = CoroutineStart.UNDISPATCHED) { sender.send("a", "") }
        try {
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            val second = async(start = CoroutineStart.UNDISPATCHED) { sender.send("b", "") }
            assertEquals(1, count.get())
            release.countDown()
            assertEquals(NotificationSendResult.Success, first.await())
            assertEquals(NotificationSendResult.Success, second.await())
            assertEquals(2, count.get())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun acceptsCodesWithoutOptionalFlags() = runBlocking {
        val sender = provider { buildResponse(body = """{"code":1000,"data":[{"code":1000}]}""") }
        assertEquals(NotificationSendResult.Success, sender.send("title", "body"))
    }

    @Test
    fun requiresBothRequestAndRecipientAcceptance() = runBlocking {
        for (body in listOf(
            "invalid",
            """{"code":1001,"data":[{"code":1000}]}""",
            """{"code":1000,"success":false,"data":[{"code":1000}]}""",
            """{"code":1000,"data":[]}""",
            """{"code":1000,"data":[null]}""",
            """{"code":1000,"data":[{"code":1001}]}""",
            """{"code":1000,"data":[{"code":1000,"success":false}]}""",
            """{"code":1000,"data":[{"code":1000},{"code":1000}]}""",
        )) {
            val sender = provider { buildResponse(body = body) }
            assertTrue(sender.send("title", "body") is NotificationSendResult.Failed)
        }
    }

    @Test
    fun retriesConnectionFailuresBeforeTheBodyStarts() = runBlocking {
        for (failure in listOf(UnknownHostException(), NoRouteToHostException(), ConnectException())) {
            val attempts = AtomicInteger()
            val sender = provider {
                if (attempts.incrementAndGet() == 1) throw failure
                buildResponse(body = """{"code":1000,"data":[{"code":1000}]}""")
            }
            assertEquals(NotificationSendResult.Success, sender.send("title", "body"))
            assertEquals(2, attempts.get())
        }
    }

    @Test
    fun stopsAfterOneAdditionalCall() = runBlocking {
        val attempts = AtomicInteger()
        val sender = provider {
            attempts.incrementAndGet()
            throw ConnectException()
        }
        assertTrue(sender.send("title", "body") is NotificationSendResult.Transient)
        assertEquals(2, attempts.get())
    }

    @Test
    fun neverReplaysAfterBodyWriteOrAmbiguousFailure() = runBlocking {
        for (writeBody in listOf(true, false)) {
            val attempts = AtomicInteger()
            val sender = provider { request ->
                attempts.incrementAndGet()
                if (writeBody) {
                    checkNotNull(request.body).writeTo(Buffer())
                    throw ConnectException()
                }
                throw IOException("unknown delivery state")
            }
            assertTrue(sender.send("title", "body") is NotificationSendResult.Transient)
            assertEquals(1, attempts.get())
        }
    }

    @Test
    fun distinguishesHttpAndNetworkErrors() = runBlocking {
        val sender = provider { buildResponse(503, """{"code":1000,"data":[{"code":1000}]}""") }
        assertTrue(sender.send("title", "body") is NotificationSendResult.Failed)
        val offline = provider { throw IOException("offline") }
        assertTrue(offline.send("title", "body") is NotificationSendResult.Transient)
    }
}
