package com.aliothmoon.maameow.data.api

import com.aliothmoon.maameow.data.model.copilot.PrtsCopilotQueryResponse
import com.aliothmoon.maameow.domain.service.CopilotStatusException
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CopilotApiServiceTest {
    private val http = mockk<HttpClientHelper>()
    private val api = CopilotApiService(http)

    private fun query(code: Int, body: String): Result<PrtsCopilotQueryResponse> = runBlocking {
        coEvery { http.get(any(), any(), any()) } returns Response.Builder()
            .request(Request.Builder().url("https://prts.maa.plus/copilot/query").build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
        api.queryCopilots(emptyMap())
    }

    private fun Result<*>.statusCode() = (exceptionOrNull() as CopilotStatusException).code

    @Test
    fun gatewayPageReportsHttpCode() {
        assertEquals(502, query(502, "<html>Bad Gateway</html>").statusCode())
    }

    @Test
    fun errorJsonWithoutStatusCodeReportsHttpCode() {
        assertEquals(503, query(503, "{}").statusCode())
        assertEquals(429, query(429, """{"error":"rate limited"}""").statusCode())
    }

    @Test
    fun businessStatusIsLeftToCaller() {
        assertEquals(404, query(200, """{"status_code":404,"message":"x"}""").getOrThrow().statusCode)
        assertEquals(500, query(500, """{"status_code":500,"message":"x"}""").getOrThrow().statusCode)
    }

    @Test
    fun cancellationIsNotSwallowed() {
        coEvery { http.get(any(), any(), any()) } throws CancellationException("replaced")
        assertThrows(CancellationException::class.java) {
            runBlocking { api.queryCopilots(emptyMap()) }
        }
    }
}
