package com.aliothmoon.maameow.core

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * 托管 MaaCore 的独立 App UID 进程（android:process=":maacore"）
 */
class MaaCoreProcessService : Service() {

    override fun onCreate() {
        super.onCreate()
        MaaCoreManager.init(applicationContext)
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
