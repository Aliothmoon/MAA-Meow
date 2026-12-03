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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import androidx.core.content.edit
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
        val exit: String = "",
    )

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingQueue = ConcurrentLinkedQueue<PendingCrash>()
    private val dedupLock = Any()
    private val prefs by lazy { appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val inFlightKeys = HashSet<String>()

    override fun recordUnexpectedCoreDeath(deadPid: Int, diedAtMs: Long, exit: String) {
        if (deadPid <= 0) return
        val item = PendingCrash(
            target = Target.CORE,
            deadPid = deadPid,
            processName = WORKER_PROCESS,
            diedAtMs = diedAtMs,
            exit = exit,
        )
        val srv = RemoteServiceManager.getInstanceOrNull()
        if (srv != null) {
            scope.launch { recoverOne(srv, item, retryOnEmpty = true) }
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
        val item = PendingCrash(Target.APP, deadPid, processName, diedAtMs)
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

    private suspend fun recoverOne(
        service: RemoteService,
        item: PendingCrash,
        retryOnEmpty: Boolean = false,
    ): Boolean {
        val dedupKey = "${item.target}:${item.deadPid}"
        if (!tryClaimRecovery(dedupKey)) return true

        val sinceMs = (item.diedAtMs - LOOKBACK_MS).coerceAtLeast(0L)
        var dump = runCatching {
            service.dumpCrashLog(item.deadPid, item.processName, sinceMs)
        }.onFailure {
            Timber.w(it, "dumpCrashLog failed for %s pid=%d", item.target, item.deadPid)
            releaseClaim(dedupKey)
        }.getOrNull() ?: return false

        if (dump.isBlank() && retryOnEmpty) {
            delay(TOMBSTONE_RETRY_DELAY_MS)
            dump = runCatching {
                service.dumpCrashLog(item.deadPid, item.processName, sinceMs)
            }.onFailure {
                Timber.w(it, "dumpCrashLog retry failed for %s pid=%d", item.target, item.deadPid)
                releaseClaim(dedupKey)
            }.getOrNull() ?: return false
        }

        if (dump.isBlank() && item.exit.isEmpty()) {
            // 未捞到不写持久水位，避免 crash_dump 尚未写完时永久跳过后续补捞
            releaseClaim(dedupKey)
            return true
        }

        markRecovered(dedupKey)

        val block = buildString {
            append("\n========== Recovered Native Crash (")
            append(item.target.name.lowercase())
            append(" pid=").append(item.deadPid)
            append(" proc=").append(item.processName)
            append(") ==========\n")
            // worker 被宿主杀掉（卡死）或正常退出码时没有 tombstone，退出方式本身就是线索
            if (item.exit.isNotEmpty()) append("exit: ").append(item.exit).append('\n')
            append(dump)
            if (dump.isNotEmpty() && !dump.endsWith('\n')) append('\n')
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

    private fun tryClaimRecovery(key: String): Boolean = synchronized(dedupLock) {
        if (key in inFlightKeys) return false
        val persisted = loadPersistedKeys()
        if (key in persisted) return false
        inFlightKeys.add(key)
        true
    }

    private fun markRecovered(key: String) = synchronized(dedupLock) {
        inFlightKeys.remove(key)
        val updated = LinkedHashSet(loadPersistedKeys())
        updated.add(key)
        while (updated.size > MAX_PERSISTED_KEYS) {
            updated.remove(updated.first())
        }
        runCatching {
            prefs.edit(commit = true) { putString(KEY_RECOVERED, updated.joinToString(",")) }
        }
    }

    private fun releaseClaim(key: String) = synchronized(dedupLock) {
        inFlightKeys.remove(key)
    }

    private fun loadPersistedKeys(): List<String> = runCatching {
        prefs.getString(KEY_RECOVERED, null)
            ?.split(',')
            ?.filter { it.isNotBlank() }
            .orEmpty()
    }.getOrDefault(emptyList())

    private companion object {
        const val PREFS = "crash_log_recovery"
        const val KEY_RECOVERED = "recovered_keys"
        const val MAX_PERSISTED_KEYS = 24
        const val LOOKBACK_MS = 10_000L
        const val TOMBSTONE_RETRY_DELAY_MS = 600L
        const val WORKER_PROCESS = "libmaacore_worker.so"
    }
}
