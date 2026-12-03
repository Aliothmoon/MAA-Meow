package com.aliothmoon.maameow.data.resource

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater

class PackFormatContractTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `native pack_format header constants match shared PackFormat`() {
        val headerFile = sequenceOf(
            File("src/main/native/pak/pack_format.h"),
            File("app/src/main/native/pak/pack_format.h"),
        ).firstOrNull { it.isFile }
        assertNotNull("pack_format.h not found", headerFile)
        val text = headerFile!!.readText()

        assertTrue(text.contains("kPackMagic[8] = {'M', 'A', 'A', 'P', 'A', 'K', 1, 0}"))
        assertTrue(text.contains("sizeof(PackHeader) == ${PackFormat.HEADER_SIZE}"))
        assertTrue(text.contains("sizeof(PackFileEntry) == ${PackFormat.FILE_ENTRY_SIZE}"))
        assertTrue(text.contains("sizeof(PackDirEntry) == ${PackFormat.DIR_ENTRY_SIZE}"))
        assertTrue(text.contains("sizeof(PackChildEntry) == ${PackFormat.CHILD_ENTRY_SIZE}"))
        assertTrue(text.contains("sizeof(PackWhiteoutEntry) == ${PackFormat.WHITEOUT_ENTRY_SIZE}"))
        assertTrue(text.contains("kPackCodecStored = ${PackFormat.CODEC_STORED}"))
        assertTrue(text.contains("kPackCodecDeflate = ${PackFormat.CODEC_DEFLATE}"))
    }

    @Test
    fun `shared packDirectoryToFile writes valid MAAPAK v1 header and index bounds`() {
        val srcDir = tempFolder.newFolder("MaaResource")
        File(srcDir, "version.json").writeText("""{"last_updated":"2026-07-01 12:00:00.000"}""")
        File(srcDir, "model/ocr/det.ncnn.bin").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(512) { (it xor 0x5A).toByte() })
        }
        File(srcDir, "model/detect/yolo.onnx").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(4096) { (it * 31).toByte() })
        }
        val bigJson = """{"tasks":[""" + (1..200).joinToString(",") { """{"id":$it}""" } + "]}"
        File(srcDir, "tasks/tasks.json").apply {
            parentFile?.mkdirs()
            writeText(bigJson)
        }
        File(srcDir, "empty.txt").writeBytes(ByteArray(0))

        val outPack = File(tempFolder.root, PackFormat.BASE_PACK_FILE_NAME)
        val stats = PackIndexSerializer.packDirectoryToFile(srcDir, outPack, level = 6)
        assertEquals("2026-07-01 12:00:00.000", stats.version)
        assertEquals(5, stats.meta.fileCount)
        assertTrue(outPack.length() > PackFormat.HEADER_SIZE)

        val hdr = ByteBuffer.wrap(outPack.readBytes().copyOf(PackFormat.HEADER_SIZE))
            .order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(8).also { hdr.get(it) }
        assertArrayEquals(PackFormat.MAGIC, magic)
        hdr.int // flags
        val entryCount = hdr.int
        val dirCount = hdr.int
        val childCount = hdr.int
        val whiteoutCount = hdr.int
        val stringPoolSize = hdr.int
        val indexOffset = hdr.long
        val indexSize = hdr.long
        assertEquals(5, entryCount)
        assertTrue(dirCount >= 5)
        assertTrue(childCount >= 5)
        assertEquals(0, whiteoutCount)
        assertTrue(stringPoolSize > 0)
        assertEquals(outPack.length(), indexOffset + indexSize)
    }

    @Test
    fun `deflateRaw output is headerless deflate matching native inflate with negative window bits`() {
        val raw = ("""{"id":1,"name":"罗德岛"}""".repeat(500)).toByteArray(Charsets.UTF_8)
        val comp = PackFormat.deflateRaw(raw, 6)
        assertTrue(comp.size < raw.size)

        val inflater = Inflater(true)
        inflater.setInput(comp)
        val out = ByteArray(raw.size)
        val n = inflater.inflate(out)
        inflater.end()
        assertEquals(raw.size, n)
        assertArrayEquals(raw, out)
    }

    @Test
    fun `compareUnsignedUtf8 matches exact UTF-8 byte order across ASCII CJK high-BMP and surrogates`() {
        val samples = listOf(
            "",
            "a",
            "aa",
            "ab",
            "tasks/tasks.json",
            "tasks.json",
            "global/YoStarKR/resource/tasks/tasks.json",
            "干员/阿米娅.png",
            "오퍼레이터",
            "\uE000_private_use",
            "\uFF01_fullwidth_bang", // UTF-8: EF BC 81 (3 bytes)
            "\uD83D\uDE00_grin",      // U+1F600 -> UTF-8: F0 9F 98 80 (4 bytes, > EF!)
            "\uD83D\uDE01_grin2",
            "\uD800_lone_high",       // 孤立代理码元保持与运行时 UTF-8 编码结果一致
        )
        for (a in samples) {
            for (b in samples) {
                val expected = PackFormat.compareUnsignedUtf8(
                    a.toByteArray(Charsets.UTF_8),
                    b.toByteArray(Charsets.UTF_8),
                ).compareTo(0)
                val actual = PackFormat.compareUnsignedUtf8(a, b).compareTo(0)
                assertEquals("Mismatch comparing '$a' vs '$b'", expected, actual)
            }
        }
    }
}
