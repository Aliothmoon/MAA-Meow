package com.aliothmoon.maameow.domain.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.domain.notification.LiveNotifyIds
import timber.log.Timber

class ShutdownNotice(context: Context) {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(NotificationManager::class.java)
    private var receiver: BroadcastReceiver? = null

    fun showCountdown(countdownMs: Long, onCancel: () -> Unit) {
        unregister()
        receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = onCancel()
        }.also {
            ContextCompat.registerReceiver(
                appContext, it, IntentFilter(ACTION_CANCEL), ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        val cancel = PendingIntent.getBroadcast(
            appContext,
            LiveNotifyIds.SHUTDOWN,
            Intent(ACTION_CANCEL).setPackage(appContext.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        post(
            builder(R.string.shutdown_countdown_title, R.string.shutdown_countdown_text)
                .setWhen(System.currentTimeMillis() + countdownMs)
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .addAction(0, appContext.getString(R.string.shutdown_cancel), cancel)
        )
    }

    fun showFailed() {
        unregister()
        post(
            builder(R.string.shutdown_failed_title, R.string.shutdown_failed_text)
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_ERROR)
        )
    }

    fun dismiss() {
        unregister()
        manager.cancel(LiveNotifyIds.SHUTDOWN)
    }

    private fun builder(titleRes: Int, textRes: Int): NotificationCompat.Builder {
        val text = appContext.getString(textRes)
        return NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_maa_logo)
            .setContentTitle(appContext.getString(titleRes))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
    }

    private fun post(builder: NotificationCompat.Builder) {
        try {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    appContext.getString(R.string.shutdown_channel_name),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply { description = appContext.getString(R.string.shutdown_channel_desc) }
            )
            manager.notify(LiveNotifyIds.SHUTDOWN, builder.build())
        } catch (e: Exception) {
            Timber.e(e, "ShutdownNotice: notify failed")
        }
    }

    private fun unregister() {
        receiver?.let { runCatching { appContext.unregisterReceiver(it) } }
        receiver = null
    }

    private companion object {
        const val CHANNEL_ID = "device_shutdown"
        const val ACTION_CANCEL = "com.aliothmoon.maameow.action.CANCEL_SHUTDOWN"
    }
}
