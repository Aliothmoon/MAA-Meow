package com.aliothmoon.maameow.domain.service

import com.aliothmoon.maameow.RemoteService

interface CrashRecoveryRecorder {

    /** [exit] 为 worker 的退出方式说明（信号、退出码或被宿主杀掉的原因） */
    fun recordUnexpectedCoreDeath(deadPid: Int, diedAtMs: Long, exit: String)

    fun recordUnexpectedRemoteDeath(deadPid: Int, diedAtMs: Long)

    fun recordSelfNativeCrash(deadPid: Int, processName: String, diedAtMs: Long)

    fun onRemoteConnected(service: RemoteService)
}
