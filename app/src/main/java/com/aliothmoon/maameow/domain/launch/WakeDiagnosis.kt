package com.aliothmoon.maameow.domain.launch

import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.domain.models.UnlockCredential
import com.aliothmoon.maameow.domain.service.WakeUnlockEngine
import com.aliothmoon.maameow.utils.i18n.UiText
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 唤醒前的设备状态，须在唤醒前采样 */
internal data class WakeSnapshot(val screenOn: Boolean, val keyguardLocked: Boolean)

private val RECORDED_AT_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/**
 * 解锁失败时写进触发日志的配置摘要
 * 触发日志会随遥测上传：只报配没配、何时录的；不报步数，点按录的手势步数就是 PIN 位数
 */
internal fun wakeConfigText(
    unlockType: String,
    credential: UnlockCredential,
    gestureRecordedAtMs: Long?,
    passwordRequired: Boolean,
    before: WakeSnapshot,
    zone: ZoneId = ZoneId.systemDefault(),
): UiText {
    val pin = uiTextOf(R.string.settings_wake_unlock_type_pin)
    val gesture = uiTextOf(R.string.settings_wake_unlock_type_gesture)
    val setup = when (credential) {
        is UnlockCredential.Pin -> uiTextOf(
            if (credential.isReady) {
                R.string.schedule_log_wake_config_pin_set
            } else {
                R.string.schedule_log_wake_config_pin_empty
            },
            pin,
        )

        is UnlockCredential.Gesture -> uiTextOf(
            R.string.schedule_log_wake_config_gesture,
            gesture,
            gestureRecordedAtMs?.let {
                RECORDED_AT_FORMAT.format(Instant.ofEpochMilli(it).atZone(zone))
            } ?: uiTextOf(R.string.schedule_log_wake_config_unknown),
        )

        // 选了手动录制但没录成时已退回无密码
        UnlockCredential.Swipe -> if (unlockType == UnlockCredential.TYPE_GESTURE) {
            uiTextOf(R.string.schedule_log_wake_config_gesture_missing, gesture)
        } else {
            uiTextOf(R.string.settings_wake_unlock_type_swipe)
        }
    }
    return uiTextOf(
        R.string.schedule_log_wake_config,
        setup,
        uiTextOf(if (passwordRequired) R.string.schedule_log_wake_yes else R.string.schedule_log_wake_no),
        uiTextOf(if (before.screenOn) R.string.schedule_log_wake_screen_on else R.string.schedule_log_wake_screen_off),
        uiTextOf(
            if (before.keyguardLocked) {
                R.string.schedule_log_wake_keyguard_locked
            } else {
                R.string.schedule_log_wake_keyguard_unlocked
            },
        ),
    )
}

/** 从提权侧 WakeTrace 提取的低基数诊断摘要，不含第三方窗口标题与包名 */
internal data class WakeTraceSummary(
    val coldWake: Boolean? = null,
    val focusKind: String? = null,
    val postScreen: String? = null,
    val dismissCb: String? = null,
    val startScreen: String? = null,
    val endScreen: String? = null,
    val initDisplay: String? = null,
    val delivery: String? = null,
    val occluded: Boolean? = null,
    val bouncer: Boolean? = null,
    val verify: Int? = null,
    val biometrics: Boolean? = null,
    val injectAtMs: Long? = null,
    val acceptMs: Long? = null,
)

private val WAS_ON_REGEX = Regex("""\bwasOn=(true|false)\b""")
private val INIT_DISPLAY_REGEX = Regex("""\bdisplay=([A-Z0-9_]+)->([A-Z0-9_]+)\b""")
private val START_SCREEN_REGEX = Regex("""\bstartScreen=(on|doze|off)\b""")
private val END_SCREEN_REGEX = Regex("""\bendScreen=(on|doze|off)\b""")
private val DELIVERY_REGEX = Regex("""(?:\bdelivery=|\binjected downs (?:all|partial|none), events )(all|partial|none)\b""")
private val INJECT_AT_REGEX = Regex("""(?m)^\+(\d+)ms (?:replaying gesture|injecting PIN) after""")
private val ACCEPT_REGEX = Regex("""unlocked \((?:gesture|PIN) accepted\) after (\d+)ms""")
private val VERIFY_REGEX = Regex("""\bverify=(\d+)\b""")
private val BIOMETRICS_REGEX = Regex("""\bbio=(true|false)\b""")
private val SNAPSHOT_LINE_REGEX = Regex("""snapshot:\s*([^\r\n]+)""")
private val SNAP_OCCLUDED_REGEX = Regex("""\bmKeyguardOccluded=(true|false)\b""")
private val SNAP_BOUNCER_REGEX = Regex("""\bbouncer=(true|false)\b""")
private val SNAP_SCREEN_ON_REGEX = Regex("""\bscreenOn=(true|false|null)\b""")
private val SNAP_DISPLAY_REGEX = Regex("""\bdisplay=([A-Za-z0-9_]+)\b""")
private val SNAP_DISMISS_REGEX = Regex("""\bdismiss=([A-Za-z0-9_]+)\b""")
private val SNAP_FOCUS_REGEX = Regex("""\bfocus=([^\s,]+)""")
private val ALLOWED_DISMISS_CALLBACKS = setOf("none", "cancelled", "error", "succeeded")
private val PROXIMITY_FOCUS_MARKERS = listOf("proximity", "pocket", "mistouch")
private val KEYGUARD_FOCUS_MARKERS = listOf(
    "notificationshade",
    "statusbar",
    "keyguard",
    "bouncer",
    "lockscreen",
    "biometric",
    "com.android.systemui",
)

/** 解析提权侧唤醒轨迹；快照类字段取最后一条失败快照 */
internal fun parseWakeTraceSummary(trace: String?): WakeTraceSummary {
    if (trace.isNullOrBlank()) return WakeTraceSummary()
    val initDisplay = INIT_DISPLAY_REGEX.find(trace)?.let {
        classifyInitDisplay(it.groupValues[1], it.groupValues[2])
    }
    val base = WakeTraceSummary(
        coldWake = WAS_ON_REGEX.find(trace)?.groupValues?.getOrNull(1)?.let { it == "false" },
        startScreen = START_SCREEN_REGEX.lastValue(trace),
        endScreen = END_SCREEN_REGEX.lastValue(trace),
        initDisplay = initDisplay,
        delivery = DELIVERY_REGEX.lastValue(trace),
        verify = VERIFY_REGEX.lastValue(trace)?.toIntOrNull(),
        biometrics = BIOMETRICS_REGEX.lastValue(trace)?.toBooleanStrict(),
        injectAtMs = INJECT_AT_REGEX.lastValue(trace)?.toLongOrNull(),
        acceptMs = ACCEPT_REGEX.lastValue(trace)?.toLongOrNull(),
    )
    val snapshot = SNAPSHOT_LINE_REGEX.lastValue(trace) ?: return base

    val display = SNAP_DISPLAY_REGEX.find(snapshot)?.groupValues?.getOrNull(1)
    val screenOn = SNAP_SCREEN_ON_REGEX.find(snapshot)?.groupValues?.getOrNull(1)
    val dismiss = SNAP_DISMISS_REGEX.find(snapshot)?.groupValues?.getOrNull(1)
        ?.lowercase(Locale.ROOT)
        ?.takeIf { it in ALLOWED_DISMISS_CALLBACKS }
    val focus = SNAP_FOCUS_REGEX.find(snapshot)?.groupValues?.getOrNull(1)

    return base.copy(
        focusKind = classifyWakeFocus(focus),
        postScreen = classifyPostScreen(display, screenOn),
        dismissCb = dismiss,
        occluded = SNAP_OCCLUDED_REGEX.find(snapshot)?.groupValues?.getOrNull(1)?.toBooleanStrict(),
        bouncer = SNAP_BOUNCER_REGEX.find(snapshot)?.groupValues?.getOrNull(1)?.toBooleanStrict(),
    )
}

private fun Regex.lastValue(text: String): String? = findAll(text).lastOrNull()?.groupValues?.getOrNull(1)

private fun classifyWakeFocus(focus: String?): String? {
    if (focus.isNullOrBlank()) return null
    val lower = focus.lowercase(Locale.ROOT)
    return when {
        lower == "null" -> "null"
        lower == "unknown" -> "unknown"
        PROXIMITY_FOCUS_MARKERS.any { it in lower } -> "proximity_guide"
        KEYGUARD_FOCUS_MARKERS.any { it in lower } -> "keyguard"
        else -> "other_window"
    }
}

private fun classifyPostScreen(display: String?, screenOn: String?): String? = when (display?.uppercase(Locale.ROOT)) {
    "ON", "ON_SUSPEND", "VR" -> "on"
    "DOZE", "DOZE_SUSPEND" -> "doze"
    "OFF" -> "off"
    else -> when (screenOn) {
        "true" -> "on"
        "false" -> "off"
        else -> null
    }
}

private fun classifyInitDisplay(from: String, to: String): String {
    val dst = to.uppercase(Locale.ROOT)
    if (dst != "ON" && dst != "ON_SUSPEND" && dst != "VR") return "not_on"
    return when (from.uppercase(Locale.ROOT)) {
        "OFF" -> "off_to_on"
        "DOZE", "DOZE_SUSPEND" -> "doze_to_on"
        "ON", "ON_SUSPEND", "VR" -> "on_to_on"
        else -> "other_to_on"
    }
}

// 须与 unlock.result tag 取值一致
private val UNLOCK_RESULT_CREDENTIAL_REJECTED = WakeUnlockEngine.WakeResult.CREDENTIAL_REJECTED.name.lowercase(Locale.ROOT)
internal const val UNLOCK_CAUSE_PROXIMITY_BLOCKED = "proximity_blocked"
internal const val UNLOCK_CAUSE_SCREEN_SLEPT = "screen_slept"
internal const val UNLOCK_CAUSE_OCCLUDED = "occluded"

/**
 * 熄屏只认注入刚结束时的采样，失败快照晚 5s 多半已超时熄屏
 * 凭证已校验或 bouncer 已弹说明输入送达，不归咎遮挡
 */
internal fun classifyUnlockCause(
    rawResult: String,
    focusKind: String?,
    endScreen: String?,
    occluded: Boolean?,
    verify: Int?,
    bouncer: Boolean?,
): String {
    if (rawResult != UNLOCK_RESULT_CREDENTIAL_REJECTED) return rawResult
    return when {
        focusKind == "proximity_guide" -> UNLOCK_CAUSE_PROXIMITY_BLOCKED
        occluded == true && (verify ?: 0) < 1 && bouncer != true -> UNLOCK_CAUSE_OCCLUDED
        endScreen == "off" || endScreen == "doze" -> UNLOCK_CAUSE_SCREEN_SLEPT
        else -> rawResult
    }
}

internal fun wakeFailureMessage(
    result: WakeUnlockEngine.WakeResult,
    unlockType: String,
    summary: WakeTraceSummary,
): UiText {
    if (result != WakeUnlockEngine.WakeResult.CREDENTIAL_REJECTED) return result.message
    return when (
        classifyUnlockCause(
            UNLOCK_RESULT_CREDENTIAL_REJECTED,
            summary.focusKind,
            summary.endScreen,
            summary.occluded,
            summary.verify,
            summary.bouncer,
        )
    ) {
        UNLOCK_CAUSE_PROXIMITY_BLOCKED -> uiTextOf(R.string.wake_result_proximity_blocked)
        UNLOCK_CAUSE_OCCLUDED -> uiTextOf(R.string.wake_result_occluded)
        UNLOCK_CAUSE_SCREEN_SLEPT -> uiTextOf(R.string.wake_result_screen_slept)
        else -> if (unlockType == UnlockCredential.TYPE_GESTURE) uiTextOf(R.string.wake_result_gesture_rejected) else result.message
    }
}
