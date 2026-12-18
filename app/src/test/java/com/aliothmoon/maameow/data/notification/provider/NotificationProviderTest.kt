package com.aliothmoon.maameow.data.notification.provider

import com.aliothmoon.maameow.data.model.LogItem
import com.aliothmoon.maameow.domain.models.NotificationImage
import com.aliothmoon.maameow.domain.models.NotificationKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime

class NotificationProviderTest {

    private val time = LocalDateTime.of(2026, 12, 18, 9, 5, 7)
    private val logs = listOf(LogItem(time = time, content = "a"), LogItem(time = time, content = "b"))

    @Test
    fun plainContent_putsLogsBeforeBody() {
        assertEquals("[09:05:07] a\n[09:05:07] b\nbody", plainContent("body", logs))
        assertEquals("body", plainContent("body", emptyList()))
    }

    @Test
    fun defaultSend_flattensLogsAndRoutesImage() = runBlocking<Unit> {
        val calls = mutableListOf<String>()
        val provider = object : NotificationProvider {
            override val id = "plain"
            override suspend fun send(title: String, content: String): NotificationSendResult {
                calls += "text:$content"
                return NotificationSendResult.Success
            }

            override suspend fun send(title: String, content: String, image: NotificationImage): NotificationSendResult {
                calls += "image:$content"
                return NotificationSendResult.Success
            }
        }

        provider.send("t", "body", logs, NotificationKind.TASK_COMPLETE, image = null)
        provider.send("t", "body", emptyList(), kind = null, image = NotificationImage(byteArrayOf(1)))

        assertEquals(listOf("text:[09:05:07] a\n[09:05:07] b\nbody", "image:body"), calls)
    }
}
