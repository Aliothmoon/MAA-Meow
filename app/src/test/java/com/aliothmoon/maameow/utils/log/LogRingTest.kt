package com.aliothmoon.maameow.utils.log

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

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
    fun contains_matchesOnlySlotsUnderItsDir() {
        val core = LogCatalog.CORE
        assertEquals(true, core.contains("logcat/core/core.3.log"))
        assertEquals(false, core.contains(LogCatalog.CORE_RECOVERED_LOG))
        assertEquals(false, core.contains("logcat/remote/remote.1.log"))
        assertEquals(false, core.contains("logcat/core/sub/core.1.log"))
    }

    @Test
    fun openAppend_deletesExistingFileAndRetries_onFileNotFound() {
        val dir = tempFolder.newFolder("retry")
        val ring = LogCatalog.Ring("remote", 2, 1024)
        val stale = File(dir, "remote.0.log").apply { writeText("owned-by-shell") }
        val attempts = mutableMapOf<String, Int>()
        val opened = ring.openAppend(dir) { file, _ ->
            val n = (attempts[file.name] ?: 0) + 1
            attempts[file.name] = n
            if (file.name == stale.name && n == 1) {
                throw FileNotFoundException("EACCES")
            }
            Closeable {}
        }

        assertEquals(2, opened.size)
        assertEquals(2, attempts[stale.name])
        assertFalse(stale.exists())
    }

    @Test
    fun openAppend_keepsExistingFile_onNonPermissionError() {
        val dir = tempFolder.newFolder("transient")
        val ring = LogCatalog.Ring("remote", 2, 1024)
        val log = File(dir, "remote.0.log").apply { writeText("pre-crash") }
        var threw = false
        try {
            ring.openAppend(dir) { file, _ ->
                if (file.name == log.name) throw FileNotFoundException("open failed: EMFILE (Too many open files)")
                Closeable {}
            }
        } catch (_: FileNotFoundException) {
            threw = true
        }

        assertTrue(threw)
        assertEquals("pre-crash", log.readText())
    }

    @Test
    fun openAppend_closesPreviouslyOpenedSlots_whenLaterSlotFails() {
        val dir = tempFolder.newFolder("cleanup")
        val ring = LogCatalog.Ring("remote", 3, 1024)
        val closed = mutableListOf<String>()
        var threw = false
        try {
            ring.openAppend(dir) { file, _ ->
                if (file.name == "remote.2.log") {
                    throw FileNotFoundException("EACCES on non-existent file")
                }
                Closeable { closed += file.name }
            }
        } catch (_: FileNotFoundException) {
            threw = true
        }

        assertTrue(threw)
        assertEquals(listOf("remote.0.log", "remote.1.log"), closed)
    }
}
