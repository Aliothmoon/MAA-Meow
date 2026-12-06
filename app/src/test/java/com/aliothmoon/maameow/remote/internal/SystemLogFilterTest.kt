package com.aliothmoon.maameow.remote.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 只带提到死者的行；别的应用被杀只计数，不把包名带出设备 */
class SystemLogFilterTest {

    private val prefix = "com.aliothmoon.maameow:"

    private fun filter(vararg lines: String, until: Long = 2_000_000_000_000L, max: Int = 300) =
        SystemLogFilter.filter(lines.asSequence(), pid = 12345, processPrefix = prefix, untilMs = until, maxLines = max)

    @Test
    fun keepsLinesNamingTheProcessOrItsPid() {
        val result = filter(
            "1791325260.100  1000  1100 I lowmemorykiller: Kill 'com.aliothmoon.maameow:shizuku_service' (12345), uid 2000",
            "1791325260.200 12345 12360 W MaaCore: last words",
            "1791325260.300  1500  1500 I ActivityManager: Start proc 23456:com.example.other",
        )

        assertEquals(2, result.kept.size)
        assertEquals(0, result.otherKills)
        assertEquals(3, result.scanned)
    }

    @Test
    fun otherKillsAreCountedNotKept() {
        val result = filter(
            "1791325260.100  1000  1100 I lowmemorykiller: Kill 'com.example.game' (23456), uid 10200",
            "1791325260.200  1500  1500 I am_kill : [0,23457,10201,com.example.chat,900,empty]",
        )

        assertTrue(result.kept.isEmpty())
        assertEquals(2, result.otherKills)
    }

    @Test
    fun pidMustBeAWholeNumber() {
        val result = filter(
            "1791325260.100  1000  1100 I Foo: pid 123456 gone",
            "1791325260.200  1000  1100 I Foo: took 12345ms",
        )

        assertTrue(result.kept.isEmpty())
    }

    @Test
    fun stopsAfterTheWindow() {
        val result = filter(
            "1791325260.100 12345 12360 I MaaCore: before",
            "1791325290.100 12345 12360 I MaaCore: after",
            until = 1791325270_000L,
        )

        assertEquals(listOf("1791325260.100 12345 12360 I MaaCore: before"), result.kept)
    }

    @Test
    fun keepsTheLatestWhenOverTheCap() {
        val result = filter(
            "1791325260.100 12345 12360 I MaaCore: a",
            "1791325260.200 12345 12360 I MaaCore: b",
            "1791325260.300 12345 12360 I MaaCore: c",
            max = 2,
        )

        assertEquals(listOf("b", "c"), result.kept.map { it.substringAfterLast(' ') })
    }

    @Test
    fun epochPrefixParses() {
        assertEquals(1791325260_481L, SystemLogFilter.epochMs("  1791325260.481  1000  1100 I Tag: msg"))
        assertNull(SystemLogFilter.epochMs("--------- beginning of main"))
    }

    @Test
    fun crashLogFilter_extractsFatalSignalAndFullDebugTombstoneBlockFromCrashDumpPid() {
        val lines = sequenceOf(
            "1700000001.000  9999  9999 F DEBUG   : *** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***",
            "1700000001.001  9999  9999 F DEBUG   : Build fingerprint: 'other'",
            "1700000001.002  9999  9999 F DEBUG   : pid: 123456, tid: 123456, name: other  >>> com.other <<<",
            "1700000001.003  9999  9999 F DEBUG   :     #00 pc 0000000000001111 /system/lib64/other.so",
            "1700000002.000 12345 12367 F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0 in tid 12367",
            "1700000002.100  8888  8888 F DEBUG   : *** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***",
            "1700000002.101  8888  8888 F DEBUG   : Build fingerprint: 'xiaomi/test'",
            "1700000002.102  8888  8888 F DEBUG   : ABI: 'arm64'",
            "1700000002.103  8888  8888 F DEBUG   : Cmdline: com.aliothmoon.maameow:maacore",
            "1700000002.104  8888  8888 F DEBUG   : pid: 12345, tid: 12367, name: maa-worker  >>> com.aliothmoon.maameow:maacore <<<",
            "1700000002.105  8888  8888 F DEBUG   : Abort message: 'Check failed: ptr != nullptr'",
            "1700000002.106  8888  8888 F DEBUG   : backtrace:",
            "1700000002.107  8888  8888 F DEBUG   :       #00 pc 0000000000012345 /data/app/libMaaCore.so",
            "1700000003.000  8888  8888 F DEBUG   : *** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***",
            "1700000003.001  8888  8888 F DEBUG   : pid: 77777, tid: 77777, name: noise  >>> com.noise <<<",
            "1700000003.002  8888  8888 F DEBUG   :       #00 pc 0000000000099999 /system/lib64/noise.so",
        )

        val out = CrashLogFilter.extract(lines, deadPid = 12345, processName = "com.aliothmoon.maameow:maacore")

        assertTrue(out.contains("Fatal signal 11"))
        assertTrue(out.contains("Build fingerprint: 'xiaomi/test'"))
        assertTrue(out.contains("pid: 12345, tid: 12367"))
        assertTrue(out.contains("Abort message: 'Check failed: ptr != nullptr'"))
        assertTrue(out.contains("#00 pc 0000000000012345 /data/app/libMaaCore.so"))
        assertFalse(out.contains("123456"))
        assertFalse(out.contains("com.other"))
        assertFalse(out.contains("com.noise"))
        assertFalse(out.contains("noise.so"))
    }

    @Test
    fun crashLogFilter_returnsEmptyWhenNoMatch() {
        val lines = sequenceOf(
            "1700000002.000 12345 12345 I MaaCore : normal info line",
            "1700000002.100  8888  8888 F DEBUG   : pid: 99999, tid: 99999 >>> com.other <<<",
        )
        assertEquals("", CrashLogFilter.extract(lines, deadPid = 12345, processName = "com.aliothmoon.maameow:maacore"))
    }

    @Test
    fun avcDeniedFilter_filtersKernelHeaderPidAndUserspaceBodyPidAndDeduplicates() {
        val lines = sequenceOf(
            // 内核 auditd 行：正文无 pid=，进程 PID 在 threadtime 第 3 列
            "12-01 05:00:01.000  3333  3333 W auditd  : type=1400 audit(0.0:1): avc:  denied  { write } for comm=\"app_process64\" scontext=u:r:shell:s0",
            "12-01 05:00:02.000  3333  3333 W auditd  : type=1400 audit(0.0:2): avc:  denied  { write } for comm=\"app_process64\" scontext=u:r:shell:s0",
            // 用户态 SELinux 行：行首是 servicemanager PID，发起方在正文 pid=
            "12-01 05:00:03.000   625   625 E SELinux : avc:  denied  { find } for pid=2222 uid=10777 name=color_display scontext=u:r:untrusted_app:s0",
            // 无关进程：ino 恰好等于目标 pid、或 pid 前缀相同都不得误命中
            "12-01 05:00:04.000  9999  9999 W auditd  : type=1400 audit(0.0:4): avc:  denied  { open } for comm=\"other\" ino=2222 app=com.other.app",
            "12-01 05:00:05.000 33334 33334 W auditd  : type=1400 audit(0.0:5): avc:  denied  { read } for comm=\"other\"",
        )

        val out = AvcDeniedFilter.extract(
            lines,
            packageName = "com.aliothmoon.maameow",
            pids = intArrayOf(2222, 3333),
            maxLines = 50,
        )
        val resultLines = out.lines()
        assertEquals(2, resultLines.size)
        assertTrue(resultLines[0].contains("{ write }"))
        assertTrue(resultLines[1].contains("{ find }"))
    }
}
