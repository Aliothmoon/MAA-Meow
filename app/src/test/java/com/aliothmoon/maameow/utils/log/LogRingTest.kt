package com.aliothmoon.maameow.utils.log

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LogRingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun orderOldestToNewest_placesEmptyFirstAndNewestNonEmptyLast() {
        val dir = tempFolder.newFolder("remote")
        val ring = LogCatalog.Ring("remote", 4, 1024)
        val slots = ring.slotFiles(dir)
        slots[1].writeText("")
        slots[2].writeText("recent")
        slots[2].setLastModified(20_000L)
        slots[3].writeText("older")
        slots[3].setLastModified(10_000L)

        val ordered = ring.oldestToNewest(dir)

        assertEquals(listOf("remote.0.log", "remote.1.log", "remote.3.log", "remote.2.log"), ordered.map { it.name })
        assertEquals("remote.2.log", ring.newestSlot(dir).name)
    }

    @Test
    fun orderOldestToNewest_allMissing_preservesStableOrder() {
        val dir = tempFolder.newFolder("remote_fresh")
        val ordered = LogCatalog.Ring("remote", 3, 1024).oldestToNewest(dir)

        assertEquals(listOf("remote.0.log", "remote.1.log", "remote.2.log"), ordered.map { it.name })
    }

    @Test
    fun isMirror_matchesOnlySlotsUnderItsMirrorDir() {
        val core = LogCatalog.CORE
        assertEquals(true, core.isMirror("logcat/core/core.3.log"))
        assertEquals(false, core.isMirror(LogCatalog.CORE_RECOVERED_LOG))
        assertEquals(false, core.isMirror("logcat/remote/remote.1.log"))
        assertEquals(false, core.isMirror("logcat/core/sub/core.1.log"))
    }
}
