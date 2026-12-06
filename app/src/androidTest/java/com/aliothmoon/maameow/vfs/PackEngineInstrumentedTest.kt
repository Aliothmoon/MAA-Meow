package com.aliothmoon.maameow.vfs

import android.content.Context
import android.content.ContextWrapper
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.datasource.ResourcePackRepacker
import com.aliothmoon.maameow.data.resource.MaaFileSystem
import com.aliothmoon.maameow.data.resource.NativePackCodec
import com.aliothmoon.maameow.data.resource.PackFormat
import com.aliothmoon.maameow.data.resource.PackIndexSerializer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 真机端到端验证统一 C++ libmaapak.so 读引擎：
 * - MAAPAK v1 格式（96B 头 + 16KB 对齐 .onnx + deflate + Whiteout + Unicode/4字节 UTF-8）
 * - APK STORED 偏移直读（packOpenFd）与双层 PackOverlay 合并
 * - ResourcePackRepacker 中央目录免解压跳过、增量补丁直拷压缩块与原子提交
 * - 真实 MaaFileSystem 绑定内置 maa_base.pak 的热重载、过期/损坏包自动清理与并发压测
 */
@RunWith(AndroidJUnit4::class)
class PackEngineInstrumentedTest {

    @get:Rule
    val tempFolder = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    private val targetContext: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private class TempDirContext(
        base: Context,
        private val root: File,
    ) : ContextWrapper(base) {
        private val internalFiles = File(root, "files").apply { mkdirs() }
        private val internalCache = File(root, "cache").apply { mkdirs() }
        private val externalFiles = File(root, "ext").apply { mkdirs() }

        override fun getFilesDir(): File = internalFiles
        override fun getCacheDir(): File = internalCache
        override fun getExternalFilesDir(type: String?): File =
            if (type == null) externalFiles else File(externalFiles, type).apply { mkdirs() }
    }

    private fun createZip(zipFile: File, entries: Map<String, ByteArray>) {
        zipFile.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            for ((name, bytes) in entries) {
                val entry = ZipEntry(name)
                zos.putNextEntry(entry)
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }

    private fun buildPack(packFile: File, files: Map<String, ByteArray>): File {
        val dir = tempFolder.newFolder("src_${System.nanoTime()}")
        for ((rel, bytes) in files) {
            File(dir, rel).apply {
                parentFile?.mkdirs()
                writeBytes(bytes)
            }
        }
        PackIndexSerializer.packDirectoryToFile(dir, packFile, level = 6)
        return packFile
    }

    private fun snapshotPackMeta(packFile: File): Map<String, Pair<Long, Int>> {
        val handle = NativeVfsLib.packOpenFile(packFile.absolutePath.toByteArray(Charsets.UTF_8))
        assertNotEquals("Failed to open pack ${packFile.absolutePath}", 0L, handle)
        return try {
            val raw = NativeVfsLib.packExportMeta(handle)!!
            NativePackCodec.decodeBaseMetaMap(raw)
        } finally {
            NativeVfsLib.packClose(handle)
        }
    }

    private suspend fun ResourcePackRepacker.repackFromZip(
        zipFile: File,
        outPackFile: File,
        baseMeta: Map<String, Pair<Long, Int>> = emptyMap(),
        prevOverlayPackFile: File? = null,
    ): ResourcePackRepacker.RepackResult {
        val staged = stageFromZip(
            zipFile = zipFile,
            outPackFile = outPackFile,
            baseMeta = baseMeta,
            prevOverlayPackFile = prevOverlayPackFile,
        ).getOrThrow()
        return try {
            commitStagedPack(staged.stagedFile, outPackFile, staged.result)
            staged.result
        } finally {
            runCatching { staged.stagedFile.delete() }
        }
    }

    @Test
    fun legacyZstdCodec_isRejectedAtOpen() {
        val dir = tempFolder.newFolder("codec1_src")
        File(dir, "a.json").writeText("""{"k":"${"v".repeat(4096)}"}""")
        val packFile = File(tempFolder.root, "codec1.pak")
        PackIndexSerializer.packDirectoryToFile(dir, packFile, level = 6)
        val pathBytes = packFile.absolutePath.toByteArray(Charsets.UTF_8)

        val handle = NativeVfsLib.packOpenFile(pathBytes)
        assertNotEquals(0L, handle)
        NativeVfsLib.packClose(handle)

        // 唯一条目的 codec 改成 1（旧 zstd）
        RandomAccessFile(packFile, "rw").use { raf ->
            val header = ByteArray(PackFormat.HEADER_SIZE).also { raf.readFully(it) }
            val hdr = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val codecPos = hdr.getLong(PackFormat.HDR_OFF_INDEX_OFFSET) +
                PackFormat.alignUp8(hdr.getInt(PackFormat.HDR_OFF_POOL_SIZE)) +
                PackFormat.FILE_OFF_CODEC
            val codec = ByteArray(4)
            raf.seek(codecPos)
            raf.readFully(codec)
            assertEquals(PackFormat.CODEC_DEFLATE, ByteBuffer.wrap(codec).order(ByteOrder.LITTLE_ENDIAN).int)
            raf.seek(codecPos)
            raf.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(1).array())
        }
        assertEquals(0L, NativeVfsLib.packOpenFile(pathBytes))
    }

    @Test
    fun roundtrip_packFormat_alignment_apkOffsetFd_unicodeAndDirectoryListing() {
        assertTrue("libmaapak.so 应成功加载", NativeVfsLib.isLoaded())
        val basePackFile = File(tempFolder.root, "maa_base.pak")
        val bigJson = ("{\"tasks\":[" + (1..200).joinToString(",") { "{\"id\":$it,\"name\":\"stage_$it\"}" } + "]}")
            .toByteArray(Charsets.UTF_8)
        val onnxPayload = ByteArray(4096) { (it * 31 + 7).toByte() }
        val ncnnPayload = ByteArray(512) { (it xor 0x5A).toByte() }
        val pngPayload = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)
        val emojiRel = "干员/\uD83D\uDE00_阿米娅.txt"
        val emojiPayload = "hello-\uD83D\uDE00-오퍼레이터".toByteArray(Charsets.UTF_8)

        buildPack(
            basePackFile,
            mapOf(
                "version.json" to """{"last_updated":"2026-05-01 12:00:00.000"}""".toByteArray(),
                "tasks/tasks.json" to bigJson,
                "model/ocr/det.onnx" to onnxPayload,
                "model/ocr/det.ncnn.bin" to ncnnPayload,
                "template/foo.png" to pngPayload,
                "empty.txt" to ByteArray(0),
                emojiRel to emojiPayload,
            ),
        )

        val h = NativeVfsLib.packOpenFile(basePackFile.absolutePath.toByteArray(Charsets.UTF_8))
        assertNotEquals(0L, h)
        try {
            assertEquals("2026-05-01 12:00:00.000", NativeVfsLib.packVersion(h)!!.toString(Charsets.UTF_8))

            val meta = NativePackCodec.decodeFileMeta(NativeVfsLib.packExportMeta(h)!!)
                .associateBy { it.relPath }
            assertEquals(7, meta.size)

            val onnx = meta.getValue("model/ocr/det.onnx")
            assertEquals(PackFormat.CODEC_STORED, onnx.codec)
            assertEquals("16KB page alignment", 0L, onnx.dataOffset % PackFormat.ALIGN_PAGE)
            assertArrayEquals(onnxPayload, NativeVfsLib.packOverlayRead(h, 0L, "model/ocr/det.onnx".toByteArray()))

            val ncnn = meta.getValue("model/ocr/det.ncnn.bin")
            assertEquals(PackFormat.CODEC_STORED, ncnn.codec)
            assertEquals(0L, ncnn.dataOffset % PackFormat.ALIGN_STORED)
            assertArrayEquals(ncnnPayload, NativeVfsLib.packOverlayRead(h, 0L, "model/ocr/det.ncnn.bin".toByteArray()))

            val tasks = meta.getValue("tasks/tasks.json")
            assertEquals(PackFormat.CODEC_DEFLATE, tasks.codec)
            assertTrue(tasks.compSize < tasks.rawSize)
            assertArrayEquals(bigJson, NativeVfsLib.packOverlayRead(h, 0L, "tasks/tasks.json".toByteArray()))

            // 空文件必须返回非 null 空数组
            val emptyBytes = NativeVfsLib.packOverlayRead(h, 0L, "empty.txt".toByteArray())
            assertNotNull(emptyBytes)
            assertEquals(0, emptyBytes!!.size)
            assertNull(NativeVfsLib.packOverlayRead(h, 0L, "does/not/exist.json".toByteArray()))

            // 标准 4 字节 UTF-8（含补充平面 emoji）不触发 JNI MUTF-8 崩溃
            assertArrayEquals(emojiPayload, NativeVfsLib.packOverlayRead(h, 0L, emojiRel.toByteArray(Charsets.UTF_8)))

            val rootEntries = NativePackCodec.decodeDirEntries(
                NativeVfsLib.packOverlayList(h, 0L, ByteArray(0))!!
            )
            assertTrue(rootEntries.any { it.name == "tasks" && it.isDir })
            assertTrue(rootEntries.any { it.name == "干员" && it.isDir })
            assertTrue(rootEntries.any { it.name == "version.json" && !it.isDir })
        } finally {
            NativeVfsLib.packClose(h)
        }

        // 模拟 base.apk 内嵌 STORED assets/maa_base.pak，按非零偏移通过 packOpenFd 直读
        val fakeApk = File(tempFolder.root, "fake_base.apk")
        val packBytes = basePackFile.readBytes()
        ZipOutputStream(FileOutputStream(fakeApk)).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write("manifest-padding-bytes-0123456789".toByteArray())
            zos.closeEntry()

            val stored = ZipEntry("assets/${PackFormat.BASE_PACK_FILE_NAME}").apply {
                method = ZipEntry.STORED
                size = packBytes.size.toLong()
                compressedSize = packBytes.size.toLong()
                crc = CRC32().apply { update(packBytes) }.value
            }
            zos.putNextEntry(stored)
            zos.write(packBytes)
            zos.closeEntry()
        }
        val apkBytes = fakeApk.readBytes()
        val magic = PackFormat.MAGIC
        val offset = (0..(apkBytes.size - magic.size)).first { pos ->
            magic.indices.all { i -> apkBytes[pos + i] == magic[i] }
        }
        assertTrue("offset inside fake apk should be > 0", offset > 0)

        ParcelFileDescriptor.open(fakeApk, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            val fdHandle = NativeVfsLib.packOpenFd(pfd.fd, offset.toLong(), packBytes.size.toLong())
            assertNotEquals(0L, fdHandle)
            try {
                assertEquals("2026-05-01 12:00:00.000", NativeVfsLib.packVersion(fdHandle)!!.toString(Charsets.UTF_8))
                assertArrayEquals(
                    onnxPayload,
                    NativeVfsLib.packOverlayRead(fdHandle, 0L, "model/ocr/det.onnx".toByteArray()),
                )
            } finally {
                NativeVfsLib.packClose(fdHandle)
            }
        }
    }

    @Test
    fun fullResourceUpdate_deduplicatesUnchanged_preservesBaseOnlyAssets_andOverlayHonorsPrecedence() = runBlocking {
        val ncnnBytes = ByteArray(1024) { (it * 17).toByte() }
        val basePackFile = buildPack(
            File(tempFolder.root, "base.pak"),
            mapOf(
                "version.json" to """{"last_updated":"2026-05-01 00:00:00.000"}""".toByteArray(),
                "tasks.json" to """{"ver":"base"}""".toByteArray(),
                "stages.json" to """[{"code":"1-7"}]""".toByteArray(),
                "model/ocr/det.ncnn.bin" to ncnnBytes,
            ),
        )
        val baseMeta = snapshotPackMeta(basePackFile)

        val zipFile = File(tempFolder.root, "update.zip")
        createZip(
            zipFile,
            mapOf(
                "MaaResource-main/resource/version.json" to """{"last_updated":"2026-06-01 00:00:00.000"}""".toByteArray(),
                "MaaResource-main/resource/tasks.json" to """{"ver":"overlay"}""".toByteArray(),
                "MaaResource-main/resource/stages.json" to """[{"code":"1-7"}]""".toByteArray(),
                "MaaResource-main/resource/model/ocr/det.ncnn.bin" to ncnnBytes,
                "MaaResource-main/resource/new_only.json" to """{"added":true}""".toByteArray(),
            ),
        )

        val overlayPackFile = File(tempFolder.root, "maa_overlay.pak")
        val res = ResourcePackRepacker().repackFromZip(
            zipFile = zipFile,
            outPackFile = overlayPackFile,
            baseMeta = baseMeta,
        )
        assertEquals("2026-06-01 00:00:00.000", res.version)
        // version.json + tasks.json + new_only.json；和 WpfGui 一样原样合并，不派生 tasks/tasks.json
        assertEquals(3, res.writtenEntries)
        assertEquals(2, res.skippedUnchanged)

        val bh = NativeVfsLib.packOpenFile(basePackFile.absolutePath.toByteArray(Charsets.UTF_8))
        val oh = NativeVfsLib.packOpenFile(overlayPackFile.absolutePath.toByteArray(Charsets.UTF_8))
        assertNotEquals(0L, bh)
        assertNotEquals(0L, oh)
        try {
            assertEquals("""{"ver":"overlay"}""", NativeVfsLib.packOverlayRead(bh, oh, "tasks.json".toByteArray())!!.toString(Charsets.UTF_8))
            assertNull(NativeVfsLib.packOverlayRead(0L, oh, "tasks/tasks.json".toByteArray()))
            assertEquals("""{"added":true}""", NativeVfsLib.packOverlayRead(bh, oh, "new_only.json".toByteArray())!!.toString(Charsets.UTF_8))
            assertArrayEquals(ncnnBytes, NativeVfsLib.packOverlayRead(bh, oh, "model/ocr/det.ncnn.bin".toByteArray()))
            assertEquals("""[{"code":"1-7"}]""", NativeVfsLib.packOverlayRead(bh, oh, "stages.json".toByteArray())!!.toString(Charsets.UTF_8))

            val rootNames = NativePackCodec.decodeDirEntries(
                NativeVfsLib.packOverlayList(bh, oh, ByteArray(0))!!
            ).map { it.name }.toSet()
            assertTrue(rootNames.containsAll(listOf("tasks.json", "new_only.json", "stages.json", "model", "version.json")))
        } finally {
            NativeVfsLib.packClose(oh)
            NativeVfsLib.packClose(bh)
        }
    }

    @Test
    fun incrementalAndFullUpdates_mergeLikeWpfGui_neverDelete() = runBlocking {
        val basePackFile = buildPack(
            File(tempFolder.root, "inc_base.pak"),
            mapOf(
                "version.json" to """{"last_updated":"2026-06-01 00:00:00.000"}""".toByteArray(),
                "config.json" to """{"version":"1.0"}""".toByteArray(),
                "a.json" to """{"ver":"base_a"}""".toByteArray(),
                "b.json" to """{"ver":"base_b"}""".toByteArray(),
                "tasks.json" to """{"ver":"base"}""".toByteArray(),
            ),
        )
        val baseMeta = snapshotPackMeta(basePackFile)
        val overlayPackFile = File(tempFolder.root, "maa_overlay.pak")
        val repacker = ResourcePackRepacker()

        // 第一轮增量补丁
        val patch1 = File(tempFolder.root, "patch1.zip")
        createZip(
            patch1,
            mapOf(
                "resource/version.json" to """{"last_updated":"2026-06-02 00:00:00.000"}""".toByteArray(),
                "resource/a.json" to """{"ver":"patch1_a"}""".toByteArray(),
                "resource/patch1_only.json" to """{"from":"p1"}""".toByteArray(),
                "resource/temp_added.json" to """{"tmp":true}""".toByteArray(),
            ),
        )
        repacker.repackFromZip(
            zipFile = patch1,
            outPackFile = overlayPackFile,
            baseMeta = baseMeta,
            prevOverlayPackFile = null,
        )

        // 第二轮增量补丁修改 config.json；和 WpfGui 一样忽略 changes.json 的删除，跳过 .gitignore
        val patch2 = File(tempFolder.root, "patch2.zip")
        createZip(
            patch2,
            mapOf(
                "changes.json" to """{"modified":["resource/config.json","resource/b.json"],"deleted":["resource/temp_added.json","resource/tasks.json"],"deleted_dir":["resource"]}""".toByteArray(),
                "resource/.gitignore" to "/*".toByteArray(),
                "resource/version.json" to """{"last_updated":"2026-06-03 00:00:00.000"}""".toByteArray(),
                "resource/config.json" to """{"version":"2.0"}""".toByteArray(),
                "resource/b.json" to """{"ver":"patch2_b"}""".toByteArray(),
            ),
        )
        repacker.repackFromZip(
            zipFile = patch2,
            outPackFile = overlayPackFile,
            baseMeta = baseMeta,
            prevOverlayPackFile = overlayPackFile,
        )

        val bh = NativeVfsLib.packOpenFile(basePackFile.absolutePath.toByteArray(Charsets.UTF_8))
        val oh2 = NativeVfsLib.packOpenFile(overlayPackFile.absolutePath.toByteArray(Charsets.UTF_8))
        try {
            assertEquals("2026-06-03 00:00:00.000", NativeVfsLib.packVersion(oh2)!!.toString(Charsets.UTF_8))
            assertEquals("""{"version":"2.0"}""", NativeVfsLib.packOverlayRead(bh, oh2, "config.json".toByteArray())!!.toString(Charsets.UTF_8))
            assertEquals("""{"ver":"patch1_a"}""", NativeVfsLib.packOverlayRead(bh, oh2, "a.json".toByteArray())!!.toString(Charsets.UTF_8))
            assertEquals("""{"from":"p1"}""", NativeVfsLib.packOverlayRead(bh, oh2, "patch1_only.json".toByteArray())!!.toString(Charsets.UTF_8))
            assertEquals("""{"tmp":true}""", NativeVfsLib.packOverlayRead(bh, oh2, "temp_added.json".toByteArray())!!.toString(Charsets.UTF_8))
            assertEquals("""{"ver":"patch2_b"}""", NativeVfsLib.packOverlayRead(bh, oh2, "b.json".toByteArray())!!.toString(Charsets.UTF_8))
            assertEquals("""{"ver":"base"}""", NativeVfsLib.packOverlayRead(bh, oh2, "tasks.json".toByteArray())!!.toString(Charsets.UTF_8))
            assertNull(NativeVfsLib.packOverlayRead(0L, oh2, ".gitignore".toByteArray()))
            val names = NativePackCodec.decodeDirEntries(NativeVfsLib.packOverlayList(bh, oh2, ByteArray(0))!!).map { it.name }
            assertTrue(names.containsAll(listOf("temp_added.json", "tasks.json")))
        } finally {
            NativeVfsLib.packClose(oh2)
        }

        // 第三轮全量更新：同样累计合并，保留旧 overlay 中本次未覆盖的文件
        val fullZip = File(tempFolder.root, "full3.zip")
        createZip(
            fullZip,
            mapOf(
                "MaaResource-main/resource/.gitignore" to "/*".toByteArray(),
                "MaaResource-main/resource/version.json" to """{"last_updated":"2026-06-04 00:00:00.000"}""".toByteArray(),
                "MaaResource-main/resource/b.json" to """{"ver":"full3_b"}""".toByteArray(),
            ),
        )
        repacker.repackFromZip(
            zipFile = fullZip,
            outPackFile = overlayPackFile,
            baseMeta = baseMeta,
            prevOverlayPackFile = overlayPackFile,
        )

        val oh3 = NativeVfsLib.packOpenFile(overlayPackFile.absolutePath.toByteArray(Charsets.UTF_8))
        try {
            assertEquals("2026-06-04 00:00:00.000", NativeVfsLib.packVersion(oh3)!!.toString(Charsets.UTF_8))
            assertEquals("""{"from":"p1"}""", NativeVfsLib.packOverlayRead(bh, oh3, "patch1_only.json".toByteArray())!!.toString(Charsets.UTF_8))
            assertEquals("""{"ver":"patch1_a"}""", NativeVfsLib.packOverlayRead(bh, oh3, "a.json".toByteArray())!!.toString(Charsets.UTF_8))
            assertEquals("""{"version":"2.0"}""", NativeVfsLib.packOverlayRead(bh, oh3, "config.json".toByteArray())!!.toString(Charsets.UTF_8))
            assertNull(NativeVfsLib.packOverlayRead(0L, oh3, ".gitignore".toByteArray()))
            assertEquals("""{"ver":"full3_b"}""", NativeVfsLib.packOverlayRead(bh, oh3, "b.json".toByteArray())!!.toString(Charsets.UTF_8))
            assertEquals("""{"ver":"base"}""", NativeVfsLib.packOverlayRead(bh, oh3, "tasks.json".toByteArray())!!.toString(Charsets.UTF_8))
        } finally {
            NativeVfsLib.packClose(oh3)
            NativeVfsLib.packClose(bh)
        }
    }

    @Test
    fun stageFromZip_skipsDecompressionForUnchangedCentralDirEntries_andCommitSwapsAtomically() = runBlocking {
        val rawUnchanged = ByteArray(2048) { (it * 13 + 7).toByte() }
        val markerPrefix = "CORRUPT_IF_READ_MARKER_0123456789ABCDEF".toByteArray()
        System.arraycopy(markerPrefix, 0, rawUnchanged, 0, markerPrefix.size)
        val basePack = buildPack(
            File(tempFolder.root, "stage_base.pak"),
            mapOf(
                "unchanged.bin" to rawUnchanged,
                "tasks.json" to """{"ver":"1"}""".toByteArray(),
            ),
        )
        val baseMeta = snapshotPackMeta(basePack)

        val zipFile = File(tempFolder.root, "corrupt_unchanged.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            val stored = ZipEntry("resource/unchanged.bin").apply {
                method = ZipEntry.STORED
                size = rawUnchanged.size.toLong()
                compressedSize = rawUnchanged.size.toLong()
                crc = CRC32().apply { update(rawUnchanged) }.value
            }
            zos.putNextEntry(stored)
            zos.write(rawUnchanged)
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("resource/tasks.json"))
            zos.write("""{"ver":"2"}""".toByteArray())
            zos.closeEntry()
        }

        // 破坏 zip 中 unchanged.bin 数据区字节，验证仅凭中央目录快速跳过，不会触发读取解压
        val zipBytes = zipFile.readBytes()
        val pos = (0..(zipBytes.size - markerPrefix.size)).first { i ->
            markerPrefix.indices.all { j -> zipBytes[i + j] == markerPrefix[j] }
        }
        for (k in 0 until 16) zipBytes[pos + k] = (zipBytes[pos + k].toInt() xor 0xFF).toByte()
        zipFile.writeBytes(zipBytes)

        val outPack = File(tempFolder.root, "committed_maa_overlay.pak")
        val repacker = ResourcePackRepacker()
        val staged = repacker.stageFromZip(
            zipFile = zipFile,
            outPackFile = outPack,
            baseMeta = baseMeta,
        ).getOrThrow()
        assertFalse("stageFromZip 不应提前替换正式目标包", outPack.exists())
        assertTrue(staged.stagedFile.isFile)
        assertEquals(1, staged.result.skippedUnchanged)
        assertEquals(1, staged.result.writtenEntries)

        repacker.commitStagedPack(staged.stagedFile, outPack, staged.result)
        assertTrue(outPack.isFile)
        assertFalse(staged.stagedFile.exists())

        val oh = NativeVfsLib.packOpenFile(outPack.absolutePath.toByteArray(Charsets.UTF_8))
        assertNotEquals(0L, oh)
        try {
            assertEquals("""{"ver":"2"}""", NativeVfsLib.packOverlayRead(0L, oh, "tasks.json".toByteArray())!!.toString(Charsets.UTF_8))
            assertNull(NativeVfsLib.packOverlayRead(0L, oh, "tasks/tasks.json".toByteArray()))
            assertNull(NativeVfsLib.packOverlayRead(0L, oh, "unchanged.bin".toByteArray()))
        } finally {
            NativeVfsLib.packClose(oh)
        }
    }

    @Test
    fun maaFileSystem_bundledBase_overlayReload_staleAndCorruptFallback_syncIgnored_andConcurrentStress() = runBlocking {
        val ctx = TempDirContext(targetContext, tempFolder.newFolder("mfs_ctx"))
        val pathConfig = MaaPathConfig(ctx)
        val repacker = ResourcePackRepacker()

        MaaFileSystem(ctx, pathConfig).use { fs ->
            assertTrue("内置 assets/maa_base.pak 应就绪", fs.isReady())
            val bundledVersion = fs.version()
            assertNotNull(bundledVersion)
            assertTrue(bundledVersion!!.isNotBlank())
            val baseMeta = fs.baseFileMeta()
            assertTrue("基线元数据应包含内置资源文件", baseMeta.isNotEmpty())
            assertNotNull(fs.readUtf8("version.json"))
            assertEquals(
                fs.readUtf8("global/YoStarEN/resource/recruitment.json"),
                fs.readUtf8("/maa_vfs/base/resource/global/YoStarEN/resource/recruitment.json"),
            )
            assertNotNull(fs.readUtf8("/maa_vfs/base/resource/global/YoStarEN/resource/recruitment.json"))
            assertTrue(fs.list("").any { it.name == "version.json" && !it.isDir })

            // 1. sync/ 只作为 LoadResource 的一层交给 MaaCore，App 侧读资源不受它影响
            val syncTaskFile = File(pathConfig.syncResourceDir, "tasks/tasks.json").apply {
                parentFile!!.mkdirs()
                writeText("""{"FromSync":true}""")
            }
            assertNotEquals("""{"FromSync":true}""", fs.readUtf8("tasks/tasks.json"))
            syncTaskFile.delete()

            // 2. 过期叠加包（版本号早于内置基线）在 reloadOverlay 时自动删除并回落基线
            val staleZip = File(tempFolder.root, "stale.zip")
            createZip(
                staleZip,
                mapOf(
                    "resource/version.json" to """{"last_updated":"2000-01-01 00:00:00.000"}""".toByteArray(),
                    "resource/stale_only.json" to """{"stale":1}""".toByteArray(),
                ),
            )
            repacker.repackFromZip(staleZip, pathConfig.overlayPackFile, baseMeta = baseMeta)
            assertTrue(pathConfig.overlayPackFile.isFile)
            fs.reloadOverlay()
            assertFalse("过期 maa_overlay.pak 应自动删除", pathConfig.overlayPackFile.exists())
            assertNull(fs.overlayPackPath())
            assertEquals(bundledVersion, fs.version())
            assertNull(fs.readBytes("stale_only.json"))

            // 3. 损坏叠加包自动删除并安全回落
            pathConfig.overlayPackFile.parentFile!!.mkdirs()
            pathConfig.overlayPackFile.writeBytes(ByteArray(128) { 0x5A })
            fs.reloadOverlay()
            assertFalse("损坏 maa_overlay.pak 应自动删除", pathConfig.overlayPackFile.exists())
            assertEquals(bundledVersion, fs.version())

            // 4. 新版叠加包生效，支持 16 协程并发读 + reloadOverlay 无锁切换，最后 clearOverlay 复位
            val newerZip = File(tempFolder.root, "newer.zip")
            createZip(
                newerZip,
                mapOf(
                    "resource/version.json" to """{"last_updated":"2099-01-01 00:00:00.000"}""".toByteArray(),
                    "resource/overlay_probe.json" to """{"probe":"ok"}""".toByteArray(),
                ),
            )
            val revBefore = fs.revision.value
            repacker.repackFromZip(newerZip, pathConfig.overlayPackFile, baseMeta = baseMeta)
            fs.reloadOverlay()
            assertEquals(revBefore + 1, fs.revision.value)
            assertEquals("2099-01-01 00:00:00.000", fs.version())
            assertEquals(pathConfig.overlayPackFile.absolutePath, fs.overlayPackPath())
            assertEquals("""{"probe":"ok"}""", fs.readUtf8("overlay_probe.json"))

            val jobs = (1..16).map { worker ->
                async(Dispatchers.Default) {
                    repeat(40) { iter ->
                        if (worker == 1 && iter == 20) {
                            fs.reloadOverlay()
                        }
                        assertEquals("""{"probe":"ok"}""", fs.readUtf8("overlay_probe.json"))
                        assertNotNull(fs.readUtf8("version.json"))
                        assertTrue(fs.list("").any { it.name == "overlay_probe.json" && !it.isDir })
                        assertNull(fs.readBytes("non_existent_$iter"))
                    }
                }
            }
            jobs.awaitAll()

            fs.clearOverlay()
            assertFalse(pathConfig.overlayPackFile.exists())
            assertNull(fs.overlayPackPath())
            assertEquals(bundledVersion, fs.version())
            assertNull(fs.readBytes("overlay_probe.json"))
        }
    }
}
