package com.aliothmoon.maameow.data.resource

import android.content.Context
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.config.ResourceVersionHelper
import com.aliothmoon.maameow.domain.service.MaaVfs
import com.aliothmoon.maameow.domain.service.MaaVfsPaths
import com.aliothmoon.maameow.vfs.NativeVfsLib
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/**
 * App 主进程侧资源文件系统，底层复用 libmaavfs.so 的 PackArchive / PackOverlay 读引擎：
 *   sync/resource/（仅当 includeSync=true） > files/maa/ro/maa_overlay.pak (+ whiteout) > base.apk!assets/maa_base.pak
 *
 * 读路径持有带引用计数的不可变 [Snapshot]，无锁并发；
 * [reloadOverlay] 换包后由最后一个在途读者释放旧 native 句柄
 */
class MaaFileSystem(
    private val context: Context,
    private val pathConfig: MaaPathConfig,
) : MaaVfs, Closeable {

    data class DirEntry(
        val name: String,
        val isDir: Boolean,
    )

    private fun openBasePack(): Long {
        if (!NativeVfsLib.isLoaded()) return 0L
        return context.assets.openFd(PackFormat.BASE_PACK_FILE_NAME).use { afd ->
            NativeVfsLib.packOpenFd(
                afd.parcelFileDescriptor.fd,
                afd.startOffset,
                afd.length,
            )
        }
    }

    /** 单个 C++ PackArchive 句柄的引用计数包装（供多个快照共享 base，归零关闭） */
    private class PackHandle(val ptr: Long) {
        private val refs = AtomicInteger(1)

        fun retain() {
            refs.incrementAndGet()
        }

        fun release() {
            if (refs.decrementAndGet() == 0) {
                NativeVfsLib.packClose(ptr)
            }
        }
    }

    /** 不可变快照：整体原子切换，由单一引用计数保护在途无锁读者 */
    private class Snapshot(
        val base: PackHandle?,
        val overlay: PackHandle?,
        val overlayPath: String?,
        val version: String?,
    ) {
        private val refs = AtomicInteger(1)
        val baseHandle: Long get() = base?.ptr ?: 0L
        val overlayHandle: Long get() = overlay?.ptr ?: 0L

        fun tryAcquire(): Boolean {
            while (true) {
                val cur = refs.get()
                if (cur <= 0) return false
                if (refs.compareAndSet(cur, cur + 1)) return true
            }
        }

        fun release() {
            if (refs.decrementAndGet() == 0) {
                overlay?.release()
                base?.release()
            }
        }
    }

    private val writeLock = Any()

    @Volatile
    private var snapshot: Snapshot? = null

    @Volatile
    private var closed = false

    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    private fun currentSnapshot(): Snapshot? {
        if (closed) return null
        snapshot?.let { return it }
        return synchronized(writeLock) {
            if (closed) return null
            snapshot ?: openInitialSnapshotLocked().also { snapshot = it }
        }
    }

    private inline fun <T> withSnapshot(block: (Snapshot?) -> T): T {
        while (true) {
            val snap = currentSnapshot() ?: return block(null)
            if (!snap.tryAcquire()) continue
            return try {
                block(snap)
            } finally {
                snap.release()
            }
        }
    }

    private fun openInitialSnapshotLocked(): Snapshot {
        val bp = runCatching(::openBasePack).onFailure {
            Timber.e(it, "打开内置 maa_base.pak 失败")
        }.getOrDefault(0L)

        val op = openValidatedOverlayPackLocked(bp)
        return buildSnapshot(
            base = bp.takeIf { it != 0L }?.let(::PackHandle),
            overlay = op.takeIf { it != 0L }?.let(::PackHandle),
        )
    }

    private fun openValidatedOverlayPackLocked(baseHandle: Long): Long {
        if (!NativeVfsLib.isLoaded()) return 0L
        val overlayFile = pathConfig.overlayPackFile
        if (!overlayFile.isFile) return 0L

        val candidate = NativeVfsLib.packOpenFile(overlayFile.absolutePath.toByteArray(Charsets.UTF_8))
        if (candidate == 0L) {
            Timber.w("打开 maa_overlay.pak 失败，自动回落基线")
            runCatching { overlayFile.delete() }
            return 0L
        }

        val bundledVer = readPackVersion(baseHandle)
        val overlayVer = readPackVersion(candidate)
        if (bundledVer.isNotEmpty() && overlayVer.isNotEmpty() &&
            ResourceVersionHelper.compareVersions(bundledVer, overlayVer) >= 0
        ) {
            Timber.i(
                "内置资源(%s)不旧于资源更新包(%s)，清理旧 maa_overlay.pak",
                bundledVer,
                overlayVer
            )
            NativeVfsLib.packClose(candidate)
            runCatching { overlayFile.delete() }
            return 0L
        }

        return candidate
    }

    private fun buildSnapshot(base: PackHandle?, overlay: PackHandle?): Snapshot {
        val baseHandle = base?.ptr ?: 0L
        val overlayHandle = overlay?.ptr ?: 0L
        val overlayFile = pathConfig.overlayPackFile
        val overlayPath =
            if (overlayHandle != 0L && overlayFile.isFile) overlayFile.absolutePath else null
        val version = readPackVersion(overlayHandle).ifBlank { null }
            ?: readPackVersion(baseHandle).ifBlank { null }
            ?: readFromHandles(baseHandle, overlayHandle, PackFormat.VERSION_FILE, includeSync = false)
                ?.toString(Charsets.UTF_8)
                ?.let(PackFormat::readLastUpdated)
        return Snapshot(
            base = base,
            overlay = overlay,
            overlayPath = overlayPath,
            version = version,
        )
    }

    private fun readPackVersion(handle: Long): String {
        if (handle == 0L) return ""
        return NativeVfsLib.packVersion(handle)?.toString(Charsets.UTF_8).orEmpty()
    }

    fun isReady(): Boolean = currentSnapshot()?.base != null

    /** 当前有效资源版本戳（maa_overlay.pak 优先，否则内置 maa_base.pak） */
    fun version(): String? = currentSnapshot()?.version

    fun overlayPackPath(): String? {
        val snap = currentSnapshot() ?: return null
        return if (snap.overlay != null && pathConfig.overlayPackFile.isFile) snap.overlayPath else null
    }

    /** 资源更新包写入后重新加载并递增 revision */
    fun reloadOverlay() {
        synchronized(writeLock) {
            if (closed) return
            val prev = snapshot ?: openInitialSnapshotLocked()
            val nextOverlay = openValidatedOverlayPackLocked(prev.baseHandle)
                .takeIf { it != 0L }?.let(::PackHandle)
            prev.base?.retain()
            snapshot = buildSnapshot(prev.base, nextOverlay)
            prev.release()
        }
        _revision.update { it + 1 }
    }

    /** 先解绑释放当前资源更新包句柄再删除磁盘文件，回退至内置基线 */
    fun clearOverlay() {
        synchronized(writeLock) {
            if (closed) return
            val prev = snapshot ?: openInitialSnapshotLocked()
            prev.base?.retain()
            snapshot = buildSnapshot(prev.base, null)
            prev.release()
            runCatching { pathConfig.overlayPackFile.delete() }
        }
        _revision.update { it + 1 }
    }

    /** 快照基线文件元数据（relPath -> (rawSize, crc32)），供差分重打包使用 */
    fun baseFileMeta(): Map<String, Pair<Long, Int>> = withSnapshot { snap ->
        val bh = snap?.baseHandle ?: 0L
        if (bh == 0L) return@withSnapshot emptyMap()
        val raw = NativeVfsLib.packExportMeta(bh) ?: return@withSnapshot emptyMap()
        NativePackCodec.decodeBaseMetaMap(raw)
    }

    override fun canonicalize(path: String): String = pathConfig.normalizeResourcePath(path)

    /** 读取字节：自动路由相对资源路径、/maa_vfs/base/resource/...、旧版路径与普通磁盘路径 */
    fun readBytes(path: String, includeSync: Boolean = false): ByteArray? {
        val canonical = canonicalize(path)
        if (canonical.startsWith(MaaVfsPaths.BASE_RESOURCE_PREFIX)) {
            val rel = canonical.removePrefix(MaaVfsPaths.BASE_RESOURCE_PREFIX)
            return withSnapshot { snap -> readFromHandles(snap?.baseHandle ?: 0L, snap?.overlayHandle ?: 0L, rel, includeSync) }
        }
        if (canonical.startsWith("/") || File(canonical).isAbsolute) {
            val file = File(canonical)
            return if (file.isFile) runCatching { file.readBytes() }.getOrNull() else null
        }
        return withSnapshot { snap -> readFromHandles(snap?.baseHandle ?: 0L, snap?.overlayHandle ?: 0L, canonical, includeSync) }
    }

    override fun readUtf8(path: String): String? = readUtf8(path, includeSync = false)

    fun readUtf8(path: String, includeSync: Boolean): String? =
        readBytes(path, includeSync)?.toString(Charsets.UTF_8)

    /** 列出合并后的直接子项（由 C++ PackOverlay 归并并过滤 whiteout，按 UTF-8 字节序有序） */
    fun list(dir: String): List<DirEntry> = withSnapshot { snap ->
        val bh = snap?.baseHandle ?: 0L
        val oh = snap?.overlayHandle ?: 0L
        if (bh == 0L && oh == 0L) return@withSnapshot emptyList()
        val norm = normalizeRel(dir)
        val raw = NativeVfsLib.packOverlayList(bh, oh, norm.toByteArray(Charsets.UTF_8))
            ?: return@withSnapshot emptyList()
        NativePackCodec.decodeDirEntries(raw)
    }

    private fun readFromHandles(
        baseHandle: Long,
        overlayHandle: Long,
        relPath: String,
        includeSync: Boolean,
    ): ByteArray? {
        val norm = normalizeRel(relPath)
        if (includeSync) {
            val syncFile = File(pathConfig.syncResourceDir, norm)
            if (syncFile.isFile) {
                return runCatching { syncFile.readBytes() }.getOrNull()
            }
        }
        if (baseHandle == 0L && overlayHandle == 0L) return null
        return NativeVfsLib.packOverlayRead(baseHandle, overlayHandle, norm.toByteArray(Charsets.UTF_8))
    }

    private fun normalizeRel(path: String): String =
        path.replace('\\', '/').trim('/')

    override fun close() {
        synchronized(writeLock) {
            closed = true
            val prev = snapshot
            snapshot = null
            prev?.release()
        }
    }
}

internal data class NativePackFileMeta(
    val relPath: String,
    val dataOffset: Long,
    val rawSize: Long,
    val compSize: Int,
    val crc32: Int,
    val codec: Int,
    val flags: Int,
)

/** 解析 libmaavfs.so 返回的小端二进制缓冲区（标准 UTF-8，规避 JNI MUTF-8 限制） */
internal object NativePackCodec {

    fun decodeDirEntries(bytes: ByteArray): List<MaaFileSystem.DirEntry> {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val count = buf.int
        if (count <= 0) return emptyList()
        val out = ArrayList<MaaFileSystem.DirEntry>(count)
        repeat(count) {
            val isDir = buf.get().toInt() != 0
            val nameLen = buf.int
            val name = readUtf8(buf, nameLen)
            out.add(MaaFileSystem.DirEntry(name = name, isDir = isDir))
        }
        return out
    }

    fun decodeBaseMetaMap(bytes: ByteArray): Map<String, Pair<Long, Int>> {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val count = buf.int
        if (count <= 0) return emptyMap()
        val out = HashMap<String, Pair<Long, Int>>(count)
        repeat(count) {
            val pathLen = buf.int
            val path = readUtf8(buf, pathLen)
            buf.long // dataOffset
            val rawSize = buf.long
            buf.int // compSize
            val crc32 = buf.int
            buf.get() // codec
            buf.get() // flags
            out[path] = rawSize to crc32
        }
        return out
    }

    fun decodeFileMeta(bytes: ByteArray): List<NativePackFileMeta> {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val count = buf.int
        if (count <= 0) return emptyList()
        val out = ArrayList<NativePackFileMeta>(count)
        repeat(count) {
            val pathLen = buf.int
            val path = readUtf8(buf, pathLen)
            val dataOffset = buf.long
            val rawSize = buf.long
            val compSize = buf.int
            val crc32 = buf.int
            val codec = buf.get().toInt() and 0xFF
            val flags = buf.get().toInt() and 0xFF
            out.add(
                NativePackFileMeta(
                    relPath = path,
                    dataOffset = dataOffset,
                    rawSize = rawSize,
                    compSize = compSize,
                    crc32 = crc32,
                    codec = codec,
                    flags = flags,
                )
            )
        }
        return out
    }

    fun decodeStrings(bytes: ByteArray): List<String> {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val count = buf.int
        if (count <= 0) return emptyList()
        val out = ArrayList<String>(count)
        repeat(count) {
            val len = buf.int
            out.add(readUtf8(buf, len))
        }
        return out
    }

    private fun readUtf8(buf: ByteBuffer, len: Int): String {
        if (len <= 0) return ""
        val start = buf.position()
        buf.position(start + len)
        return String(buf.array(), start, len, Charsets.UTF_8)
    }
}
