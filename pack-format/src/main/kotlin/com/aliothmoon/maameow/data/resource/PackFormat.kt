package com.aliothmoon.maameow.data.resource

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * MAAPAK v1 二进制常量、表项偏移与共享比较规则（build-logic 与 App 共用单一真源，与 native pack_format.h 对齐）
 */
object PackFormat {
    val MAGIC = byteArrayOf(
        'M'.code.toByte(), 'A'.code.toByte(), 'A'.code.toByte(),
        'P'.code.toByte(), 'A'.code.toByte(), 'K'.code.toByte(),
        1, 0,
    )
    const val HEADER_SIZE = 96
    const val FILE_ENTRY_SIZE = 48
    const val DIR_ENTRY_SIZE = 24
    const val CHILD_ENTRY_SIZE = 12
    const val WHITEOUT_ENTRY_SIZE = 8

    // Header 96B 字段偏移
    const val HDR_OFF_FLAGS = 8
    const val HDR_OFF_FILE_COUNT = 12
    const val HDR_OFF_DIR_COUNT = 16
    const val HDR_OFF_CHILD_COUNT = 20
    const val HDR_OFF_WHITEOUT_COUNT = 24
    const val HDR_OFF_POOL_SIZE = 28
    const val HDR_OFF_INDEX_OFFSET = 32
    const val HDR_OFF_INDEX_SIZE = 40
    const val HDR_OFF_VERSION = 48
    const val HDR_VERSION_BYTES = 32

    // FileEntry 48B 字段偏移
    const val FILE_OFF_PATH_OFF = 0
    const val FILE_OFF_PATH_LEN = 4
    const val FILE_OFF_NAME_OFF = 8
    const val FILE_OFF_NAME_LEN = 12
    const val FILE_OFF_DATA_OFFSET = 16
    const val FILE_OFF_RAW_SIZE = 24
    const val FILE_OFF_COMP_SIZE = 32
    const val FILE_OFF_CRC32 = 36
    const val FILE_OFF_CODEC = 40
    const val FILE_OFF_FLAGS = 44

    // DirEntry 24B 字段偏移
    const val DIR_OFF_PATH_OFF = 0
    const val DIR_OFF_PATH_LEN = 4
    const val DIR_OFF_NAME_OFF = 8
    const val DIR_OFF_NAME_LEN = 12
    const val DIR_OFF_FIRST_CHILD = 16
    const val DIR_OFF_CHILD_COUNT = 20

    // ChildEntry 12B 字段偏移
    const val CHILD_OFF_NAME_OFF = 0
    const val CHILD_OFF_NAME_LEN = 4
    const val CHILD_OFF_PACKED_REF = 8

    const val FLAG_DELTA = 1 shl 0
    const val FLAG_HAS_WHITEOUTS = 1 shl 1

    const val CODEC_STORED = 0

    // raw deflate；1 曾是 zstd，含它的旧包在索引校验时直接拒收
    const val CODEC_DEFLATE = 2

    const val ENTRY_FLAG_PAGE_ALIGNED = 1 shl 0
    const val CHILD_DIR_BIT = 1 shl 31
    const val CHILD_IDX_MASK = 0x7FFF_FFFF

    const val ALIGN_PAGE = 16_384
    const val ALIGN_STORED = 64
    const val ALIGN_COMPRESSED = 8

    const val BASE_PACK_FILE_NAME = "maa_base.pak"
    const val OVERLAY_PACK_FILE_NAME = "maa_overlay.pak"
    const val APK_ENTRY_NAME = "assets/$BASE_PACK_FILE_NAME"
    const val VERSION_FILE = "version.json"

    private val LAST_UPDATED_RE = Regex("\"last_updated\"\\s*:\\s*\"([^\"]*)\"")

    val STORED_EXTENSIONS = setOf("onnx", "bin", "png")
    val PAGE_ALIGNED_EXTENSIONS = setOf("onnx")

    fun readLastUpdated(versionJson: String): String? =
        LAST_UPDATED_RE.find(versionJson)?.groupValues?.get(1)

    fun readLastUpdated(versionFile: File): String? =
        runCatching { readLastUpdated(versionFile.readText()) }.getOrNull()

    fun alignUp8(v: Int): Int = (v + 7) and 7.inv()

    fun alignUp(v: Long, align: Int): Long {
        val mask = (align - 1).toLong()
        return (v + mask) and mask.inv()
    }

    /** 数据区排布桶：0 = 16KB 页对齐 STORED，1 = 64B 对齐 STORED，2 = 8B 对齐压缩条目 */
    fun entryLayoutBucket(relPath: String): Int {
        val ext = relPath.substringAfterLast('.', "").lowercase()
        return when (ext) {
            in PAGE_ALIGNED_EXTENSIONS -> 0
            in STORED_EXTENSIONS -> 1
            else -> 2
        }
    }

    /** 条目写入对齐粒度 */
    fun alignmentFor(codec: Int, flags: Int): Int = when {
        (flags and ENTRY_FLAG_PAGE_ALIGNED) != 0 -> ALIGN_PAGE
        codec == CODEC_DEFLATE -> ALIGN_COMPRESSED
        else -> ALIGN_STORED
    }

    fun deflateRaw(raw: ByteArray, level: Int): ByteArray {
        val deflater = Deflater(level, true)
        try {
            deflater.setInput(raw)
            deflater.finish()
            val out = ByteArrayOutputStream(maxOf(64, raw.size / 4))
            val buf = ByteArray(64 * 1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    fun compareUnsignedUtf8(a: ByteArray, b: ByteArray): Int {
        val min = minOf(a.size, b.size)
        for (i in 0 until min) {
            val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (d != 0) return d
        }
        return a.size - b.size
    }

    /**
     * 零堆分配的无符号 UTF-8 字典序比较：
     * - 常规 ASCII / 拉丁 / 中日韩字符 (< 0xD800) 直接比较 UTF-16 码元
     * - 遇到 0xD800..0xFFFF 区间（代理对 vs 高位 BMP）按 Unicode 标量码点比较，与 UTF-8 字节序完全等价
     */
    fun compareUnsignedUtf8(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        val na = a.length
        val nb = b.length
        while (ia < na && ib < nb) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca == cb && !ca.isSurrogate()) {
                ia++
                ib++
                continue
            }
            if (ca.code < 0xD800 && cb.code < 0xD800) {
                return ca.code - cb.code
            }
            val cpA = decodeValidScalar(a, ia)
            val cpB = decodeValidScalar(b, ib)
            if (cpA < 0 || cpB < 0) {
                // 非法孤立代理码元罕见慢路径：回退到运行时 UTF-8 编码器以保证与字符串池 100% 一致
                return compareUnsignedUtf8(
                    a.toByteArray(Charsets.UTF_8),
                    b.toByteArray(Charsets.UTF_8),
                )
            }
            if (cpA != cpB) {
                return cpA - cpB
            }
            ia += if (cpA >= 0x10000) 2 else 1
            ib += if (cpB >= 0x10000) 2 else 1
        }
        return (na - ia) - (nb - ib)
    }

    private fun decodeValidScalar(s: String, index: Int): Int {
        val c = s[index]
        if (!c.isSurrogate()) return c.code
        if (c.isHighSurrogate() && index + 1 < s.length && s[index + 1].isLowSurrogate()) {
            return Character.toCodePoint(c, s[index + 1])
        }
        return -1
    }

    val UNSIGNED_UTF8_COMPARATOR: Comparator<String> = Comparator { a, b ->
        compareUnsignedUtf8(a, b)
    }
}

/** 索引区五段布局偏移与尺寸计算（读写端共享） */
class PackTableLayout(
    stringPoolSize: Int,
    fileCount: Int,
    dirCount: Int,
    childCount: Int,
    whiteoutCount: Int,
) {
    val poolPadded: Int = PackFormat.alignUp8(stringPoolSize)
    val fileTableSize: Int = fileCount * PackFormat.FILE_ENTRY_SIZE
    val dirTableSize: Int = dirCount * PackFormat.DIR_ENTRY_SIZE
    val childTablePadded: Int = PackFormat.alignUp8(childCount * PackFormat.CHILD_ENTRY_SIZE)
    val whiteoutTableSize: Int = whiteoutCount * PackFormat.WHITEOUT_ENTRY_SIZE

    val fileTableOffset: Int = poolPadded
    val dirTableOffset: Int = fileTableOffset + fileTableSize
    val childTableOffset: Int = dirTableOffset + dirTableSize
    val whiteoutTableOffset: Int = childTableOffset + childTablePadded

    val expectedIndexSize: Long = poolPadded.toLong() +
        fileTableSize.toLong() +
        dirTableSize.toLong() +
        childTablePadded.toLong() +
        whiteoutTableSize.toLong()
}

data class PackWrittenEntry(
    val relPath: String,
    val name: String,
    val dataOffset: Long,
    val rawSize: Long,
    val compSize: Int,
    val crc32: Int,
    val codec: Int,
    val flags: Int,
)

data class PackIndexMeta(
    val fileCount: Int,
    val dirCount: Int,
    val childCount: Int,
    val whiteoutCount: Int,
    val poolSize: Int,
    val indexOffset: Long,
    val indexSize: Long,
)

data class PackDirectoryBuildStats(
    val meta: PackIndexMeta,
    val version: String,
    val storedBytes: Long,
    val compressedRawBytes: Long,
    val compressedBytes: Long,
)

data class PackBuildPayload(
    val entries: Collection<PackWrittenEntry>,
    val whiteouts: List<String> = emptyList(),
    val version: String = "",
)

class PackStreamWriter(private val out: OutputStream) {
    private val zeroChunk = ByteArray(PackFormat.ALIGN_PAGE)

    var cursor: Long = 0L
        private set

    var storedBytes: Long = 0L
        private set

    var compressedRawBytes: Long = 0L
        private set

    var compressedBytes: Long = 0L
        private set

    fun write(bytes: ByteArray, off: Int = 0, len: Int = bytes.size - off) {
        if (len <= 0) return
        out.write(bytes, off, len)
        cursor += len
    }

    fun writeZeros(count: Int) {
        var rem = count
        while (rem > 0) {
            val step = minOf(rem, zeroChunk.size)
            out.write(zeroChunk, 0, step)
            rem -= step
        }
        cursor += count
    }

    fun padTo(alignment: Int) {
        val aligned = PackFormat.alignUp(cursor, alignment)
        val pad = (aligned - cursor).toInt()
        if (pad > 0) writeZeros(pad)
    }

    fun writePayload(
        relPath: String,
        raw: ByteArray,
        crcVal: Int,
        level: Int,
    ): PackWrittenEntry {
        val name = relPath.substringAfterLast('/')
        if (raw.isEmpty()) {
            return PackWrittenEntry(relPath, name, 0L, 0L, 0, crcVal, PackFormat.CODEC_STORED, 0)
        }
        val ext = relPath.substringAfterLast('.', "").lowercase()
        val pageAligned = ext in PackFormat.PAGE_ALIGNED_EXTENSIONS
        val forceStored = ext in PackFormat.STORED_EXTENSIONS
        if (forceStored) {
            val flags = if (pageAligned) PackFormat.ENTRY_FLAG_PAGE_ALIGNED else 0
            padTo(PackFormat.alignmentFor(PackFormat.CODEC_STORED, flags))
            val off = cursor
            write(raw)
            storedBytes += raw.size
            return PackWrittenEntry(
                relPath = relPath,
                name = name,
                dataOffset = off,
                rawSize = raw.size.toLong(),
                compSize = raw.size,
                crc32 = crcVal,
                codec = PackFormat.CODEC_STORED,
                flags = flags,
            )
        }
        val comp = PackFormat.deflateRaw(raw, level)
        return if (comp.size < raw.size) {
            padTo(PackFormat.ALIGN_COMPRESSED)
            val off = cursor
            write(comp)
            compressedRawBytes += raw.size
            compressedBytes += comp.size
            PackWrittenEntry(
                relPath = relPath,
                name = name,
                dataOffset = off,
                rawSize = raw.size.toLong(),
                compSize = comp.size,
                crc32 = crcVal,
                codec = PackFormat.CODEC_DEFLATE,
                flags = 0,
            )
        } else {
            padTo(PackFormat.ALIGN_STORED)
            val off = cursor
            write(raw)
            storedBytes += raw.size
            PackWrittenEntry(
                relPath = relPath,
                name = name,
                dataOffset = off,
                rawSize = raw.size.toLong(),
                compSize = raw.size,
                crc32 = crcVal,
                codec = PackFormat.CODEC_STORED,
                flags = 0,
            )
        }
    }

    /** 免解压、免重压直拷已有压缩数据块 */
    fun writeRawEntry(
        relPath: String,
        rawSize: Long,
        compSize: Int,
        crc32: Int,
        codec: Int,
        flags: Int,
        copyChunk: (PackStreamWriter) -> Unit,
    ): PackWrittenEntry {
        val name = relPath.substringAfterLast('/')
        if (rawSize == 0L || compSize == 0) {
            return PackWrittenEntry(relPath, name, 0L, 0L, 0, crc32, PackFormat.CODEC_STORED, 0)
        }
        padTo(PackFormat.alignmentFor(codec, flags))
        val off = cursor
        copyChunk(this)
        check(cursor - off == compSize.toLong()) {
            "Raw entry copy size mismatch for $relPath: expected=$compSize actual=${cursor - off}"
        }
        if (codec == PackFormat.CODEC_DEFLATE) {
            compressedRawBytes += rawSize
            compressedBytes += compSize
        } else {
            storedBytes += compSize
        }
        return PackWrittenEntry(
            relPath = relPath,
            name = name,
            dataOffset = off,
            rawSize = rawSize,
            compSize = compSize,
            crc32 = crc32,
            codec = codec,
            flags = flags,
        )
    }

    fun flush() = out.flush()
}

/**
 * MAAPAK v1 索引区与 96B Header 统一序列化器（build-logic 整包构建与 App 差分重打包共用）
 */
object PackIndexSerializer {

    private data class ChildRef(
        val name: String,
        val isDir: Boolean,
        val targetIdx: Int,
    )

    private fun addAncestorDirs(relPath: String, out: MutableSet<String>) {
        var slash = relPath.lastIndexOf('/')
        while (slash > 0) {
            val d = relPath.substring(0, slash)
            if (!out.add(d)) break
            slash = d.lastIndexOf('/')
        }
    }

    fun writeIndex(
        entries: Collection<PackWrittenEntry>,
        whiteouts: List<String>,
        writer: PackStreamWriter,
    ): PackIndexMeta {
        val sortedFiles = entries.sortedWith { a, b ->
            PackFormat.compareUnsignedUtf8(a.relPath, b.relPath)
        }
        val sortedWhiteouts = if (whiteouts.size <= 1) {
            whiteouts
        } else {
            whiteouts.sortedWith(PackFormat.UNSIGNED_UTF8_COMPARATOR)
        }

        val dirSet = HashSet<String>().apply { add("") }
        for ((relPath) in sortedFiles) {
            addAncestorDirs(relPath, dirSet)
        }
        val sortedDirs = dirSet.sortedWith(PackFormat.UNSIGNED_UTF8_COMPARATOR)
        val dirIndex = HashMap<String, Int>(sortedDirs.size * 2)
        sortedDirs.forEachIndexed { idx, d -> dirIndex[d] = idx }

        val dirChildren = Array(sortedDirs.size) { ArrayList<ChildRef>() }
        for (i in 1 until sortedDirs.size) {
            val d = sortedDirs[i]
            val parent = d.substringBeforeLast('/', "")
            val name = d.substringAfterLast('/')
            dirChildren[dirIndex.getValue(parent)].add(ChildRef(name, isDir = true, targetIdx = i))
        }
        sortedFiles.forEachIndexed { idx, f ->
            val parent = f.relPath.substringBeforeLast('/', "")
            dirChildren[dirIndex.getValue(parent)].add(ChildRef(f.name, isDir = false, targetIdx = idx))
        }
        dirChildren.forEach { list ->
            list.sortWith { a, b -> PackFormat.compareUnsignedUtf8(a.name, b.name) }
        }

        val stringPool = ByteArrayOutputStream(maxOf(1024, sortedFiles.size * 48))
        val pathOffs = HashMap<String, Pair<Int, Int>>(sortedFiles.size + sortedDirs.size + sortedWhiteouts.size)
        fun intern(s: String): Pair<Int, Int> {
            pathOffs[s]?.let { return it }
            val b = s.toByteArray(Charsets.UTF_8)
            val off = stringPool.size()
            stringPool.write(b)
            stringPool.write(0)
            val p = off to b.size
            pathOffs[s] = p
            return p
        }
        for ((relPath) in sortedFiles) intern(relPath)
        for (d in sortedDirs) intern(d)
        for (w in sortedWhiteouts) intern(w)

        val rawPool = stringPool.toByteArray()
        val totalChildren = dirChildren.sumOf { it.size }
        val layout = PackTableLayout(
            stringPoolSize = rawPool.size,
            fileCount = sortedFiles.size,
            dirCount = sortedDirs.size,
            childCount = totalChildren,
            whiteoutCount = sortedWhiteouts.size,
        )

        writer.padTo(PackFormat.ALIGN_STORED)
        val indexOffset = writer.cursor

        writer.write(rawPool)
        if (layout.poolPadded > rawPool.size) writer.writeZeros(layout.poolPadded - rawPool.size)

        val fileBuf = ByteBuffer.allocate(layout.fileTableSize).order(ByteOrder.LITTLE_ENDIAN)
        for (f in sortedFiles) {
            val (pOff, pLen) = pathOffs.getValue(f.relPath)
            val nLen = f.name.toByteArray(Charsets.UTF_8).size
            fileBuf.putInt(pOff)
            fileBuf.putInt(pLen)
            fileBuf.putInt(pOff + (pLen - nLen))
            fileBuf.putInt(nLen)
            fileBuf.putLong(f.dataOffset)
            fileBuf.putLong(f.rawSize)
            fileBuf.putInt(f.compSize)
            fileBuf.putInt(f.crc32)
            fileBuf.putInt(f.codec)
            fileBuf.putInt(f.flags)
        }
        writer.write(fileBuf.array())

        val dirBuf = ByteBuffer.allocate(layout.dirTableSize).order(ByteOrder.LITTLE_ENDIAN)
        val childBuf = ByteBuffer.allocate(layout.childTablePadded).order(ByteOrder.LITTLE_ENDIAN)
        var childCursor = 0
        sortedDirs.forEachIndexed { idx, d ->
            val (pOff, pLen) = pathOffs.getValue(d)
            val baseName = if (d.isEmpty()) "" else d.substringAfterLast('/')
            val nLen = baseName.toByteArray(Charsets.UTF_8).size
            val children = dirChildren[idx]
            dirBuf.putInt(pOff)
            dirBuf.putInt(pLen)
            dirBuf.putInt(pOff + (pLen - nLen))
            dirBuf.putInt(nLen)
            dirBuf.putInt(childCursor)
            dirBuf.putInt(children.size)

            for ((name, isDir, targetIdx) in children) {
                val tp = if (isDir) sortedDirs[targetIdx] else sortedFiles[targetIdx].relPath
                val (tOff, tLen) = pathOffs.getValue(tp)
                val cLen = name.toByteArray(Charsets.UTF_8).size
                val packed = (if (isDir) PackFormat.CHILD_DIR_BIT else 0) or
                    (targetIdx and PackFormat.CHILD_IDX_MASK)
                childBuf.putInt(tOff + (tLen - cLen))
                childBuf.putInt(cLen)
                childBuf.putInt(packed)
            }
            childCursor += children.size
        }
        writer.write(dirBuf.array())
        writer.write(childBuf.array())

        if (sortedWhiteouts.isNotEmpty()) {
            val wBuf = ByteBuffer.allocate(layout.whiteoutTableSize).order(ByteOrder.LITTLE_ENDIAN)
            for (w in sortedWhiteouts) {
                val (wOff, wLen) = pathOffs.getValue(w)
                wBuf.putInt(wOff)
                wBuf.putInt(wLen)
            }
            writer.write(wBuf.array())
        }

        return PackIndexMeta(
            fileCount = sortedFiles.size,
            dirCount = sortedDirs.size,
            childCount = totalChildren,
            whiteoutCount = sortedWhiteouts.size,
            poolSize = rawPool.size,
            indexOffset = indexOffset,
            indexSize = layout.expectedIndexSize,
        )
    }

    fun writeHeader(packFile: File, meta: PackIndexMeta, isDelta: Boolean, versionStr: String) {
        RandomAccessFile(packFile, "rw").use { raf ->
            val hdr = ByteBuffer.allocate(PackFormat.HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            hdr.put(PackFormat.MAGIC)
            var flags = if (isDelta) PackFormat.FLAG_DELTA else 0
            if (meta.whiteoutCount > 0) flags = flags or PackFormat.FLAG_HAS_WHITEOUTS
            hdr.putInt(flags)
            hdr.putInt(meta.fileCount)
            hdr.putInt(meta.dirCount)
            hdr.putInt(meta.childCount)
            hdr.putInt(meta.whiteoutCount)
            hdr.putInt(meta.poolSize)
            hdr.putLong(meta.indexOffset)
            hdr.putLong(meta.indexSize)
            val vb = versionStr.toByteArray(Charsets.UTF_8)
            val verFixed = ByteArray(PackFormat.HDR_VERSION_BYTES)
            System.arraycopy(vb, 0, verFixed, 0, minOf(vb.size, PackFormat.HDR_VERSION_BYTES - 1))
            hdr.put(verFixed)
            hdr.put(ByteArray(16))
            raf.seek(0)
            raf.write(hdr.array())
        }
    }

    /** 统一构建 .pak 文件骨架（预留头部 -> 写入数据区 -> 写索引 -> 回填 96B Header） */
    fun buildPackToFile(
        targetFile: File,
        isDelta: Boolean,
        populate: (PackStreamWriter) -> PackBuildPayload,
    ): PackDirectoryBuildStats {
        targetFile.parentFile?.mkdirs()
        var meta: PackIndexMeta
        var payload: PackBuildPayload
        var storedBytes = 0L
        var compressedRawBytes = 0L
        var compressedBytes = 0L

        BufferedOutputStream(FileOutputStream(targetFile), 256 * 1024).use { bos ->
            val writer = PackStreamWriter(bos)
            writer.writeZeros(PackFormat.HEADER_SIZE)
            payload = populate(writer)
            meta = writeIndex(payload.entries, payload.whiteouts, writer)
            writer.flush()
            storedBytes = writer.storedBytes
            compressedRawBytes = writer.compressedRawBytes
            compressedBytes = writer.compressedBytes
        }
        writeHeader(targetFile, meta, isDelta = isDelta, versionStr = payload.version)
        return PackDirectoryBuildStats(
            meta = meta,
            version = payload.version,
            storedBytes = storedBytes,
            compressedRawBytes = compressedRawBytes,
            compressedBytes = compressedBytes,
        )
    }

    /** 将磁盘目录打包为完整基线 pack（供 build-logic 与契约测试共用） */
    fun packDirectoryToFile(
        srcDir: File?,
        outPackFile: File,
        level: Int,
    ): PackDirectoryBuildStats {
        outPackFile.parentFile?.mkdirs()
        val rawFiles = if (srcDir != null && srcDir.isDirectory) {
            collectDirectoryFiles(srcDir)
        } else {
            emptyList()
        }
        val versionStr = if (srcDir != null && srcDir.isDirectory) {
            PackFormat.readLastUpdated(File(srcDir, PackFormat.VERSION_FILE)).orEmpty()
        } else {
            ""
        }

        val writeOrder = rawFiles.sortedWith(
            compareBy(
                { PackFormat.entryLayoutBucket(it.first) },
                { it.first },
            )
        )

        val tmpFile = File(outPackFile.parentFile, "${outPackFile.name}.tmp")
        val stats = try {
            buildPackToFile(tmpFile, isDelta = false) { writer ->
                val crc = CRC32()
                val built = ArrayList<PackWrittenEntry>(writeOrder.size)
                for ((rel, file) in writeOrder) {
                    val raw = file.readBytes()
                    crc.reset()
                    crc.update(raw)
                    built += writer.writePayload(rel, raw, crc.value.toInt(), level)
                }
                PackBuildPayload(entries = built, version = versionStr)
            }
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw t
        }
        java.nio.file.Files.move(
            tmpFile.toPath(),
            outPackFile.toPath(),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        )
        return stats
    }

    private fun collectDirectoryFiles(root: File): List<Pair<String, File>> {
        val out = ArrayList<Pair<String, File>>()
        root.walkTopDown().forEach { f ->
            if (f.isFile) {
                val rel = f.relativeTo(root).invariantSeparatorsPath
                if (rel.isNotEmpty()) out.add(rel to f)
            }
        }
        return out
    }
}
