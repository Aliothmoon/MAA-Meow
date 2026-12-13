package com.aliothmoon.maameow.schedule

import android.app.Activity
import android.os.Bundle

/** 供定时唤醒守护进程在 Provider 无法唤醒冻结进程时拉起解冻，启动后立即退出 */
class ScheduleWakeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
    }
}
