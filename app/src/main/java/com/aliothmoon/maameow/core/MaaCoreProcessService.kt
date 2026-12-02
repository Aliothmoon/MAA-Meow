package com.aliothmoon.maameow.core

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.IBinder
import android.os.Process
import android.util.DisplayMetrics
import android.util.Log
import com.aliothmoon.maameow.constant.LogConfig
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.domain.service.SpecialUseFgsGate
import com.aliothmoon.maameow.utils.log.NativeLogLib
import java.io.File

/** 托管 MaaCore 的独立进程；前台期复用主进程通知并持有零缓冲私有虚拟屏豁免息屏冻结 */
class MaaCoreProcessService : Service() {

    private val fgLock = Any()
    private var foregroundActive = false
    private var keepAliveDisplay: VirtualDisplay? = null

    override fun onCreate() {
        super.onCreate()
        initCoreNativeLog()
        MaaCoreManager.init(applicationContext)
        MaaCoreManager.maaService.attachServiceHost(this)
    }

    private fun initCoreNativeLog() {
        runCatching {
            val coreLogDir = File(MaaPathConfig(applicationContext).debugDir, "logcat/core")
            if (NativeLogLib.initPath(
                    coreLogDir.absolutePath,
                    "core",
                    "log",
                    LogConfig.CORE_LOG_SEGMENT_BYTES,
                    LogConfig.CORE_LOG_MAX_FILES,
                    Log.WARN,
                )
            ) {
                NativeLogLib.writeRaw("\n=== MaaCore Process Start pid=${Process.myPid()} ===\n")
            }
        }
    }

    internal fun enterForeground(notificationId: Int, notification: Notification): Boolean =
        synchronized(fgLock) {
            acquireKeepAliveDisplayLocked()
            try {
                SpecialUseFgsGate.startForeground(this, notificationId, notification)
                foregroundActive = true
                CoreLog.i(TAG, "enterForeground ok (id=$notificationId, pid=${Process.myPid()})")
                true
            } catch (e: RuntimeException) {
                CoreLog.w(TAG, "enterForeground denied: ${e.message}", e)
                false
            }
        }

    internal fun exitForeground(): Unit = synchronized(fgLock) {
        releaseKeepAliveDisplayLocked()
        if (!foregroundActive) return
        foregroundActive = false
        runCatching {
            stopForeground(STOP_FOREGROUND_DETACH)
            CoreLog.i(TAG, "exitForeground ok (pid=${Process.myPid()})")
        }.onFailure {
            CoreLog.w(TAG, "exitForeground failed: ${it.message}", it)
        }
    }

    private fun acquireKeepAliveDisplayLocked() {
        if (keepAliveDisplay != null) return
        runCatching {
            val dm = getSystemService(DisplayManager::class.java) ?: return
            keepAliveDisplay = dm.createVirtualDisplay(
                KEEP_ALIVE_DISPLAY_NAME,
                16,
                16,
                DisplayMetrics.DENSITY_MEDIUM,
                null,
                0,
            )
        }.onFailure {
            CoreLog.w(TAG, "acquireKeepAliveDisplay failed: ${it.message}", it)
        }
    }

    private fun releaseKeepAliveDisplayLocked() {
        val display = keepAliveDisplay ?: return
        keepAliveDisplay = null
        runCatching { display.release() }
    }

    override fun onBind(intent: Intent?): IBinder = MaaCoreManager.maaService

    override fun onUnbind(intent: Intent?): Boolean {
        // 与主进程同生共死：解绑即退出，杜绝跨会话静态状态残留
        exitForeground()
        MaaCoreManager.maaService.destroy()
        return false
    }

    override fun onDestroy() {
        exitForeground()
        MaaCoreManager.maaService.detachServiceHost(this)
        MaaCoreManager.maaService.destroy()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MaaCoreProcessService"
        private const val KEEP_ALIVE_DISPLAY_NAME = "MaaCoreKeepAlive"
    }
}
