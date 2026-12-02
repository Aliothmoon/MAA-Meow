package com.aliothmoon.maameow.data.log

import com.aliothmoon.maameow.domain.service.GameExitCause.Kind
import com.aliothmoon.maameow.remote.ProcessExitRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class ProcessExitLogTest {

    private fun record(
        timestamp: Long,
        pid: Int = 100,
        reason: Int = 3,
        reasonName: String = "LOW_MEMORY",
        status: Int = 9,
        description: String? = null,
    ) = ProcessExitRecord(
        timestamp = timestamp,
        pid = pid,
        processName = "com.example",
        reason = reason,
        reasonName = reasonName,
        detail = 0,
        detailName = "",
        status = status,
        importance = 125,
        pssKb = 1024L * 1024,
        rssKb = 0,
        description = description,
    )

    @Test
    fun firstRun_backfillsOnlyLatestFew() {
        val records = (1L..6L).map { record(timestamp = it * 1000) }.shuffled()

        val fresh = ProcessExitLog.selectNew(records, watermark = null)

        assertEquals(listOf(4000L, 5000L, 6000L), fresh.map { it.timestamp })
    }

    @Test
    fun afterWatermark_onlyNewerAreSelected() {
        val records = listOf(record(1000), record(2000), record(3000))

        val fresh = ProcessExitLog.selectNew(records, ProcessExitLog.Watermark(2000, 100))

        assertEquals(listOf(3000L), fresh.map { it.timestamp })
    }

    @Test
    fun repeatedStartWithoutNewDeath_selectsNothing() {
        val records = listOf(record(1000), record(2000))
        val watermark = ProcessExitLog.selectNew(records, null).last().let { ProcessExitLog.Watermark(it.timestamp, it.pid) }

        assertTrue("反复启动不得重复记录", ProcessExitLog.selectNew(records, watermark).isEmpty())
    }

    @Test
    fun sameMillisecond_isOrderedByPidAndNotRepeated() {
        val records = listOf(record(2000, pid = 7), record(2000, pid = 3))

        val first = ProcessExitLog.selectNew(records, ProcessExitLog.Watermark(1000, 0))
        assertEquals(listOf(3, 7), first.map { it.pid })

        val again = ProcessExitLog.selectNew(records, ProcessExitLog.Watermark(2000, 7))
        assertTrue(again.isEmpty())
    }

    @Test
    fun matchCoreExit_prefersExactPidAndSkipsCleanSelfExitOnWindowFallback() {
        val coreProc = "com.example:maacore"
        val mainRec = ProcessExitRecord(10_000, 101, "com.example", 3, "LOW_MEMORY", 0, "", 0, 200, 0, 0, null)
        val staleCore = ProcessExitRecord(1_000, 202, coreProc, 3, "LOW_MEMORY", 0, "", 0, 200, 0, 0, null)
        val cleanRestart = ProcessExitRecord(9_950, 302, coreProc, 1, "EXIT_SELF", 0, "", 0, 200, 0, 0, null)
        val freshCore = ProcessExitRecord(9_800, 303, coreProc, 13, "OTHER", 0, "", 0, 200, 0, 0, "nirvana")

        val records = listOf(mainRec, staleCore, cleanRestart, freshCore)
        assertEquals(staleCore, ProcessExitLog.matchCoreExit(records, coreProc, pid = 202, diedAtMs = 10_000))
        assertNull(ProcessExitLog.matchCoreExit(records, coreProc, pid = 999, diedAtMs = 10_000))
        assertEquals(freshCore, ProcessExitLog.matchCoreExit(records, coreProc, pid = null, diedAtMs = 10_000))
    }

    @Test
    fun expected_updatesCleanExitAndTaskForceStop() {
        assertTrue(ProcessExitLog.isExpected(ExitSubject.SELF, record(1, reason = 16, reasonName = "PACKAGE_UPDATED")))
        assertTrue(ProcessExitLog.isExpected(ExitSubject.SELF, record(1, reason = 1, reasonName = "EXIT_SELF", status = 0)))
        assertTrue(
            ProcessExitLog.isExpected(
                ExitSubject.SELF,
                record(1, reason = 10, reasonName = "USER REQUESTED", description = "stop com.example due to installPackageLI"),
            )
        )
        assertTrue(
            ProcessExitLog.isExpected(
                ExitSubject.GAME,
                record(1, reason = 10, reasonName = "USER_REQUESTED", description = "stop com.hypergryph.arknights due to from pid 4993"),
            )
        )
        // MIUI / vivo 的写法
        assertTrue(
            ProcessExitLog.isExpected(
                ExitSubject.GAME,
                record(1, reason = 10, reasonName = "USER REQUESTED", description = "stop com.hypergryph.arknights due to from process:8818"),
            )
        )
        assertTrue(
            ProcessExitLog.isExpected(
                ExitSubject.GAME,
                record(1, reason = 10, reasonName = "USER REQUESTED", description = "[FORCE STOP] stop com.hypergryph.arknights due to stop by 29477"),
            )
        )
    }

    @Test
    fun unexpected_killsCrashesAndUserForceStopOfApp() {
        assertFalse(ProcessExitLog.isExpected(ExitSubject.SELF, record(1)))
        // MIUI 锁屏清理：系统杀的，必须 WARN
        assertFalse(
            ProcessExitLog.isExpected(
                ExitSubject.GAME,
                record(1, reason = 10, reasonName = "USER REQUESTED", description = "stop com.hypergryph.arknights due to AutoLockOffClean"),
            )
        )
        assertFalse(ProcessExitLog.isExpected(ExitSubject.SELF, record(1, reason = 1, reasonName = "EXIT_SELF", status = 1)))
        // vivo 单划/系统清理不是自身重启，必须 WARN
        assertFalse(
            ProcessExitLog.isExpected(
                ExitSubject.GAME,
                record(1, reason = 10, reasonName = "USER REQUESTED", description = "[FORCE STOP] stop com.hypergryph.arknights due to single-cleaner"),
            )
        )
        // App 自身被强行停止要 WARN：排查时据此排除「用户自己关的」
        assertFalse(
            ProcessExitLog.isExpected(
                ExitSubject.SELF,
                record(1, reason = 10, reasonName = "USER_REQUESTED", description = "stop com.example due to from pid 1"),
            )
        )
        assertFalse(
            ProcessExitLog.isExpected(
                ExitSubject.SELF,
                record(1, reason = 10, reasonName = "USER REQUESTED", description = "[FORCE STOP] stop com.example due to stop by 22346"),
            )
        )
    }

    private fun kindOf(record: ProcessExitRecord, servicePid: Int? = 4993) =
        ProcessExitLog.explain(record, servicePid)?.kind

    @Test
    fun explain_romKillsAreBackgroundOrLowMemory() {
        assertEquals(Kind.LOW_MEMORY, kindOf(record(1)))
        assertEquals(Kind.BACKGROUND_KILL, kindOf(record(1, reason = 2, reasonName = "SIGNALED", status = 9)))
        assertEquals(Kind.BACKGROUND_KILL, kindOf(record(1, reason = 13, reasonName = "OTHER KILLS BY APP", description = "kill background")))
        assertEquals(Kind.BACKGROUND_KILL, kindOf(record(1, reason = 14, reasonName = "FREEZER")))
        assertEquals(
            Kind.BACKGROUND_KILL,
            kindOf(record(1, reason = 13, reasonName = "OTHER KILLS BY SYSTEM", description = "[UNKNOWN] Cached(nirvana)[(service){fg-service}]")),
        )
        assertEquals(
            Kind.BACKGROUND_KILL,
            kindOf(record(1, reason = 10, reasonName = "USER REQUESTED", description = "stop com.hypergryph.arknights due to freecess")),
        )
        assertEquals(
            Kind.BACKGROUND_KILL,
            kindOf(record(1, reason = 10, reasonName = "USER REQUESTED", description = "stop com.aliothmoon.maameow due to com.zui.safecenter")),
        )
    }

    @Test
    fun explain_crashesAreNotBlamedOnTheSystem() {
        assertEquals(Kind.CRASH, kindOf(record(1, reason = 5, reasonName = "CRASH_NATIVE")))
        assertEquals(Kind.CRASH, kindOf(record(1, reason = 6, reasonName = "ANR")))
        assertEquals(Kind.CRASH, kindOf(record(1, reason = 2, reasonName = "SIGNALED", status = 11)))
    }

    @Test
    fun explain_forceStopByOurServiceIsNotACause() {
        assertNull(ProcessExitLog.explain(record(1, reason = 10, description = "stop com.hypergryph.arknights due to from pid 4993"), 4993))
        assertNull(ProcessExitLog.explain(record(1, reason = 10, description = "stop com.hypergryph.arknights due to from process:4993"), 4993))
        assertNull(ProcessExitLog.explain(record(1, reason = 10, description = "[FORCE STOP] stop com.hypergryph.arknights due to stop by 4993"), 4993))
        assertEquals(Kind.FORCE_STOPPED, kindOf(record(1, reason = 10, description = "stop com.hypergryph.arknights due to from pid 1234")))
        assertEquals(Kind.FORCE_STOPPED, kindOf(record(1, reason = 10, description = "[FORCE STOP] stop com.hypergryph.arknights due to stop by 1234")))
        assertEquals(Kind.FORCE_STOPPED, kindOf(record(1, reason = 10, description = "stop com.hypergryph.arknights due to from pid 4993"), servicePid = null))
    }

    @Test
    fun explain_miuiLockScreenCleanIsForceStopWithItsTag() {
        val cause = ProcessExitLog.explain(
            record(1, reason = 10, reasonName = "USER REQUESTED", description = "stop com.hypergryph.arknights due to AutoLockOffClean"),
            4993,
        )

        assertEquals(Kind.FORCE_STOPPED, cause?.kind)
        assertEquals("USER REQUESTED, AutoLockOffClean", cause?.tag)
    }

    @Test
    fun explain_vivoForceStopPrefixIsStrippedFromTag() {
        val cause = ProcessExitLog.explain(
            record(1, reason = 10, reasonName = "USER REQUESTED", description = "[FORCE STOP] stop com.hypergryph.arknights due to single-cleaner")
                .copy(detail = 21, detailName = "FORCE STOP"),
            4993,
        )

        assertEquals(Kind.FORCE_STOPPED, cause?.kind)
        assertEquals("USER REQUESTED, FORCE STOP, single-cleaner", cause?.tag)
    }

    @Test
    fun explain_oemPowerAndMemoryKillersUnderUserRequestedAreBackgroundKills() {
        val descriptions = listOf(
            "[FORCE STOP] stop com.hypergryph.arknights due to com.vivo.abe",
            "[FORCE STOP] stop com.hypergryph.arknights due to com.vivo.pem",
            "[FORCE STOP] stop com.hypergryph.arknights due to stop by com.vivo.sps",
            "[FORCE STOP] stop com.hypergryph.arknights due to forceStopPackageByUid 1000",
            "[FORCE STOP] stop com.hypergryph.arknights due to The system laoding is too high.",
            "[FORCE STOP] stop com.hypergryph.arknights due to The system loading is too high.",
            "stop com.hypergryph.arknights due to com.miui.powerkeeper",
            "stop com.hypergryph.arknights due to MiuiMemoryService",
            "stop com.hypergryph.arknights due to AutoPowerKill",
            "ScreenOffCPUCheckKill over +10m0s231ms used +1m59s7ms (19.826866%) threshold 2.0",
            "[FORCE STOP] stop com.hypergryph.arknights due to com.vivo.gamecube",
            "stop com.hypergryph.arknights due to com.oplus.athena",
            "stop com.hypergryph.arknights due to com.oplus.battery",
            "stop com.hypergryph.arknights due to powergenie",
            "stop com.hypergryph.arknights due to iaware",
        )
        for (desc in descriptions) {
            val rec = record(1, reason = 10, reasonName = "USER REQUESTED", description = desc)
            assertFalse("OEM kill must not be marked expected: $desc", ProcessExitLog.isExpected(ExitSubject.GAME, rec))
            assertEquals("Expected BACKGROUND_KILL for: $desc", Kind.BACKGROUND_KILL, kindOf(rec))
        }
    }

    @Test
    fun explain_tagCarriesSignalSubreasonAndFirstDescriptionLine() {
        assertEquals("SIGNALED 9", ProcessExitLog.explain(record(1, reason = 2, reasonName = "SIGNALED", status = 9), null)?.tag)

        val crash = record(1, reason = 4, reasonName = "CRASH", description = "java.lang.IllegalStateException\n\tat a.b.C")
            .copy(detail = 7, detailName = "EXCESSIVE CPU")
        assertEquals("CRASH, EXCESSIVE CPU, java.lang.IllegalStateException", ProcessExitLog.explain(crash, null)?.tag)
    }

    @Test
    fun format_containsReasonImportanceMemoryAndDescription() {
        val line = ProcessExitLog.format(
            ExitSubject.GAME,
            record(0, pid = 42, description = "oplus kill"),
            zone = ZoneId.of("UTC"),
        )

        assertEquals(
            "Process exit [game] com.example pid=42 at 01-01 00:00:00.000 reason=LOW_MEMORY(3) status=9 " +
                "importance=FOREGROUND_SERVICE(125) pss=1024.0MB desc=\"oplus kill\"",
            line,
        )
    }

    @Test
    fun parseNames_readsHiddenSubreasonFromToString() {
        val raw = "ApplicationExitInfo(timestamp=10/17/26 0:51 pid=8790 realUid=10123 packageUid=10123 " +
            "definingUid=10123 user=0 process=com.aliothmoon.maameow reason=3 (LOW_MEMORY) " +
            "subreason=5 (TOO MANY EMPTY) status=0 importance=125 pss=1.1GB rss=1.4GB description=null " +
            "state=empty trace=null)"

        val names = ProcessExitRecord.parseNames(raw)

        assertEquals("LOW_MEMORY", names.reasonName)
        assertEquals(5, names.detail)
        assertEquals("TOO MANY EMPTY", names.detailName)
    }
}
