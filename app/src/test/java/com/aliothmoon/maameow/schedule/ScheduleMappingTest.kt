package com.aliothmoon.maameow.schedule

import android.os.Build
import com.aliothmoon.maameow.domain.launch.LaunchSource
import com.aliothmoon.maameow.domain.service.OemPowerHint
import com.aliothmoon.maameow.domain.service.OemPowerHints
import com.aliothmoon.maameow.schedule.model.ExecutionFixMapping
import com.aliothmoon.maameow.schedule.model.ExecutionResult
import com.aliothmoon.maameow.schedule.model.ScheduleFixAction
import com.aliothmoon.maameow.schedule.model.ScheduleStrategy
import com.aliothmoon.maameow.schedule.service.ExactAlarmSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 定时相关的纯映射：精确闹钟开关、失败修复入口、厂商省电提示、启动请求 */
class ScheduleMappingTest {

    // ==================== 精确闹钟 ====================

    @Test
    fun belowS_alwaysAllowed_andNoToggle() {
        assertTrue(ExactAlarmSettings.isAllowed(sdkInt = Build.VERSION_CODES.Q, canScheduleExactAlarms = false))
        assertFalse(ExactAlarmSettings.hasToggle(Build.VERSION_CODES.Q))
    }

    @Test
    fun atS_followsSystemSwitch() {
        assertTrue(ExactAlarmSettings.hasToggle(Build.VERSION_CODES.S))
        assertTrue(ExactAlarmSettings.isAllowed(sdkInt = Build.VERSION_CODES.S, canScheduleExactAlarms = true))
        assertFalse(ExactAlarmSettings.isAllowed(sdkInt = Build.VERSION_CODES.S, canScheduleExactAlarms = false))
    }

    // ==================== 失败修复入口 ====================

    @Test
    fun `skipped locked maps to unlock credential settings`() {
        assertEquals(
            ScheduleFixAction.UNLOCK_CREDENTIAL,
            ExecutionFixMapping.fixActionFor(ExecutionResult.SKIPPED_LOCKED),
        )
    }

    @Test
    fun `ui launch and start failures map to backend readiness`() {
        assertEquals(
            ScheduleFixAction.BACKEND_READY,
            ExecutionFixMapping.fixActionFor(ExecutionResult.FAILED_UI_LAUNCH),
        )
        assertEquals(
            ScheduleFixAction.BACKEND_READY,
            ExecutionFixMapping.fixActionFor(ExecutionResult.FAILED_START),
        )
    }

    @Test
    fun `other results have no fix entry`() {
        assertNull(ExecutionFixMapping.fixActionFor(ExecutionResult.STARTED))
        assertNull(ExecutionFixMapping.fixActionFor(ExecutionResult.FAILED_VALIDATION))
        assertNull(ExecutionFixMapping.fixActionFor(ExecutionResult.SKIPPED_BUSY))
        assertNull(ExecutionFixMapping.fixActionFor(ExecutionResult.SKIPPED_BLACKLIST))
        assertNull(ExecutionFixMapping.fixActionFor(ExecutionResult.CANCELLED))
    }

    // ==================== 厂商省电提示 ====================

    @Test
    fun `known manufacturers map to their hint`() {
        assertEquals(OemPowerHint.MIUI, OemPowerHints.hintFor("Xiaomi"))
        assertEquals(OemPowerHint.MIUI, OemPowerHints.hintFor("redmi"))
        assertEquals(OemPowerHint.MIUI, OemPowerHints.hintFor("POCO"))
        assertEquals(OemPowerHint.MIUI, OemPowerHints.hintFor("blackshark"))
        assertEquals(OemPowerHint.HUAWEI, OemPowerHints.hintFor("HUAWEI"))
        assertEquals(OemPowerHint.HONOR, OemPowerHints.hintFor("honor"))
        assertEquals(OemPowerHint.OPPO, OemPowerHints.hintFor("oppo"))
        assertEquals(OemPowerHint.OPPO, OemPowerHints.hintFor("realme"))
        assertEquals(OemPowerHint.OPPO, OemPowerHints.hintFor("OnePlus"))
        assertEquals(OemPowerHint.VIVO, OemPowerHints.hintFor("vivo"))
        assertEquals(OemPowerHint.VIVO, OemPowerHints.hintFor("iQOO"))
        assertEquals(OemPowerHint.SAMSUNG, OemPowerHints.hintFor("samsung"))
        assertEquals(OemPowerHint.LENOVO, OemPowerHints.hintFor("Lenovo"))
        assertEquals(OemPowerHint.ZTE, OemPowerHints.hintFor("ZTE"))
        assertEquals(OemPowerHint.ZTE, OemPowerHints.hintFor("nubia"))
        assertEquals(OemPowerHint.MEIZU, OemPowerHints.hintFor("Meizu"))
    }

    @Test
    fun `rom detection takes priority over manufacturer`() {
        assertEquals(OemPowerHint.LENOVO, OemPowerHints.hintFor("motorola", romName = "zui"))
        assertEquals(OemPowerHint.HONOR, OemPowerHints.hintFor("huawei", romName = "magicos"))
        assertEquals(OemPowerHint.VIVO, OemPowerHints.hintFor("unknown", romName = "originosocean"))
    }

    @Test
    fun `unknown manufacturers get no hint or generic fallback`() {
        assertNull(OemPowerHints.hintFor("Google"))
        assertNull(OemPowerHints.hintFor("motorola"))
        assertNull(OemPowerHints.hintFor(""))
    }

    // ==================== 启动请求 ====================
    // requestId 由 (策略, 计划时刻) 唯一决定，重复投递才能命中管线幂等

    private fun strategy(id: String = "strat-1") = ScheduleStrategy(
        id = id,
        name = "定时任务-1",
        profileId = "profile-1",
    )

    @Test
    fun sameOccurrence_producesSameRequestId() {
        val s = strategy()
        val a = LaunchIntentMapper.fromStrategy(s, scheduledTimeMs = 1_786_364_760_000)
        val b = LaunchIntentMapper.fromStrategy(s, scheduledTimeMs = 1_786_364_760_000)
        assertEquals(a.requestId, b.requestId)
        assertEquals(LaunchSource.Schedule, a.source)
    }

    @Test
    fun laterOccurrence_producesDifferentRequestId() {
        val s = strategy()
        val a = LaunchIntentMapper.fromStrategy(s, scheduledTimeMs = 1_786_364_760_000)
        val b = LaunchIntentMapper.fromStrategy(s, scheduledTimeMs = 1_786_364_820_000)
        assertNotEquals(a.requestId, b.requestId)
    }

    @Test
    fun differentStrategies_producesDifferentRequestId() {
        val a = LaunchIntentMapper.fromStrategy(strategy("a"), scheduledTimeMs = 1_786_364_760_000)
        val b = LaunchIntentMapper.fromStrategy(strategy("b"), scheduledTimeMs = 1_786_364_760_000)
        assertNotEquals(a.requestId, b.requestId)
    }

    @Test
    fun orchestrationTarget_isCarriedIntoRequest() {
        val s = strategy().copy(profileId = "", orchestrationId = "orch-1")
        val request = LaunchIntentMapper.fromStrategy(s, scheduledTimeMs = 1L)
        assertEquals("", request.profileId)
        assertEquals("orch-1", request.orchestrationId)
    }

    @Test
    fun strategyFlags_areCarriedIntoRequest() {
        val s = strategy().copy(
            forceStart = true,
            autoScreenSaver = true,
            autoSleepAfterTask = true,
            skipAutoSleepIfAwake = true,
            closeGameAfterTask = true,
            exitAppAfterTask = true,
        )
        val request = LaunchIntentMapper.fromStrategy(s, scheduledTimeMs = 1L)
        assertEquals(true, request.forceStart)
        assertEquals(true, request.autoScreenSaver)
        assertEquals(true, request.autoSleepAfterTask)
        assertEquals(true, request.skipAutoSleepIfAwake)
        assertEquals(true, request.closeGameAfterTask)
        assertEquals(true, request.exitAppAfterTask)
    }
}
