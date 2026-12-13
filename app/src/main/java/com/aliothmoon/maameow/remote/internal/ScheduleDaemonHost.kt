package com.aliothmoon.maameow.remote.internal

import android.os.Process
import com.aliothmoon.maameow.BuildConfig
import com.aliothmoon.maameow.remote.RemoteRuntimePaths
import com.aliothmoon.maameow.root.ScheduleWakeDaemon
import com.aliothmoon.maameow.root.ScheduleWakePlan
import com.aliothmoon.maameow.root.elevatedProcessName
import com.aliothmoon.maameow.third.Ln
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption

/**
 * 提权进程侧管理定时唤醒守护进程：写入计划文件并直接拉起独立子进程（不经 Shizuku 追踪，App 退出后继续存活）
 */
object ScheduleDaemonHost {
    private const val TAG = "ScheduleDaemonHost"
    private const val PROCESS_SUFFIX = "sched_daemon"
    private const val GRACEFUL_EXIT_WAIT_MS = 2_000L
    private const val LOCK_RELEASE_WAIT_MS = 3_000L
    private val SETSID = File("/system/bin/setsid")

    private data class Running(val pid: Int, val version: Long)

    @Synchronized
    fun sync(planText: String?): Boolean {
        val plan = planText?.let(ScheduleWakePlan::parse)
        if (plan == null) {
            Ln.w("$TAG: rejected plan")
            return false
        }
        val dir = File(RemoteRuntimePaths.RUNTIME_DIR, ScheduleWakePlan.dirName(plan.userId))
        val planFile = File(dir, ScheduleWakePlan.PLAN_FILE)
        if (plan.entries.isEmpty()) {
            if (planFile.exists() && !planFile.delete()) Ln.w("$TAG: delete plan failed")
            return true
        }
        if (!dir.isDirectory && !dir.mkdirs()) {
            Ln.w("$TAG: mkdir failed: $dir")
            return false
        }
        val old = running(dir)
        // 计划内容未变时不重复写盘，避免无谓唤醒守护进程
        if (old?.version == plan.versionCode && runCatching { planFile.readText() }.getOrNull() == planText) {
            return true
        }
        if (!writeAtomic(planFile, planText)) return false
        if (old != null && old.version != plan.versionCode) replace(old, plan.userId, dir)
        if (!isLockHeld(dir)) spawn(plan, dir)
        return true
    }

    private fun processName(userId: Int) = elevatedProcessName(BuildConfig.APPLICATION_ID, PROCESS_SUFFIX, userId)

    /** 等待旧版守护进程读到新计划后自行退出；超时仍未释放锁则核对进程名后强杀（防止 PID 复用误杀） */
    private fun replace(old: Running, userId: Int, dir: File) {
        Ln.i("$TAG: replacing daemon pid=${old.pid} version=${old.version}")
        if (pollUntil(GRACEFUL_EXIT_WAIT_MS) { !isLockHeld(dir) }) return
        if (old.pid <= 0 || cmdlineName(old.pid) != processName(userId)) {
            Ln.w("$TAG: pid=${old.pid} is not the daemon, skip kill")
            return
        }
        Process.killProcess(old.pid)
        if (!pollUntil(LOCK_RELEASE_WAIT_MS) { !isLockHeld(dir) }) Ln.w("$TAG: old daemon still holds the lock")
    }

    private fun isLockHeld(dir: File): Boolean {
        val lockFile = File(dir, ScheduleWakePlan.LOCK_FILE)
        if (!lockFile.exists()) return false
        return runCatching {
            FileChannel.open(lockFile.toPath(), StandardOpenOption.WRITE).use { channel ->
                val lock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                }
                lock?.release()
                lock == null
            }
        }.getOrDefault(false)
    }

    private fun running(dir: File): Running? {
        if (!isLockHeld(dir)) return null
        val state = runCatching {
            File(dir, ScheduleWakePlan.LOCK_FILE).readText().trim().split(' ')
        }.getOrDefault(emptyList())
        return Running(state.getOrNull(0)?.toIntOrNull() ?: -1, state.getOrNull(1)?.toLongOrNull() ?: -1L)
    }

    /** --nice-name 会改写 argv0，取 cmdline 首段核对进程名 */
    private fun cmdlineName(pid: Int): String? = runCatching {
        File("/proc/$pid/cmdline").readBytes().let { bytes ->
            val end = bytes.indexOf(0.toByte()).let { if (it < 0) bytes.size else it }
            String(bytes, 0, end, Charsets.UTF_8)
        }
    }.getOrNull()

    private fun writeAtomic(target: File, text: String): Boolean = runCatching {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(text)
        check(tmp.renameTo(target)) { "rename failed" }
    }.onFailure { Ln.w("$TAG: write plan failed: ${it.message}") }.isSuccess

    private fun spawn(plan: ScheduleWakePlan, dir: File) {
        val log = File(RemoteRuntimePaths.RUNTIME_DIR, ScheduleWakePlan.logFileName(plan.userId))
        val useSetsid = SETSID.canExecute()
        val command = buildList {
            // 独立 session，避免收到父进程组的信号
            if (useSetsid) add(SETSID.path)
            add("/system/bin/app_process")
            add("/system/bin")
            add("--nice-name=" + processName(plan.userId))
            add(ScheduleWakeDaemon::class.java.name)
            add("--dir=" + dir.absolutePath)
            add("--log=" + log.absolutePath)
        }
        runCatching {
            val devNull = File("/dev/null")
            val builder = ProcessBuilder(command)
                .redirectInput(devNull)
                .redirectOutput(devNull)
                // 仅用于捕获 JVM 启动期错误，运行期异常由守护进程自行记录
                .redirectError(ProcessBuilder.Redirect.appendTo(log))
            builder.environment().apply {
                put("CLASSPATH", plan.apkPath)
                remove("LD_LIBRARY_PATH")
                remove("LD_PRELOAD")
            }
            builder.start()
        }.onSuccess {
            Ln.i("$TAG: daemon spawned user=${plan.userId} entries=${plan.entries.size} setsid=$useSetsid")
        }.onFailure {
            Ln.w("$TAG: spawn daemon failed: ${it.message}")
        }
    }
}
