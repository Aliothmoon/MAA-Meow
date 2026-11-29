package com.aliothmoon.maameow.remote.recovery

import android.net.LocalServerSocket
import android.system.ErrnoException
import android.system.OsConstants
import com.aliothmoon.maameow.third.Ln
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit

fun interface RecoveryLease : Closeable

fun interface RecoveryLeaseAcquirer {
    fun acquire(socketName: String, fallbackLockFile: File, timeoutMs: Long): RecoveryLease?

    fun acquire(socketName: String, fallbackLockFile: File): RecoveryLease? =
        acquire(socketName, fallbackLockFile, DEFAULT_TIMEOUT_MS)

    companion object {
        const val DEFAULT_TIMEOUT_MS = 2_500L
    }
}

/** 优先抽象命名空间 Socket，SELinux 拒绝时降级文件锁 */
object DefaultRecoveryLeaseAcquirer : RecoveryLeaseAcquirer {
    private const val TAG = "RecoveryLease"
    private const val POLL_INTERVAL_MS = 25L

    override fun acquire(
        socketName: String,
        fallbackLockFile: File,
        timeoutMs: Long,
    ): RecoveryLease? {
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
        return acquireAbstractSocketOrFallback(socketName, fallbackLockFile, deadlineNs)
    }

    private fun acquireAbstractSocketOrFallback(
        socketName: String,
        fallbackLockFile: File,
        deadlineNs: Long,
    ): RecoveryLease? {
        while (true) {
            try {
                val socket = LocalServerSocket(socketName)
                return object : RecoveryLease {
                    override fun close() {
                        runCatching { socket.close() }
                    }
                }
            } catch (e: Throwable) {
                if (!isAddressInUse(e)) {
                    Ln.w("$TAG: abstract socket '$socketName' unavailable (${e.message}), falling back to file lock")
                    return acquireFileLock(fallbackLockFile, deadlineNs)
                }
                if (System.nanoTime() >= deadlineNs) {
                    Ln.w("$TAG: timed out waiting for socket lease '$socketName'")
                    return null
                }
                sleepQuietly(POLL_INTERVAL_MS)
            }
        }
    }

    internal fun acquireFileLock(lockFile: File, deadlineNs: Long): RecoveryLease? {
        val parent = lockFile.parentFile
        if (parent != null && !parent.exists()) {
            runCatching { parent.mkdirs() }
        }
        val channel = try {
            FileChannel.open(
                lockFile.toPath(),
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
                StandardOpenOption.CREATE,
            )
        } catch (e: Throwable) {
            Ln.w("$TAG: open fallback lock ${lockFile.absolutePath} failed: ${e.message}")
            return null
        }

        while (true) {
            try {
                val lock = channel.tryLock(0L, Long.MAX_VALUE, false)
                if (lock != null) {
                    return object : RecoveryLease {
                        override fun close() {
                            runCatching { lock.release() }
                            runCatching { channel.close() }
                        }
                    }
                }
            } catch (_: OverlappingFileLockException) {
            } catch (e: Throwable) {
                Ln.w("$TAG: tryLock ${lockFile.absolutePath} failed: ${e.message}")
                runCatching { channel.close() }
                return null
            }

            if (System.nanoTime() >= deadlineNs) {
                Ln.w("$TAG: timed out waiting for file lease ${lockFile.absolutePath}")
                runCatching { channel.close() }
                return null
            }
            sleepQuietly(POLL_INTERVAL_MS)
        }
    }

    internal fun isAddressInUse(error: Throwable): Boolean {
        var cur: Throwable? = error
        while (cur != null) {
            if (cur is ErrnoException && cur.errno == OsConstants.EADDRINUSE) {
                return true
            }
            if (cur is IOException) {
                val msg = cur.message.orEmpty()
                if (msg.contains("Address already in use", ignoreCase = true) ||
                    msg.contains("EADDRINUSE", ignoreCase = true)
                ) {
                    return true
                }
            }
            cur = cur.cause
        }
        return false
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
