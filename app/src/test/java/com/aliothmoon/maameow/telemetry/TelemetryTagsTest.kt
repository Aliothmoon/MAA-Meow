package com.aliothmoon.maameow.telemetry

import com.aliothmoon.maameow.constant.VirtualDisplayUpgradeOutcome
import com.aliothmoon.maameow.domain.models.LabFeature
import com.aliothmoon.maameow.domain.models.WorkerExit
import com.aliothmoon.maameow.domain.models.WorkerStartException
import com.aliothmoon.maameow.domain.service.GameExitCause
import com.aliothmoon.maameow.domain.service.RunTriggerSource
import com.aliothmoon.maameow.domain.service.UnlockAttempt
import io.sentry.SentryEvent
import io.sentry.protocol.Mechanism
import io.sentry.protocol.SentryException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 上报前把原始值归成低基数 tag 的纯函数 */
class TelemetryTagsTest {

    // ==================== ANR ====================

    @Test
    fun `按系统记下的原因分类`() {
        assertEquals(
            "input",
            TelemetryAnr.kindOf(
                "Input dispatching timed out (8b7c1d0 com.aliothmoon.maameow/com.aliothmoon.maameow.MainActivity " +
                    "(server) is not responding. Waited 5001ms for MotionEvent)"
            ),
        )
        assertEquals(
            "service",
            TelemetryAnr.kindOf("executing service com.aliothmoon.maameow/.schedule.service.ScheduleExecutionService"),
        )
        assertEquals(
            "fgs_start",
            TelemetryAnr.kindOf(
                "Context.startForegroundService() did not then call Service.startForeground(): " +
                    "ServiceRecord{84b18c7 u0 com.aliothmoon.maameow/.domain.service.TaskExecutionService}"
            ),
        )
        assertEquals(
            "broadcast",
            TelemetryAnr.kindOf(
                "Broadcast of Intent { act=com.aliothmoon.maameow.SCHEDULE_TRIGGER flg=0x10000010 " +
                    "cmp=com.aliothmoon.maameow/.schedule.receiver.ScheduleReceiver (has extras) }"
            ),
        )
        assertEquals("provider", TelemetryAnr.kindOf("ContentProvider not responding"))
    }

    @Test
    fun `用户在弹窗里关掉的照样认出原因`() {
        assertEquals(
            "input",
            TelemetryAnr.kindOf("user request after error: Input dispatching timed out (Application does not have a focused window)"),
        )
    }

    @Test
    fun `没有原因或认不出的分开记`() {
        assertEquals("unknown", TelemetryAnr.kindOf(null))
        assertEquals("unknown", TelemetryAnr.kindOf(" "))
        assertEquals("other", TelemetryAnr.kindOf("user request after error"))
    }

    // ==================== Core 退出 ====================

    private fun tags(exit: WorkerExit): Pair<String?, String?> {
        val event = SentryEvent()
        TelemetryCoreExit.applyTo(event, exit)
        return event.getTag(TelemetryCoreExit.REASON_TAG) to event.getTag(TelemetryCoreExit.STATUS_TAG)
    }

    @Test
    fun `区分信号、退出码与看门狗强杀`() {
        assertEquals("signaled" to "SIGSEGV", tags(WorkerExit(signaled = true, value = 11, reason = 0)))
        assertEquals("exit" to "1", tags(WorkerExit(signaled = false, value = 1, reason = 0)))
        assertEquals("crash_hang" to "SIGKILL", tags(WorkerExit(signaled = true, value = 9, reason = WorkerExit.REASON_CRASH_HANG)))
        assertEquals("hang" to "SIGKILL", tags(WorkerExit(signaled = true, value = 9, reason = WorkerExit.REASON_HANG)))
        assertEquals("signaled" to "sig_33", tags(WorkerExit(signaled = true, value = 33, reason = 0)))
    }

    @Test
    fun `本地运行日志的说法`() {
        assertEquals("terminated by signal 6 (SIGABRT)", WorkerExit(true, 6, 0).describe())
        assertEquals("exit code 1 (uncaught exception)", WorkerExit(false, 1, 0).describe())
        assertEquals("killed: heartbeat timeout", WorkerExit(true, 9, WorkerExit.REASON_HANG).describe())
        assertEquals("exit code 91 (hooks unsupported)", WorkerExit(false, 91, 0).describe())
        assertEquals("exit code 92 (MaaCore load failed)", WorkerExit(false, 92, 0).describe())
    }

    @Test
    fun `只有 hook 装不上算环境不支持`() {
        assertTrue(WorkerStartException(WorkerExit(false, 91, 0), "x").environmentUnsupported)
        assertFalse(WorkerStartException(WorkerExit(false, 90, 0), "x").environmentUnsupported)
        assertFalse(WorkerStartException(WorkerExit(true, 91, 0), "x").environmentUnsupported)
        assertFalse(WorkerStartException(null, "x").environmentUnsupported)
    }

    // ==================== 前台服务超时 ====================

    @Test
    fun `只认任务服务的前台超时`() {
        assertTrue(
            TelemetryFgs.isTaskServiceTimeout(
                "Context.startForegroundService() did not then call Service.startForeground(): " +
                    "ServiceRecord{ca7301f u0 com.aliothmoon.maameow/.domain.service.TaskExecutionService c:com.aliothmoon.maameow}"
            )
        )
        assertFalse(
            TelemetryFgs.isTaskServiceTimeout(
                "Context.startForegroundService() did not then call Service.startForeground(): " +
                    "ServiceRecord{18b964b u0 com.aliothmoon.maameow/.schedule.service.ScheduleExecutionService}"
            )
        )
        assertFalse(TelemetryFgs.isTaskServiceTimeout("TaskExecutionService crashed"))
        assertFalse(TelemetryFgs.isTaskServiceTimeout(null))
    }

    // ==================== 定时错过 ====================

    @Test
    fun `延误时长按固定区间分桶`() {
        assertEquals("unknown", TelemetryMissed.delayBucket(null))
        assertEquals("unknown", TelemetryMissed.delayBucket(-1L))
        assertEquals("under_30m", TelemetryMissed.delayBucket(0L))
        assertEquals("under_30m", TelemetryMissed.delayBucket(29 * 60_000L + 59_000L))
        assertEquals("30m_2h", TelemetryMissed.delayBucket(30 * 60_000L))
        assertEquals("30m_2h", TelemetryMissed.delayBucket(119 * 60_000L))
        assertEquals("2h_24h", TelemetryMissed.delayBucket(2 * 60 * 60_000L))
        assertEquals("2h_24h", TelemetryMissed.delayBucket(23 * 60 * 60_000L))
        assertEquals("24h_plus", TelemetryMissed.delayBucket(24 * 60 * 60_000L))
        assertEquals("24h_plus", TelemetryMissed.delayBucket(72 * 60 * 60_000L))
    }

    @Test
    fun `进程退出原因归类为低基数标签`() {
        assertEquals("exit_self", TelemetryMissed.classifyExit(1, 0, null))
        assertEquals("signaled", TelemetryMissed.classifyExit(2, 9, null))
        assertEquals("low_memory", TelemetryMissed.classifyExit(3, 0, null))
        assertEquals("crash", TelemetryMissed.classifyExit(4, 0, "java.lang.RuntimeException"))
        assertEquals("crash", TelemetryMissed.classifyExit(5, 11, null))
        assertEquals("anr", TelemetryMissed.classifyExit(6, 0, "Input dispatching timed out"))
        assertEquals("crash", TelemetryMissed.classifyExit(7, 0, null))
        assertEquals("oem_kill", TelemetryMissed.classifyExit(9, 0, "excessive cpu"))
        assertEquals("oem_kill", TelemetryMissed.classifyExit(14, 0, "freezer binder"))
        assertEquals("package_update", TelemetryMissed.classifyExit(16, 0, null))
        assertEquals("force_stop", TelemetryMissed.classifyExit(11, 0, null))
        assertEquals("other", TelemetryMissed.classifyExit(13, 0, "isolated not needed"))
    }

    @Test
    fun `USER_REQUESTED 区分覆盖安装、划卡清理、厂商查杀与手动强停`() {
        assertEquals(
            "package_update",
            TelemetryMissed.classifyExit(10, 0, "stop com.aliothmoon.maameow due to installPackageLI"),
        )
        assertEquals(
            "swipe_clean",
            TelemetryMissed.classifyExit(10, 0, "remove task"),
        )
        assertEquals(
            "swipe_clean",
            TelemetryMissed.classifyExit(10, 0, "stop com.aliothmoon.maameow due to SwipeUpClean"),
        )
        assertEquals(
            "swipe_clean",
            TelemetryMissed.classifyExit(10, 0, "[FORCE STOP] stop com.aliothmoon.maameow due to single-cleaner"),
        )
        assertEquals(
            "swipe_clean",
            TelemetryMissed.classifyExit(3, 0, "single-cleaner"),
        )
        assertEquals(
            "oem_kill",
            TelemetryMissed.classifyExit(10, 0, "stop com.aliothmoon.maameow due to com.vivo.abe"),
        )
        assertEquals(
            "oem_kill",
            TelemetryMissed.classifyExit(10, 0, "[FORCE STOP] stop com.aliothmoon.maameow due to stop by com.vivo.sps"),
        )
        assertEquals(
            "oem_kill",
            TelemetryMissed.classifyExit(10, 0, "stop com.aliothmoon.maameow due to com.miui.powerkeeper"),
        )
        assertEquals(
            "oem_kill",
            TelemetryMissed.classifyExit(10, 0, "stop com.aliothmoon.maameow due to the system laoding is too high"),
        )
        assertEquals(
            "oem_kill",
            TelemetryMissed.classifyExit(10, 0, "stop com.aliothmoon.maameow due to com.oplus.athena"),
        )
        assertEquals(
            "oem_kill",
            TelemetryMissed.classifyExit(13, 0, "killed by com.vivo.pem"),
        )
        assertEquals(
            "oem_kill",
            TelemetryMissed.classifyExit(
                13,
                0,
                "ScreenOffCPUCheckKill over +10m0s231ms used +1m59s7ms (19.826866%) threshold 2.0",
            ),
        )
        assertEquals(
            "oem_kill",
            TelemetryMissed.classifyExit(13, 0, "[UNKNOWN] Cached(nirvana)[(service){fg-service}]"),
        )
        assertEquals(
            "oem_kill",
            TelemetryMissed.classifyExit(10, 0, "stop com.aliothmoon.maameow due to hans freeze"),
        )
        assertEquals(
            "force_stop",
            TelemetryMissed.classifyExit(10, 0, "stop com.aliothmoon.maameow due to from pid 1234"),
        )
        assertEquals(
            "force_stop",
            TelemetryMissed.classifyExit(10, 0, null),
        )
    }

    // ==================== 页面 tag ====================

    @Test
    fun `崩溃与 ANR 留下页面`() {
        listOf(
            event(exception("IllegalArgumentException", handled = false)),
            event(exception("ApplicationNotResponding", handled = null)),
        ).forEach {
            TelemetryRoute.filter(it)
            assertEquals("settings", it.getTag(TelemetryRoute.TAG))
        }
    }

    @Test
    fun `其余事件摘掉页面`() {
        listOf(
            event(),
            event(exception("IllegalStateException", handled = true)),
        ).forEach {
            TelemetryRoute.filter(it)
            assertNull(it.getTag(TelemetryRoute.TAG))
        }
    }

    private fun event(vararg exceptions: SentryException) = SentryEvent().apply {
        setTag(TelemetryRoute.TAG, "settings")
        if (exceptions.isNotEmpty()) this.exceptions = exceptions.toList()
    }

    private fun exception(type: String, handled: Boolean?) = SentryException().apply {
        this.type = type
        mechanism = Mechanism().apply { setHandled(handled) }
    }

    // ==================== 运行 tag ====================

    @Test
    fun `Shizuku 身份按可用、授权、uid 依次判`() {
        assertEquals("unavailable", TelemetryRunTags.shizukuIdentity(available = false, granted = false, uid = null))
        assertEquals("not_granted", TelemetryRunTags.shizukuIdentity(available = true, granted = false, uid = 2000))
        assertEquals("unknown", TelemetryRunTags.shizukuIdentity(available = true, granted = true, uid = null))
        assertEquals("root", TelemetryRunTags.shizukuIdentity(available = true, granted = true, uid = 0))
        assertEquals("adb", TelemetryRunTags.shizukuIdentity(available = true, granted = true, uid = 2000))
    }

    @Test
    fun `定时触发偏移分桶，来源缺省按闹钟`() {
        assertEquals("unknown", TelemetryRunTags.triggerDelayBucket(-1L))
        assertEquals("under_10s", TelemetryRunTags.triggerDelayBucket(9_999L))
        assertEquals("10s_1m", TelemetryRunTags.triggerDelayBucket(10_000L))
        assertEquals("1m_5m", TelemetryRunTags.triggerDelayBucket(60_000L))
        assertEquals("5m_30m", TelemetryRunTags.triggerDelayBucket(5 * 60_000L))
        assertEquals("30m_plus", TelemetryRunTags.triggerDelayBucket(30 * 60_000L))

        assertEquals(RunTriggerSource.DAEMON_ACTIVITY, RunTriggerSource.of("daemon_activity"))
        assertEquals(RunTriggerSource.ALARM, RunTriggerSource.of(null))
        assertEquals(RunTriggerSource.ALARM, RunTriggerSource.of("bogus"))
        assertFalse(RunTriggerSource.ALARM.byDaemon)
        assertTrue(RunTriggerSource.DAEMON.byDaemon)
    }

    @Test
    fun `解锁 tag 分桶且缺的字段不带`() {
        assertEquals("lt_1000", TelemetryRunTags.unlockInjectBucket(999L))
        assertEquals("1500", TelemetryRunTags.unlockInjectBucket(1_668L))
        assertEquals("2500", TelemetryRunTags.unlockInjectBucket(2_749L))
        assertEquals("3500_plus", TelemetryRunTags.unlockInjectBucket(3_500L))
        assertEquals("8000_plus", TelemetryRunTags.unlockInjectBucket(8_000L))
        assertEquals("500", TelemetryRunTags.unlockAcceptBucket(606L))
        assertEquals("2000_plus", TelemetryRunTags.unlockAcceptBucket(5_000L))
        assertEquals("1", TelemetryRunTags.unlockVerifyBucket(1))
        assertEquals("2_plus", TelemetryRunTags.unlockVerifyBucket(5))
        assertEquals(0, TelemetryRunTags.parseUnlockVerify("0"))
        assertEquals(2, TelemetryRunTags.parseUnlockVerify("2_plus"))
        assertNull(TelemetryRunTags.parseUnlockVerify(null))

        val ok = TelemetryRunTags.unlockTags(
            UnlockAttempt(
                type = "gesture",
                ready = true,
                result = "ok",
                coldWake = true,
                verify = 3,
                biometrics = false,
                injectAtMs = 2_640L,
                acceptMs = 606L,
            ),
        )
        assertEquals(
            mapOf(
                "unlock.type" to "gesture",
                "unlock.ready" to "true",
                "unlock.result" to "ok",
                "unlock.cold_wake" to "true",
                "unlock.verify" to "2_plus",
                "unlock.biometrics" to "false",
                "unlock.inject_at" to "2500",
                "unlock.accept" to "500",
            ),
            ok,
        )

        val rejected = TelemetryRunTags.unlockTags(
            UnlockAttempt(
                type = "gesture",
                ready = true,
                result = "credential_rejected",
                startScreen = "on",
                endScreen = "doze",
                initDisplay = "not_on",
                delivery = "partial",
                occluded = true,
                bouncer = false,
                verify = 0,
            ),
        )
        assertEquals("on", rejected["unlock.start_screen"])
        assertEquals("doze", rejected["unlock.end_screen"])
        assertEquals("not_on", rejected["unlock.init_display"])
        assertEquals("partial", rejected["unlock.delivery"])
        assertEquals("true", rejected["unlock.occluded"])
        assertEquals("false", rejected["unlock.bouncer"])
        assertEquals("0", rejected["unlock.verify"])
        assertNull(rejected["unlock.accept"])
    }

    @Test
    fun `不知道触发来源就不带触发 tag`() {
        assertEquals(emptyMap<String, String>(), TelemetryRunTags.triggerTags(null, 61_000L))
        assertEquals(
            mapOf("trigger.source" to "daemon", "trigger.delay" to "1m_5m"),
            TelemetryRunTags.triggerTags(RunTriggerSource.DAEMON, 61_000L),
        )
        assertEquals("unknown", TelemetryRunTags.triggerTags(RunTriggerSource.ALARM, null)["trigger.delay"])
    }

    @Test
    fun `Shizuku binder 按本进程收到与断开的先后判`() {
        assertEquals("never_received", TelemetryShizuku.binderState(receivedAt = null, deadAt = null))
        assertEquals("alive", TelemetryShizuku.binderState(receivedAt = 100, deadAt = null))
        assertEquals("dead", TelemetryShizuku.binderState(receivedAt = 100, deadAt = 200))
        // 断过又回来了
        assertEquals("alive", TelemetryShizuku.binderState(receivedAt = 300, deadAt = 200))
    }

    @Test
    fun `虚拟屏显示组、AUTO 升级结果与游戏退出分类映射到低基数 tag`() {
        assertEquals("own", TelemetryRunTags.vdGroup(2))
        assertEquals("main", TelemetryRunTags.vdGroup(0))
        assertEquals("unknown", TelemetryRunTags.vdGroup(-1))

        assertEquals("none", TelemetryRunTags.vdUpgrade(VirtualDisplayUpgradeOutcome.NONE))
        assertEquals("upgraded", TelemetryRunTags.vdUpgrade(VirtualDisplayUpgradeOutcome.UPGRADED))
        assertEquals("fallback", TelemetryRunTags.vdUpgrade(VirtualDisplayUpgradeOutcome.FALLBACK))
        assertEquals("unsupported", TelemetryRunTags.vdUpgrade(VirtualDisplayUpgradeOutcome.UNSUPPORTED))

        assertEquals("background_kill", TelemetryRunTags.gameExitKind(GameExitCause.Kind.BACKGROUND_KILL))
        assertEquals("low_memory", TelemetryRunTags.gameExitKind(GameExitCause.Kind.LOW_MEMORY))
        assertEquals("unknown", TelemetryRunTags.gameExitKind(null))
    }

    @Test
    fun `实验室遥测仅输出允许上报项的布尔状态`() {
        val states = linkedMapOf(
            LabFeature("xiaomi_fix", 1, 2) to true,
            LabFeature("universal_off", 1, 2) to false,
            LabFeature("no_telemetry", 1, 2, telemetryEnabled = false) to true,
        )

        assertEquals(
            mapOf(
                "lab.xiaomi_fix" to "true",
                "lab.universal_off" to "false",
            ),
            TelemetryRunTags.labTags(states),
        )
    }

    // ==================== 用户 ID ====================

    @Test
    fun `哈希稳定且看不出原值`() {
        val id = TelemetryUserId.hash("a1b2c3d4e5f60718")

        assertEquals(id, TelemetryUserId.hash("a1b2c3d4e5f60718"))
        assertNotEquals(id, TelemetryUserId.hash("a1b2c3d4e5f60719"))
        assertEquals(64, id.length)
        assertTrue(id.all { it in "0123456789abcdef" })
        assertTrue("a1b2c3d4e5f60718" !in id)
    }

    @Test
    fun `取不到或已知坏值的 ANDROID_ID 不用`() {
        assertNull(TelemetryUserId.usableAndroidId(null))
        assertNull(TelemetryUserId.usableAndroidId("  "))
        assertNull(TelemetryUserId.usableAndroidId("9774D56D682E549C"))
        assertEquals("a1b2", TelemetryUserId.usableAndroidId(" a1b2 "))
    }
}
