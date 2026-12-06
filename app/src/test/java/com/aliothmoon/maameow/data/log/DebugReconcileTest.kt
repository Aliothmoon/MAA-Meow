package com.aliothmoon.maameow.data.log

import com.aliothmoon.maameow.remote.DebugEntry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DebugReconcileTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun local(root: File, path: String, bytes: Int, mtime: Long) =
        File(root, path).apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(bytes))
            setLastModified(mtime)
        }

    @Test
    fun `pulls missing and changed files and deletes what the worker removed`() {
        val root = tmp.newFolder("debug")
        local(root, "interface/a.png", 10, 1_000_000)
        local(root, "interface/b.png", 10, 1_000_000)
        local(root, "map/old.png", 5, 1_000_000)
        val remote = listOf(
            DebugEntry("interface/a.png", 10, 1_000_000),
            DebugEntry("interface/b.png", 12, 2_000_000),
            DebugEntry("interface/c.png", 7, 3_000_000),
            DebugEntry("map/new.png", 3, 3_000_000),
        )

        val plan = DebugReconcile.plan(remote, root)
        assertEquals(listOf("interface/b.png", "interface/c.png", "map/new.png"), plan.pull.map { it.path })
        assertEquals(listOf("map/old.png"), plan.delete)
    }

    @Test
    fun `app owned directories and root files are never touched`() {
        val root = tmp.newFolder("debug")
        local(root, "gui/meow_log.log", 10, 1)
        local(root, "screenshots/s.png", 10, 1)
        local(root, "asst.log", 10, 1)
        val remote = listOf(
            DebugEntry("gui/meow_log.log", 99, 9),
            DebugEntry("interface/x.png", 4, 9),
            DebugEntry("stray.log", 1, 1),
        )

        val plan = DebugReconcile.plan(remote, root)
        assertEquals(listOf("interface/x.png"), plan.pull.map { it.path })
        assertEquals(emptyList<String>(), plan.delete)
    }

    @Test
    fun `leftover part file from a killed pull is deleted`() {
        val root = tmp.newFolder("debug")
        local(root, "interface/x.png.part", 10, 1)
        val remote = listOf(DebugEntry("interface/x.png", 4, 9))

        val plan = DebugReconcile.plan(remote, root)
        assertEquals(listOf("interface/x.png"), plan.pull.map { it.path })
        assertEquals(listOf("interface/x.png.part"), plan.delete)
    }

    @Test
    fun `second-level mtime rounding does not cause re-pulls`() {
        val root = tmp.newFolder("debug")
        local(root, "interface/a.png", 10, 1_000_000)
        val plan = DebugReconcile.plan(listOf(DebugEntry("interface/a.png", 10, 1_000_900)), root)
        assertEquals(emptyList<DebugEntry>(), plan.pull)
    }
}
