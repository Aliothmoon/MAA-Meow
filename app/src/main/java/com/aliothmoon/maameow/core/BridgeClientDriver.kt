package com.aliothmoon.maameow.core

import com.aliothmoon.maameow.core.CoreLog as Log
import android.view.KeyEvent
import android.view.MotionEvent
import com.aliothmoon.maameow.RemoteService
import java.util.concurrent.atomic.AtomicReference

/**
 * :maacore 进程内 libbridge_client.so 的 JNI upcall 入口
 *
 * 触控/按键/启动游戏经统一 Binder 通道转发给特权进程
 */
object BridgeClientDriver {
    private const val TAG = "BridgeClientDriver"

    private val remoteRef = AtomicReference<RemoteService?>(null)

    fun bindRemote(remote: RemoteService?) {
        remoteRef.set(remote)
    }

    /** 首帧等待在特权侧 startGameOnDisplay 内完成，那里有权威帧计数 */
    @JvmStatic
    fun startApp(packageName: String, displayId: Int, forceStop: Boolean): Boolean {
        val srv = remoteRef.get() ?: return false
        return runCatching {
            srv.startGameOnDisplay(packageName, displayId, forceStop)
        }.onFailure {
            Log.e(TAG, "startGameOnDisplay failed: ${it.message}")
        }.getOrDefault(false)
    }

    @JvmStatic
    fun touchDown(x: Int, y: Int, contact: Int, displayId: Int): Boolean =
        dispatchTouch(MotionEvent.ACTION_DOWN, x, y, contact, displayId)

    @JvmStatic
    fun touchMove(x: Int, y: Int, contact: Int, displayId: Int): Boolean =
        dispatchTouch(MotionEvent.ACTION_MOVE, x, y, contact, displayId)

    @JvmStatic
    fun touchUp(x: Int, y: Int, contact: Int, displayId: Int): Boolean =
        dispatchTouch(MotionEvent.ACTION_UP, x, y, contact, displayId)

    @JvmStatic
    fun keyDown(keyCode: Int, displayId: Int): Boolean =
        dispatchKey(KeyEvent.ACTION_DOWN, keyCode, displayId)

    @JvmStatic
    fun keyUp(keyCode: Int, displayId: Int): Boolean =
        dispatchKey(KeyEvent.ACTION_UP, keyCode, displayId)

    @JvmStatic
    fun ensureLatestFrame(): Boolean {
        val srv = remoteRef.get() ?: return false
        return runCatching { srv.ensureLatestFrame() }
            .onFailure { Log.w(TAG, "ensureLatestFrame failed: ${it.message}") }
            .getOrDefault(false)
    }

    private fun dispatchTouch(action: Int, x: Int, y: Int, contact: Int, displayId: Int): Boolean {
        val srv = remoteRef.get() ?: return false
        return runCatching { srv.dispatchTouch(action, x, y, contact, displayId) }
            .onFailure { Log.w(TAG, "dispatchTouch failed: ${it.message}") }
            .getOrDefault(false)
    }

    private fun dispatchKey(action: Int, keyCode: Int, displayId: Int): Boolean {
        val srv = remoteRef.get() ?: return false
        return runCatching { srv.dispatchKey(action, keyCode, displayId) }
            .onFailure { Log.w(TAG, "dispatchKey failed: ${it.message}") }
            .getOrDefault(false)
    }
}
