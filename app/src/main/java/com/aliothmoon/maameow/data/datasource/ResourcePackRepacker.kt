package com.aliothmoon.maameow.data.datasource

import com.aliothmoon.maameow.data.resource.NativePackCodec
import com.aliothmoon.maameow.data.resource.NativePackFileMeta
import com.aliothmoon.maameow.data.resource.PackBuildPayload
import com.aliothmoon.maameow.data.resource.PackFormat
import com.aliothmoon.maameow.data.resource.PackIndexSerializer
import com.aliothmoon.maameow.data.resource.PackStreamWriter
import com.aliothmoon.maameow.data.resource.PackWrittenEntry
import com.aliothmoon.maameow.utils.JsonUtils
import com.aliothmoon.maameow.vfs.NativeVfsLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
 * - 复用 pack-format 的 PackIndexSerializer.buildPackToFile 统一骨架
 * - 利用 Zip 中央目录 size/crc 免解压快速跳过未变更条目
 * - 增量补丁继承旧 maa_overlay.pak 条目时免解压直拷原始压缩字节块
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
        val whiteoutCount: Int,
        val version: String,
    )

    data class StagedPack(
        val stagedFile: File,
        val result: RepackResult,
    )

    companion object {
        private const val RESOURCE_ZIP_TOP_DIR = "MaaResource-main/"
        private const val RESOURCE_ZIP_SUBDIR = "resource/"
        private const val CHANGES_JSON = "changes.json"
        private const val DEFLATE_LEVEL = 6
        private const val COPY_SCRATCH_BYTES = 64 * 1024

        private val GLOBAL_ROOT_TASKS_RE = Regex("""^global/([^/]+)/resource/tasks\.json$""")

        /** 若资源更新包提供根级 tasks.json 而未提供 tasks/tasks.json，返回需派生的镜像路径 */
        internal fun derivedTasksRelPath(relPath: String): String? {
            if (relPath == "tasks.json") return "tasks/tasks.json"
            val m = GLOBAL_ROOT_TASKS_RE.matchEntire(relPath) ?: return null
            return "global/${m.groupValues[1]}/resource/tasks/tasks.json"
        }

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
        incremental: Boolean = false,
        onProgress: ((RepackProgress) -> Unit)? = null,
    ): Result<StagedPack> = withContext(Dispatchers.IO) {
        runCatching {
            outPackFile.parentFile?.mkdirs()
            val tmpFile = File(outPackFile.parentFile, "${outPackFile.name}.tmp.${System.nanoTime()}")
            try {
                var skippedUnchanged = 0
                var carryFailed = false
                val stats = ZipFile(zipFile).use { zip ->
                    val changesDeleted = parseChangesJson(zip)
                    val isIncremental = incremental || changesDeleted != null
                    val deletedInPatch = changesDeleted.orEmpty()
                    val candidates = collectSortedCandidates(zip)
                    val total = candidates.size.coerceAtLeast(1)

                    PackIndexSerializer.buildPackToFile(tmpFile, isDelta = true) { writer ->
                        var versionStr = ""
                        val seenInZip = HashSet<String>()
                        val written = LinkedHashMap<String, PackWrittenEntry>()
                        val candidatePaths = candidates.mapTo(HashSet(candidates.size * 2)) { it.first }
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
                            val derivedRel = derivedTasksRelPath(rel)?.takeIf { it !in candidatePaths }
                            seenInZip.add(rel)
                            if (derivedRel != null) seenInZip.add(derivedRel)

                            val zeSize = ze.size
                            val zeCrc = ze.crc
                            if (!isVersionFile && zeSize >= 0L && zeCrc >= 0L) {
                                val crcVal = zeCrc.toInt()
                                val primarySame = matchesBase(rel, zeSize, crcVal)
                                val derivedSame = derivedRel == null || matchesBase(derivedRel, zeSize, crcVal)
                                if (primarySame && derivedSame) {
                                    skippedUnchanged += if (derivedRel != null) 2 else 1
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
                            if (derivedRel != null) {
                                writeIfChanged(derivedRel, raw, crcVal, isVersionFile = false)
                            }

                            if (onProgress != null && (idx % 32 == 0 || idx == candidates.lastIndex)) {
                                val pct = (((idx + 1) * 90L) / total).toInt().coerceIn(0, 90)
                                onProgress(RepackProgress(pct, idx + 1, total))
                            }
                        }

                        val patchWhiteouts = LinkedHashSet<String>()
                        for (delPath in deletedInPatch) {
                            if (delPath !in seenInZip) {
                                patchWhiteouts.add(delPath)
                            }
                        }

                        if (isIncremental && prevOverlayPackFile != null && prevOverlayPackFile.isFile) {
                            val carried = carryForwardPreviousOverlayPack(
                                prevOverlayPackFile = prevOverlayPackFile,
                                seenInZip = seenInZip,
                                deletedInPatch = deletedInPatch,
                                baseMeta = baseMeta,
                                written = written,
                                writer = writer,
                                currentVersion = versionStr,
                            )
                            if (carried == null) {
                                carryFailed = true
                            } else {
                                versionStr = carried.first
                                patchWhiteouts.addAll(carried.second)
                            }
                        }

                        PackBuildPayload(
                            entries = written.values,
                            whiteouts = patchWhiteouts.toList(),
                            version = versionStr,
                        )
                    }
                }

                if (carryFailed) {
                    runCatching { tmpFile.delete() }
                    return@withContext Result.failure(IOException("Previous maa_overlay.pak unreadable, incremental update aborted"))
                }

                onProgress?.invoke(RepackProgress(100, 1, 1))
                StagedPack(
                    stagedFile = tmpFile,
                    result = RepackResult(
                        writtenEntries = stats.meta.fileCount,
                        skippedUnchanged = skippedUnchanged,
                        whiteoutCount = stats.meta.whiteoutCount,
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
                "Repacked resource pack: written=%d skipped=%d whiteouts=%d size=%.2fMB ver=%s",
                result.writtenEntries,
                result.skippedUnchanged,
                result.whiteoutCount,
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

    /** 解析 MirrorChyan 增量包根目录 changes.json：存在即代表增量包，返回其 deleted 资源路径集合 */
    private fun parseChangesJson(zip: ZipFile): Set<String>? {
        val ze = zip.getEntry(CHANGES_JSON) ?: zip.getEntry("$RESOURCE_ZIP_TOP_DIR$CHANGES_JSON") ?: return null
        return runCatching {
            val text = zip.getInputStream(ze).use { it.readBytes().toString(Charsets.UTF_8) }
            val deletedArr = JsonUtils.common.parseToJsonElement(text).jsonObject["deleted"]?.jsonArray
            val out = HashSet<String>()
            deletedArr?.forEach { elem ->
                val rawPath = elem.jsonPrimitive.contentOrNull ?: return@forEach
                resourceEntryToRelPath(rawPath)?.let(out::add)
            }
            out
        }.onFailure {
            Timber.w(it, "Failed to parse changes.json in resource update zip")
        }.getOrElse { emptySet() }
    }

    /**
     * 增量补丁时继承旧 maa_overlay.pak 条目：借 C++ 读索引，直接流式拷贝已有压缩块
     * 任一读失败返回 null，由调用方让整次重打包失败，避免新包静默丢掉旧补丁内容
     */
    private fun carryForwardPreviousOverlayPack(
        prevOverlayPackFile: File,
        seenInZip: Set<String>,
        deletedInPatch: Set<String>,
        baseMeta: Map<String, Pair<Long, Int>>,
        written: MutableMap<String, PackWrittenEntry>,
        writer: PackStreamWriter,
        currentVersion: String,
    ): Pair<String, List<String>>? {
        if (!NativeVfsLib.isLoaded()) {
            Timber.e("libmaavfs not loaded, cannot carry forward previous maa_overlay.pak")
            return null
        }
        val handle = NativeVfsLib.packOpenFile(
            prevOverlayPackFile.absolutePath.toByteArray(Charsets.UTF_8),
        )
        if (handle == 0L) {
            Timber.e("Cannot open previous maa_overlay.pak for incremental repack")
            return null
        }
        try {
            val entries = NativeVfsLib.packExportMeta(handle)?.let(NativePackCodec::decodeFileMeta)
            val whiteouts = NativeVfsLib.packWhiteouts(handle)?.let(NativePackCodec::decodeStrings)
            if (entries == null || whiteouts == null) {
                Timber.e("Cannot read index of previous maa_overlay.pak")
                return null
            }
            val copied = runCatching {
                val scratch = ByteArray(COPY_SCRATCH_BYTES)
                RandomAccessFile(prevOverlayPackFile, "r").use { raf ->
                    val ch = raf.channel
                    for (entry in entries) {
                        if (entry.relPath in seenInZip || entry.relPath in deletedInPatch) continue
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
            val resolvedVersion = currentVersion.ifEmpty {
                NativeVfsLib.packVersion(handle)?.toString(Charsets.UTF_8).orEmpty()
            }
            val carriedWhiteouts = whiteouts.filterNot { w ->
                w in seenInZip || seenInZip.any { it.startsWith("$w/") }
            }
            return resolvedVersion to carriedWhiteouts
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
