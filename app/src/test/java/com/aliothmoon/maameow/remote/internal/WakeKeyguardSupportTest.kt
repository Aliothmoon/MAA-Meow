package com.aliothmoon.maameow.remote.internal

import android.view.Display
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeKeyguardSupportTest {

    @Test
    fun awaitBouncerReady_waitsFullSettleWhenLocked() {
        var now = 0L
        val retries = mutableListOf<Pair<DismissEvent, Boolean>>()
        val outcome = awaitBouncerReady(
            initialSettleMs = 2_000L,
            maxTotalMs = 5_000L,
            pollIntervalMs = 100L,
            clockMs = { now },
            sleep = { now += it },
            isKeyguardLocked = { true },
            consumeRetryableDismiss = { null },
            retryDismiss = { true },
            onRetry = { e, ok -> retries += e to ok },
        )
        assertEquals(SettleOutcome.READY_TO_INJECT, outcome)
        assertEquals(2_000L, now)
        assertEquals(0, retries.size)
    }

    @Test
    fun awaitBouncerReady_returnsImmediatelyWhenUnlockedDuringSettle() {
        var now = 0L
        val outcome = awaitBouncerReady(
            initialSettleMs = 2_000L,
            maxTotalMs = 5_000L,
            pollIntervalMs = 100L,
            clockMs = { now },
            sleep = { now += it },
            isKeyguardLocked = { now < 400L },
            consumeRetryableDismiss = { null },
            retryDismiss = { true },
            onRetry = { _, _ -> },
        )
        assertEquals(SettleOutcome.ALREADY_UNLOCKED, outcome)
        assertEquals(400L, now)
    }

    @Test
    fun awaitBouncerReady_retriesDismissOnceOnCancelledAndExtendsSettle() {
        var now = 0L
        var pendingEvent: DismissEvent? = null
        val retries = mutableListOf<Pair<DismissEvent, Boolean>>()
        val outcome = awaitBouncerReady(
            initialSettleMs = 1_200L,
            maxTotalMs = 5_000L,
            pollIntervalMs = 100L,
            redismissDelayMs = 300L,
            retrySettleMs = 1_200L,
            clockMs = { now },
            sleep = {
                now += it
                if (now == 500L) pendingEvent = DismissEvent.CANCELLED
                if (now == 1_000L) pendingEvent = DismissEvent.ERROR
            },
            isKeyguardLocked = { true },
            consumeRetryableDismiss = { pendingEvent.also { pendingEvent = null } },
            retryDismiss = { true },
            onRetry = { e, ok -> retries += e to ok },
        )
        assertEquals(SettleOutcome.READY_TO_INJECT, outcome)
        assertEquals(listOf(DismissEvent.CANCELLED to true), retries)
        // 500ms 触发取消 + 300ms 缓冲 + 1200ms 补等 = 2000ms
        assertEquals(2_000L, now)
    }

    @Test
    fun awaitBouncerReady_capsTotalTimeAtMaxTotalMs() {
        var now = 0L
        var fired = false
        val outcome = awaitBouncerReady(
            initialSettleMs = 4_500L,
            maxTotalMs = 5_000L,
            pollIntervalMs = 100L,
            redismissDelayMs = 300L,
            retrySettleMs = 1_200L,
            clockMs = { now },
            sleep = { now += it },
            isKeyguardLocked = { true },
            consumeRetryableDismiss = {
                if (!fired && now >= 4_200L) {
                    fired = true
                    DismissEvent.ERROR
                } else {
                    null
                }
            },
            retryDismiss = { true },
            onRetry = { _, _ -> },
        )
        assertEquals(SettleOutcome.READY_TO_INJECT, outcome)
        assertEquals(5_000L, now)
    }

    @Test
    fun awaitBouncerReady_returnsUnsupportedWhenKeyguardStateUnavailable() {
        var now = 0L
        val outcome = awaitBouncerReady(
            initialSettleMs = 2_000L,
            maxTotalMs = 5_000L,
            clockMs = { now },
            sleep = { now += it },
            isKeyguardLocked = { null },
            consumeRetryableDismiss = { null },
            retryDismiss = { true },
            onRetry = { _, _ -> },
        )
        assertEquals(SettleOutcome.UNSUPPORTED, outcome)
        assertEquals(0L, now)
    }

    @Test
    fun parseWindowFocusSummary_extractsFocusAndPolicyWithoutLeakingTitle() {
        val policy = """
            WINDOW MANAGER POLICY STATE (dumpsys window policy)
              mAwake=true mScreenOnEarly=true mScreenOnFully=true
              mKeyguardDrawComplete=true mWindowManagerDrawComplete=true
              screenState=SCREEN_STATE_ON
              isStatusBarKeyguard=true
              mShowingDream=false mKeyguardOccluded=false
        """.trimIndent()
        val displays = """
            WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)
              Display: mDisplayId=0 (organized)
              mCurrentFocus=Window{3a9f10c u0 NotificationShade 敏感标题不应该出现}
              mFocusedApp=ActivityRecord{123 u0 com.aliothmoon.maameow/.MainActivity}
        """.trimIndent()

        val summary = parseWindowFocusSummary(policy, displays)
        assertEquals(
            "focus=NotificationShade, mAwake=true, mScreenOnFully=true, screenState=SCREEN_STATE_ON, isStatusBarKeyguard=true, mShowingDream=false, mKeyguardOccluded=false",
            summary,
        )
    }

    @Test
    fun parseWindowFocusSummary_handlesNullFocusAndComponentWindow() {
        val displays = "  mCurrentFocus=Window{abcd123 u0 com.miui.aod/com.miui.aod.AntiMistouch}"
        assertEquals(
            "focus=com.miui.aod/com.miui.aod.AntiMistouch",
            parseWindowFocusSummary("", displays),
        )
        assertEquals("focus=null", parseWindowFocusSummary("", "  mCurrentFocus=null"))
        assertNull(parseWindowFocusSummary("", ""))
    }

    @Test
    fun parseWindowFocusSummary_takesMainDisplayWhenOtherDisplaysComeFirst() {
        // vivo：副屏排在前面，hash 段带包名
        val vivo = """
            WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)
              Display: mDisplayId=90000 rootTasks=0
              mCurrentFocus=null
              mFocusedApp=null
              Display: mDisplayId=0 rootTasks=5
              mCurrentFocus=Window{com.android.systemui:74e2b2a u0 NotificationShade}
              mFocusedApp=null
        """.trimIndent()
        assertEquals("focus=NotificationShade", parseWindowFocusSummary("", vivo))

        // 后台虚拟屏上的游戏排在主屏前面
        val withVirtualDisplay = """
              Display: mDisplayId=12 rootTasks=1
              mCurrentFocus=Window{1a2b3c u0 com.hypergryph.arknights/com.u8.sdk.U8UnityContext}
              Display: mDisplayId=0 rootTasks=3
              mCurrentFocus=Window{907e0c4 u0 NotificationShade}
        """.trimIndent()
        assertEquals("focus=NotificationShade", parseWindowFocusSummary("", withVirtualDisplay))

        // 主屏段里没有焦点行时退回全文
        val focusOutsideSections = """
            mCurrentFocus=Window{907e0c4 u0 NotificationShade}
              Display: mDisplayId=0 rootTasks=3
              mFocusedApp=null
              Display: mDisplayId=5 rootTasks=1
        """.trimIndent()
        assertEquals("focus=NotificationShade", parseWindowFocusSummary("", focusOutsideSections))
    }

    @Test
    fun parseCredentialChecks_countsVerifyLinesAndTakesLastBiometricsFlag() {
        val lines = listOf(
            "--------- beginning of system",
            "12-17 14:07:59.574  2070  2070 I LockSettingsService: Device doesn't implement AuthSecret HAL",
            "12-17 14:11:19.301  2070  2092 D LockSettingsService: spBasedDoVerifyCredential: user=0 hasEnrolledBiometrics=false",
            "12-17 14:11:21.004  2070  2092 D LockSettingsService: spBasedDoVerifyCredential: user=0 hasEnrolledBiometrics=true",
        )
        assertEquals(CredentialChecks(count = 2, biometrics = true), parseCredentialChecks(lines))
        assertEquals(CredentialChecks(count = 0, biometrics = null), parseCredentialChecks(lines.take(2)))
    }

    @Test
    fun keyguardDumpParser_prefersViewManagerFieldAndFallsBackToUpdateMonitor() {
        val parser = KeyguardDumpParser()
        assertFalse(parser.feed("        strongAuthFlags=4"))
        assertFalse(parser.feed("        mBouncerIsOrWillBeShowing=true"))
        assertEquals(KeyguardDump(bouncer = true, strongAuth = "4"), parser.result())
        assertTrue(parser.feed("      isBouncerShowing(): false"))
        assertEquals(KeyguardDump(bouncer = false, strongAuth = "4"), parser.result())

        val primary = KeyguardDumpParser()
        primary.feed("    mPrimaryBouncerFullyShown=false")
        assertEquals(false, primary.result().bouncer)
        assertEquals(KeyguardDump(bouncer = null, strongAuth = null), KeyguardDumpParser().result())
    }

    @Test
    fun keyguardDumpParser_keepsReadingUntilStrongAuthAndTakesFirst() {
        val parser = KeyguardDumpParser()
        assertFalse(parser.feed("      isBouncerShowing(): true"))
        assertTrue(parser.feed("        strongAuthFlags=80"))
        parser.feed("        strongAuthFlags=0")
        assertEquals(KeyguardDump(bouncer = true, strongAuth = "80"), parser.result())
    }

    @Test
    fun parseLastWakeRecord_takesLatestDefaultGroupWake() {
        val lines = listOf(
            "--------- beginning of system",
            "         1797917232.507 11753 12087 I PowerManagerService: Waking up from Dozing (uid=1000, reason=WAKE_REASON_POWER_BUTTON, details=android.policy:POWER)...",
            "         1797918257.683 31581 31908 I PowerGroup: Waking up power group from Asleep (groupId=0, uid=10123, reason=WAKE_REASON_APPLICATION, details=com.example.clock:alarm)...",
            "         1797918300.000 31581 31908 I PowerGroup: Waking up power group from Asleep (groupId=3, uid=2000, reason=WAKE_REASON_APPLICATION, details=vd)...",
            "         1797918301.000 31581 31908 I PowerManagerService: Going to sleep due to timeout (uid 1000)...",
        )
        assertEquals(
            WakeRecord(wallMs = 1_797_918_257_683L, by = "app", reason = "WAKE_REASON_APPLICATION"),
            parseLastWakeRecord(lines, appUid = 10_390),
        )
        assertNull(parseLastWakeRecord(lines.take(1), appUid = 10_390))
    }

    @Test
    fun parseLastWakeRecord_classifiesOwnerWithoutPackageName() {
        fun owner(uid: Int, details: String) = parseLastWakeRecord(
            listOf("1797917232.507 1 2 I PowerManagerService: Waking up from Asleep (uid=$uid, reason=WAKE_REASON_APPLICATION, details=$details)..."),
            appUid = 10_390,
        )?.by
        assertEquals("self", owner(10_390, "maameow"))
        assertEquals("systemui", owner(10_201, "com.android.systemui:NOTIFICATION"))
        assertEquals("shell", owner(2_000, "maameow:wake"))
        assertEquals("system", owner(1_000, "android.policy:POWER"))
        assertEquals("app", owner(10_123, "com.example.clock:alarm"))
    }

    @Test
    fun parseLastWakeUptime_readsPowerDump() {
        assertEquals(410_997_304L, parseLastWakeUptime("  mWakefulnessChanging=false\n  mLastWakeTime=410997304 (105937775 ms ago)"))
        assertEquals(12_345L, parseLastWakeUptime("  mLastGlobalWakeTime=12345 (1 ms ago)"))
        assertNull(parseLastWakeUptime("  mLastSleepTime=459039432 (57871062 ms ago)"))
    }

    @Test
    fun displayStateName_mapsKnownAndUnknownStates() {
        assertEquals("UNKNOWN", displayStateName(Display.STATE_UNKNOWN))
        assertEquals("OFF", displayStateName(Display.STATE_OFF))
        assertEquals("ON", displayStateName(Display.STATE_ON))
        assertEquals("DOZE", displayStateName(Display.STATE_DOZE))
        assertEquals("DOZE_SUSPEND", displayStateName(Display.STATE_DOZE_SUSPEND))
        assertEquals("STATE_99", displayStateName(99))
    }

    @Test
    fun screenStateLabel_prefersDisplayPanelStateOverInteractiveFlag() {
        // 硬件熄屏或面板不同步时 isDisplayInteractive 可能为 true，仍须按面板状态判 off / doze
        assertEquals("off", screenStateLabel(Display.STATE_OFF, screenOn = true))
        assertEquals("doze", screenStateLabel(Display.STATE_DOZE, screenOn = true))
        assertEquals("doze", screenStateLabel(Display.STATE_DOZE_SUSPEND, screenOn = false))
        assertEquals("on", screenStateLabel(Display.STATE_ON, screenOn = false))
        assertEquals("on", screenStateLabel(Display.STATE_ON_SUSPEND, screenOn = false))
        assertEquals("on", screenStateLabel(Display.STATE_VR, screenOn = null))
        assertEquals("on", screenStateLabel(Display.STATE_UNKNOWN, screenOn = true))
        assertEquals("off", screenStateLabel(Display.STATE_UNKNOWN, screenOn = false))
        assertEquals("unknown", screenStateLabel(Display.STATE_UNKNOWN, screenOn = null))
    }

    @Test
    fun parseWindowFocusSummary_fallsBackToMainDisplayPolicyForMissingKeys() {
        val policy = "  mKeyguardOccluded=false\n  screenState=SCREEN_STATE_ON"
        val displays = """
              Display: mDisplayId=12 rootTasks=1
              mAwake=false mScreenOnFully=false
              Display: mDisplayId=0 rootTasks=3
              mCurrentFocus=Window{907e0c4 u0 NotificationShade}
              DisplayPolicy: mAwake=true mScreenOnFully=true mKeyguardOccluded=true
        """.trimIndent()
        assertEquals(
            "focus=NotificationShade, mKeyguardOccluded=false, screenState=SCREEN_STATE_ON, mAwake=true, mScreenOnFully=true",
            parseWindowFocusSummary(policy, displays),
        )
    }

    @Test
    fun runParallelForensics_runsConcurrentlyAndIsolatesFailures() {
        val startMs = System.currentTimeMillis()
        val result = runParallelForensics(
            timeoutMs = 1_500L,
            clockMs = System::currentTimeMillis,
            captureChecks = {
                Thread.sleep(100L)
                CredentialChecks(count = 1, biometrics = true)
            },
            captureWakeSource = {
                Thread.sleep(100L)
                "by=system"
            },
            captureKeyguard = {
                Thread.sleep(100L)
                KeyguardDump(bouncer = true, strongAuth = "0")
            },
            captureFocus = {
                Thread.sleep(100L)
                error("boom")
            },
            captureInput = {
                Thread.sleep(100L)
                "dispatchEnabled=true"
            },
        )
        val elapsedMs = System.currentTimeMillis() - startMs
        assertEquals(CredentialChecks(count = 1, biometrics = true), result.credentialChecks)
        assertEquals(KeyguardDump(bouncer = true, strongAuth = "0"), result.keyguard)
        assertEquals("by=system", result.wakeSource)
        assertNull(result.windowFocus)
        assertEquals("dispatchEnabled=true", result.inputSummary)
        assertTrue("expected parallel execution (<350ms), took ${elapsedMs}ms", elapsedMs < 350L)
    }
}
