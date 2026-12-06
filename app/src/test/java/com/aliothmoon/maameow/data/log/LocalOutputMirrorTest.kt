package com.aliothmoon.maameow.data.log

import com.aliothmoon.maameow.utils.log.LogCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class LocalOutputMirrorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var local: File
    private lateinit var root: File
    private lateinit var debug: File

    private val localAsst get() = File(local, "debug/asst.log")
    private val localBak get() = File(local, "debug/asst.bak.log")
    private val localCrash get() = File(local, "crash.log")
    private val extAsst get() = File(debug, "asst.log")
    private val extBak get() = File(debug, "asst.bak.log")
    private val extCrash get() = File(root, "crash.log")

    @Before
    fun setUp() {
        local = tmp.newFolder("worker")
        File(local, "debug").mkdirs()
        root = tmp.newFolder("Maa")
        debug = File(root, "debug").apply { mkdirs() }
    }

    /** 模拟提权侧 pullOutput：从 offset 灌到当前末尾 */
    private fun pull(name: String, offset: Long, dest: File?): Long? {
        val src = File(local, name)
        if (!src.isFile) return 0L
        val len = src.length()
        val from = offset.coerceIn(0, len)
        if (dest != null && len > from) {
            val bytes = RandomAccessFile(src, "r").use { raf ->
                raf.seek(from)
                ByteArray((len - from).toInt()).also { raf.readFully(it) }
            }
            dest.appendBytes(bytes)
        }
        return len
    }

    private val mirror by lazy { LocalOutputMirror(debug, root, ::pull) }

    @Test
    fun `first pull keeps the old external log as bak and copies from zero`() {
        extAsst.writeText("old\n")
        localAsst.writeText("a\n")
        mirror.run()
        assertEquals("old\n", extBak.readText())
        assertEquals("a\n", extAsst.readText())
    }

    @Test
    fun `later pulls append only the new tail`() {
        localAsst.writeText("a\n")
        mirror.run()
        localAsst.appendText("b\n")
        mirror.run()
        mirror.run()
        assertEquals("a\nb\n", extAsst.readText())
    }

    @Test
    fun `maacore rotation finishes the old tail then restarts from the new file`() {
        localAsst.writeText("a\n")
        mirror.run()
        localAsst.appendText("tail\n")
        localAsst.renameTo(localBak)
        localAsst.writeText("n\n")
        mirror.run()
        assertEquals("a\ntail\n", extBak.readText())
        assertEquals("n\n", extAsst.readText())
    }

    @Test
    fun `rotation between the two pulls is finished on the next tick`() {
        var rotateNow = false
        val racing = LocalOutputMirror(debug, root) { name, offset, dest ->
            if (rotateNow && name == LogCatalog.LOCAL_ASST_LOG) {
                rotateNow = false
                localAsst.renameTo(localBak)
                localAsst.writeText("n")
            }
            pull(name, offset, dest)
        }
        localAsst.writeText("a\n")
        racing.run()
        localAsst.appendText("tail\n")
        rotateNow = true
        racing.run()
        racing.run()
        assertEquals("a\ntail\n", extBak.readText())
        assertEquals("n", extAsst.readText())
    }

    @Test
    fun `failed pull right after rotation restarts from zero instead of rotating again`() {
        var failFromZero = false
        val flaky = LocalOutputMirror(debug, root) { name, offset, dest ->
            if (failFromZero && name == LogCatalog.LOCAL_ASST_LOG && offset == 0L && dest != null) {
                failFromZero = false
                null
            } else {
                pull(name, offset, dest)
            }
        }
        localAsst.writeText("a\n")
        flaky.run()
        localAsst.renameTo(localBak)
        localAsst.writeText("n\n")
        failFromZero = true
        flaky.run()
        flaky.run()
        assertEquals("a\n", extBak.readText())
        assertEquals("n\n", extAsst.readText())
    }

    @Test
    fun `crash of the last worker is copied in full even before the first tick`() {
        extCrash.writeText("kept\n")
        localCrash.writeText("=== FATAL ===\n")
        mirror.run()
        mirror.run()
        assertEquals("kept\n=== FATAL ===\n", extCrash.readText())
    }

    @Test
    fun `crash log cleared by a new worker starts over`() {
        localCrash.writeText("one\n")
        mirror.run()
        localCrash.delete()
        mirror.run()
        localCrash.writeText("two\n")
        mirror.run()
        assertEquals("one\ntwo\n", extCrash.readText())
    }

    @Test
    fun `crash of a restarted worker is copied in full even when longer than the old progress`() {
        localCrash.writeText("one\n")
        mirror.run()
        localCrash.delete()
        localCrash.writeText("second crash\n")
        mirror.onWorkerRestarted()
        mirror.run()
        assertEquals("one\nsecond crash\n", extCrash.readText())
    }

    @Test
    fun `first pull takes the local bak instead of moving the mirrored prefix into bak`() {
        localBak.writeText("prev\n")
        localAsst.writeText("a\nb\n")
        extAsst.writeText("a\n")
        extBak.writeText("stale\n")
        mirror.run()
        assertEquals("prev\n", extBak.readText())
        assertEquals("a\nb\n", extAsst.readText())
    }

    @Test
    fun `failed tail pull on rotation is retried instead of rotating a truncated log`() {
        var failTail = false
        val flaky = LocalOutputMirror(debug, root) { name, offset, dest ->
            if (failTail && name == LogCatalog.LOCAL_ASST_BAK_LOG && dest != null) {
                failTail = false
                null
            } else {
                pull(name, offset, dest)
            }
        }
        localAsst.writeText("a\n")
        flaky.run()
        localAsst.appendText("tail\n")
        localAsst.renameTo(localBak)
        localAsst.writeText("n\n")
        failTail = true
        flaky.run()
        flaky.run()
        assertEquals("a\ntail\n", extBak.readText())
        assertEquals("n\n", extAsst.readText())
    }

    @Test
    fun `missing local files are a no-op`() {
        mirror.run()
        mirror.run()
        assertFalse(extCrash.exists())
        assertEquals("", extAsst.takeIf { it.exists() }?.readText().orEmpty())
    }
}
