package com.aliothmoon.maameow.core

import android.util.Log
import com.aliothmoon.maameow.utils.log.NativeLogLib

internal object CoreLog {

    fun d(tag: String, msg: String) {
        Log.d(tag, msg)
        fallback(Log.DEBUG, tag, msg, null)
    }

    fun i(tag: String, msg: String) {
        Log.i(tag, msg)
        fallback(Log.INFO, tag, msg, null)
    }

    fun w(tag: String, msg: String, tr: Throwable? = null) {
        if (tr != null) Log.w(tag, msg, tr) else Log.w(tag, msg)
        fallback(Log.WARN, tag, msg, tr)
    }

    fun e(tag: String, msg: String, tr: Throwable? = null) {
        if (tr != null) Log.e(tag, msg, tr) else Log.e(tag, msg)
        fallback(Log.ERROR, tag, msg, tr)
    }

    private fun fallback(priority: Int, tag: String, msg: String, tr: Throwable?) {
        if (NativeLogLib.isLiblogHooked() || !NativeLogLib.isInitialized()) return
        val text = if (tr != null) "$msg\n${Log.getStackTraceString(tr)}" else msg
        NativeLogLib.writeEntry(NativeLogLib.LOG_ID_MAIN, priority, tag, text)
    }
}
