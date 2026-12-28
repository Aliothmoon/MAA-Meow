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
            "+3000ms replay done, endScreen=on, injected downs none, events none, reason=returned_false\n" +
            "+3800ms snapshot: screenOn=true, display=ON, dismiss=none, focus=NotificationShade, screenState=SCREEN_STATE_ON\n" +
            "+3840ms input: dispatchEnabled=true, frozen=false, filter=false, focusedDisplay=0, verifier=dev(-1):[0]"
        val summary = parseWakeTraceSummary(trace)
        assertEquals(true, summary.coldWake)
        assertEquals("keyguard", summary.focusKind)
        assertEquals("on", summary.postScreen)
        assertEquals("none", summary.dismissCb)
        assertEquals("on", summary.endScreen)
    }

    @Test
    fun parseWakeTrace_endScreenComesFromInjectionLineNotSnapshot() {
        // 回放时屏还亮着、5s 后快照已被锁屏超时熄成 DOZE：不能算解锁途中熄屏
        val timedOutAfterwards = parseWakeTraceSummary(
            "+79ms screen on in 8ms, wasOn=false, display=OFF->ON (+53ms)\n" +
                "+4790ms replay done, endScreen=on, injected downs all, events all\n" +
                "+10098ms snapshot: screenOn=false, display=DOZE, dismiss=none, focus=NotificationShade, screenState=SCREEN_STATE_OFF"
        )
        assertEquals("doze", timedOutAfterwards.postScreen)
        assertEquals("on", timedOutAfterwards.endScreen)
        assertEquals(
            uiTextOf(R.string.wake_result_gesture_rejected),
            wakeFailureMessage(WakeResult.CREDENTIAL_REJECTED, UnlockCredential.TYPE_GESTURE, timedOutAfterwards),
        )

        val sleptDuringPin = parseWakeTraceSummary(
            "+2400ms PIN injected, endScreen=off, delivery=all\n" +
                "+8400ms snapshot: screenOn=false, display=OFF, dismiss=none, focus=NotificationShade"
        )
        assertEquals("off", sleptDuringPin.endScreen)
        assertEquals(
            uiTextOf(R.string.wake_result_screen_slept),
            wakeFailureMessage(WakeResult.CREDENTIAL_REJECTED, UnlockCredential.TYPE_PIN, sleptDuringPin),
        )

        // 采样失败的 unknown 与没有注入行的旧格式都不归为熄屏
        assertNull(parseWakeTraceSummary("+4790ms replay done, endScreen=unknown, injected downs all").endScreen)
        assertNull(parseWakeTraceSummary("+4790ms replay done, injected downs all, events all").endScreen)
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
                WakeTraceSummary(focusKind = "keyguard", postScreen = "off", endScreen = "off"),
            ),
        )
        assertEquals(
            uiTextOf(R.string.wake_result_gesture_rejected),
            wakeFailureMessage(
                WakeResult.CREDENTIAL_REJECTED,
                UnlockCredential.TYPE_GESTURE,
                WakeTraceSummary(focusKind = "keyguard", postScreen = "doze", endScreen = "on"),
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
                WakeTraceSummary(focusKind = "proximity_guide", endScreen = "off"),
            ),
        )
    }

    private fun firstArg(text: UiText) = (text as UiText.Resource).args.first()

    @Test
    fun `classifyUnlockCause 仅细分 credential_rejected，防误触优先于遮挡，遮挡优先于熄屏`() {
        assertEquals(
            UNLOCK_CAUSE_PROXIMITY_BLOCKED,
            classify(focusKind = "proximity_guide", endScreen = "off", occluded = true),
        )
        assertEquals(
            UNLOCK_CAUSE_OCCLUDED,
            classify(focusKind = "other_window", endScreen = "off", occluded = true),
        )
        assertEquals(
            UNLOCK_CAUSE_OCCLUDED,
            classify(focusKind = "other_window", endScreen = "on", occluded = true, verify = 0, bouncer = false),
        )
        assertEquals(
            UNLOCK_CAUSE_SCREEN_SLEPT,
            classify(focusKind = "keyguard", endScreen = "off", occluded = false),
        )
        assertEquals(
            UNLOCK_CAUSE_SCREEN_SLEPT,
            classify(focusKind = null, endScreen = "off", occluded = null),
        )
        assertEquals(
            "credential_rejected",
            classify(focusKind = "keyguard", endScreen = "on", occluded = false),
        )
        assertEquals(
            "credential_rejected",
            classify(focusKind = "keyguard", endScreen = null, occluded = null),
        )
        assertEquals(
            "ipc_failed",
            classifyUnlockCause("ipc_failed", "proximity_guide", "off", occluded = true, verify = null, bouncer = null),
        )
    }

    @Test
    fun `classifyUnlockCause 凭据已校验或 bouncer 已弹出时不归咎遮挡`() {
        // 闹钟盖着但 PIN 已提交并被拒：多半是 PIN 错了
        assertEquals(
            "credential_rejected",
            classify(focusKind = "other_window", endScreen = "on", occluded = true, verify = 1),
        )
        assertEquals(
            "credential_rejected",
            classify(focusKind = "other_window", endScreen = "on", occluded = true, verify = 2, bouncer = false),
        )
        assertEquals(
            "credential_rejected",
            classify(focusKind = "other_window", endScreen = "on", occluded = true, bouncer = true),
        )
        // 让出遮挡后仍按熄屏归因
        assertEquals(
            UNLOCK_CAUSE_SCREEN_SLEPT,
            classify(focusKind = "other_window", endScreen = "off", occluded = true, verify = 1),
        )
    }

    private fun classify(
        focusKind: String?,
        endScreen: String?,
        occluded: Boolean?,
        verify: Int? = null,
        bouncer: Boolean? = null,
    ) = classifyUnlockCause("credential_rejected", focusKind, endScreen, occluded, verify, bouncer)

    @Test
    fun parseWakeTrace_extractsTimingVerifyBouncerAndOccluded() {
        val ok = parseWakeTraceSummary(
            "+0ms unlock, gesture\n" +
                "+170ms screen on in 23ms, wasOn=false, display=OFF->ON (+103ms)\n" +
                "+2640ms replaying gesture after 2652ms settle (wake 126ms, cold=true)\n" +
                "+5818ms replay done, endScreen=on, injected downs all, events all\n" +
                "+6424ms unlocked (gesture accepted) after 606ms\n" +
                "+6470ms credential checks: verify=1, bio=false\n" +
                "+6470ms settle 500ms before ui launch"
        )
        assertEquals(2_640L, ok.injectAtMs)
        assertEquals(606L, ok.acceptMs)
        assertEquals(1, ok.verify)
        assertEquals(false, ok.biometrics)
        assertNull(ok.bouncer)

        // 闹钟盖住锁屏，PIN 没提交
        val alarm = parseWakeTraceSummary(
            "+2500ms injecting PIN after 2150ms settle (wake 70ms, cold=true)\n" +
                "+3500ms PIN injected, endScreen=on, delivery=all\n" +
                "+8500ms credential checks: verify=0, bio=unknown\n" +
                "+8700ms snapshot: screenOn=true, display=ON, dismiss=cancelled, bouncer=false, " +
                "focus=com.coloros.alarmclock/com.oplus.alarmclock.alert.AlarmAlertFullScreen, mKeyguardOccluded=true"
        )
        assertEquals(2_500L, alarm.injectAtMs)
        assertNull(alarm.acceptMs)
        assertEquals(0, alarm.verify)
        assertNull(alarm.biometrics)
        assertEquals(false, alarm.bouncer)
        assertEquals(true, alarm.occluded)
        assertEquals(
            uiTextOf(R.string.wake_result_occluded),
            wakeFailureMessage(WakeResult.CREDENTIAL_REJECTED, UnlockCredential.TYPE_PIN, alarm),
        )

        // 读不到 logcat 时不给次数
        assertNull(parseWakeTraceSummary("+8500ms credential checks: verify=unknown").verify)
    }

    @Test
    fun parseWakeTrace_coldWakeTagFollowsWasOnNotSettleBranch() {
        // 被别的来源点亮：等待按冷唤醒走，tag 仍记 false，前后版本的失败率才能对比
        val summary = parseWakeTraceSummary(
            "+148ms screen on in 7ms, wasOn=true, display=OFF->ON (+110ms)\n" +
                "+2780ms replaying gesture after 2634ms settle (wake 117ms, cold=true), startScreen=on\n" +
                "+6640ms replay done, endScreen=on, injected downs all, events all\n" +
                "+8900ms bouncer 2000ms after replay: true\n" +
                "+11900ms snapshot: screenOn=true, display=ON, dismiss=none, bouncer=false, strongAuth=80, " +
                "focus=NotificationShade, mKeyguardOccluded=false\n" +
                "+11900ms wake source: by=system, reason=WAKE_REASON_APPLICATION, at=-35ms"
        )
        assertEquals(false, summary.coldWake)
        assertEquals("off_to_on", summary.initDisplay)
        assertEquals(false, summary.bouncer)
        assertEquals("keyguard", summary.focusKind)
    }

    @Test
    fun parseWakeTrace_extractsStartScreenInitDisplayDeliveryAndSystemUiFocus() {
        val gesture = parseWakeTraceSummary(
            "+0ms unlock, gesture\n" +
                "+79ms screen on in 8ms, wasOn=false, display=OFF->ON (+53ms)\n" +
                "+2520ms replaying gesture after 2440ms settle (wake 61ms, cold=true), startScreen=on\n" +
                "+5704ms replay done, endScreen=doze, injected downs partial, events partial, reason=returned_false\n" +
                "+10800ms snapshot: screenOn=true, display=ON, dismiss=none, focus=com.android.systemui, mKeyguardOccluded=false"
        )
        assertEquals("on", gesture.startScreen)
        assertEquals("doze", gesture.endScreen)
        assertEquals("off_to_on", gesture.initDisplay)
        assertEquals("partial", gesture.delivery)
        assertEquals("keyguard", gesture.focusKind)
        assertEquals(UNLOCK_CAUSE_SCREEN_SLEPT, classify(gesture.focusKind, gesture.endScreen, gesture.occluded))

        // wasOn=true 但面板未亮：initDisplay 归为 not_on，PIN 送达与 startScreen=off 均能解析
        val panelOff = parseWakeTraceSummary(
            "+2047ms screen on in 2ms, wasOn=true, display=OFF->OFF (+2044ms)\n" +
                "+7056ms injecting PIN after 5003ms settle (wake 2046ms, cold=false), startScreen=off\n" +
                "+8057ms PIN injected, endScreen=off, delivery=partial"
        )
        assertEquals("not_on", panelOff.initDisplay)
        assertEquals("off", panelOff.startScreen)
        assertEquals("off", panelOff.endScreen)
        assertEquals("partial", panelOff.delivery)

        // DOZE->ON 与 ON->ON 区分；SystemUI 下的防误触仍优先判 proximity_guide
        assertEquals("doze_to_on", parseWakeTraceSummary("display=DOZE_SUSPEND->ON (+120ms)").initDisplay)
        assertEquals("on_to_on", parseWakeTraceSummary("display=ON->ON (+0ms)").initDisplay)
        assertEquals(
            "proximity_guide",
            parseWakeTraceSummary("snapshot: screenOn=true, display=ON, focus=com.android.systemui/ProximityGuide").focusKind,
        )
    }

    /** 重放过一次时，各字段都取第二次 */
    @Test
    fun retriedGesture_reportsLastAttempt() {
        val summary = parseWakeTraceSummary(
            """
            +76ms screen on in 7ms, wasOn=false, display=OFF->ON (+51ms)
            +2596ms replaying gesture after 2516ms settle (wake 58ms, cold=true), startScreen=on
            +4957ms replay done, endScreen=on, injected downs partial, events partial
            +9991ms still locked 5033ms after gesture replay — some injections not delivered
            +10300ms replaying gesture after bouncer never showed (retry), startScreen=on
            +12600ms replay done, endScreen=on, injected downs all, events all
            +13000ms unlocked (gesture accepted) after 400ms
            """.trimIndent(),
        )
        assertEquals(10_300L, summary.injectAtMs)
        assertEquals("all", summary.delivery)
        assertEquals(400L, summary.acceptMs)
    }

    /** 重新点亮后仍黑屏、没有注入，仍要归到熄屏 */
    @Test
    fun skippedInjection_isClassifiedAsScreenSlept() {
        val summary = parseWakeTraceSummary(
            """
            +12ms screen on in 3ms, wasOn=false, display=OFF->ON (+51ms)
            +2600ms screen off before injection, waking again
            +5100ms injection skipped, endScreen=off
            +5600ms snapshot: screenOn=false, display=OFF, dismiss=none, bouncer=false, strongAuth=0x0
            """.trimIndent(),
        )
        assertEquals(
            UNLOCK_CAUSE_SCREEN_SLEPT,
            classifyUnlockCause(
                "credential_rejected",
                summary.focusKind,
                summary.endScreen,
                summary.occluded,
                summary.verify,
                summary.bouncer,
            ),
        )
        assertNull(summary.injectAtMs)
    }
}
