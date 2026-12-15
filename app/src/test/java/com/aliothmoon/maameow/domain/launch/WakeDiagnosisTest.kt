package com.aliothmoon.maameow.domain.launch

import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.domain.models.UnlockCredential
import com.aliothmoon.maameow.domain.service.WakeUnlockEngine.WakeResult
import com.aliothmoon.maameow.utils.i18n.UiText
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/** 解锁失败时的配置摘要：报配没配，不带凭证 */
class WakeDiagnosisTest {

    private val idle = WakeSnapshot(screenOn = false, keyguardLocked = true)
    private val gesture = uiTextOf(R.string.settings_wake_unlock_type_gesture)

    @Test
    fun pinSet_reportsSetWithoutDigits() {
        val text = wakeConfigText(
            unlockType = UnlockCredential.TYPE_PIN,
            credential = UnlockCredential.Pin("135790"),
            gestureRecordedAtMs = null,
            passwordRequired = true,
            before = idle,
        )
        assertEquals(
            uiTextOf(
                R.string.schedule_log_wake_config,
                uiTextOf(R.string.schedule_log_wake_config_pin_set, uiTextOf(R.string.settings_wake_unlock_type_pin)),
                uiTextOf(R.string.schedule_log_wake_yes),
                uiTextOf(R.string.schedule_log_wake_screen_off),
                uiTextOf(R.string.schedule_log_wake_keyguard_locked),
            ),
            text,
        )
        assertFalse(text.toString().contains("135790"))
    }

    @Test
    fun pinBlank_reportsNotSet() {
        val text = wakeConfigText(
            unlockType = UnlockCredential.TYPE_PIN,
            credential = UnlockCredential.Pin(""),
            gestureRecordedAtMs = null,
            passwordRequired = true,
            before = idle,
        )
        assertEquals(
            uiTextOf(R.string.schedule_log_wake_config_pin_empty, uiTextOf(R.string.settings_wake_unlock_type_pin)),
            firstArg(text),
        )
    }

    @Test
    fun gestureRecorded_reportsRecordingTime() {
        val text = wakeConfigText(
            unlockType = UnlockCredential.TYPE_GESTURE,
            credential = UnlockCredential.Gesture("{}"),
            // 2026-10-16 09:30 UTC
            gestureRecordedAtMs = 1_792_143_000_000L,
            passwordRequired = true,
            before = WakeSnapshot(screenOn = true, keyguardLocked = false),
            zone = ZoneOffset.UTC,
        )
        assertEquals(
            uiTextOf(R.string.schedule_log_wake_config_gesture, gesture, "2026-10-16 09:30"),
            firstArg(text),
        )
    }

    @Test
    fun gestureTypeWithoutRecording_reportsFallback() {
        // 没录成时 UnlockCredential.of 已退回 Swipe
        val text = wakeConfigText(
            unlockType = UnlockCredential.TYPE_GESTURE,
            credential = UnlockCredential.Swipe,
            gestureRecordedAtMs = null,
            passwordRequired = false,
            before = idle,
        )
        assertEquals(uiTextOf(R.string.schedule_log_wake_config_gesture_missing, gesture), firstArg(text))
    }

    @Test
    fun gestureUnknownTime_fallsBackToUnknown() {
        val text = wakeConfigText(
            unlockType = UnlockCredential.TYPE_GESTURE,
            credential = UnlockCredential.Gesture("{}"),
            gestureRecordedAtMs = null,
            passwordRequired = true,
            before = idle,
        )
        assertEquals(
            uiTextOf(
                R.string.schedule_log_wake_config_gesture,
                gesture,
                uiTextOf(R.string.schedule_log_wake_config_unknown),
            ),
            firstArg(text),
        )
    }

    @Test
    fun parseWakeTrace_xiaomiProximityOverlay() {
        val trace = "+5ms screen on in 90ms, wasOn=false, display=OFF->ON (+20ms)\n" +
            "+3800ms snapshot: screenOn=true, display=ON, dismiss=cancelled, focus=ScreenOnProximitySensorGuide, screenState=SCREEN_STATE_ON"
        val summary = parseWakeTraceSummary(trace)
        assertEquals(true, summary.coldWake)
        assertEquals("proximity_guide", summary.focusKind)
        assertEquals("on", summary.postScreen)
        assertEquals("cancelled", summary.dismissCb)
    }

    @Test
    fun parseWakeTrace_honorProximityAndKeyguardAndOtherWindow() {
        val honor = parseWakeTraceSummary("snapshot: screenOn=true, display=ON, dismiss=none, focus=Magic:ProximityWnd")
        assertEquals("proximity_guide", honor.focusKind)
        assertEquals("on", honor.postScreen)
        assertEquals("none", honor.dismissCb)
        assertNull(honor.coldWake)

        val keyguard = parseWakeTraceSummary("wasOn=true\nsnapshot: screenOn=true, display=ON_SUSPEND, dismiss=error, focus=NotificationShade")
        assertEquals(false, keyguard.coldWake)
        assertEquals("keyguard", keyguard.focusKind)
        assertEquals("on", keyguard.postScreen)
        assertEquals("error", keyguard.dismissCb)

        // 第三方窗口只归为 other_window，不带包名和 Activity 名
        val thirdParty = parseWakeTraceSummary("snapshot: screenOn=false, display=OFF, dismiss=none, focus=com.example.secret/com.example.ChatActivity")
        assertEquals("other_window", thirdParty.focusKind)
        assertEquals("off", thirdParty.postScreen)
    }

    @Test
    fun parseWakeTrace_nullAndDozeAndFallbackAndLastSnapshot() {
        val doze = parseWakeTraceSummary(
            "wasOn=false\n" +
                "snapshot: screenOn=true, display=ON, dismiss=none, focus=NotificationShade\n" +
                "snapshot: screenOn=false, display=DOZE_SUSPEND, dismiss=succeeded, focus=null"
        )
        assertTrue(doze.coldWake == true)
        assertEquals("null", doze.focusKind)
        assertEquals("doze", doze.postScreen)
        assertEquals("succeeded", doze.dismissCb)

        // display 为 UNKNOWN 时退回 screenOn，未列出的 dismiss 值丢弃
        val fallback = parseWakeTraceSummary("snapshot: screenOn=true, display=UNKNOWN, dismiss=unexpected_val, focus=unknown")
        assertEquals("unknown", fallback.focusKind)
        assertEquals("on", fallback.postScreen)
        assertNull(fallback.dismissCb)

        val noSnapshot = parseWakeTraceSummary("+0ms screen on in 12ms, wasOn=true")
        assertEquals(false, noSnapshot.coldWake)
        assertNull(noSnapshot.focusKind)
        assertNull(noSnapshot.postScreen)
        assertNull(noSnapshot.dismissCb)

        assertEquals(WakeTraceSummary(), parseWakeTraceSummary(null))
        assertEquals(WakeTraceSummary(), parseWakeTraceSummary("   "))
    }

    @Test
    fun parseWakeTrace_ignoresTrailingInputDiagnosticLine() {
        val trace = "+5ms screen on in 90ms, wasOn=false, display=OFF->ON (+20ms)\n" +
            "+3000ms replay done, injected downs none, events none, reason=returned_false\n" +
            "+3800ms snapshot: screenOn=true, display=ON, dismiss=none, focus=NotificationShade, screenState=SCREEN_STATE_ON\n" +
            "+3840ms input: dispatchEnabled=true, frozen=false, filter=false, focusedDisplay=0, verifier=dev(-1):[0]"
        val summary = parseWakeTraceSummary(trace)
        assertEquals(true, summary.coldWake)
        assertEquals("keyguard", summary.focusKind)
        assertEquals("on", summary.postScreen)
        assertEquals("none", summary.dismissCb)
    }

    @Test
    fun wakeFailureMessage_distinguishesProximityScreenSleepAndGesture() {
        assertEquals(
            uiTextOf(R.string.wake_result_proximity_blocked),
            wakeFailureMessage(
                WakeResult.CREDENTIAL_REJECTED,
                UnlockCredential.TYPE_PIN,
                WakeTraceSummary(focusKind = "proximity_guide", postScreen = "on"),
            ),
        )
        assertEquals(
            uiTextOf(R.string.wake_result_screen_slept),
            wakeFailureMessage(
                WakeResult.CREDENTIAL_REJECTED,
                UnlockCredential.TYPE_GESTURE,
                WakeTraceSummary(focusKind = "keyguard", postScreen = "off"),
            ),
        )
        assertEquals(
            uiTextOf(R.string.wake_result_screen_slept),
            wakeFailureMessage(
                WakeResult.CREDENTIAL_REJECTED,
                UnlockCredential.TYPE_GESTURE,
                WakeTraceSummary(focusKind = "keyguard", postScreen = "doze"),
            ),
        )
        assertEquals(
            uiTextOf(R.string.wake_result_gesture_rejected),
            wakeFailureMessage(
                WakeResult.CREDENTIAL_REJECTED,
                UnlockCredential.TYPE_GESTURE,
                WakeTraceSummary(focusKind = "keyguard", postScreen = "on"),
            ),
        )
        assertEquals(
            WakeResult.CREDENTIAL_REJECTED.message,
            wakeFailureMessage(
                WakeResult.CREDENTIAL_REJECTED,
                UnlockCredential.TYPE_PIN,
                WakeTraceSummary(focusKind = "keyguard", postScreen = "on"),
            ),
        )
        assertEquals(
            WakeResult.WAKE_FAILED.message,
            wakeFailureMessage(
                WakeResult.WAKE_FAILED,
                UnlockCredential.TYPE_GESTURE,
                WakeTraceSummary(focusKind = "proximity_guide", postScreen = "off"),
            ),
        )
    }

    private fun firstArg(text: UiText) = (text as UiText.Resource).args.first()

    @Test
    fun `classifyUnlockCause 仅细分 credential_rejected 且防误触优先于熄屏`() {
        assertEquals(
            UNLOCK_CAUSE_PROXIMITY_BLOCKED,
            classifyUnlockCause("credential_rejected", focusKind = "proximity_guide", postScreen = "off"),
        )
        assertEquals(
            UNLOCK_CAUSE_SCREEN_SLEPT,
            classifyUnlockCause("credential_rejected", focusKind = "keyguard", postScreen = "off"),
        )
        assertEquals(
            UNLOCK_CAUSE_SCREEN_SLEPT,
            classifyUnlockCause("credential_rejected", focusKind = null, postScreen = "doze"),
        )
        assertEquals(
            "credential_rejected",
            classifyUnlockCause("credential_rejected", focusKind = "keyguard", postScreen = "on"),
        )
        assertEquals(
            "ipc_failed",
            classifyUnlockCause("ipc_failed", focusKind = "proximity_guide", postScreen = "off"),
        )
    }
}
