package com.aliothmoon.maameow.remote.internal

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process as OsProcess
import android.os.SystemClock
import android.view.Display
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal enum class DismissEvent(val label: String) {
    ERROR("error"),
    SUCCEEDED("succeeded"),
    CANCELLED("cancelled"),
}

/**
 * 框架侧 IKeyguardDismissCallback 的手工 Binder 代理
 * 避免引入隐藏类副本；仅记录事件，供冷唤醒期间识别被系统取消/报错的 dismissKeyguard
 */
internal class KeyguardDismissWatcher(
    private val onEvent: (DismissEvent) -> Unit,
) {
    private val last = AtomicReference<DismissEvent?>(null)
    private val retryable = AtomicReference<DismissEvent?>(null)

    val lastEvent: DismissEvent? get() = last.get()

    /** 取走并清空一次可重试的失败回调（error / cancelled），避免重复触发 */
    fun consumeRetryable(): DismissEvent? = retryable.getAndSet(null)

    private val binder = object : Binder() {
        init {
            attachInterface(null, DESCRIPTOR)
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            val event = when (code) {
                txError -> DismissEvent.ERROR
                txSucceeded -> DismissEvent.SUCCEEDED
                txCancelled -> DismissEvent.CANCELLED
                else -> return super.onTransact(code, data, reply, flags)
            }
            data.enforceInterface(DESCRIPTOR)
            record(event)
            return true
        }
    }

    val proxy: Any? = runCatching {
        val iface = Class.forName(DESCRIPTOR)
        Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { proxy, method, args ->
            when (method.name) {
                "asBinder" -> binder
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                "toString" -> "KeyguardDismissWatcher"
                else -> null
            }
        }
    }.getOrNull()

    private fun record(event: DismissEvent) {
        last.set(event)
        if (event == DismissEvent.ERROR || event == DismissEvent.CANCELLED) {
            retryable.set(event)
        }
        onEvent(event)
    }

    private companion object {
        const val DESCRIPTOR = "com.android.internal.policy.IKeyguardDismissCallback"

        private val stubClass: Class<*>? = runCatching { Class.forName("$DESCRIPTOR\$Stub") }.getOrNull()

        private fun resolveTx(fieldName: String, fallback: Int): Int = runCatching {
            val field = stubClass?.getDeclaredField(fieldName) ?: return fallback
            field.isAccessible = true
            field.getInt(null)
        }.getOrDefault(fallback)

        val txError: Int = resolveTx("TRANSACTION_onDismissError", IBinder.FIRST_CALL_TRANSACTION)
        val txSucceeded: Int = resolveTx("TRANSACTION_onDismissSucceeded", IBinder.FIRST_CALL_TRANSACTION + 1)
        val txCancelled: Int = resolveTx("TRANSACTION_onDismissCancelled", IBinder.FIRST_CALL_TRANSACTION + 2)
    }
}

internal enum class SettleOutcome {
    READY_TO_INJECT,
    ALREADY_UNLOCKED,
    UNSUPPORTED,
}

/**
 * 等待 bouncer 就绪：期间提前解锁立刻放行，收到 dismissKeyguard 取消/报错时最多补请求一次
 * 不重试 PIN 注入，避免连续输错触发系统锁定
 */
internal fun awaitBouncerReady(
    initialSettleMs: Long,
    maxTotalMs: Long,
    pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    redismissDelayMs: Long = 300L,
    retrySettleMs: Long = 1_200L,
    clockMs: () -> Long = SystemClock::elapsedRealtime,
    sleep: (Long) -> Unit = Thread::sleep,
    isKeyguardLocked: () -> Boolean?,
    consumeRetryableDismiss: () -> DismissEvent?,
    retryDismiss: () -> Boolean,
    onRetry: (DismissEvent, Boolean) -> Unit,
): SettleOutcome {
    val startMs = clockMs()
    val hardDeadline = startMs + maxTotalMs.coerceAtLeast(0L)
    var targetMs = (startMs + initialSettleMs.coerceAtLeast(0L)).coerceAtMost(hardDeadline)
    var retried = false

    while (true) {
        when (isKeyguardLocked()) {
            false -> return SettleOutcome.ALREADY_UNLOCKED
            null -> return SettleOutcome.UNSUPPORTED
            true -> Unit
        }

        val failedEvent = consumeRetryableDismiss()
        if (failedEvent != null && !retried) {
            retried = true
            val pause = redismissDelayMs.coerceAtMost((hardDeadline - clockMs()).coerceAtLeast(0L))
            if (pause > 0L) sleep(pause)
            when (isKeyguardLocked()) {
                false -> return SettleOutcome.ALREADY_UNLOCKED
                null -> return SettleOutcome.UNSUPPORTED
                true -> Unit
            }
            val ok = retryDismiss()
            onRetry(failedEvent, ok)
            if (ok) {
                targetMs = (clockMs() + retrySettleMs).coerceAtMost(hardDeadline)
            }
        }

        val remaining = targetMs - clockMs()
        if (remaining <= 0L) break
        sleep(minOf(pollIntervalMs, remaining))
    }

    return when (isKeyguardLocked()) {
        false -> SettleOutcome.ALREADY_UNLOCKED
        null -> SettleOutcome.UNSUPPORTED
        true -> SettleOutcome.READY_TO_INJECT
    }
}

internal fun displayStateName(state: Int): String = when (state) {
    Display.STATE_UNKNOWN -> "UNKNOWN"
    Display.STATE_OFF -> "OFF"
    Display.STATE_ON -> "ON"
    Display.STATE_DOZE -> "DOZE"
    Display.STATE_DOZE_SUSPEND -> "DOZE_SUSPEND"
    Display.STATE_VR -> "VR"
    Display.STATE_ON_SUSPEND -> "ON_SUSPEND"
    else -> "STATE_$state"
}

/** 面板状态优先：isDisplayInteractive=true 时面板仍可能 OFF */
internal fun screenStateLabel(displayState: Int, screenOn: Boolean?): String = when (displayState) {
    Display.STATE_ON, Display.STATE_ON_SUSPEND, Display.STATE_VR -> "on"
    Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND -> "doze"
    Display.STATE_OFF -> "off"
    else -> when (screenOn) {
        true -> "on"
        false -> "off"
        null -> "unknown"
    }
}

private val DISPLAY_HEADER_REGEX = Regex("""Display: mDisplayId=(\d+)""")
private val CURRENT_FOCUS_REGEX = Regex("""mCurrentFocus=(null|Window\{[^}]*\})""")

/** vivo 的 hash 段写成 `包名:hash` */
private val WINDOW_TOKEN_REGEX = Regex("""Window\{\S+\s+u\d+\s+([^\s}]+)""")
private val SAFE_TOKEN_REGEX = Regex("""[^A-Za-z0-9._/$:-]""")
private val POLICY_KEYS = listOf(
    "screenState",
    "mScreenOnFully",
    "mAwake",
    "mKeyguardOccluded",
    "mShowingDream",
    "isStatusBarKeyguard",
)
private val POLICY_VALUE_REGEX = Regex("""\b(${POLICY_KEYS.joinToString("|")})=([A-Za-z0-9_]+)""")

/**
 * 从 dumpsys window policy / displays 摘出焦点窗口与屏幕策略状态，仅在解锁失败时调用
 * 焦点只保留不含空格的组件/类名片段，避免把通知或窗口标题带进遥测日志
 */
internal fun parseWindowFocusSummary(dumpsysPolicy: String, dumpsysDisplays: String): String? {
    val parts = mutableListOf<String>()
    val mainDisplay = mainDisplaySection(dumpsysDisplays)

    val focusMatch = (CURRENT_FOCUS_REGEX.find(mainDisplay)
        ?: CURRENT_FOCUS_REGEX.find(dumpsysDisplays))?.groupValues?.getOrNull(1)
    if (focusMatch != null) {
        val focus = if (focusMatch == "null") {
            "null"
        } else {
            val raw = WINDOW_TOKEN_REGEX.find(focusMatch)?.groupValues?.getOrNull(1) ?: "unknown"
            SAFE_TOKEN_REGEX.replace(raw, "").take(80).ifEmpty { "unknown" }
        }
        parts += "focus=$focus"
    }

    // Android 14+ mAwake 等字段迁入主屏 DisplayPolicy
    val seen = LinkedHashMap<String, String>()
    for (source in listOf(dumpsysPolicy, mainDisplay)) {
        for (m in POLICY_VALUE_REGEX.findAll(source)) {
            val key = m.groupValues[1]
            if (key !in seen) seen[key] = m.groupValues[2]
        }
    }
    for ((k, v) in seen) {
        parts += "$k=$v"
    }

    return parts.takeIf { it.isNotEmpty() }?.joinToString(", ")
}

/** 虚拟屏、厂商副屏可能排在主屏前面 */
private fun mainDisplaySection(displays: String): String {
    val headers = DISPLAY_HEADER_REGEX.findAll(displays).toList()
    val main = headers.indexOfFirst { it.groupValues[1] == "0" }
    if (main < 0) return displays
    val end = headers.getOrNull(main + 1)?.range?.first ?: displays.length
    return displays.substring(headers[main].range.first, end)
}

/** [biometrics] 取自最后一次校验 */
internal data class CredentialChecks(val count: Int, val biometrics: Boolean?)

private const val VERIFY_MARKER = "spBasedDoVerifyCredential"
private val BIOMETRICS_REGEX = Regex("""hasEnrolledBiometrics=(true|false)""")

internal fun parseCredentialChecks(lines: List<String>): CredentialChecks {
    val checks = lines.filter { VERIFY_MARKER in it }
    val biometrics = checks.lastOrNull()
        ?.let { BIOMETRICS_REGEX.find(it)?.groupValues?.get(1) }
        ?.toBooleanStrict()
    return CredentialChecks(checks.size, biometrics)
}

/**
 * AOSP LockSettingsService 每校验一次凭证打一行日志
 * 厂商可能裁掉，0 次是否可信要对照同机型成功样本
 */
internal fun captureCredentialChecks(sinceWallMs: Long, timeoutMs: Long = 1_000L): CredentialChecks? {
    val since = String.format(Locale.ROOT, "%d.%03d", sinceWallMs / 1000, sinceWallMs % 1000)
    val lines = mutableListOf<String>()
    val ok = streamLinesBounded(
        arrayOf("logcat", "-d", "-b", "main", "-b", "system", "-t", since, "-s", "LockSettingsService"),
        SystemClock.elapsedRealtime() + timeoutMs,
    ) { line ->
        synchronized(lines) { lines += line }
        false
    }
    if (!ok) return null
    return parseCredentialChecks(synchronized(lines) { lines.toList() })
}

/** 依次为 StatusBarKeyguardViewManager 与 KeyguardUpdateMonitor 的写法，靠前的优先 */
private val BOUNCER_KEYS = listOf(
    Regex("""isBouncerShowing\(\):\s*(true|false)"""),
    Regex("""\bm(?:Primary)?BouncerIsOrWillBeShowing[=:]\s*(true|false)"""),
    Regex("""\bm(?:Primary)?BouncerFullyShown[=:]\s*(true|false)"""),
)

private val STRONG_AUTH_REGEX = Regex("""\bstrongAuthFlags=([0-9a-fA-F]+)""")

/**
 * [bouncer] 没弹即上滑或 dismissKeyguard 没生效
 * [strongAuth] 十六进制标志，非 0 即有生物识别被停用，未必强制输密码
 */
internal data class KeyguardDump(val bouncer: Boolean?, val strongAuth: String?)

internal class KeyguardDumpParser {
    private val bouncer = arrayOfNulls<Boolean>(BOUNCER_KEYS.size)
    private var strongAuth: String? = null

    /** 最优先的 bouncer 字段与 strongAuth 都拿到即返回 true */
    @Synchronized
    fun feed(line: String): Boolean {
        for ((i, regex) in BOUNCER_KEYS.withIndex()) {
            if (bouncer[i] == null) regex.find(line)?.let { bouncer[i] = it.groupValues[1] == "true" }
        }
        if (strongAuth == null) strongAuth = STRONG_AUTH_REGEX.find(line)?.groupValues?.get(1)
        return bouncer[0] != null && strongAuth != null
    }

    @Synchronized
    fun result() = KeyguardDump(bouncer.firstOrNull { it != null }, strongAuth)
}

/** 会占用 SystemUI 主线程，只在解锁已经不顺时调 */
internal fun captureKeyguardDump(timeoutMs: Long = 1_500L): KeyguardDump {
    val parser = KeyguardDumpParser()
    streamLinesBounded(
        arrayOf("dumpsys", "activity", "service", "com.android.systemui/.SystemUIService"),
        SystemClock.elapsedRealtime() + timeoutMs,
        parser::feed,
    )
    return parser.result()
}

/** [by] 只分类别，不带第三方应用名 */
internal data class WakeRecord(val wallMs: Long, val by: String, val reason: String)

private val WAKE_LOG_REGEX = Regex(
    """^\s*(\d+)\.(\d{3})\s.*Waking up .*?from \S+ \((?:groupId=(\d+), )?uid=(\d+), reason=(\w+), details=(\S*)""",
)
private val LAST_WAKE_REGEX = Regex("""\bmLast(?:Global)?WakeTime=(\d+)""")
private const val WAKE_LOG_WINDOW_MS = 60_000L

/** 取默认屏最后一次点亮；[lines] 为 `logcat -v epoch` 输出 */
internal fun parseLastWakeRecord(lines: List<String>, appUid: Int): WakeRecord? =
    lines.asReversed().firstNotNullOfOrNull { line ->
        val (sec, ms, group, uid, reason, details) =
            WAKE_LOG_REGEX.find(line)?.destructured ?: return@firstNotNullOfOrNull null
        if (group.isNotEmpty() && group != "0") return@firstNotNullOfOrNull null
        WakeRecord(sec.toLong() * 1000 + ms.toLong(), wakeOwner(uid.toInt(), details, appUid), reason)
    }

private fun wakeOwner(uid: Int, details: String, appUid: Int): String = when {
    uid == appUid -> "self"
    details.startsWith("com.android.systemui") -> "systemui"
    uid == OsProcess.SHELL_UID -> "shell"
    uid < OsProcess.FIRST_APPLICATION_UID -> "system"
    else -> "app"
}

internal fun parseLastWakeUptime(dumpsysPower: String): Long? =
    LAST_WAKE_REGEX.find(dumpsysPower)?.groupValues?.get(1)?.toLongOrNull()

/**
 * 屏幕不是自己点亮时查是谁点的；at 相对解锁开始，负数即在那之前
 * 系统日志可能被厂商裁掉，此时只剩 dumpsys 给的时刻
 */
internal fun captureWakeSource(traceStartMs: Long, appUid: Int, timeoutMs: Long = 1_500L): String {
    val nowMs = SystemClock.elapsedRealtime()
    val deadline = nowMs + timeoutMs
    val startWallMs = System.currentTimeMillis() - (nowMs - traceStartMs)
    val startUptimeMs = SystemClock.uptimeMillis() - (nowMs - traceStartMs)

    val lastWakeMs = parseLastWakeUptime(runDumpsysBounded(arrayOf("dumpsys", "power"), deadline))
    val sinceMs = startWallMs - WAKE_LOG_WINDOW_MS
    val since = String.format(Locale.ROOT, "%d.%03d", sinceMs / 1000, sinceMs % 1000)
    val lines = mutableListOf<String>()
    streamLinesBounded(
        arrayOf(
            "logcat", "-d", "-v", "epoch", "-b", "system", "-t", since,
            "-s", "PowerManagerService", "PowerGroup",
        ),
        deadline,
    ) { line ->
        synchronized(lines) { lines += line }
        false
    }
    val record = parseLastWakeRecord(synchronized(lines) { lines.toList() }, appUid)
    val atMs = record?.let { it.wallMs - startWallMs } ?: lastWakeMs?.let { it - startUptimeMs }
    return "by=${record?.by ?: "unknown"}, reason=${record?.reason ?: "unknown"}, at=${atMs?.let { "${it}ms" } ?: "unknown"}"
}

internal data class FailureForensics(
    val credentialChecks: CredentialChecks?,
    val keyguard: KeyguardDump?,
    val windowFocus: String?,
    val inputSummary: String?,
    val wakeSource: String?,
)

/** 并行共享截止时间，串行叠加会逼近 IPC 超时 */
internal fun runParallelForensics(
    timeoutMs: Long = 1_800L,
    clockMs: () -> Long = SystemClock::elapsedRealtime,
    captureChecks: ((Long) -> CredentialChecks?)? = null,
    captureWakeSource: ((Long) -> String?)? = null,
    captureKeyguard: (Long) -> KeyguardDump?,
    captureFocus: (Long) -> String?,
    captureInput: (Long) -> String?,
): FailureForensics {
    val deadline = clockMs() + timeoutMs.coerceAtLeast(50L)
    val checksRef = AtomicReference<CredentialChecks?>(null)
    val keyguardRef = AtomicReference<KeyguardDump?>(null)
    val wakeSourceRef = AtomicReference<String?>(null)
    val focusRef = AtomicReference<String?>(null)
    val inputRef = AtomicReference<String?>(null)

    fun remaining() = (deadline - clockMs()).coerceAtLeast(50L)

    val threads = mutableListOf<Thread>()
    fun spawn(name: String, block: () -> Unit) {
        threads += Thread(block, name).apply {
            isDaemon = true
            start()
        }
    }

    if (captureChecks != null) {
        spawn("wake-checks") { checksRef.set(runCatching { captureChecks(minOf(1_000L, remaining())) }.getOrNull()) }
    }
    if (captureWakeSource != null) {
        spawn("wake-source") { wakeSourceRef.set(runCatching { captureWakeSource(minOf(1_500L, remaining())) }.getOrNull()) }
    }
    spawn("wake-keyguard") { keyguardRef.set(runCatching { captureKeyguard(minOf(1_500L, remaining())) }.getOrNull()) }
    spawn("wake-focus") { focusRef.set(runCatching { captureFocus(minOf(1_500L, remaining())) }.getOrNull()) }
    inputRef.set(runCatching { captureInput(minOf(1_200L, remaining())) }.getOrNull())

    for (t in threads) {
        val left = deadline - clockMs()
        if (left > 0L) t.join(left)
    }
    return FailureForensics(
        credentialChecks = checksRef.get(),
        keyguard = keyguardRef.get(),
        windowFocus = focusRef.get(),
        inputSummary = inputRef.get(),
        wakeSource = wakeSourceRef.get(),
    )
}

/**
 * [onLine] 返回 true 提前收工，结束时强杀子进程
 * @return 读完且退出码为 0
 */
private fun streamLinesBounded(cmd: Array<String>, deadlineMs: Long, onLine: (String) -> Boolean): Boolean {
    if (deadlineMs - SystemClock.elapsedRealtime() <= 50L) return false
    var process: Process? = null
    return try {
        process = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val stopped = AtomicBoolean(false)
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (onLine(line)) {
                            stopped.set(true)
                            break
                        }
                    }
                }
            }
        }.apply {
            name = "wake-dumpsys"
            isDaemon = true
            start()
        }
        reader.join((deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(50L))
        if (reader.isAlive || stopped.get()) return false
        process.waitFor((deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(50L), TimeUnit.MILLISECONDS) &&
                process.exitValue() == 0
    } catch (_: Exception) {
        false
    } finally {
        process?.destroyForcibly()
    }
}

/** 带严格超时的窗口状态采样；仅在解锁失败后执行，超时强杀子进程 */
internal fun captureWindowFocusSummary(timeoutMs: Long = 1_500L): String? {
    val deadline = SystemClock.elapsedRealtime() + timeoutMs
    val policy = runDumpsysBounded(arrayOf("dumpsys", "window", "policy"), deadline)
    val displays = runDumpsysBounded(arrayOf("dumpsys", "window", "displays"), deadline)
    if (policy.isEmpty() && displays.isEmpty()) return null
    return parseWindowFocusSummary(policy, displays)
}

private const val MAX_DUMPSYS_BYTES = 128 * 1024

private fun runDumpsysBounded(cmd: Array<String>, deadlineMs: Long): String {
    val budget = deadlineMs - SystemClock.elapsedRealtime()
    if (budget <= 50L) return ""
    var process: Process? = null
    return try {
        process = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val buf = ByteArrayOutputStream()
        val reader = Thread {
            runCatching {
                val chunk = ByteArray(4096)
                val stream = process.inputStream
                while (true) {
                    val n = stream.read(chunk)
                    if (n <= 0) break
                    val left = MAX_DUMPSYS_BYTES - buf.size()
                    if (left > 0) buf.write(chunk, 0, minOf(n, left))
                }
            }
        }.apply {
            name = "wake-dumpsys"
            isDaemon = true
            start()
        }
        val remaining = (deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(50L)
        if (!process.waitFor(remaining, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
        }
        reader.join(100L)
        buf.toString(Charsets.UTF_8.name())
    } catch (_: Exception) {
        process?.destroyForcibly()
        ""
    }
}
