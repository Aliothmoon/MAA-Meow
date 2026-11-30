package com.aliothmoon.maameow.core

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import android.util.Log
import com.aliothmoon.maameow.constant.LogConfig
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.utils.log.NativeLogLib
import java.io.File

/**
 * 托管 MaaCore 的独立 App UID 进程（android:process=":maacore"）
 */
class MaaCoreProcessService : Service() {

    override fun onCreate() {
        super.onCreate()
        initCoreNativeLog()
        MaaCoreManager.init(applicationContext)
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

    override fun onBind(intent: Intent?): IBinder = MaaCoreManager.maaService

    override fun onUnbind(intent: Intent?): Boolean {
        // 与主进程同生共死：解绑即退出，杜绝跨会话静态状态残留
        MaaCoreManager.maaService.destroy()
        return false
    }

    override fun onDestroy() {
        MaaCoreManager.maaService.destroy()
        super.onDestroy()
    }
}
