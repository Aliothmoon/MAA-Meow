package com.aliothmoon.maameow.remote.internal

import android.content.Intent
import android.os.Binder
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import com.aliothmoon.maameow.constant.WakeUnlockResult
import com.aliothmoon.maameow.domain.models.UnlockCredential
import com.aliothmoon.maameow.domain.models.UnlockGesture
import com.aliothmoon.maameow.maa.InputControlUtils
import com.aliothmoon.maameow.maa.InputVerifierDump
import com.aliothmoon.maameow.remote.WakeOutcome
import com.aliothmoon.maameow.remote.internal.ScreenPowerAttempts.SleepAction
import com.aliothmoon.maameow.remote.internal.ScreenPowerAttempts.WakeAction
import com.aliothmoon.maameow.remote.internal.WakeUnlockController.LOCK_SETTLE_MS
import com.aliothmoon.maameow.remote.internal.WakeUnlockController.lockAndSleep
import com.aliothmoon.maameow.third.wrappers.DisplayManager
import com.aliothmoon.maameow.third.wrappers.PowerManager
import com.aliothmoon.maameow.third.wrappers.ServiceManager
import com.aliothmoon.maameow.third.wrappers.WindowManager
import com.aliothmoon.maameow.utils.device.Rom
import com.aliothmoon.maameow.utils.device.RomDetector
import java.util.concurrent.atomic.AtomicReference

/** 唤醒/解锁/锁屏；提权进程内完成，凭证支持纯数字 PIN 与录制手势 */
object WakeUnlockController {

    private const val SCREEN_ON_TIMEOUT_MS = 5_000L
    private const val DISPLAY_ON_TIMEOUT_MS = 2_000L
    private const val DISPLAY_ON_POLL_MS = 50L
    private const val KEY_WAKE_TIMEOUT_MS = 2_000L
    private const val KEYGUARD_GONE_TIMEOUT_MS = 5_000L

    /** 息屏/AOD 刚切到 Display.STATE_ON 时再让 Keyguard 稳一下，避免 dismissKeyguard 在过渡期被吞 */
    private const val POST_WAKE_DISMISS_DELAY_MS = 300L

    /** bouncer 就绪基线：亮屏热机 1.2s，息屏/Doze 冷唤醒 2.0s */
    private const val BOUNCER_SETTLE_MS = 1_200L
    private const val COLD_BOUNCER_SETTLE_MS = 2_000L

    /** 限制稳定等待，避免拉长定时任务启动耗时 */
    private const val BOUNCER_SETTLE_MAX_MS = 5_000L
    private const val DIGIT_GAP_MS = 50L

    /** PIN 注入补足到固定时长，trace 与触发日志的耗时推不出位数；常见位数都在预算内 */
    private const val PIN_INJECT_BUDGET_MS = 1_000L

    /** 手势回放前等锁屏首屏稳定；冷唤醒需留足动画与触摸就绪窗口，ColorOS 17 长时间息屏后 1.8s 内回放常解不开 */
    private const val GESTURE_SETTLE_MS = 800L
    private const val COLD_GESTURE_SETTLE_MS = 2_400L
    private const val GESTURE_SETTLE_MAX_MS = 3_000L

    /** 解锁后等锁屏退场与桌面恢复，避免紧跟的 startActivity 被过渡吞掉 */
    private const val POST_UNLOCK_SETTLE_MS = 500L

    /** 测试：上锁/息屏后等待系统稳定再解锁 */
    private const val LOCK_SETTLE_MS = 500L
    private const val SCREEN_OFF_TIMEOUT_MS = 3_000L

    private const val DEFAULT_WAKE_DETAILS = "maameow:wake"

    /** MIUI/HyperOS 的 BaseMiuiPhoneWindowManager 跳过 MiuiScreenOnProximityLock 的白名单标识 */
    private const val XIAOMI_SKIP_PROXIMITY_WAKE_DETAILS = "android.policy:FINGERPRINT"

    /** 时钟误差余量 */
    private const val CREDENTIAL_CHECK_MARGIN_MS = 200L

    /** 不超过 [POST_UNLOCK_SETTLE_MS]，成功路径不额外变慢 */
    private const val SUCCESS_CREDENTIAL_CHECK_TIMEOUT_MS = 500L

    /** 手势成功的 99% 以上在此之前就解开，dump 占用 SystemUI 也影响不到它们 */
    private const val STILL_LOCKED_SAMPLE_MS = 2_000L

    /** 叠上长手势也不逼近 IPC_TIMEOUT_MS */
    private const val FAILURE_FORENSICS_TIMEOUT_MS = 1_800L

    /** 重放一次手势的最晚收尾时间，给 IPC_TIMEOUT_MS 留余量 */
    private const val GESTURE_RETRY_DEADLINE_MS = 27_000L

    /** 取时才拼文本 */
    @Volatile
    private var last: WakeTrace? = null

    /**
     * 最近一次解锁（含自测）的步骤与耗时，App 解锁失败时取走写进触发日志
     * @param sinceElapsedMs App 发起解锁时的 elapsedRealtime；更早开始的不算，免得把别次的过程记到这次头上
     */
    fun lastTrace(sinceElapsedMs: Long): String =
        last?.takeIf { it.startMs >= sinceElapsedMs }?.render().orEmpty()

    /**
     * 设置页自测：先 [lockAndSleep]，等待 [LOCK_SETTLE_MS] 后再解锁
     * 整段在提权进程内完成，避免息屏后 App 侧协程被挂起
     * @param type [UnlockCredential.type]
     */
    fun testUnlock(type: String, payload: String): Int = traced("test unlock, $type") {
        lockForTest(it) ?: unlockBy(type, payload, it)
    }

    /** @return 非 null 即上锁失败的结果码 */
    private fun lockForTest(trace: WakeTrace): Int? {
        val lockCode = lockAndSleep(trace)
        if (lockCode != WakeUnlockResult.OK) return lockCode
        trace.i("locked for test, settle ${LOCK_SETTLE_MS}ms")
        Thread.sleep(LOCK_SETTLE_MS)
        return null
    }

    /** lockNow 上锁并 goToSleep 息屏 */
    fun lockAndSleep(): Int = lockAndSleep(WakeTrace())

    private fun lockAndSleep(trace: WakeTrace): Int {
        val pm = ServiceManager.getPowerManager()
        val wm = ServiceManager.getWindowManager()

        if (!wm.lockNow()) {
            trace.w("lockNow unavailable")
            return WakeUnlockResult.UNSUPPORTED
        }
        if (!pollUntil(KEYGUARD_GONE_TIMEOUT_MS) { wm.isKeyguardLocked == true }) {
            // 锁屏方式为「无」时 lockNow 后 keyguard 永不出现；滑动/密码锁屏均会出现，
            // 超时且非 secure 即视为未设置锁屏，此时也无需息屏验证
            if (wm.isKeyguardSecure(0) != true) {
                trace.i("keyguard never appeared and not secure — no lock screen configured")
                return WakeUnlockResult.NO_KEYGUARD
            }
            trace.w("keyguard did not lock after lockNow")
            return WakeUnlockResult.LOCK_FAILED
        }

        if (!ensureScreenOff(pm, trace)) {
            trace.w("screen still on after sleep attempts (keyguard already locked)")
        } else {
            trace.i("screen locked and off")
        }
        return WakeUnlockResult.OK
    }

    internal fun wakeDetailsFor(rom: Rom = RomDetector.current): String =
        if (rom.isXiaomi) XIAOMI_SKIP_PROXIMITY_WAKE_DETAILS else DEFAULT_WAKE_DETAILS

    internal fun bouncerSettleMs(wakeCostMs: Long, coldWake: Boolean = false): Long {
        val base = if (coldWake) COLD_BOUNCER_SETTLE_MS else BOUNCER_SETTLE_MS
        return (base + wakeCostMs * 2).coerceAtMost(BOUNCER_SETTLE_MAX_MS)
    }

    internal fun gestureSettleMs(wakeCostMs: Long, coldWake: Boolean = false): Long {
        val base = if (coldWake) COLD_GESTURE_SETTLE_MS else GESTURE_SETTLE_MS
        return (base + if (coldWake) wakeCostMs * 2 else 0L).coerceAtMost(GESTURE_SETTLE_MAX_MS)
    }

    /** 被别的来源抢先点亮时 isScreenOn 已为 true，面板却还在 OFF/DOZE 过渡，仍按冷唤醒等 */
    internal fun isColdWake(screenWasOn: Boolean, initialDisplay: Int): Boolean = when (initialDisplay) {
        Display.STATE_OFF, Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND -> true
        else -> !screenWasOn
    }

    private sealed interface WakeCheck {
        /** @param wasOn 屏幕不是这次点亮的 */
        data class Ready(val wasOn: Boolean, val coldWake: Boolean, val wakeCostMs: Long) : WakeCheck
        data class Done(val resultCode: Int) : WakeCheck
    }

    /**
     * 亮屏（含等待主屏进入 Display.STATE_ON）并确认 keyguard 还在
     */
    private fun wakeAndRequireKeyguard(
        pm: PowerManager,
        dm: DisplayManager,
        wm: WindowManager,
        trace: WakeTrace,
    ): WakeCheck {
        val startMs = SystemClock.elapsedRealtime()
        val screenWasOn = pm.isScreenOn(0)
        val initialDisplay = dm.getDisplayState(0)
        if (!ensureScreenOn(pm, trace)) {
            trace.w("screen did not turn on after wakeUp and key fallback")
            return WakeCheck.Done(WakeUnlockResult.WAKE_FAILED)
        }
        val interactiveMs = SystemClock.elapsedRealtime() - startMs

        // isDisplayInteractive 在 system_server 里几十 ms 就翻 true，但面板与 SystemUI 可能还在 OFF/DOZE 过渡
        val displayWaitStartMs = SystemClock.elapsedRealtime()
        val finalDisplay = waitForDisplayOn(dm, initialDisplay)
        val displayWaitMs = SystemClock.elapsedRealtime() - displayWaitStartMs
        val totalWakeMs = SystemClock.elapsedRealtime() - startMs

        val displayNote = if (initialDisplay != Display.STATE_UNKNOWN) {
            ", display=${displayStateName(initialDisplay)}->${displayStateName(finalDisplay)} (+${displayWaitMs}ms)"
        } else {
            ""
        }
        trace.i("screen on in ${interactiveMs}ms, wasOn=$screenWasOn$displayNote")
        val coldWake = isColdWake(screenWasOn, initialDisplay)
        if (coldWake) {
            // 续一下锁屏亮屏计时，避免短超时 ROM 在等 bouncer 期间自己熄回去
            pm.userActivity(0)
        }

        val locked = wm.isKeyguardLocked
        if (locked == null) {
            trace.w("isKeyguardLocked unavailable")
            return WakeCheck.Done(WakeUnlockResult.UNSUPPORTED)
        }
        if (!locked) {
            trace.i("keyguard not showing, nothing to do")
            return WakeCheck.Done(WakeUnlockResult.OK)
        }
        return WakeCheck.Ready(wasOn = screenWasOn, coldWake = coldWake, wakeCostMs = totalWakeMs)
    }

    private fun waitForDisplayOn(dm: DisplayManager, initialState: Int): Int {
        if (initialState == Display.STATE_UNKNOWN) return Display.STATE_UNKNOWN
        var state = dm.getDisplayState(0)
        if (state == Display.STATE_ON || state == Display.STATE_UNKNOWN) return state
        pollUntil(DISPLAY_ON_TIMEOUT_MS, intervalMs = DISPLAY_ON_POLL_MS) {
            state = dm.getDisplayState(0)
            state == Display.STATE_ON || state == Display.STATE_UNKNOWN
        }
        return state
    }

    /**
     * 解锁后按需拉起并确认界面到主屏前台；解锁没成但锁屏已不在也照拉
     * @param type [UnlockCredential.type]，null 不碰锁屏
     */
    fun wakeAndLaunch(type: String?, payload: String, launchIntent: Intent?): WakeOutcome =
        traced("unlock, ${type ?: "skipped"}") { trace ->
            var unlockedAtMs = 0L
            val code = unlockBy(type, payload, trace) { unlockedAtMs = SystemClock.elapsedRealtime() }
            WakeOutcome(code, launchIntent != null && launchUi(type, code, launchIntent, unlockedAtMs, trace))
        }

    private fun unlockBy(
        type: String?,
        payload: String,
        trace: WakeTrace,
        onUnlocked: () -> Unit = {},
    ): Int = when (type) {
        null -> WakeUnlockResult.OK
        UnlockCredential.TYPE_PIN -> doUnlock(payload, trace, onUnlocked)
        UnlockCredential.TYPE_GESTURE -> doUnlockWithGesture(payload, trace, onUnlocked)
        else -> doUnlock("", trace, onUnlocked)
    }

    private fun launchUi(
        type: String?,
        unlockCode: Int,
        intent: Intent,
        unlockedAtMs: Long,
        trace: WakeTrace,
    ): Boolean {
        if (unlockCode != WakeUnlockResult.OK && ServiceManager.getWindowManager().isKeyguardLocked != false) {
            trace.w("still locked, ui launch skipped")
            return false
        }
        if (type != null) {
            // 扣掉解锁后查 logcat 已花的时间
            val elapsed = if (unlockedAtMs > 0L) (SystemClock.elapsedRealtime() - unlockedAtMs).coerceAtLeast(0L) else 0L
            val remaining = (POST_UNLOCK_SETTLE_MS - elapsed).coerceAtLeast(0L)
            if (remaining > 0L) {
                trace.i("settle ${remaining}ms before ui launch")
                Thread.sleep(remaining)
            }
        }
        return ActivityUtils.launchAndConfirm(intent, onInfo = trace::i, onWarn = trace::w)
    }

    /** @param credential 纯数字 PIN，无凭证锁屏传空串 */
    private fun doUnlock(credential: String, trace: WakeTrace, onUnlocked: () -> Unit = {}): Int {
        val pm = ServiceManager.getPowerManager()
        val dm = ServiceManager.getDisplayManager()
        val wm = ServiceManager.getWindowManager()

        return withColdWakeProximityGuard(pm, trace) {
            val wake = when (val check = wakeAndRequireKeyguard(pm, dm, wm, trace)) {
                is WakeCheck.Done -> return check.resultCode
                is WakeCheck.Ready -> check
            }

            val secure = wm.isKeyguardSecure(0) ?: false
            trace.i("keyguard locked, secure=$secure")

            if (wake.coldWake) {
                Thread.sleep(POST_WAKE_DISMISS_DELAY_MS)
                keyguardGoneBeforeInject(wm, "dismiss", trace)?.let { return it }
            }

            val dismissWatcher = KeyguardDismissWatcher { event ->
                trace.i("dismissKeyguard callback: ${event.label}")
            }
            if (!wm.dismissKeyguard(dismissWatcher.proxy)) {
                trace.w("dismissKeyguard unavailable on this ROM")
                return WakeUnlockResult.UNSUPPORTED
            }
            trace.i("dismissKeyguard requested")

            if (!secure) {
                return if (pollKeyguardGone(wm, pm)) {
                    onUnlocked()
                    trace.i("unlocked (insecure keyguard)")
                    WakeUnlockResult.OK
                } else {
                    trace.w("insecure keyguard did not dismiss")
                    logFailureSnapshot(pm, dm, wake, dismissWatcher, trace)
                    WakeUnlockResult.CREDENTIAL_REJECTED
                }
            }

            if (credential.isEmpty()) {
                trace.w("secure keyguard but no credential configured")
                return WakeUnlockResult.CREDENTIAL_REQUIRED
            }
            if (credential.any { !it.isDigit() }) {
                trace.w("only numeric PIN is supported")
                return WakeUnlockResult.CREDENTIAL_REQUIRED
            }

            // bouncer 弹出期间 isKeyguardLocked 仍为 true；轮询等待，中途若被系统取消则补请求一次 dismissKeyguard
            fun settleBouncer(settleMs: Long): Int? = when (
                awaitBouncerReady(
                    initialSettleMs = settleMs,
                    maxTotalMs = BOUNCER_SETTLE_MAX_MS,
                    redismissDelayMs = POST_WAKE_DISMISS_DELAY_MS,
                    retrySettleMs = BOUNCER_SETTLE_MS,
                    isKeyguardLocked = { wm.isKeyguardLocked },
                    consumeRetryableDismiss = dismissWatcher::consumeRetryable,
                    retryDismiss = { wm.dismissKeyguard(dismissWatcher.proxy) },
                    onRetry = { event, ok ->
                        trace.w("dismissKeyguard ${event.label} during settle, retrying once (ok=$ok)")
                    },
                )
            ) {
                SettleOutcome.ALREADY_UNLOCKED -> {
                    trace.i("keyguard gone before PIN injection, skipped")
                    WakeUnlockResult.OK
                }

                SettleOutcome.UNSUPPORTED -> {
                    trace.w("isKeyguardLocked unavailable before PIN injection")
                    WakeUnlockResult.UNSUPPORTED
                }

                SettleOutcome.READY_TO_INJECT -> null
            }

            val settleStartMs = SystemClock.elapsedRealtime()
            settleBouncer(bouncerSettleMs(wake.wakeCostMs, coldWake = wake.coldWake))?.let { return it }
            relightIfDark(pm, dm, wake, dismissWatcher, trace) {
                Thread.sleep(POST_WAKE_DISMISS_DELAY_MS)
                wm.dismissKeyguard(dismissWatcher.proxy)
                settleBouncer(COLD_BOUNCER_SETTLE_MS)
            }?.let { return it }
            val actualSettleMs = SystemClock.elapsedRealtime() - settleStartMs
            val startScreen = currentScreenLabel(dm, pm)
            // 位数不进任何日志：logcat 也会在提权进程死亡时被补报
            trace.i("injecting PIN after ${actualSettleMs}ms settle (wake ${wake.wakeCostMs}ms, cold=${wake.coldWake}), startScreen=$startScreen")

            val injectStartMs = SystemClock.elapsedRealtime()
            val injectWallMs = System.currentTimeMillis()
            var events = 0
            var eventsOk = 0
            var firstFailureReason: String? = null
            fun injectKeyStep(ok: Boolean) {
                events++
                if (ok) {
                    eventsOk++
                } else if (firstFailureReason == null) {
                    firstFailureReason = InputControlUtils.getLastInjectFailure()
                }
            }
            for (c in credential) {
                val keyCode = KeyEvent.KEYCODE_0 + (c - '0')
                injectKeyStep(InputControlUtils.keyDown(keyCode, 0))
                injectKeyStep(InputControlUtils.keyUp(keyCode, 0))
                Thread.sleep(DIGIT_GAP_MS)
            }
            // 部分 ROM 输完自动解锁，仍锁着才补 ENTER
            if (wm.isKeyguardLocked != false) {
                injectKeyStep(InputControlUtils.keyDown(KeyEvent.KEYCODE_ENTER, 0))
                injectKeyStep(InputControlUtils.keyUp(KeyEvent.KEYCODE_ENTER, 0))
            }
            val delivery = Delivery.of(eventsOk, events)
            val padMs = PIN_INJECT_BUDGET_MS - (SystemClock.elapsedRealtime() - injectStartMs)
            if (padMs > 0) Thread.sleep(padMs)
            val reasonNote = if (delivery != Delivery.ALL && !firstFailureReason.isNullOrBlank()) {
                ", reason=$firstFailureReason"
            } else {
                ""
            }
            trace.i("PIN injected, endScreen=${currentScreenLabel(dm, pm)}, delivery=${delivery.label}$reasonNote")

            val pollStartMs = SystemClock.elapsedRealtime()
            if (pollKeyguardGone(wm, pm)) {
                onUnlocked()
                trace.i("unlocked (PIN accepted) after ${SystemClock.elapsedRealtime() - pollStartMs}ms")
                logCredentialChecks(injectWallMs, trace, timeoutMs = SUCCESS_CREDENTIAL_CHECK_TIMEOUT_MS)
                WakeUnlockResult.OK
            } else {
                // 不重试，避免连续输错触发系统锁定
                val cause = if (delivery == Delivery.ALL) {
                    "wrong PIN, or bouncer was not ready and swallowed the keys"
                } else {
                    "key delivery=${delivery.label}: events likely blocked by the system"
                }
                trace.w("still locked ${SystemClock.elapsedRealtime() - pollStartMs}ms after PIN injection — $cause")
                logFailureSnapshot(pm, dm, wake, dismissWatcher, trace, injectWallMs = injectWallMs)
                WakeUnlockResult.CREDENTIAL_REJECTED
            }
        }
    }

    /**
     * 亮屏并回放录制的解锁手势
     * @param gestureJson 空串表示未录制
     */
    private fun doUnlockWithGesture(gestureJson: String, trace: WakeTrace, onUnlocked: () -> Unit = {}): Int {
        val gesture = UnlockGesture.parseOrNull(gestureJson) { trace.w(it) }
        if (gesture == null || gesture.steps.isEmpty()) {
            trace.w("no usable gesture recorded")
            return WakeUnlockResult.GESTURE_EMPTY
        }

        val pm = ServiceManager.getPowerManager()
        val dm = ServiceManager.getDisplayManager()
        val wm = ServiceManager.getWindowManager()

        return withColdWakeProximityGuard(pm, trace) {
            val wake = when (val check = wakeAndRequireKeyguard(pm, dm, wm, trace)) {
                is WakeCheck.Done -> return check.resultCode
                is WakeCheck.Ready -> check
            }

            // 与录制一致，在 keyguard 还在时采样
            val screen = ScreenGeometry.current() ?: run {
                trace.w("screen geometry unavailable")
                return WakeUnlockResult.UNSUPPORTED
            }
            if (screen.rotation != gesture.rotation) {
                trace.w("rotation ${screen.rotation} != recorded ${gesture.rotation}")
                return WakeUnlockResult.GESTURE_SCREEN_MISMATCH
            }
            if (screen.width != gesture.screenWidth || screen.height != gesture.screenHeight) {
                trace.w(
                    "screen ${screen.width}x${screen.height} != recorded" +
                            " ${gesture.screenWidth}x${gesture.screenHeight}, scaling"
                )
            }

            // 录制起点就是亮屏后的锁屏首屏，这里不能再 dismissKeyguard 打乱状态
            val settleMs = gestureSettleMs(wake.wakeCostMs, coldWake = wake.coldWake)
            Thread.sleep(settleMs)
            keyguardGoneBeforeInject(wm, "gesture", trace)?.let { return it }
            relightIfDark(pm, dm, wake, dismissWatcher = null, trace = trace) {
                Thread.sleep(COLD_GESTURE_SETTLE_MS)
                keyguardGoneBeforeInject(wm, "gesture", trace)
            }?.let { return it }
            val actions = UnlockGestureReplay.timeline(gesture, screen.width, screen.height)
            if (actions.none { it is InjectAction.Down }) {
                trace.w("gesture has nothing to replay")
                return WakeUnlockResult.GESTURE_EMPTY
            }
            // 不报步数：点按录的手势步数就是 PIN 位数
            var attempt = replayGesture(
                actions, pm, dm, wm, trace,
                note = "after ${settleMs}ms settle (wake ${wake.wakeCostMs}ms, cold=${wake.coldWake})",
                onUnlocked = onUnlocked,
            )
            if (!attempt.unlocked && bouncerNeverShown(attempt, pm, dm, trace)) {
                keyguardGoneBeforeInject(wm, "gesture", trace)?.let { return it }
                attempt = replayGesture(
                    actions, pm, dm, wm, trace,
                    note = "after bouncer never showed (retry)",
                    onUnlocked = onUnlocked,
                )
            }
            if (attempt.unlocked) {
                WakeUnlockResult.OK
            } else {
                logFailureSnapshot(pm, dm, wake, dismissWatcher = null, trace = trace, injectWallMs = attempt.injectWallMs)
                WakeUnlockResult.CREDENTIAL_REJECTED
            }
        }
    }

    private class GestureAttempt(
        val unlocked: Boolean,
        val injectWallMs: Long,
        val replayMs: Long,
        val endScreen: String,
        val bouncerMid: Boolean?,
    )

    private fun replayGesture(
        actions: List<InjectAction>,
        pm: PowerManager,
        dm: DisplayManager,
        wm: WindowManager,
        trace: WakeTrace,
        note: String,
        onUnlocked: () -> Unit,
    ): GestureAttempt {
        val startScreen = currentScreenLabel(dm, pm)
        pm.userActivity(0)
        trace.i("replaying gesture $note, startScreen=$startScreen")
        val injectWallMs = System.currentTimeMillis()
        val replayStartMs = SystemClock.elapsedRealtime()
        val stats = UnlockGestureReplay.execute(actions, onKeepAwake = { pm.userActivity(0) })
        val replayMs = SystemClock.elapsedRealtime() - replayStartMs
        val endScreen = currentScreenLabel(dm, pm)
        pm.userActivity(0)
        trace.i("replay done, endScreen=$endScreen, injected $stats")

        val bouncerMid = AtomicReference<Boolean?>()
        val pollStartMs = SystemClock.elapsedRealtime()
        val unlocked = pollKeyguardGone(wm, pm, onStillLocked = { sampleBouncerAsync(trace, bouncerMid::set) })
        val pollMs = SystemClock.elapsedRealtime() - pollStartMs
        if (unlocked) {
            onUnlocked()
            trace.i("unlocked (gesture accepted) after ${pollMs}ms")
            logCredentialChecks(injectWallMs, trace, timeoutMs = SUCCESS_CREDENTIAL_CHECK_TIMEOUT_MS)
        } else {
            val cause = if (stats.allAccepted) {
                "all injected: stale trajectory, or keyguard ignores injected events"
            } else {
                "some injections not delivered: events likely blocked by the system"
            }
            trace.w("still locked ${pollMs}ms after gesture replay — $cause")
        }
        return GestureAttempt(unlocked, injectWallMs, replayMs, endScreen, bouncerMid.get())
    }

    /** 密码页没弹过就还没提交过凭证，重放不会累计输错次数；其余情况一律不重试，避免触发系统锁定 */
    private fun bouncerNeverShown(
        attempt: GestureAttempt,
        pm: PowerManager,
        dm: DisplayManager,
        trace: WakeTrace,
    ): Boolean {
        if (attempt.bouncerMid != false) return false
        val bouncerEnd = captureKeyguardDump().bouncer
        return canReplayAgain(
            bouncers = listOf(attempt.bouncerMid, bouncerEnd),
            screens = listOf(attempt.endScreen, currentScreenLabel(dm, pm)),
            elapsedMs = SystemClock.elapsedRealtime() - trace.startMs,
            replayMs = attempt.replayMs,
        )
    }

    /** 熄屏会收起密码页，屏幕没一直亮着就不能断定没弹过 */
    internal fun canReplayAgain(
        bouncers: List<Boolean?>,
        screens: List<String>,
        elapsedMs: Long,
        replayMs: Long,
    ): Boolean = bouncers.all { it == false } &&
            screens.all { it == "on" } &&
            elapsedMs + replayMs + KEYGUARD_GONE_TIMEOUT_MS + FAILURE_FORENSICS_TIMEOUT_MS <= GESTURE_RETRY_DEADLINE_MS

    /**
     * 等待期间又熄屏就重新点亮一次；黑屏下注入必然落空，仍不亮就放弃
     * @param resettle 点亮后重新等锁屏就绪，返回非 null 即不该再注入
     * @return 非 null 即不该注入，调用方直接返回
     */
    private inline fun relightIfDark(
        pm: PowerManager,
        dm: DisplayManager,
        wake: WakeCheck.Ready,
        dismissWatcher: KeyguardDismissWatcher?,
        trace: WakeTrace,
        resettle: () -> Int?,
    ): Int? {
        val before = currentScreenLabel(dm, pm)
        if (!isDark(before)) return null
        trace.w("screen $before before injection, waking again")
        if (ensureScreenOn(pm, trace)) {
            waitForDisplayOn(dm, dm.getDisplayState(0))
            pm.userActivity(0)
            resettle()?.let { return it }
        }
        val after = currentScreenLabel(dm, pm)
        if (!isDark(after)) return null
        trace.w("injection skipped, endScreen=$after")
        logFailureSnapshot(pm, dm, wake, dismissWatcher, trace)
        return WakeUnlockResult.CREDENTIAL_REJECTED
    }

    private fun isDark(label: String): Boolean = label == "off" || label == "doze"

    /**
     * 等待期间续亮屏，免得失败快照前已超时熄屏、收起 bouncer
     * @param onStillLocked 过了 [STILL_LOCKED_SAMPLE_MS] 仍锁着时调一次，不能阻塞
     */
    private fun pollKeyguardGone(
        wm: WindowManager,
        pm: PowerManager,
        onStillLocked: (() -> Unit)? = null,
    ): Boolean {
        val startMs = SystemClock.elapsedRealtime()
        var lastKeepAwakeMs = startMs
        var stillLocked = onStillLocked
        return pollUntil(KEYGUARD_GONE_TIMEOUT_MS) {
            if (wm.isKeyguardLocked == false) return@pollUntil true
            val now = SystemClock.elapsedRealtime()
            if (now - lastKeepAwakeMs >= UnlockGestureReplay.KEEP_AWAKE_INTERVAL_MS) {
                pm.userActivity(0)
                lastKeepAwakeMs = now
            }
            if (now - startMs >= STILL_LOCKED_SAMPLE_MS) {
                stillLocked?.invoke()
                stillLocked = null
            }
            false
        }
    }

    /** 与失败快照里的 bouncer 对照，区分没弹出和弹出后又收起 */
    private fun sampleBouncerAsync(trace: WakeTrace, onSampled: (Boolean?) -> Unit) {
        Thread({
            val bouncer = captureKeyguardDump().bouncer
            onSampled(bouncer)
            trace.i("bouncer ${STILL_LOCKED_SAMPLE_MS}ms after replay: ${bouncer ?: "unknown"}")
        }, "wake-bouncer-mid").apply {
            isDaemon = true
            start()
        }
    }

    private fun currentScreenLabel(dm: DisplayManager, pm: PowerManager): String =
        screenStateLabel(dm.getDisplayState(0), pm.isScreenOnOrNull(0))

    /** 仍锁着时 0 次即没提交、有次数即被拒；成功也记，看该 ROM 打不打这行日志 */
    private fun logCredentialChecks(sinceWallMs: Long, trace: WakeTrace, timeoutMs: Long = 1_000L) {
        val checks = captureCredentialChecks(sinceWallMs - CREDENTIAL_CHECK_MARGIN_MS, timeoutMs = timeoutMs)
        trace.i(formatCredentialChecks(checks))
    }

    private fun formatCredentialChecks(checks: CredentialChecks?): String =
        if (checks == null) {
            "credential checks: verify=unknown"
        } else {
            "credential checks: verify=${checks.count}, bio=${checks.biometrics ?: "unknown"}"
        }

    /** 解锁失败时补记当前屏幕状态、回调结果与焦点窗口类名，辅助区分防误触/未弹 bouncer/已息屏 */
    private fun logFailureSnapshot(
        pm: PowerManager,
        dm: DisplayManager,
        wake: WakeCheck.Ready,
        dismissWatcher: KeyguardDismissWatcher?,
        trace: WakeTrace,
        injectWallMs: Long? = null,
    ) {
        val screenOn = pm.isScreenOnOrNull(0)
        val displayState = displayStateName(dm.getDisplayState(0))
        val dismiss = dismissWatcher?.lastEvent?.label ?: "none"
        val appUid = Binder.getCallingUid()
        val forensics = runParallelForensics(
            timeoutMs = FAILURE_FORENSICS_TIMEOUT_MS,
            captureChecks = injectWallMs?.let { wallMs ->
                { budget -> captureCredentialChecks(wallMs - CREDENTIAL_CHECK_MARGIN_MS, timeoutMs = budget) }
            },
            // 自己点亮的不用查
            captureWakeSource = if (wake.wasOn) {
                { budget -> captureWakeSource(trace.startMs, appUid, timeoutMs = budget) }
            } else {
                null
            },
            captureKeyguard = { budget -> captureKeyguardDump(timeoutMs = budget) },
            captureFocus = { budget -> captureWindowFocusSummary(timeoutMs = budget) },
            captureInput = { budget -> InputVerifierDump.captureSnapshot(Display.DEFAULT_DISPLAY, budget)?.toCompactLog() },
        )
        if (injectWallMs != null) {
            trace.i(formatCredentialChecks(forensics.credentialChecks))
        }
        val bouncer = forensics.keyguard?.bouncer?.toString() ?: "unknown"
        val strongAuth = forensics.keyguard?.strongAuth ?: "unknown"
        val extra = if (forensics.windowFocus != null) ", ${forensics.windowFocus}" else ""
        trace.w("snapshot: screenOn=$screenOn, display=$displayState, dismiss=$dismiss, bouncer=$bouncer, strongAuth=$strongAuth$extra")
        forensics.wakeSource?.let { trace.w("wake source: $it") }
        forensics.inputSummary?.let { trace.w("input: $it") }
    }

    /**
     * 等待期间可能已被用户或其他途径解开，此时再注入 PIN 会打进前台应用、手势会点到桌面
     * @return 非 null 即不该注入，调用方直接返回
     */
    private fun keyguardGoneBeforeInject(wm: WindowManager, what: String, trace: WakeTrace): Int? =
        when (wm.isKeyguardLocked) {
            true -> null
            false -> {
                trace.i("keyguard gone before $what injection, skipped")
                WakeUnlockResult.OK
            }

            null -> {
                trace.w("isKeyguardLocked unavailable before $what injection")
                WakeUnlockResult.UNSUPPORTED
            }
        }

    /**
     * 冷唤醒（息屏/AOD）期间临时压制荣耀/华为系 touch_disable_mode，覆盖整个解锁流程后在 finally 恢复；
     * 已亮屏时不动系统设置，避免干扰正常使用。
     */
    private inline fun <T> withColdWakeProximityGuard(
        pm: PowerManager,
        trace: WakeTrace,
        block: () -> T,
    ): T {
        val token = if (pm.isScreenOnOrNull(0) == false) {
            TouchDisableModeGuard.suppress(onInfo = trace::i, onWarn = trace::w)
        } else {
            TouchDisableModeGuard.SuppressToken.NOOP
        }
        return try {
            block()
        } finally {
            TouchDisableModeGuard.release(token, onInfo = trace::i, onWarn = trace::w)
        }
    }

    /** 只亮屏，不碰 keyguard；录制手势时用，和回放走同一条唤醒路径 */
    fun wakeScreen(): Boolean {
        val pm = ServiceManager.getPowerManager()
        val dm = ServiceManager.getDisplayManager()
        val trace = WakeTrace()
        return withColdWakeProximityGuard(pm, trace) {
            val initialDisplay = dm.getDisplayState(0)
            if (!ensureScreenOn(pm, trace)) return@withColdWakeProximityGuard false
            waitForDisplayOn(dm, initialDisplay)
            true
        }
    }

    /** 每次解锁换一份 trace，异常时也留下已走到的步骤 */
    private inline fun <T> traced(what: String, block: (WakeTrace) -> T): T {
        val trace = WakeTrace()
        trace.note(what)
        try {
            return block(trace).also { trace.note("result=$it") }
        } finally {
            last = trace
        }
    }

    private fun ensureScreenOn(pm: PowerManager, trace: WakeTrace): Boolean =
        ScreenPowerAttempts.run(
            actions = ScreenPowerAttempts.wakeActions,
            alreadyDone = { pm.isScreenOn(0) },
            perform = { action ->
                when (action) {
                    WakeAction.BINDER -> {
                        if (!pm.wakeUp(wakeDetailsFor())) {
                            trace.w("wakeUp() invoke failed, polling then falling back to keys")
                        }
                    }

                    WakeAction.KEY_WAKEUP -> {
                        trace.w("injecting KEYCODE_WAKEUP")
                        injectKey(KeyEvent.KEYCODE_WAKEUP)
                    }

                    WakeAction.KEY_POWER -> if (!pm.isScreenOn(0)) {
                        trace.w("injecting KEYCODE_POWER")
                        injectKey(KeyEvent.KEYCODE_POWER)
                    }
                }
            },
            pollAfter = { action ->
                val timeout = if (action == WakeAction.BINDER) {
                    SCREEN_ON_TIMEOUT_MS
                } else {
                    KEY_WAKE_TIMEOUT_MS
                }
                val on = pollUntil(timeout) { pm.isScreenOn(0) }
                if (!on) trace.w("screen still off after $action")
                on
            },
        )

    private fun ensureScreenOff(pm: PowerManager, trace: WakeTrace): Boolean =
        ScreenPowerAttempts.run(
            actions = ScreenPowerAttempts.sleepActions,
            alreadyDone = { !pm.isScreenOn(0) },
            perform = { action ->
                when (action) {
                    SleepAction.BINDER -> {
                        if (!pm.goToSleep()) {
                            trace.w("goToSleep() invoke failed, polling then falling back to keys")
                        }
                    }

                    SleepAction.KEY_SLEEP -> {
                        trace.w("injecting KEYCODE_SLEEP")
                        injectKey(KeyEvent.KEYCODE_SLEEP)
                    }

                    SleepAction.KEY_POWER -> if (pm.isScreenOn(0)) {
                        trace.w("injecting KEYCODE_POWER")
                        injectKey(KeyEvent.KEYCODE_POWER)
                    }
                }
            },
            pollAfter = { action ->
                val timeout = if (action == SleepAction.BINDER) {
                    SCREEN_OFF_TIMEOUT_MS
                } else {
                    KEY_WAKE_TIMEOUT_MS
                }
                val off = pollUntil(timeout) { !pm.isScreenOn(0) }
                if (!off) trace.w("screen still on after $action")
                off
            },
        )

    private fun injectKey(keyCode: Int) {
        InputControlUtils.keyDown(keyCode, 0)
        InputControlUtils.keyUp(keyCode, 0)
    }
}
