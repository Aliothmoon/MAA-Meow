package com.aliothmoon.maameow.data.notification.provider

import android.content.Context
import androidx.annotation.StringRes
import androidx.core.text.htmlEncode
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.LogColorRole
import com.aliothmoon.maameow.data.model.LogItem
import com.aliothmoon.maameow.data.notification.NotificationSettingsManager
import com.aliothmoon.maameow.domain.models.NotificationImage
import com.aliothmoon.maameow.domain.models.NotificationKind
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import jakarta.activation.DataHandler
import jakarta.mail.Authenticator
import jakarta.mail.Message
import jakarta.mail.Part
import jakarta.mail.PasswordAuthentication
import jakarta.mail.Session
import jakarta.mail.Transport
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import jakarta.mail.util.ByteArrayDataSource
import kotlinx.coroutines.flow.first
import timber.log.Timber
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Properties

/** 模板与 Logo 来自 WPF，页眉另加上游 PR #19578 初版头图的静态网点 SVG */
class SmtpProvider(
    context: Context,
    private val settingsManager: NotificationSettingsManager
) : NotificationProvider {

    private val appContext = context.applicationContext
    private val template by lazy { readRaw(R.raw.smtp_email_template).decodeToString() }
    private val logo by lazy { readRaw(R.raw.smtp_email_logo) }

    override val id = "SMTP"

    override val supportsImage = true

    override suspend fun send(title: String, content: String): NotificationSendResult =
        send(title, content, emptyList(), kind = null, image = null)

    override suspend fun send(
        title: String,
        content: String,
        image: NotificationImage,
    ): NotificationSendResult = send(title, content, emptyList(), kind = null, image = image)

    override suspend fun send(
        title: String,
        body: String,
        logs: List<LogItem>,
        kind: NotificationKind?,
        image: NotificationImage?,
    ): NotificationSendResult {
        if (image == null) return sendInternal(title, body, logs, kind, image = null)
        // 发信异常含附件超限都归 Transient，Failed 只来自配置校验，重试无用
        val result = sendInternal(title, body, logs, kind, image)
        if (result !is NotificationSendResult.Transient) return result
        Timber.w("%s image send failed, retry without image", id)
        return sendInternal(title, body, logs, kind, image = null)
    }

    private suspend fun sendInternal(
        title: String,
        body: String,
        logs: List<LogItem>,
        kind: NotificationKind?,
        image: NotificationImage?,
    ): NotificationSendResult {
        val settings = settingsManager.settings.first()
        val server = settings.smtpServer.takeIf { it.isNotBlank() }
            ?: return NotificationSendResult.Failed(
                uiTextOf(R.string.notification_err_smtp_server_empty)
            )
        val port = settings.smtpPort.toIntOrNull()
            ?: return NotificationSendResult.Failed(
                uiTextOf(R.string.notification_err_smtp_port_invalid)
            )
        val from = settings.smtpFrom.takeIf { it.isNotBlank() }
            ?: return NotificationSendResult.Failed(
                uiTextOf(R.string.notification_err_smtp_from_empty)
            )
        val to = settings.smtpTo.takeIf { it.isNotBlank() }
            ?: return NotificationSendResult.Failed(
                uiTextOf(R.string.notification_err_smtp_to_empty)
            )
        val useSsl = settings.smtpUseSsl.toBooleanStrictOrNull() ?: false
        val requireAuthentication =
            settings.smtpRequireAuthentication.toBooleanStrictOrNull() ?: false
        val user = settings.smtpUser
        val password = settings.smtpPassword

        if (requireAuthentication && (user.isBlank() || password.isBlank())) {
            return NotificationSendResult.Failed(
                uiTextOf(R.string.notification_err_smtp_auth_empty)
            )
        }

        val properties = Properties().apply {
            put("mail.transport.protocol", "smtp")
            put("mail.smtp.host", server)
            put("mail.smtp.port", port.toString())
            put("mail.smtp.auth", requireAuthentication.toString())
            put("mail.smtp.ssl.enable", useSsl.toString())
            put("mail.smtp.connectiontimeout", "30000")
            put("mail.smtp.timeout", "60000")
            put("mail.smtp.writetimeout", "60000")
        }

        val authenticator = if (requireAuthentication) {
            object : Authenticator() {
                override fun getPasswordAuthentication(): PasswordAuthentication {
                    return PasswordAuthentication(user, password)
                }
            }
        } else {
            null
        }

        val sanitizedTitle = title.replace("\r", "").replace("\n", "")

        return runCatching {
            val htmlBody = buildHtmlBody(sanitizedTitle, renderContent(body, logs), kind)
            val session = Session.getInstance(properties, authenticator)
            val message = MimeMessage(session).apply {
                setFrom(InternetAddress(from))
                setRecipients(Message.RecipientType.TO, InternetAddress.parse(to))
                subject = sanitizedTitle
                sentDate = Date()
                setContent(buildMessageBody(htmlBody, image))
            }
            Transport.send(message)
            NotificationSendResult.Success
        }.getOrElse {
            Timber.e(it, "SMTP send failed")
            NotificationSendResult.Transient(uiTextOf(R.string.notification_err_network))
        }
    }

    private fun buildHtmlBody(title: String, content: String, kind: NotificationKind?): String {
        val (chipColor, chipText) = when (kind) {
            NotificationKind.TASK_COMPLETE -> "#1f883d" to R.string.notification_email_chip_task_complete
            NotificationKind.TASK_ERROR, NotificationKind.TASK_COMPLETE_WITH_ERRORS ->
                "#d1242f" to R.string.notification_email_chip_task_error

            NotificationKind.HANDOVER_REQUIRED, null -> "#111214" to R.string.notification_email_chip_notification
        }
        val values = mapOf(
            "lang" to appContext.resources.configuration.locales[0].toLanguageTag().htmlEncode(),
            "pageTitle" to str(R.string.notification_email_page_title),
            "chipColor" to chipColor,
            "chipText" to str(chipText),
            "time" to LocalDateTime.now().format(TIME_FORMAT),
            "greeting" to str(R.string.notification_email_hello),
            "title" to title.htmlEncode(),
            "content" to content,
            "footerLineOne" to str(R.string.notification_email_footer_line_one),
            "footerLineTwo" to str(R.string.notification_email_footer_line_two),
            "officialSite" to str(R.string.notification_email_link_official_site),
            "copilotSite" to str(R.string.notification_email_link_copilot_site),
            "externalNotification" to str(R.string.notification_email_external_notification),
        )
        // 单遍替换，正文里的 {xxx} 不会被二次展开
        return TEMPLATE_TOKEN.replace(template) { values[it.groupValues[1]] ?: it.value }
    }

    private fun renderContent(body: String, logs: List<LogItem>): String = buildString {
        logs.forEach { log ->
            val (cssClass, color) = logStyle(log.level.colorRole)
            append("<span class='log-trace' style='color:#6e7681;'>")
            append(log.formattedTime).append("&nbsp; </span>")
            append("<span class='").append(cssClass).append("' style='color:").append(color).append(";'>")
            append(log.content.toHtmlLines()).append("</span><br/>")
        }
        append(body.toHtmlLines())
    }

    private fun buildMessageBody(htmlBody: String, image: NotificationImage?): MimeMultipart {
        val related = MimeMultipart("related").apply {
            addBodyPart(MimeBodyPart().apply { setContent(htmlBody, "text/html; charset=UTF-8") })
            addBodyPart(MimeBodyPart().apply {
                dataHandler = DataHandler(ByteArrayDataSource(logo, "image/png"))
                contentID = "<maa-logo>"
                disposition = Part.INLINE
                fileName = "maa-logo.png"
            })
        }
        if (image == null) return related
        return MimeMultipart(
            MimeBodyPart().apply { setContent(related) },
            MimeBodyPart().apply {
                dataHandler = DataHandler(ByteArrayDataSource(image.bytes, image.mimeType))
                fileName = image.fileName
            },
        )
    }

    private fun str(@StringRes id: Int): String = appContext.getString(id).htmlEncode()

    private fun readRaw(id: Int): ByteArray =
        appContext.resources.openRawResource(id).use { it.readBytes() }

    private fun String.toHtmlLines(): String = replace("\r", "").htmlEncode().replace("\n", "<br/>")

    private companion object {
        val TEMPLATE_TOKEN = Regex("""\{([a-zA-Z]+)\}""")
        val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

        /** 对齐 WPF UiLogColor 分组，深色由模板 CSS 覆盖 */
        fun logStyle(role: LogColorRole): Pair<String, String> = when (role) {
            LogColorRole.DEFAULT, LogColorRole.STAR_1 -> "log-text" to "#26292f"
            LogColorRole.TRACE, LogColorRole.ROBOT, LogColorRole.ROGUELIKE_ABANDON -> "log-trace" to "#6e7681"
            LogColorRole.INFO -> "log-info" to "#0b7285"
            LogColorRole.SUCCESS, LogColorRole.ROGUELIKE_SUCCESS -> "log-success" to "#1f883d"
            LogColorRole.ERROR, LogColorRole.ROGUELIKE_BOSS, LogColorRole.ROGUELIKE_EMERGENCY -> "log-error" to "#cf222e"
            LogColorRole.WARNING, LogColorRole.STAR_5 -> "log-warning" to "#9a6700"
            LogColorRole.RARE, LogColorRole.STAR_6, LogColorRole.ROGUELIKE_COMBAT -> "log-rare" to "#c25900"
            LogColorRole.STAR_4 -> "log-purple" to "#6f42c1"
            LogColorRole.STAR_2 -> "log-lime" to "#5c8a00"
            LogColorRole.STAR_3 -> "log-blue" to "#0969da"
        }
    }
}
