package com.aliothmoon.maameow.data.datasource

import com.aliothmoon.maameow.data.resource.NativePackCodec
import com.aliothmoon.maameow.data.resource.NativePackFileMeta
import com.aliothmoon.maameow.data.resource.PackBuildPayload
import com.aliothmoon.maameow.data.resource.PackFormat
import com.aliothmoon.maameow.data.resource.PackIndexSerializer
import com.aliothmoon.maameow.data.resource.PackStreamWriter
import com.aliothmoon.maameow.data.resource.PackWrittenEntry
import com.aliothmoon.maameow.vfs.NativeVfsLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * 将 GitHub Releases / MirrorChyan 下载的资源更新 Zip 流式重打包为只含差异条目的 MAAPAK v1 (maa_overlay.pak)：
 * - 语义对齐 MaaWpfGui 的 DirectoryMerge：只覆盖合并、从不删除，忽略 changes.json 的 deleted、跳过 .gitignore
 *   MaaResource 只是主仓库 resource 的子集，删除不代表内置包里的同名文件该消失；
 *   MaaCore 按目录遍历加载 tasks / 模板，文件集合须与 WpfGui 一致
 * - 全量与增量都继承旧 maa_overlay.pak 条目，免解压直拷原始压缩字节块
 * - 利用 Zip 中央目录 size/crc 免解压快速跳过与内置包相同的条目
 */
class ResourcePackRepacker {

    data class RepackProgress(
        val progress: Int,
        val current: Int,
        val total: Int,
    )

    data class RepackResult(
        val writtenEntries: Int,
        val skippedUnchanged: Int,
        val version: String,
    )

    data class StagedPack(
        val stagedFile: File,
        val result: RepackResult,
    )

    companion object {
        private const val RESOURCE_ZIP_TOP_DIR = "MaaResource-main/"
        private const val RESOURCE_ZIP_SUBDIR = "resource/"
        private const val DEFLATE_LEVEL = 6
        private const val COPY_SCRATCH_BYTES = 64 * 1024
        private const val GITIGNORE = ".gitignore"

        internal fun resourceEntryToRelPath(entryName: String): String? {
            val clean = entryName.replace('\\', '/').trimStart('/')
            if (clean.isEmpty() || clean.contains("..")) return null
            val stripped = if (clean.startsWith(RESOURCE_ZIP_TOP_DIR)) {
                clean.substring(RESOURCE_ZIP_TOP_DIR.length)
            } else {
                clean
            }
            if (!stripped.startsWith(RESOURCE_ZIP_SUBDIR)) return null
            val rel = stripped.substring(RESOURCE_ZIP_SUBDIR.length).trim('/')
            return rel.ifEmpty { null }
        }
    }

    /** 清理被杀进程留下的暂存包，仅在启动时调用，避免误删进行中的暂存 */
    fun deleteStaleStaging(outPackFile: File) {
        val prefix = "${outPackFile.name}.tmp."
        outPackFile.parentFile?.listFiles { f -> f.name.startsWith(prefix) }?.forEach { f ->
            Timber.i("Delete stale staged pack: %s -> %s", f.name, f.delete())
        }
    }

    /** 在锁外将资源更新 Zip 差分打包为同目录临时 .pak */
    suspend fun stageFromZip(
        zipFile: File,
        outPackFile: File,
        baseMeta: Map<String, Pair<Long, Int>> = emptyMap(),
        prevOverlayPackFile: File? = null,
        onProgress: ((RepackProgress) -> Unit)? = null,
    ): Result<StagedPack> = withContext(Dispatchers.IO) {
        runCatching {
            outPackFile.parentFile?.mkdirs()
            val tmpFile = File(outPackFile.parentFile, "${outPackFile.name}.tmp.${System.nanoTime()}")
            try {
                var skippedUnchanged = 0
                var carryFailed = false
                val stats = ZipFile(zipFile).use { zip ->
                    val candidates = collectSortedCandidates(zip)
                    val total = candidates.size.coerceAtLeast(1)

                    PackIndexSerializer.buildPackToFile(tmpFile, isDelta = true) { writer ->
                        var versionStr = ""
                        val seenInZip = HashSet<String>()
                        val written = LinkedHashMap<String, PackWrittenEntry>()
                        val crc = CRC32()

                        fun matchesBase(targetRel: String, size: Long, crcVal: Int): Boolean {
                            val info = baseMeta[targetRel] ?: return false
                            return info.first == size && info.second == crcVal
                        }

                        fun writeIfChanged(targetRel: String, raw: ByteArray, crcVal: Int, isVersionFile: Boolean) {
                            if (!isVersionFile && matchesBase(targetRel, raw.size.toLong(), crcVal)) {
                                skippedUnchanged++
                            } else {
                                written[targetRel] = writer.writePayload(targetRel, raw, crcVal, DEFLATE_LEVEL)
                            }
                        }

                        candidates.forEachIndexed { idx, (rel, ze) ->
                            val isVersionFile = rel == PackFormat.VERSION_FILE
                            seenInZip.add(rel)

                            val zeSize = ze.size
                            val zeCrc = ze.crc
                            if (!isVersionFile && zeSize >= 0L && zeCrc >= 0L) {
                                val crcVal = zeCrc.toInt()
                                if (matchesBase(rel, zeSize, crcVal)) {
                                    skippedUnchanged++
                                    if (onProgress != null && (idx % 32 == 0 || idx == candidates.lastIndex)) {
                                        val pct = (((idx + 1) * 90L) / total).toInt().coerceIn(0, 90)
                                        onProgress(RepackProgress(pct, idx + 1, total))
                                    }
                                    return@forEachIndexed
                                }
                            }

                            val raw = zip.getInputStream(ze).use { it.readBytes() }
                            if (isVersionFile) {
                                versionStr = PackFormat.readLastUpdated(raw.toString(Charsets.UTF_8)).orEmpty()
                            }

                            val crcVal = if (zeSize == raw.size.toLong() && zeCrc >= 0L) {
                                zeCrc.toInt()
                            } else {
                                crc.reset()
                                crc.update(raw)
                                crc.value.toInt()
                            }

                            writeIfChanged(rel, raw, crcVal, isVersionFile)

                            if (onProgress != null && (idx % 32 == 0 || idx == candidates.lastIndex)) {
                                val pct = (((idx + 1) * 90L) / total).toInt().coerceIn(0, 90)
                                onProgress(RepackProgress(pct, idx + 1, total))
                            }
                        }

                        if (prevOverlayPackFile != null && prevOverlayPackFile.isFile) {
                            val carried = carryForwardPreviousOverlayPack(
                                prevOverlayPackFile = prevOverlayPackFile,
                                seenInZip = seenInZip,
                                baseMeta = baseMeta,
                                written = written,
                                writer = writer,
                                currentVersion = versionStr,
                            )
                            if (carried == null) carryFailed = true else versionStr = carried
                        }

                        PackBuildPayload(entries = written.values, version = versionStr)
                    }
                }

                if (carryFailed) {
                    runCatching { tmpFile.delete() }
                    return@withContext Result.failure(IOException("Previous maa_overlay.pak unreadable, resource update aborted"))
                }

                onProgress?.invoke(RepackProgress(100, 1, 1))
                StagedPack(
                    stagedFile = tmpFile,
                    result = RepackResult(
                        writtenEntries = stats.meta.fileCount,
                        skippedUnchanged = skippedUnchanged,
                        version = stats.version,
                    ),
                )
            } catch (t: Throwable) {
                runCatching { tmpFile.delete() }
                throw t
            }
        }
    }

    /** 将锁外构建好的临时差分包原子替换为正式文件 */
    fun commitStagedPack(stagedFile: File, outPackFile: File, result: RepackResult? = null) {
        outPackFile.parentFile?.mkdirs()
        Files.move(stagedFile.toPath(), outPackFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        if (result != null) {
            Timber.i(
                "Repacked resource pack: written=%d skipped=%d size=%.2fMB ver=%s",
                result.writtenEntries,
                result.skippedUnchanged,
                outPackFile.length() / 1048576.0,
                result.version,
            )
        }
    }

    private fun collectSortedCandidates(zip: ZipFile): List<Pair<String, ZipEntry>> {
        val candidates = ArrayList<Pair<String, ZipEntry>>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val ze = entries.nextElement()
            if (ze.isDirectory) continue
            val rel = resourceEntryToRelPath(ze.name) ?: continue
            if (rel.substringAfterLast('/') == GITIGNORE) continue
            candidates.add(rel to ze)
        }
        candidates.sortWith(
            compareBy<Pair<String, ZipEntry>>(
                { PackFormat.entryLayoutBucket(it.first) },
                { it.first },
            )
        )
        return candidates
    }

    /**
     * 继承旧 maa_overlay.pak 中本次 Zip 未覆盖的条目：借 C++ 读索引，直接流式拷贝已有压缩块
     * 旧包的删除标记不再继承；返回最终版本号，任一读失败返回 null，由调用方让整次重打包失败
     */
    private fun carryForwardPreviousOverlayPack(
        prevOverlayPackFile: File,
        seenInZip: Set<String>,
        baseMeta: Map<String, Pair<Long, Int>>,
        written: MutableMap<String, PackWrittenEntry>,
        writer: PackStreamWriter,
        currentVersion: String,
    ): String? {
        if (!NativeVfsLib.isLoaded()) {
            Timber.e("libmaavfs not loaded, cannot carry forward previous maa_overlay.pak")
            return null
        }
        val handle = NativeVfsLib.packOpenFile(
            prevOverlayPackFile.absolutePath.toByteArray(Charsets.UTF_8),
        )
        if (handle == 0L) {
            Timber.e("Cannot open previous maa_overlay.pak for repack")
            return null
        }
        try {
            val entries = NativeVfsLib.packExportMeta(handle)?.let(NativePackCodec::decodeFileMeta)
            if (entries == null) {
                Timber.e("Cannot read index of previous maa_overlay.pak")
                return null
            }
            val copied = runCatching {
                val scratch = ByteArray(COPY_SCRATCH_BYTES)
                RandomAccessFile(prevOverlayPackFile, "r").use { raf ->
                    val ch = raf.channel
                    for (entry in entries) {
                        if (entry.relPath in seenInZip) continue
                        val isVersion = entry.relPath == PackFormat.VERSION_FILE
                        val baseInfo = baseMeta[entry.relPath]
                        if (!isVersion && baseInfo != null &&
                            baseInfo.first == entry.rawSize &&
                            baseInfo.second == entry.crc32
                        ) {
                            continue
                        }
                        written[entry.relPath] = copyRawPayload(ch, entry, writer, scratch)
                    }
                }
            }
            if (copied.isFailure) {
                Timber.e(copied.exceptionOrNull(), "Copy entries from previous maa_overlay.pak failed")
                return null
            }
            return currentVersion.ifEmpty {
                NativeVfsLib.packVersion(handle)?.toString(Charsets.UTF_8).orEmpty()
            }
        } finally {
            NativeVfsLib.packClose(handle)
        }
    }

    private fun copyRawPayload(
        channel: FileChannel,
        entry: NativePackFileMeta,
        writer: PackStreamWriter,
        scratch: ByteArray,
    ): PackWrittenEntry {
        val payloadSize = if (entry.codec == PackFormat.CODEC_STORED) {
            entry.rawSize.toInt()
        } else {
            entry.compSize
        }
        return writer.writeRawEntry(
            relPath = entry.relPath,
            rawSize = entry.rawSize,
            compSize = payloadSize,
            crc32 = entry.crc32,
            codec = entry.codec,
            flags = entry.flags,
        ) { dst ->
            var pos = entry.dataOffset
            var remaining = payloadSize
            while (remaining > 0) {
                val toRead = minOf(remaining, scratch.size)
                val buf = ByteBuffer.wrap(scratch, 0, toRead)
                while (buf.hasRemaining()) {
                    val n = channel.read(buf, pos)
                    if (n < 0) throw EOFException("Unexpected EOF copying ${entry.relPath}")
                    pos += n
                }
                dst.write(scratch, 0, toRead)
                remaining -= toRead
            }
        }
    }
}
