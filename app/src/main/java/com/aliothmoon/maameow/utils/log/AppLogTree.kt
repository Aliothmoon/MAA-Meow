package com.aliothmoon.maameow.utils.log

import android.annotation.SuppressLint
import android.util.Log
import com.aliothmoon.maameow.BuildConfig
import com.aliothmoon.maameow.data.log.ApplicationLogWriter
import kotlinx.coroutines.flow.StateFlow
import timber.log.Timber

class AppLogTree(
    private val writer: ApplicationLogWriter,
    private val debugMode: StateFlow<Boolean>,
) : Timber.DebugTree() {

    override fun createStackElementTag(element: StackTraceElement): String {
        val className = element.className
        val tag = when {
            className.endsWith("Kt") -> className.substringAfterLast('.').dropLast(2)
            className.contains('$') -> className.substringAfterLast('.').substringBefore('$')
            else -> className.substringAfterLast('.')
        }
        return if (tag.length <= MAX_TAG_LENGTH) tag else tag.take(MAX_TAG_LENGTH)
    }

    override fun isLoggable(tag: String?, priority: Int): Boolean =
        BuildConfig.DEBUG || priority >= Log.WARN || debugMode.value

    @SuppressLint("LogNotTimber")
    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        val logTag = tag ?: "MaaMeow"
        when (priority) {
            Log.VERBOSE -> if (t != null) Log.v(logTag, message, t) else Log.v(logTag, message)
            Log.DEBUG -> if (t != null) Log.d(logTag, message, t) else Log.d(logTag, message)
            Log.INFO -> if (t != null) Log.i(logTag, message, t) else Log.i(logTag, message)
            Log.WARN -> if (t != null) Log.w(logTag, message, t) else Log.w(logTag, message)
            Log.ERROR -> if (t != null) Log.e(logTag, message, t) else Log.e(logTag, message)
            Log.ASSERT -> if (t != null) Log.wtf(logTag, message, t) else Log.wtf(logTag, message)
            else -> Log.println(priority, logTag, message)
        }
        if (!NativeLogLib.isLiblogHooked() && (priority >= Log.WARN || debugMode.value)) {
            writer.ensureInitialized()
            if (!NativeLogLib.isLiblogHooked()) {
                writer.writeDirect(priority, logTag, message, t)
            }
        }
    }

    companion object {
        private const val MAX_TAG_LENGTH = 23
    }
}
