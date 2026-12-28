package com.aliothmoon.maameow.maa.callback

import android.content.Context
import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.data.model.LogLevel
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test

/** MaaFwController 每 10 次截图回传一次耗时，不能条条进运行日志 */
class ConnectionInfoHandlerTest {

    private val sessionLogger = mockk<MaaSessionLogger>(relaxed = true) {
        every { sessionStartTimeMillis } returns 1L
    }
    private val handler = ConnectionInfoHandler(mockk<Context>(relaxed = true), sessionLogger)

    private fun screencapCost(avg: Int) = handler.onConnectionInfo(
        JSONObject.of("what", "ScreencapCost", "details", JSONObject.of("min", 1, "avg", avg, "max", 999)),
    )

    private fun verifyWarnings(count: Int) =
        verify(exactly = count) { sessionLogger.append(any<String>(), LogLevel.WARNING, any()) }

    @Test
    fun normalCost_isNotLogged() {
        repeat(5) { screencapCost(30) }
        verify(exactly = 0) { sessionLogger.append(any<String>(), any(), any()) }
    }

    @Test
    fun slowCost_warnsOncePerSession() {
        screencapCost(399)
        verifyWarnings(0)
        screencapCost(400)
        screencapCost(900)
        verifyWarnings(1)

        every { sessionLogger.sessionStartTimeMillis } returns 2L
        screencapCost(900)
        verifyWarnings(2)
    }
}
