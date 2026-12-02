package com.aliothmoon.maameow.telemetry

import com.aliothmoon.maameow.telemetry.TelemetryCoreExit.CoreExitSnapshot
import io.sentry.SentryEvent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TelemetryCoreExitTest {

    private val coreProc = "com.aliothmoon.maameow:maacore"

    private fun snapshot(
        pid: Int = 1234,
        processName: String = coreProc,
        timestamp: Long = 10_000L,
        reason: Int = 3,
        subreason: String = "UNKNOWN",
        status: Int = 0,
        importance: Int = 300,
        pssKb: Long = 512L * 1024,
        rssKb: Long = 640L * 1024,
        description: String? = null,
    ) = CoreExitSnapshot(
        pid = pid,
        processName = processName,
        timestamp = timestamp,
        reason = reason,
        subreason = subreason,
        status = status,
        importance = importance,
        pssKb = pssKb,
        rssKb = rssKb,
        description = description,
    )

    @Test
    fun `区分 LMK、native 崩溃、Java 崩溃、信号、自退出与厂商查杀`() {
        assertEquals("low_memory", TelemetryCoreExit.classifyReason(3, null))
        assertEquals("crash_native", TelemetryCoreExit.classifyReason(5, null))
        assertEquals("crash", TelemetryCoreExit.classifyReason(4, "java.lang.RuntimeException"))
        assertEquals("signaled", TelemetryCoreExit.classifyReason(2, null))
        assertEquals("exit_self", TelemetryCoreExit.classifyReason(1, null))
        assertEquals("excessive_resource", TelemetryCoreExit.classifyReason(9, "excessive cpu"))
        assertEquals("freezer", TelemetryCoreExit.classifyReason(14, null))
        assertEquals("oem_kill", TelemetryCoreExit.classifyReason(10, "stop due to com.miui.powerkeeper"))
        assertEquals(
            "oem_kill",
            TelemetryCoreExit.classifyReason(
                13,
                "ScreenOffCPUCheckKill over +10m0s231ms used +1m59s7ms (19.826866%) threshold 2.0",
            ),
        )
        assertEquals(
            "oem_kill",
            TelemetryCoreExit.classifyReason(13, "[UNKNOWN] Cached(nirvana)[(service){fg-service}]"),
        )
        assertEquals("oem_kill", TelemetryCoreExit.classifyReason(10, "killed by freecess"))
        assertEquals("swipe_clean", TelemetryCoreExit.classifyReason(3, "single-cleaner"))
        assertEquals("package_update", TelemetryCoreExit.classifyReason(10, "stop due to installPackageLI"))
        assertEquals("user_requested", TelemetryCoreExit.classifyReason(10, "stop by user"))
    }

    @Test
    fun `信号与退出码映射为可读标签`() {
        assertEquals("SIGABRT", TelemetryCoreExit.statusLabel(5, 6))
        assertEquals("SIGSEGV", TelemetryCoreExit.statusLabel(5, 11))
        assertEquals("SIGKILL", TelemetryCoreExit.statusLabel(2, 9))
        assertEquals("SIGBUS", TelemetryCoreExit.statusLabel(5, 7))
        assertEquals("sig_42", TelemetryCoreExit.statusLabel(2, 42))
        assertEquals("1", TelemetryCoreExit.statusLabel(1, 1))
        assertEquals("0", TelemetryCoreExit.statusLabel(1, 0))
        assertNull(TelemetryCoreExit.statusLabel(3, 0))
    }

    @Test
    fun `RSS 按固定区间分桶`() {
        assertEquals("unknown", TelemetryCoreExit.rssBucket(0L))
        assertEquals("under_256m", TelemetryCoreExit.rssBucket(200L * 1024))
        assertEquals("256m_512m", TelemetryCoreExit.rssBucket(400L * 1024))
        assertEquals("512m_768m", TelemetryCoreExit.rssBucket(640L * 1024))
        assertEquals("768m_1g", TelemetryCoreExit.rssBucket(900L * 1024))
        assertEquals("1g_plus", TelemetryCoreExit.rssBucket(1100L * 1024))
    }

    @Test
    fun `轮询等待 AMS 落盘并在命中后立即返回`() = runBlocking {
        var calls = 0
        val pauses = mutableListOf<Long>()
        val expected = snapshot(pid = 23505, reason = 5, status = 6)

        val result = TelemetryCoreExit.awaitExit(
            coreProcessName = coreProc,
            pid = 23505,
            diedAtMs = 10_000L,
            query = {
                calls++
                if (calls < 3) emptyList() else listOf(expected)
            },
            pause = { pauses += it },
            maxAttempts = 6,
            pollIntervalMs = 200L,
        )

        assertEquals(expected, result)
        assertEquals(3, calls)
        assertEquals(listOf(200L, 200L), pauses)
    }

    @Test
    fun `轮询耗尽仍无记录时返回 null`() = runBlocking {
        val pauses = mutableListOf<Long>()

        val result = TelemetryCoreExit.awaitExit(
            coreProcessName = coreProc,
            pid = 9999,
            diedAtMs = 10_000L,
            query = { emptyList() },
            pause = { pauses += it },
            maxAttempts = 4,
            pollIntervalMs = 200L,
        )

        assertNull(result)
        assertEquals(listOf(200L, 200L, 200L), pauses)
    }

    @Test
    fun `无 PID 时按进程名与时间窗回落匹配，不误拿主进程或过期记录`() {
        val mainExit = snapshot(pid = 100, processName = "com.aliothmoon.maameow", timestamp = 10_000L)
        val staleCore = snapshot(pid = 200, processName = coreProc, timestamp = 1_000L)
        val freshCore = snapshot(pid = 300, processName = coreProc, timestamp = 9_800L)

        val matched = TelemetryCoreExit.select(
            records = listOf(mainExit, staleCore, freshCore),
            coreProcessName = coreProc,
            pid = null,
            diedAtMs = 10_000L,
        )

        assertEquals(freshCore, matched)
    }

    @Test
    fun `写入 tag、精确内存与截断后的原始 description`() {
        val event = SentryEvent()
        val longDesc = "x".repeat(600)
        val exit = snapshot(
            reason = 5,
            subreason = "MEMORY_PRESSURE",
            status = 6,
            importance = 300,
            pssKb = 520L * 1024,
            rssKb = 680L * 1024,
            description = longDesc,
        )

        TelemetryCoreExit.applyTo(event, exit)

        assertEquals("crash_native", event.getTag(TelemetryCoreExit.REASON_TAG))
        assertEquals("SIGABRT", event.getTag(TelemetryCoreExit.STATUS_TAG))
        assertEquals("512m_768m", event.getTag(TelemetryCoreExit.RSS_BUCKET_TAG))
        assertEquals("service", event.getTag(TelemetryCoreExit.IMPORTANCE_TAG))
        assertEquals(5, event.getExtra("core_exit.reason_code"))
        assertEquals(6, event.getExtra("core_exit.status_code"))
        assertEquals("MEMORY_PRESSURE", event.getExtra("core_exit.subreason"))
        assertEquals(520L, event.getExtra("core_exit.pss_mb"))
        assertEquals(680L, event.getExtra("core_exit.rss_mb"))
        assertEquals(520L * 1024, event.getExtra("core_exit.pss_kb"))
        assertEquals(680L * 1024, event.getExtra("core_exit.rss_kb"))
        assertEquals("x".repeat(500), event.getExtra(TelemetryCoreExit.DESCRIPTION_EXTRA))

        val blankEvent = SentryEvent()
        TelemetryCoreExit.applyTo(blankEvent, snapshot(description = "   "))
        assertNull(blankEvent.getExtra(TelemetryCoreExit.DESCRIPTION_EXTRA))
    }
}
