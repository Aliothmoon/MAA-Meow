package com.aliothmoon.maameow.remote

import com.aliothmoon.maameow.third.Ln
import java.io.File

object RemoteBootTrace {

    @Suppress("UNUSED_PARAMETER")
    fun bindRuntimeDir(runtimeDir: File) = Unit

    fun mark(stage: String, msg: String = "") {
        val ts = System.currentTimeMillis()
        if (msg.isEmpty()) {
            Ln.i("[BOOT] $ts $stage")
        } else {
            Ln.i("[BOOT] $ts $stage $msg")
        }
    }
}
