package com.aliothmoon.maameow.data.notification.provider

import com.aliothmoon.maameow.domain.models.NotificationImage
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import timber.log.Timber

internal fun NotificationImage.toRequestBody(): RequestBody =
    bytes.toRequestBody(mimeType.toMediaType())

internal fun discordMultipart(content: String, image: NotificationImage): MultipartBody =
    MultipartBody.Builder()
        .setType(MultipartBody.FORM)
        .addFormDataPart("payload_json", buildJsonObject { put("content", content) }.toString())
        .addFormDataPart("files[0]", image.fileName, image.toRequestBody())
        .build()

/**
 * 文字和图片同一次请求发出的渠道用：附件被拒就退回纯文字
 * 网络异常不重发，对端可能其实已经收到
 */
internal suspend fun NotificationProvider.sendWithTextFallback(
    title: String,
    content: String,
    sendWithImage: suspend () -> NotificationSendResult,
): NotificationSendResult {
    val result = sendWithImage()
    if (result !is NotificationSendResult.Failed) return result
    Timber.w("%s image send failed, retry without image", id)
    return send(title, content)
}
