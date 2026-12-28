package com.aliothmoon.maameow.remote.internal

import android.view.Display
import com.aliothmoon.maameow.utils.device.Rom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BouncerSettleTest {

    @Test
    fun activeDeviceKeepsBaseline() {
        // 屏幕本就亮着，唤醒接近 0，不额外拖慢亮屏解锁
        assertEquals(1_200L, WakeUnlockController.bouncerSettleMs(0L))
        assertEquals(1_200L, WakeUnlockController.bouncerSettleMs(0L, coldWake = false))
    }

    @Test
    fun coldWakeUsesLongerBaselineEvenWhenInteractiveFlipsFast() {
        // 息屏/Doze 下 isDisplayInteractive 往往几十 ms 就变 true，冷唤醒需留足 bouncer 弹出时间
        assertEquals(2_000L, WakeUnlockController.bouncerSettleMs(0L, coldWake = true))
        assertEquals(2_172L, WakeUnlockController.bouncerSettleMs(86L, coldWake = true))
    }

    @Test
    fun screenLitByOthersStillCountsAsColdWhilePanelIsOff() {
        // HyperOS 4 现场：isScreenOn 已为 true，display=OFF->ON (+110ms)，只等 800ms 就回放
        assertTrue(WakeUnlockController.isColdWake(screenWasOn = true, initialDisplay = Display.STATE_OFF))
        assertTrue(WakeUnlockController.isColdWake(screenWasOn = true, initialDisplay = Display.STATE_DOZE))
        assertTrue(WakeUnlockController.isColdWake(screenWasOn = true, initialDisplay = Display.STATE_DOZE_SUSPEND))
    }

    @Test
    fun coldWakeFollowsInteractiveFlagWhenPanelIsOnOrUnknown() {
        for (display in listOf(Display.STATE_ON, Display.STATE_UNKNOWN)) {
            assertFalse(WakeUnlockController.isColdWake(screenWasOn = true, initialDisplay = display))
            assertTrue(WakeUnlockController.isColdWake(screenWasOn = false, initialDisplay = display))
        }
    }

    @Test
    fun deepSleepWakeGetsProportionallyLongerSettle() {
        // #230 现场：唤醒约 1.2 秒，原来只等 1.2 秒就打 PIN
        assertEquals(3_600L, WakeUnlockController.bouncerSettleMs(1_200L))
        assertEquals(4_400L, WakeUnlockController.bouncerSettleMs(1_200L, coldWake = true))
    }

    @Test
    fun settleIsCappedSoCountdownBudgetSurvives() {
        assertEquals(5_000L, WakeUnlockController.bouncerSettleMs(5_000L))
        assertEquals(5_000L, WakeUnlockController.bouncerSettleMs(60_000L))
        assertEquals(5_000L, WakeUnlockController.bouncerSettleMs(5_000L, coldWake = true))
    }

    @Test
    fun xiaomiRomsUseFingerprintWakeDetailsToSkipProximityLock() {
        assertEquals("android.policy:FINGERPRINT", WakeUnlockController.wakeDetailsFor(Rom("hyperos", "3.0")))
        assertEquals("android.policy:FINGERPRINT", WakeUnlockController.wakeDetailsFor(Rom("hyperos", "4.0")))
        assertEquals("android.policy:FINGERPRINT", WakeUnlockController.wakeDetailsFor(Rom("miui", "V140")))
    }

    @Test
    fun nonXiaomiRomsKeepDefaultWakeDetails() {
        assertEquals("maameow:wake", WakeUnlockController.wakeDetailsFor(Rom("originos", "6")))
        assertEquals("maameow:wake", WakeUnlockController.wakeDetailsFor(Rom("coloros", "V16.0.0")))
        assertEquals("maameow:wake", WakeUnlockController.wakeDetailsFor(Rom("magicos", "10.0.0")))
        assertEquals("maameow:wake", WakeUnlockController.wakeDetailsFor(Rom("other", "")))
    }

    @Test
    fun gestureSettleScalesOnColdWakeAndStaysFixedOnWarmWake() {
        assertEquals(800L, WakeUnlockController.gestureSettleMs(0L, coldWake = false))
        assertEquals(800L, WakeUnlockController.gestureSettleMs(500L, coldWake = false))
        assertEquals(2_400L, WakeUnlockController.gestureSettleMs(0L, coldWake = true))
        assertEquals(2_600L, WakeUnlockController.gestureSettleMs(100L, coldWake = true))
        assertEquals(3_000L, WakeUnlockController.gestureSettleMs(2_000L, coldWake = true))
    }

    /** 只有确认密码页从没弹过才重放，否则可能累计输错次数 */
    @Test
    fun gestureIsReplayedOnlyWhenBouncerWasNeverShown() {
        val on = listOf("on", "on")
        fun retry(
            bouncers: List<Boolean?> = listOf(false, false),
            screens: List<String> = on,
            elapsedMs: Long = 11_000L,
            replayMs: Long = 2_500L,
        ) = WakeUnlockController.canReplayAgain(bouncers, screens, elapsedMs, replayMs)

        assertTrue(retry())
        assertFalse(retry(bouncers = listOf(true, false)))
        assertFalse(retry(bouncers = listOf(false, true)))
        assertFalse(retry(bouncers = listOf(null, false)))
        assertFalse(retry(bouncers = listOf(false, null)))
        // 熄屏会收起密码页
        assertFalse(retry(screens = listOf("off", "on")))
        assertFalse(retry(screens = listOf("on", "doze")))
        // 长手势再放一遍会逼近 IPC 超时
        assertFalse(retry(elapsedMs = 17_000L, replayMs = 6_000L))
    }
}
