package com.aliothmoon.maameow.maa

import android.os.SystemClock
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** `dumpsys input` 实时 InputDispatcher 状态快照（仅布尔/整型与 verifier 指针映射，不含窗口名与坐标） */
data class InputDispatcherSnapshot(
    val dispatchEnabled: Boolean? = null,
    val dispatchFrozen: Boolean? = null,
    val inputFilterEnabled: Boolean? = null,
    val focusedDisplayId: Int? = null,
    val verifierFound: Boolean = false,
    val verifierSummary: String? = null,
    val stuckPointerIds: List<Int> = emptyList(),
) {
    fun toCompactLog(): String? {
        val parts = mutableListOf<String>()
        dispatchEnabled?.let { parts += "dispatchEnabled=$it" }
        dispatchFrozen?.let { parts += "frozen=$it" }
        inputFilterEnabled?.let { parts += "filter=$it" }
        focusedDisplayId?.let { parts += "focusedDisplay=$it" }
        if (verifierFound) {
            parts += "verifier=${verifierSummary ?: "empty"}"
        } else if (parts.isNotEmpty()) {
            parts += "verifier=absent"
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }
}

object InputVerifierDump {

    private const val MAX_ANDROID_POINTER_ID = 31
    private const val INJECTED_DEVICE_ID = -1 // VIRTUAL_KEYBOARD_ID
    private const val MAX_DUMPSYS_LINES = 20_000

    private val DISPATCH_ENABLED_REGEX = Regex("""^DispatchEnabled:\s*(true|false)\b""")
    private val DISPATCH_FROZEN_REGEX = Regex("""^DispatchFrozen:\s*(true|false)\b""")
    private val INPUT_FILTER_REGEX = Regex("""^InputFilterEnabled:\s*(true|false)\b""")
    private val FOCUSED_DISPLAY_REGEX = Regex("""^FocusedDisplayId:\s*(-?\d+)\b""")
    private val VERIFIER_LINE_REGEX = Regex("""^Verifier\s+on\s+(-?\d+)\s*:\s*(.*)$""")
    private val DEVICE_ENTRY_REGEX = Regex("""(?:DeviceId\(\s*(-?\d+)\s*\)|(-?\d+))\s*:\s*\{([^}]*)\}""")
    private val INT_TOKEN_REGEX = Regex("""-?\d+""")

    @JvmStatic
    fun parseDump(dump: String, displayId: Int): InputDispatcherSnapshot =
        parseLines(dump.lineSequence(), displayId)

    /** 只取首段实时 Input Dispatcher State，跳过后续 ANR 历史段 */
    fun parseLines(lines: Sequence<String>, displayId: Int): InputDispatcherSnapshot {
        var dispatchEnabled: Boolean? = null
        var dispatchFrozen: Boolean? = null
        var inputFilterEnabled: Boolean? = null
        var focusedDisplayId: Int? = null
        var verifierFound = false
        var verifierSummary: String? = null
        var stuckPointers: List<Int> = emptyList()

        var sawHeader = false
        var inDispatcher = false
        var sawDispatcherField = false

        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue

            if (trimmed.startsWith("Input Dispatcher State at time of last ANR:")) {
                if (inDispatcher || sawHeader) break
                continue
            }
            if (trimmed == "Input Dispatcher State:") {
                if (sawHeader) break
                sawHeader = true
                inDispatcher = true
                continue
            }

            if (!inDispatcher) {
                if (DISPATCH_ENABLED_REGEX.containsMatchIn(trimmed) || VERIFIER_LINE_REGEX.containsMatchIn(trimmed)) {
                    inDispatcher = true
                } else {
                    continue
                }
            }

            if (sawDispatcherField && isPostVerifierSection(trimmed)) {
                break
            }

            DISPATCH_ENABLED_REGEX.find(trimmed)?.let {
                dispatchEnabled = it.groupValues[1] == "true"
                sawDispatcherField = true
                continue
            }
            DISPATCH_FROZEN_REGEX.find(trimmed)?.let {
                dispatchFrozen = it.groupValues[1] == "true"
                sawDispatcherField = true
                continue
            }
            INPUT_FILTER_REGEX.find(trimmed)?.let {
                inputFilterEnabled = it.groupValues[1] == "true"
                sawDispatcherField = true
                continue
            }
            FOCUSED_DISPLAY_REGEX.find(trimmed)?.let {
                focusedDisplayId = it.groupValues[1].toIntOrNull()
                sawDispatcherField = true
                continue
            }

            VERIFIER_LINE_REGEX.find(trimmed)?.let { m ->
                sawDispatcherField = true
                val targetDisplay = m.groupValues[1].toIntOrNull()
                if (targetDisplay == displayId) {
                    verifierFound = true
                    val rawValue = m.groupValues[2]
                    val deviceMap = parseVerifierDeviceMap(rawValue)
                    verifierSummary = formatVerifierSummary(rawValue, deviceMap)
                    stuckPointers = deviceMap[INJECTED_DEVICE_ID]
                        ?.filter { it in 0..MAX_ANDROID_POINTER_ID }
                        ?.distinct()
                        ?.sorted()
                        ?.take(TouchPointerSequence.MAX_CONTACTS)
                        ?: emptyList()
                }
            }
        }

        return InputDispatcherSnapshot(
            dispatchEnabled = dispatchEnabled,
            dispatchFrozen = dispatchFrozen,
            inputFilterEnabled = inputFilterEnabled,
            focusedDisplayId = focusedDisplayId,
            verifierFound = verifierFound,
            verifierSummary = verifierSummary,
            stuckPointerIds = stuckPointers,
        )
    }

    internal fun parseVerifierDeviceMap(raw: String): Map<Int, List<Int>> {
        val result = LinkedHashMap<Int, List<Int>>()
        for (m in DEVICE_ENTRY_REGEX.findAll(raw)) {
            val deviceIdStr = m.groupValues[1].ifEmpty { m.groupValues[2] }
            val deviceId = deviceIdStr.toIntOrNull() ?: continue
            val pointers = INT_TOKEN_REGEX.findAll(m.groupValues[3])
                .mapNotNull { it.value.toIntOrNull() }
                .distinct()
                .sorted()
                .toList()
            result[deviceId] = pointers
        }
        return result
    }

    private fun formatVerifierSummary(raw: String, deviceMap: Map<Int, List<Int>>): String {
        if (deviceMap.isEmpty()) {
            return if (raw.trim() == "{}") "empty" else "unparsed"
        }
        return deviceMap.entries
            .sortedBy { it.key }
            .joinToString(";") { (devId, pointers) ->
                "dev($devId):[${pointers.joinToString(",")}]"
            }
    }

    internal fun isPostVerifierSection(trimmedLine: String): Boolean =
        trimmedLine.startsWith("RecentQueue:") ||
            trimmedLine.startsWith("PendingEvent:") ||
            trimmedLine.startsWith("InboundQueue:")

    /** 流式采样 dumpsys input，读到 RecentQueue 即停，避免前面窗口列表过大截断 Verifier 行 */
    @JvmStatic
    @JvmOverloads
    fun captureSnapshot(displayId: Int, timeoutMs: Long = 1_200L): InputDispatcherSnapshot? {
        if (timeoutMs <= 50L) return null
        val deadlineMs = SystemClock.elapsedRealtime() + timeoutMs
        var process: Process? = null
        return try {
            process = ProcessBuilder("dumpsys", "input").redirectErrorStream(true).start()
            val proc = process
            val parsed = AtomicReference<InputDispatcherSnapshot?>(null)
            val reader = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { br ->
                        val boundedLines = generateSequence { br.readLine() }.take(MAX_DUMPSYS_LINES)
                        parsed.set(parseLines(boundedLines, displayId))
                    }
                }
                proc.destroyForcibly()
            }.apply {
                name = "input-verifier-dumpsys"
                isDaemon = true
                start()
            }

            val remaining = (deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(50L)
            reader.join(remaining)
            if (reader.isAlive) {
                proc.destroyForcibly()
                reader.join(100L)
            } else {
                proc.waitFor(50L, TimeUnit.MILLISECONDS)
                proc.destroyForcibly()
            }

            val snapshot = parsed.get() ?: return null
            if (snapshot.toCompactLog() == null) null else snapshot
        } catch (_: Exception) {
            process?.destroyForcibly()
            null
        }
    }
}
