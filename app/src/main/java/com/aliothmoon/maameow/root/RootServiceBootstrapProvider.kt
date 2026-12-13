package com.aliothmoon.maameow.root

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import com.aliothmoon.maameow.schedule.service.ScheduleDaemonEntry
import timber.log.Timber

class RootServiceBootstrapProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != RootServiceBootstrapRegistry.METHOD_ATTACH_REMOTE_SERVICE &&
            method != RootServiceBootstrapRegistry.METHOD_ACK_BOOTSTRAP &&
            method != RootServiceBootstrapRegistry.METHOD_FETCH_LOG_FDS &&
            method != ScheduleWakeDaemon.METHOD_TRIGGER
        ) {
            return super.call(method, arg, extras)
        }
        val callingUid = Binder.getCallingUid()
        // launcher 两种后端都降到 shell，回投方只会是 2000
        if (callingUid != Process.SHELL_UID) {
            Timber.w("Rejecting root bootstrap caller uid=%s", callingUid)
            return null
        }

        if (method == ScheduleWakeDaemon.METHOD_TRIGGER) {
            return ScheduleDaemonEntry.onTrigger(context ?: return null, extras)
        }

        if (method == RootServiceBootstrapRegistry.METHOD_ACK_BOOTSTRAP) {
            if (!arg.isNullOrEmpty()) {
                RootServiceBootstrapRegistry.closeHandshakeFds(arg)
            }
            return Bundle.EMPTY
        }

        if (method == RootServiceBootstrapRegistry.METHOD_FETCH_LOG_FDS) {
            return fetchLogFds(arg)
        }

        if (extras == null) return null

        val token = extras.getString(RootServiceBootstrapRegistry.KEY_TOKEN)
            ?: return null
        val binder = extras.getBinder(RootServiceBootstrapRegistry.KEY_SERVICE_BINDER)
            ?: return null

        val appBinder = RootServiceBootstrapRegistry.attach(token, binder) ?: run {
            Timber.w("Root bootstrap token not found: %s", token)
            return null
        }

        val lifeline = RootServiceBootstrapRegistry.lifelineReadEnd()
        // Bundle 不向嵌套 PFD 传 WRITE_RETURN_VALUE，由对端 ack 后主动关
        RootServiceBootstrapRegistry.trackHandshakeFds(token, binder, listOf(lifeline))

        return Bundle().apply {
            putBinder(RootServiceBootstrapRegistry.KEY_APP_BINDER, appBinder)
            putParcelable(RootServiceBootstrapRegistry.KEY_LIFELINE, lifeline)
        }
    }

    private fun fetchLogFds(token: String?): Bundle? {
        if (token.isNullOrEmpty()) return null
        val handshake = RootServiceBootstrapRegistry.openRemoteLogHandshake() ?: return Bundle.EMPTY
        if (!RootServiceBootstrapRegistry.trackLogFds(token, handshake.fds)) {
            handshake.fds.forEach { runCatching { it.close() } }
            return null
        }
        return Bundle().apply {
            putParcelableArrayList(RootServiceBootstrapRegistry.KEY_LOG_FDS, handshake.fds)
            putLong(RootServiceBootstrapRegistry.KEY_LOG_MAX_SEGMENT_BYTES, handshake.maxSegmentBytes)
            putInt(RootServiceBootstrapRegistry.KEY_LOG_MIN_PRIORITY, handshake.minPriority)
            putInt(RootServiceBootstrapRegistry.KEY_LOG_TZ_OFFSET_SEC, handshake.tzOffsetSec)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
