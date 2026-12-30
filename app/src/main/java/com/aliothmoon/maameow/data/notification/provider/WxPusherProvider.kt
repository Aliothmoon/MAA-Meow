package com.aliothmoon.maameow.data.notification.provider

import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.api.useCancellable
import com.aliothmoon.maameow.data.model.LogItem
import com.aliothmoon.maameow.data.notification.NotificationSettingsManager
import com.aliothmoon.maameow.domain.models.NotificationImage
import com.aliothmoon.maameow.domain.models.NotificationKind
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class WxPusherProvider(
    client: OkHttpClient,
    private val settingsManager: NotificationSettingsManager,
    private val text: (Int) -> String,
) : NotificationProvider {
    override val id = "WxPusher"

    private val sendMutex = Mutex()
    private val http = client.newBuilder()
        .followRedirects(false)
        .retryOnConnectionFailure(true)
        .callTimeout(DELIVERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    override suspend fun send(title: String, content: String) = sendStatus(null)

    // 标题可能含有设备标识。只按通知类型选择固定文案，不转发标题、正文、日志或截图。
    override suspend fun send(
        title: String,
        body: String,
        logs: List<LogItem>,
        kind: NotificationKind?,
        image: NotificationImage?,
    ) = sendStatus(kind)

    private suspend fun sendStatus(kind: NotificationKind?): NotificationSendResult = sendMutex.withLock {
        deliver(kind)
    }

    private suspend fun deliver(kind: NotificationKind?): NotificationSendResult {
        val token = settingsManager.settings.first().wxPusherSpt.trim()
        if (!SPT.matches(token)) {
            return NotificationSendResult.Failed(uiTextOf(R.string.notification_err_wxpusher_spt))
        }
        val status = when (kind) {
            NotificationKind.TASK_COMPLETE -> R.string.notification_event_all_tasks_completed
            NotificationKind.TASK_COMPLETE_WITH_ERRORS -> R.string.notification_event_all_tasks_completed_with_errors
            NotificationKind.TASK_ERROR -> R.string.notification_event_task_error
            NotificationKind.HANDOVER_REQUIRED -> R.string.notification_wxpusher_handover
            null -> R.string.notification_wxpusher_other
        }
        val payload = buildJsonObject {
            put("spt", token)
            put("contentType", 1)
            put("content", "MAA Meow · " + text(status))
        }
        // 允许 OkHttp 在建立连接失败时换路；一旦开始投递就不重放非幂等的推送。
        val bytes = payload.toString().toByteArray()
        val bodyStarted = AtomicBoolean()
        val body = object : RequestBody() {
            override fun contentType() = "application/json".toMediaType()
            override fun contentLength() = bytes.size.toLong()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                bodyStarted.set(true)
                sink.write(bytes)
            }
        }
        val request = Request.Builder()
            .url("https://wxpusher.zjiecode.com/api/send/message/simple-push")
            .post(body)
            .build()

        return try {
            // 单一路由也可能短暂离线。仅在确认未开始写入正文时，允许再建一次连接。
            withTimeoutOrNull(DELIVERY_TIMEOUT_MS) {
                try {
                    post(request)
                } catch (e: IOException) {
                    val connectionFailed = e is UnknownHostException ||
                        e is NoRouteToHostException || e is ConnectException
                    if (!connectionFailed || bodyStarted.get()) throw e
                    delay(300)
                    post(request)
                }
            } ?: networkError()
        } catch (_: IOException) {
            networkError()
        } catch (_: IllegalArgumentException) {
            rejected()
        }
    }

    private suspend fun post(request: Request): NotificationSendResult =
        http.newCall(request).useCancellable { response ->
            response.use {
                if (it.code == 200 && accepted(it.peekBody(65536).string())) {
                    NotificationSendResult.Success
                } else {
                    rejected()
                }
            }
        }

    private fun networkError() =
        NotificationSendResult.Transient(uiTextOf(R.string.notification_err_network))

    // 即使请求成功，单个收件人也可能被拒绝。
    private fun accepted(body: String): Boolean {
        val result = Json.parseToJsonElement(body) as? JsonObject ?: return false
        val recipient = (result["data"] as? JsonArray)?.singleOrNull() as? JsonObject ?: return false
        return result.successful() && recipient.successful()
    }

    private fun JsonObject.successful() = get("code") == JsonPrimitive(1000) &&
        ("success" !in this || get("success") == JsonPrimitive(true))

    private fun rejected() =
        NotificationSendResult.Failed(uiTextOf(R.string.notification_err_wxpusher_rejected))

    private companion object {
        const val DELIVERY_TIMEOUT_MS = 10_000L
        val SPT = Regex("SPT_[A-Za-z0-9_-]+")
    }
}
