package com.aliothmoon.maameow.remote.recovery

import com.aliothmoon.maameow.third.Ln
import com.aliothmoon.maameow.third.Workarounds
import java.io.File

object RecoveryRunner {
    private const val TAG = "RecoveryRunner"
    internal const val HARD_DEADLINE_MS = 4_000L

    @JvmStatic
    fun main(args: Array<String>) {
        var filePath: String? = null
        var socketName: String? = null
        var deadPid = 0

        for (arg in args) {
            when {
                arg.startsWith("--file=") -> filePath = arg.substring(7)
                arg.startsWith("--socket=") -> socketName = arg.substring(9)
                arg.startsWith("--dead-pid=") -> deadPid = arg.substring(11).toIntOrNull() ?: 0
            }
        }

        if (filePath.isNullOrEmpty() || socketName.isNullOrEmpty()) {
            Ln.e("$TAG: missing required --file or --socket")
            Runtime.getRuntime().halt(1)
            return
        }

        val watchdog = startDeadlineWatchdog()
        var exitCode = 0
        try {
            Workarounds.apply()
            val outcome = RecoveryCoordinator.runCrashRecovery(
                journalFile = File(filePath),
                socketName = socketName,
                deadPid = deadPid,
            )
            Ln.i("$TAG: finished outcome=$outcome deadPid=$deadPid")
        } catch (tr: Throwable) {
            Ln.e("$TAG: recovery failed", tr)
            exitCode = 1
        } finally {
            watchdog.interrupt()
        }
        // halt 立即退出，避免 Binder 线程拖住进程
        Runtime.getRuntime().halt(exitCode)
    }

    private fun startDeadlineWatchdog(): Thread = Thread({
        try {
            Thread.sleep(HARD_DEADLINE_MS)
        } catch (_: InterruptedException) {
            return@Thread
        }
        Ln.e("$TAG: exceeded ${HARD_DEADLINE_MS}ms hard deadline, halting")
        Runtime.getRuntime().halt(1)
    }, "recovery-deadline").apply {
        isDaemon = true
        start()
    }
}
