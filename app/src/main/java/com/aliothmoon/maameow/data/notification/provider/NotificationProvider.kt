package com.aliothmoon.maameow.data.notification.provider

import com.aliothmoon.maameow.data.model.LogItem
import com.aliothmoon.maameow.domain.models.NotificationImage
import com.aliothmoon.maameow.domain.models.NotificationKind

interface NotificationProvider {
    val id: String

    /** 能随文字附带图片的渠道置真，其余渠道收到图片时只发文字 */
    val supportsImage: Boolean get() = false

    suspend fun send(title: String, content: String): NotificationSendResult

    /** 图片发送失败不影响文字，结果以文字为准 */
    suspend fun send(title: String, content: String, image: NotificationImage): NotificationSendResult =
        send(title, content)

    /** 默认拼成纯文本走上面两个，邮件覆盖它按类型和日志级别排版 */
    suspend fun send(
        title: String,
        body: String,
        logs: List<LogItem>,
        kind: NotificationKind?,
        image: NotificationImage?,
    ): NotificationSendResult {
        val content = plainContent(body, logs)
        return if (image != null) send(title, content, image) else send(title, content)
    }
}

internal fun plainContent(body: String, logs: List<LogItem>): String =
    if (logs.isEmpty()) body
    else logs.joinToString("\n", postfix = "\n$body") { "[${it.formattedTime}] ${it.content}" }
