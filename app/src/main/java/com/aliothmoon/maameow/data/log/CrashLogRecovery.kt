package com.aliothmoon.maameow.data.log

import android.content.Context
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.domain.service.CrashRecoveryRecorder
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.utils.log.NativeLogLib
import com.aliothmoon.maameow.utils.log.RemoteLogRingSlots
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue

class CrashLogRecovery(
    context: Context,
    private val pathConfig: MaaPathConfig,
) : CrashRecoveryRecorder {

    private enum class Target { APP, CORE, REMOTE }

    private data class PendingCrash(
        val target: Target,
        val deadPid: Int,
        val processName: String,
        val diedAtMs: Long,
    )

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingQueue = ConcurrentLinkedQueue<PendingCrash>()
    private val recoveredKeys = Collections.synchronizedSet(LinkedHashSet<String>())

    override fun recordUnexpectedCoreDeath(deadPid: Int, diedAtMs: Long) {
        if (deadPid <= 0) return
        val item = PendingCrash(
            target = Target.CORE,
            deadPid = deadPid,
            processName = "${appContext.packageName}:maacore",
            diedAtMs = diedAtMs,
        )
        val srv = RemoteServiceManager.getInstanceOrNull()
        if (srv != null) {
            scope.launch { recoverOne(srv, item) }
        } else {
            pendingQueue.add(item)
        }
    }

    override fun recordUnexpectedRemoteDeath(deadPid: Int, diedAtMs: Long) {
        if (deadPid <= 0) return
        pendingQueue.add(
            PendingCrash(
                target = Target.REMOTE,
                deadPid = deadPid,
                processName = "${appContext.packageName}:",
                diedAtMs = diedAtMs,
            ),
        )
    }

    override fun recordSelfNativeCrash(deadPid: Int, processName: String, diedAtMs: Long) {
        if (deadPid <= 0) return
        val target = if (processName.endsWith(":maacore")) Target.CORE else Target.APP
        val item = PendingCrash(target, deadPid, processName, diedAtMs)
        val srv = RemoteServiceManager.getInstanceOrNull()
        if (srv != null) {
            scope.launch { recoverOne(srv, item) }
        } else {
            pendingQueue.add(item)
        }
    }

    override fun onRemoteConnected(service: RemoteService) {
        if (pendingQueue.isEmpty()) return
        scope.launch {
            val currentRemotePid = runCatching { service.pid() }.getOrDefault(0)
            val deferred = ArrayList<PendingCrash>()
            while (true) {
                val item = pendingQueue.poll() ?: break
                if (item.target == Target.REMOTE && item.deadPid == currentRemotePid) {
                    continue
                }
                if (!recoverOne(service, item)) {
                    deferred.add(item)
                }
            }
            deferred.forEach { pendingQueue.add(it) }
        }
    }

    private fun recoverOne(service: RemoteService, item: PendingCrash): Boolean {
        val dedupKey = "${item.target}:${item.deadPid}:${item.diedAtMs / 60_000L}"
        if (!recoveredKeys.add(dedupKey)) return true

        val sinceMs = (item.diedAtMs - LOOKBACK_MS).coerceAtLeast(0L)
        val dump = runCatching {
            service.dumpCrashLog(item.deadPid, item.processName, sinceMs)
        }.onFailure {
            Timber.w(it, "dumpCrashLog failed for %s pid=%d", item.target, item.deadPid)
            recoveredKeys.remove(dedupKey)
        }.getOrNull() ?: return false

        if (dump.isBlank()) return true

        val block = buildString {
            append("\n========== Recovered Native Crash (")
            append(item.target.name.lowercase())
            append(" pid=").append(item.deadPid)
            append(" proc=").append(item.processName)
            append(") ==========\n")
            append(dump)
            if (!dump.endsWith('\n')) append('\n')
            append("========== End Recovered Native Crash ==========\n")
        }

        appendToTargetLog(item.target, block)
        Timber.w("Recovered native crash log for %s pid=%d (%d bytes)", item.target, item.deadPid, dump.length)
        return true
    }

    private fun appendToTargetLog(target: Target, content: String) {
        when (target) {
            Target.APP -> {
                if (NativeLogLib.isInitialized()) {
                    NativeLogLib.writeRaw(content)
                } else {
                    appendFile(File(pathConfig.debugDir, "error_logs/error.log"), content)
                }
            }

            Target.CORE -> appendFile(File(pathConfig.debugDir, "logcat/core/core.log"), content)
            Target.REMOTE -> {
                val remoteDir = File(pathConfig.debugDir, "logcat/remote")
                appendFile(RemoteLogRingSlots.newestSlotFile(remoteDir), content)
            }
        }
    }

    private fun appendFile(file: File, content: String) {
        runCatching {
            file.parentFile?.mkdirs()
            FileOutputStream(file, true).use { it.write(content.toByteArray(Charsets.UTF_8)) }
        }.onFailure { Timber.w(it, "append recovered crash log failed: %s", file.absolutePath) }
    }

    private companion object {
        const val LOOKBACK_MS = 10_000L
    }
}
