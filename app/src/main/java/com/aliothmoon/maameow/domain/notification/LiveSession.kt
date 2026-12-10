package com.aliothmoon.maameow.domain.notification

import java.util.concurrent.atomic.AtomicLong

enum class LiveBackend {
    HYPER_OS_FOCUS,
    AOSP_PROMOTED,
    PLAIN,
}

enum class LiveCategory {
    PROGRESS,
    RESULT,
}

enum class LiveResultKind {
    COMPLETED,
    STOPPED,
    FAILED,
    SERVICE_DIED,
}

data class LiveCapability(
    val backend: LiveBackend,
    val postNotifications: Boolean,
    val promotedAvailable: Boolean,
    val promotedGranted: Boolean,
    val focusLikely: Boolean,
    val focusGranted: Boolean,
) {
    /** 原生实时更新要 16+，超级岛不看系统版本 */
    val liveSupported: Boolean
        get() = promotedAvailable || focusLikely

    /** 样式页有可生效的项：标准通知栏在 16 以下退化为系统进度条，颜色与图标都不生效 */
    val styleConfigurable: Boolean
        get() = backend != LiveBackend.PLAIN || promotedAvailable
}

data class LiveSession(
    val sessionId: String,
    val category: LiveCategory,
    val title: String,
    val text: String,
    val capsuleText: String,
    /** 当前任务名；链未登记时为 null，与兜底后的 [title] 区分 */
    val taskName: String? = null,
    val progressCurrent: Int? = null,
    val progressMax: Int? = null,
    /** 任务计数文案，如 "2/5"；岛左栏用它替代百分比 */
    val progressLabel: String? = null,
    val ongoing: Boolean,
    val firstFloat: Boolean,
    val timeoutSec: Int? = null,
    val isError: Boolean = false,
    /** 结果通知是否走弹出通道，跟随内部通知级别 */
    val alert: Boolean = false,
    val actions: List<LiveAction> = emptyList(),
) {
    fun fingerprint(): String =
        "$sessionId|$title|$text|$capsuleText|$taskName|$progressCurrent|$progressMax|$progressLabel|$ongoing|$isError|$actions"

    /** 正文去掉 "n/m · " 前缀后的状态行 */
    fun statusLine(): String = progressLabel?.let { text.removePrefix("$it · ") } ?: text

    fun progressPercent(): Int? {
        val cur = progressCurrent ?: return null
        val max = progressMax ?: return null
        if (max <= 0) return null
        return ((cur.toLong() * 100) / max).toInt().coerceIn(0, 100)
    }
}

/** 通知按钮，PendingIntent 由数据层构造 */
sealed interface LiveAction {
    data object OpenShizuku : LiveAction
}

object FocusSequence {
    fun next(last: Long, nowMs: Long): Long = maxOf(last + 1L, nowMs)
}

object LiveNotifyIds {
    const val RESULT = 9002
    const val PROGRESS = 9003
    const val TEST = 9005
    const val LAUNCH = 9006
    const val SHIZUKU_DOWN = 9007
    const val SHUTDOWN = 9008

    const val PROGRESS_SESSION = "maa:task-progress"
    const val RESULT_SESSION = "maa:task-result"
    const val TEST_SESSION = "maa:live-test"

    /** 定时 / 外部触发没跑起来；与任务结果分开，免得互相顶掉 */
    const val LAUNCH_SESSION = "maa:launch-result"

    const val SHIZUKU_DOWN_SESSION = "maa:shizuku-down"

    const val CHANNEL_PROGRESS = "task_execution_live"

    /** 静默结果通道；旧的 task_execution_result 建在默认提示音上，只能换 id 重开 */
    const val CHANNEL_RESULT = "task_execution_result_silent"
    const val CHANNEL_RESULT_ALERT = "task_execution_result_alert"
    const val CHANNEL_ISLAND = "maa_live_progress_island"
    const val GROUP_ISLAND = "maa_live_island"

    /** 一次性迁移用：早期版本沿用了第三方应用的分组命名，且岛通道与进度通道重名 */
    const val LEGACY_CHANNEL_RESULT = "task_execution_result"
    const val LEGACY_GROUP_ISLAND = "noticeflow_hyper_island"

    const val PROGRESS_STYLE_MAX = 1000

    fun of(sessionId: String): Int = when (sessionId) {
        PROGRESS_SESSION -> PROGRESS
        RESULT_SESSION -> RESULT
        TEST_SESSION -> TEST
        LAUNCH_SESSION -> LAUNCH
        SHIZUKU_DOWN_SESSION -> SHIZUKU_DOWN
        else -> sessionId.hashCode() and Int.MAX_VALUE
    }
}

/** 进度占用时结果进待发队列 */
class LiveSessionSlot {
    @Volatile
    var progressActive: Boolean = false
        private set

    var pendingResult: LiveSession? = null
        private set

    private var lastFingerprint: String? = null
    private var lastProgress: LiveSession? = null
    private var lastResult: LiveSession? = null
    private var progressFloated: Boolean = false

    fun beginProgress(session: LiveSession): LiveSession {
        progressActive = true
        val floated = session.copy(firstFloat = session.firstFloat && !progressFloated)
        progressFloated = true
        lastProgress = floated
        lastFingerprint = floated.fingerprint()
        return floated
    }

    fun updateProgress(session: LiveSession): LiveSession? {
        if (!progressActive) return null
        val next = session.copy(firstFloat = false)
        val fp = next.fingerprint()
        if (fp == lastFingerprint) return null
        lastProgress = next
        lastFingerprint = fp
        return next
    }

    fun currentProgress(): LiveSession? = lastProgress?.takeIf { progressActive }

    fun offerResult(session: LiveSession): LiveSession? {
        if (progressActive) {
            pendingResult = session
            return null
        }
        lastResult = session
        lastFingerprint = session.fingerprint()
        return session
    }

    fun endProgress(): LiveSession? {
        progressActive = false
        progressFloated = false
        lastProgress = null
        val pending = pendingResult
        pendingResult = null
        if (pending != null) {
            lastResult = pending
            lastFingerprint = pending.fingerprint()
        }
        return pending
    }

    fun currentResult(): LiveSession? = lastResult

    fun clearResult() {
        lastResult = null
        if (!progressActive) lastFingerprint = null
    }
}

/** 一次运行一个 token；结果通知每轮只发一次 */
class LiveRunGate {
    private val token = AtomicLong(0)

    @Volatile
    var resultPublished: Boolean = false
        private set

    fun beginRun(): Long {
        resultPublished = false
        return token.incrementAndGet()
    }

    fun current(): Long = token.get()

    fun isCurrent(runToken: Long): Boolean = runToken != 0L && runToken == token.get()

    @Synchronized
    fun tryClaimResult(runToken: Long): Boolean {
        if (!isCurrent(runToken) || resultPublished) return false
        resultPublished = true
        return true
    }
}
