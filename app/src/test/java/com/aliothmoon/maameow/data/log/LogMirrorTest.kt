package com.aliothmoon.maameow.data.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

class LogMirrorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var out: File
    private lateinit var debug: File
    private lateinit var root: File

    private val slot0 get() = File(out, "asst.0.log")
    private val slot1 get() = File(out, "asst.1.log")
    private val extLog get() = File(debug, "asst.log")
    private val extBak get() = File(debug, "asst.bak.log")

    @Before
    fun setUp() {
        out = tmp.newFolder("out")
        root = tmp.newFolder("Maa")
        debug = File(root, "debug")
        slot0.writeText("")
        slot1.writeText("")
    }

    private fun mirror() = LogMirror(out, debug).run()

    /** 模拟 worker 写 asst.ctl */
    private fun ctl(gen: Int, current: Int, torn: Boolean = false) {
        val buf = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(0x4C544341).putInt(gen).putInt(current)
        val raw = buf.array()
        val crc = CRC32().apply { update(raw, 0, 28) }.value.toInt()
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).putInt(28, if (torn) crc xor 1 else crc)
        File(out, "asst.ctl").writeBytes(raw)
    }

    /** 模拟 MaaCore 轮转：另一槽清空成为当前槽 */
    private fun rotate(gen: Int, next: Int) {
        (if (next == 0) slot0 else slot1).writeText("")
        ctl(gen, next)
    }

    @Test
    fun `missing ctl leaves the external log alone`() {
        debug.mkdirs()
        extLog.writeText("kept\n")
        mirror()
        assertEquals("kept\n", extLog.readText())
        assertFalse(extBak.exists())
    }

    @Test
    fun `rotation interrupted before saving progress does not merge new content into bak`() {
        ctl(0, 0)
        slot0.writeText("a\n")
        mirror()
        val before = File(out, ".mirror.json").readText()
        slot0.appendText("tail\n")
        rotate(1, 1)
        slot1.writeText("new\n")
        mirror()
        // 改名、镜像新槽之后进程被杀，进度没存下来
        File(out, ".mirror.json").writeText(before)
        mirror()
        assertEquals("a\ntail\n", extBak.readText())
        assertEquals("new\n", extLog.readText())
    }

    @Test
    fun `first takeover keeps the old external log as bak and mirrors the current slot`() {
        debug.mkdirs()
        extLog.writeText("legacy\n")
        ctl(0, 0)
        slot0.writeText("a1\n")

        mirror()
        assertEquals("legacy\n", extBak.readText())
        assertEquals("a1\n", extLog.readText())
    }

    @Test
    fun `appends only the new tail`() {
        ctl(0, 0)
        slot0.writeText("a1\n")
        mirror()
        slot0.appendText("a2\n")
        mirror()
        assertEquals("a1\na2\n", extLog.readText())
    }

    @Test
    fun `single rotation finishes the old tail and renames instead of recopying`() {
        ctl(0, 0)
        slot0.writeText("old-1\n")
        mirror()
        slot0.appendText("old-2\n")
        rotate(gen = 1, next = 1)
        slot1.writeText("new-1\n")

        mirror()
        assertEquals("old-1\nold-2\n", extBak.readText())
        assertEquals("new-1\n", extLog.readText())

        slot1.appendText("new-2\n")
        rotate(gen = 2, next = 0)
        slot0.writeText("newer\n")
        mirror()
        assertEquals("new-1\nnew-2\n", extBak.readText())
        assertEquals("newer\n", extLog.readText())
    }

    @Test
    fun `gen jump while frozen recopies both slots by current`() {
        ctl(0, 0)
        slot0.writeText("gen0\n")
        mirror()

        // App 冻结期间轮转了两次：两槽内容都换过
        slot1.writeText("gen1\n")
        slot0.writeText("gen2\n")
        ctl(2, 0)
        mirror()
        assertEquals("gen1\n", extBak.readText())
        assertEquals("gen2\n", extLog.readText())
    }

    @Test
    fun `torn ctl frame is skipped until it is consistent`() {
        ctl(0, 0)
        slot0.writeText("a\n")
        mirror()
        ctl(1, 1, torn = true)
        slot1.writeText("b\n")
        mirror()
        assertEquals("a\n", extLog.readText())
        assertFalse(extBak.exists())

        ctl(1, 1)
        mirror()
        assertEquals("a\n", extBak.readText())
        assertEquals("b\n", extLog.readText())
    }

    @Test
    fun `replaced slot content is recopied from zero`() {
        ctl(0, 0)
        slot0.writeText("first line\n")
        mirror()
        slot0.writeText("other content that is longer\n")
        mirror()
        assertEquals("other content that is longer\n", extLog.readText())
    }

    @Test
    fun `external file deleted by the user is rebuilt`() {
        ctl(0, 0)
        slot0.writeText("x\n")
        mirror()
        extLog.delete()
        slot0.appendText("y\n")
        mirror()
        assertEquals("x\ny\n", extLog.readText())
    }

    @Test
    fun `progress survives a restart through the state file`() {
        ctl(0, 0)
        slot0.writeText("a\n")
        mirror()
        slot0.appendText("b\n")
        LogMirror(out, debug).run()
        assertEquals("a\nb\n", extLog.readText())
    }
}
