package com.aliothmoon.maameow.telemetry

import org.junit.Assert.assertEquals
import org.junit.Test

class TelemetryMissedTest {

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
}
