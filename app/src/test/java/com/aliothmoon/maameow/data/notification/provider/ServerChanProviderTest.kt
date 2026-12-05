package com.aliothmoon.maameow.data.notification.provider

import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.api.HttpClientHelper
import com.aliothmoon.maameow.data.notification.NotificationSettings
import com.aliothmoon.maameow.utils.i18n.UiText
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerChanProviderTest {

    private val httpClient = mockk<HttpClientHelper>()
    private val capturedUrl = slot<String>()
    private val capturedParams = slot<Map<String, String>>()

    private fun sendMocked(
        sendKey: String,
        title: String = "MAA Meow",
        content: String = "任务完成",
        responseCode: Int = 200,
        responseBody: String = """{"code":0,"message":"","data":{}}""",
    ): NotificationSendResult {
        coEvery {
            httpClient.postForm(capture(capturedUrl), capture(capturedParams), any())
        } returns buildResponse(code = responseCode, body = responseBody)
        return runBlocking {
            ServerChanProvider(
                httpClient,
                settingsManagerOf(NotificationSettings(serverChanSendKey = sendKey)),
            ).send(title, content)
        }
    }

    @Test
    fun routesMaxSendKeyAndPreservesCase() {
        val key = "scx-12345-AbCdEfGhIjKlMnOpQrStUvWx"
        val result = sendMocked(sendKey = key, title = "完成\n通知", content = "正文内容")

        assertEquals(NotificationSendResult.Success, result)
        assertEquals(
            "https://12345.max.ft07.com/scx-12345-AbCdEfGhIjKlMnOpQrStUvWx.send",
            capturedUrl.captured,
        )
        assertEquals(mapOf("text" to "完成通知", "desp" to "正文内容"), capturedParams.captured)
    }

    @Test
    fun routesMaxSendKeyWithTwentyDigitUid() {
        val key = "scx-12345678901234567890-AbCdEf"
        val result = sendMocked(sendKey = key)

        assertEquals(NotificationSendResult.Success, result)
        assertEquals(
            "https://12345678901234567890.max.ft07.com/scx-12345678901234567890-AbCdEf.send",
            capturedUrl.captured,
        )
    }

    @Test
    fun trimsWhitespaceAroundSendKey() {
        val result = sendMocked(sendKey = "  scx-12345-AbCdEfGhIjKlMnOpQrStUvWx \n\t ")

        assertEquals(NotificationSendResult.Success, result)
        assertEquals(
            "https://12345.max.ft07.com/scx-12345-AbCdEfGhIjKlMnOpQrStUvWx.send",
            capturedUrl.captured,
        )
    }

    @Test
    fun routesSc3SendKey() {
        val result = sendMocked(sendKey = "sctp12345tAbCdEf")

        assertEquals(NotificationSendResult.Success, result)
        assertEquals(
            "https://12345.push.ft07.com/send/sctp12345tAbCdEf.send",
            capturedUrl.captured,
        )
    }

    @Test
    fun routesTurboSendKey() {
        val result = sendMocked(sendKey = "SCT12345TAbCdEf")

        assertEquals(NotificationSendResult.Success, result)
        assertEquals(
            "https://sctapi.ftqq.com/SCT12345TAbCdEf.send",
            capturedUrl.captured,
        )
    }

    @Test
    fun uppercaseScxPrefixIsCaseSensitiveAndDoesNotRouteToMax() {
        val result = sendMocked(sendKey = "SCX-12345-AbCdEfGhIjKlMnOpQrStUvWx")

        assertEquals(NotificationSendResult.Success, result)
        assertEquals(
            "https://sctapi.ftqq.com/SCX-12345-AbCdEfGhIjKlMnOpQrStUvWx.send",
            capturedUrl.captured,
        )
    }

    @Test
    fun rejectsInvalidScxSendKeysWithoutFallbackOrKeyLeak() = runBlocking {
        val invalidKeys = listOf(
            "scx-0-abc",
            "scx-0123-abc",
            "scx-abc-def",
            "scx-1-",
            "scx-1",
            "scx--abc",
            "scx-123456789012345678901-abc",
            "scx-1-abc\ndef",
        )
        for (badKey in invalidKeys) {
            val client = mockk<HttpClientHelper>()
            val result = ServerChanProvider(
                client,
                settingsManagerOf(NotificationSettings(serverChanSendKey = badKey)),
            ).send("title", "body")

            assertTrue("expected Failed for $badKey, got $result", result is NotificationSendResult.Failed)
            val msg = (result as NotificationSendResult.Failed).message as UiText.Resource
            assertEquals("wrong error resource for $badKey", R.string.notification_err_serverchan_scx_fmt, msg.resId)
            assertTrue("error args must be empty to avoid key leak", msg.args.isEmpty())
            assertFalse("error must not leak sendkey", result.toString().contains(badKey))
            coVerify(exactly = 0) { client.postForm(any(), any(), any()) }
        }
    }

    @Test
    fun rejectsInvalidSctpSendKeyWithoutFallbackOrKeyLeak() = runBlocking {
        val badKey = "sctpNOTNUM"
        val client = mockk<HttpClientHelper>()
        val result = ServerChanProvider(
            client,
            settingsManagerOf(NotificationSettings(serverChanSendKey = badKey)),
        ).send("title", "body")

        assertTrue("expected Failed, got $result", result is NotificationSendResult.Failed)
        val msg = (result as NotificationSendResult.Failed).message as UiText.Resource
        assertEquals(R.string.notification_err_serverchan_sctp_fmt, msg.resId)
        assertTrue(msg.args.isEmpty())
        assertFalse(result.toString().contains(badKey))
        coVerify(exactly = 0) { client.postForm(any(), any(), any()) }
    }

    @Test
    fun realHttpClientPostsFormEncodedRequestToMaxEndpoint() = runBlocking {
        var recordedRequest: Request? = null
        var recordedBody: String? = null
        val okHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                recordedRequest = req
                val buf = Buffer()
                req.body?.writeTo(buf)
                recordedBody = buf.readUtf8()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"code":0,"message":"","data":{"pushid":"1"}}""".toResponseBody(null))
                    .build()
            }
            .build()

        val provider = ServerChanProvider(
            HttpClientHelper(okHttpClient),
            settingsManagerOf(
                NotificationSettings(serverChanSendKey = "  scx-12345-AbCdEfGhIjKlMnOpQrStUvWx  "),
            ),
        )
        val result = provider.send("Test Title", "Hello Max")

        assertEquals(NotificationSendResult.Success, result)
        val req = recordedRequest
        assertNotNull(req)
        assertEquals("POST", req!!.method)
        assertEquals(
            "https://12345.max.ft07.com/scx-12345-AbCdEfGhIjKlMnOpQrStUvWx.send",
            req.url.toString(),
        )
        assertEquals(
            "application/x-www-form-urlencoded",
            req.body?.contentType()?.toString(),
        )
        assertEquals("text=Test+Title&desp=Hello+Max", recordedBody)
    }

    @Test
    fun nonZeroCodeResponseReturnsFailed() {
        val result = sendMocked(
            sendKey = "scx-12345-AbCdEfGhIjKlMnOpQrStUvWx",
            responseCode = 200,
            responseBody = """{"code":40001,"message":"invalid sendkey"}""",
        )

        assertTrue("expected Failed, got $result", result is NotificationSendResult.Failed)
        val msg = (result as NotificationSendResult.Failed).message as UiText.Resource
        assertEquals(R.string.notification_err_http_status, msg.resId)
        assertEquals(listOf(200), msg.args)
    }
}
