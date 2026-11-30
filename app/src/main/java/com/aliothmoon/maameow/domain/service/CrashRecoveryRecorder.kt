package com.aliothmoon.maameow.domain.service

import com.aliothmoon.maameow.RemoteService

interface CrashRecoveryRecorder {

    fun recordUnexpectedCoreDeath(deadPid: Int, diedAtMs: Long)

    fun recordUnexpectedRemoteDeath(deadPid: Int, diedAtMs: Long)

    fun recordSelfNativeCrash(deadPid: Int, processName: String, diedAtMs: Long)

    fun onRemoteConnected(service: RemoteService)
}
