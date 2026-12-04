package com.aliothmoon.maameow.remote.internal

import com.aliothmoon.maameow.utils.device.Rom
import org.junit.Assert.assertEquals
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
        assertEquals(1_400L, WakeUnlockController.gestureSettleMs(0L, coldWake = true))
        assertEquals(1_600L, WakeUnlockController.gestureSettleMs(100L, coldWake = true))
        assertEquals(3_000L, WakeUnlockController.gestureSettleMs(2_000L, coldWake = true))
    }
}
