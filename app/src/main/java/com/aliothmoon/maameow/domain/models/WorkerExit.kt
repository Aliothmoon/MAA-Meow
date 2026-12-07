package com.aliothmoon.maameow.domain.models

/**
 * MaaCore worker 怎么退的：RemoteService waitpid 所得，被看门狗杀掉的另记 [reason]
 * [reason] 取值见 worker_host.h 的 ExitReason
 */
data class WorkerExit(val signaled: Boolean, val value: Int, val reason: Int) {

    /** 遥测分类 */
    val kind: String
        get() = when (reason) {
            REASON_CRASH_HANG -> "crash_hang"
            REASON_HANG -> "hang"
            REASON_SHUTDOWN, REASON_KILLED -> "host_kill"
            else -> if (signaled) "signaled" else "exit"
        }

    /** 信号名或退出码 */
    val status: String get() = if (signaled) signalName(value) else value.toString()

    fun describe(): String = when (reason) {
        REASON_CRASH_HANG -> "killed: stuck in crash handler"
        REASON_HANG -> "killed: heartbeat timeout"
        else -> when {
            signaled -> "terminated by signal $value (${signalName(value)})"
            value == EXIT_UNCAUGHT -> "exit code 1 (uncaught exception)"
            value == EXIT_LAUNCH_FAILED -> "exit code 90 (launch failed)"
            value == EXIT_HOOK_UNSUPPORTED -> "exit code 91 (hooks unsupported)"
            value == EXIT_CORE_LOAD_FAILED -> "exit code 92 (MaaCore load failed)"
            value == EXIT_EXEC_FAILED -> "exit code 127 (exec failed)"
            else -> "exit code $value"
        }
    }

    companion object {
        const val REASON_SHUTDOWN = 1
        const val REASON_CRASH_HANG = 2
        const val REASON_HANG = 3
        const val REASON_KILLED = 4
        const val EXIT_UNCAUGHT = 1
        const val EXIT_LAUNCH_FAILED = 90
        const val EXIT_HOOK_UNSUPPORTED = 91
        const val EXIT_CORE_LOAD_FAILED = 92
        const val EXIT_EXEC_FAILED = 127

        fun signalName(sig: Int): String = when (sig) {
            4 -> "SIGILL"
            5 -> "SIGTRAP"
            6 -> "SIGABRT"
            7 -> "SIGBUS"
            8 -> "SIGFPE"
            9 -> "SIGKILL"
            11 -> "SIGSEGV"
            15 -> "SIGTERM"
            31 -> "SIGSYS"
            else -> "sig_$sig"
        }
    }
}
