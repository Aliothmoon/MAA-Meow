package com.aliothmoon.maameow.remote.internal

import com.aliothmoon.maameow.third.Ln
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 替已死亡进程从 logd 事后回捞系统日志、原生崩溃 tombstone 块及按需 SELinux avc 拒绝
 *
 * 所有过滤均按目标 PID/包名收缩，不把无关应用日志带出设备
 */
internal object SystemLogDump {

    private const val TAG = "SystemLogDump"
    private const val WAIT_SECONDS = 10L

    fun dump(sinceMs: Long, untilMs: Long, pid: Int, processPrefix: String): String {
        val since = formatEpochSince(sinceMs)
        val process = runCatching {
            ProcessBuilder("logcat", "-d", "-b", "default", "-b", "events", "-v", "epoch", "-t", since)
                .redirectErrorStream(true)
                .start()
        }.getOrElse {
            Ln.w("$TAG: start logcat failed", it)
            return "# logcat start failed: ${it.message}"
        }
        return try {
            val result = process.inputStream.bufferedReader().useLines { lines ->
                SystemLogFilter.filter(lines, pid, processPrefix, untilMs)
            }
            if (!process.waitFor(WAIT_SECONDS, TimeUnit.SECONDS)) process.destroy()
            result.render(sinceMs, untilMs)
        } catch (e: Exception) {
            Ln.w("$TAG: read logcat failed", e)
            process.destroy()
            "# logcat read failed: ${e.message}"
        }
    }

    fun dumpCrashLog(deadPid: Int, processName: String, sinceMs: Long): String {
        if (deadPid <= 0 && processName.isBlank()) return ""
        val cmd = ArrayList<String>(9).apply {
            add("logcat")
            add("-d")
            add("-b")
            add("default")
            add("-v")
            add("epoch")
            if (sinceMs > 0L) {
                add("-t")
                add(formatEpochSince(sinceMs))
            }
        }
        val process = runCatching {
            ProcessBuilder(cmd).redirectErrorStream(true).start()
        }.getOrElse {
            Ln.w("$TAG: start crash logcat failed", it)
            return ""
        }
        return try {
            val extracted = process.inputStream.bufferedReader().useLines { lines ->
                CrashLogFilter.extract(lines, deadPid, processName)
            }
            if (!process.waitFor(WAIT_SECONDS, TimeUnit.SECONDS)) process.destroy()
            extracted
        } catch (e: Exception) {
            Ln.w("$TAG: read crash logcat failed", e)
            process.destroy()
            ""
        }
    }

    fun dumpAvcDenied(packageName: String, pids: IntArray, maxLines: Int = 50): String {
        if (packageName.isBlank() && pids.isEmpty()) return ""
        val process = runCatching {
            ProcessBuilder("logcat", "-d", "-b", "default", "-v", "threadtime", "-e", "avc:")
                .redirectErrorStream(true)
                .start()
        }.getOrElse {
            Ln.w("$TAG: start avc logcat failed", it)
            return ""
        }
        return try {
            val extracted = process.inputStream.bufferedReader().useLines { lines ->
                AvcDeniedFilter.extract(lines, packageName, pids, maxLines)
            }
            if (!process.waitFor(WAIT_SECONDS, TimeUnit.SECONDS)) process.destroy()
            extracted
        } catch (e: Exception) {
            Ln.w("$TAG: read avc logcat failed", e)
            process.destroy()
            ""
        }
    }

    private fun formatEpochSince(sinceMs: Long): String =
        String.format(Locale.US, "%d.%03d", sinceMs / 1000, sinceMs % 1000)
}

internal object SystemLogFilter {

    private const val MAX_LINES = 300
    private val KILL = Regex("kill", RegexOption.IGNORE_CASE)

    class Result(val kept: List<String>, val otherKills: Int, val scanned: Int) {
        fun render(sinceMs: Long, untilMs: Long): String = buildString {
            append("# window ").append(sinceMs).append("..").append(untilMs)
            append(", scanned ").append(scanned)
            append(", kept ").append(kept.size)
            append(", other kill lines ").append(otherKills).append('\n')
            kept.forEach { append(it).append('\n') }
        }
    }

    /** [lines] 须按时间排好，越过 [untilMs] 即停 */
    fun filter(
        lines: Sequence<String>,
        pid: Int,
        processPrefix: String,
        untilMs: Long,
        maxLines: Int = MAX_LINES,
    ): Result {
        // 整数匹配：1234 不命中 12345
        val pidToken = Regex("""\b$pid\b""")
        val kept = ArrayDeque<String>()
        var otherKills = 0
        var scanned = 0
        for (line in lines) {
            val at = epochMs(line)
            if (at != null && at > untilMs) break
            scanned++
            if (processPrefix in line || pidToken.containsMatchIn(line)) {
                kept.addLast(line)
                // 离死亡越近越要紧，超了丢最早的
                if (kept.size > maxLines) kept.removeFirst()
            } else if (KILL.containsMatchIn(line)) {
                otherKills++
            }
        }
        return Result(kept.toList(), otherKills, scanned)
    }

    /** `-v epoch` 行首是「秒.毫秒」，分隔线等解析不了的返回 null */
    internal fun epochMs(line: String): Long? {
        val token = line.trimStart().substringBefore(' ')
        val seconds = token.substringBefore('.').toLongOrNull() ?: return null
        val millis = token.substringAfter('.', "").take(3).padEnd(3, '0').toLongOrNull() ?: 0L
        return seconds * 1000 + millis
    }
}

/** 按死者 PID 与 crash_dump64 tombstone 块提取原生崩溃栈 */
internal object CrashLogFilter {

    private const val MAX_LOOKBACK_LINES = 16
    private const val MAX_OUTPUT_LINES = 500
    private const val TOMBSTONE_BANNER = "*** *** *** ***"

    private val HEADER_REGEX = Regex("""^\s*\d+\.\d+\s+(\d+)\s+\d+\s+([VDIWEFA])\s+([^:\s]+)\s*:\s?(.*)$""")
    private val CRASH_KEYWORDS = listOf(
        "Fatal signal",
        "FORTIFY",
        "Abort message",
        "CheckJNI",
        "scudo",
        "jemalloc",
        "SIGSEGV",
        "SIGABRT",
        "SIGBUS",
        "SIGFPE",
        "SIGTRAP",
        "Fatal exception",
    )

    fun extract(
        lines: Sequence<String>,
        deadPid: Int,
        processName: String,
        maxLines: Int = MAX_OUTPUT_LINES,
    ): String {
        val pidHeaderRegex = if (deadPid > 0) Regex("""\bpid:\s*$deadPid\b""") else null
        val procMarker = if (processName.isNotBlank()) ">>> $processName <<<" else null

        val output = ArrayList<String>()
        val lookbackByDumpPid = HashMap<Int, ArrayDeque<String>>()
        val activeDumpPids = HashSet<Int>()

        fun emit(line: String): Boolean {
            if (output.size >= maxLines) return false
            output.add(line)
            return true
        }

        for (line in lines) {
            if (output.size >= maxLines) break
            val m = HEADER_REGEX.matchEntire(line) ?: continue
            val linePid = m.groupValues[1].toIntOrNull() ?: continue
            val level = m.groupValues[2][0]
            val tag = m.groupValues[3]
            val msg = m.groupValues[4]

            if (tag == "DEBUG") {
                val isBanner = msg.startsWith(TOMBSTONE_BANNER)
                if (isBanner) {
                    activeDumpPids.remove(linePid)
                    val q = lookbackByDumpPid.getOrPut(linePid) { ArrayDeque() }
                    q.clear()
                    q.addLast(line)
                    continue
                }

                if (linePid in activeDumpPids) {
                    emit(line)
                    continue
                }

                val matchedTarget = (pidHeaderRegex != null && pidHeaderRegex.containsMatchIn(msg)) ||
                    (deadPid <= 0 && procMarker != null && procMarker in msg) ||
                    (pidHeaderRegex == null && processName.isNotBlank() && processName in msg && "pid:" in msg)

                if (matchedTarget) {
                    activeDumpPids.add(linePid)
                    lookbackByDumpPid.remove(linePid)?.forEach { emit(it) }
                    emit(line)
                } else {
                    val q = lookbackByDumpPid.getOrPut(linePid) { ArrayDeque() }
                    q.addLast(line)
                    if (q.size > MAX_LOOKBACK_LINES) q.removeFirst()
                }
                continue
            }

            if (linePid in activeDumpPids) {
                activeDumpPids.remove(linePid)
            }

            if (deadPid > 0 && linePid == deadPid) {
                val isFatalOrAbort = level == 'F' ||
                    (level == 'E' && (tag == "libc" || tag == "linker" || tag == "art")) ||
                    CRASH_KEYWORDS.any { msg.contains(it, ignoreCase = true) }
                if (isFatalOrAbort) {
                    emit(line)
                }
            }
        }

        return if (output.isEmpty()) "" else output.joinToString("\n")
    }
}

internal object AvcDeniedFilter {

    private val AVC_REGEX = Regex("""avc:\s+denied""")

    fun extract(
        lines: Sequence<String>,
        packageName: String,
        pids: IntArray,
        maxLines: Int = 50,
    ): String {
        val pidMatchers = pids.filter { it > 0 }.flatMap {
            listOf(Regex("""^\s*\S+\s+\S+\s+$it\s"""), Regex("""\bpid=$it\b"""))
        }
        val seen = LinkedHashSet<String>()
        val kept = ArrayList<String>()

        for (line in lines) {
            if (kept.size >= maxLines) break
            val avcMatch = AVC_REGEX.find(line) ?: continue
            val belongs = (packageName.isNotBlank() && packageName in line) ||
                pidMatchers.any { it.containsMatchIn(line) }
            if (!belongs) continue
            val dedupKey = line.substring(avcMatch.range.first)
            if (seen.add(dedupKey)) {
                kept.add(line)
            }
        }
        return if (kept.isEmpty()) "" else kept.joinToString("\n")
    }
}
