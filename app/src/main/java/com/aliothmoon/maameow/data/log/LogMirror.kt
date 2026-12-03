package com.aliothmoon.maameow.data.log

import com.aliothmoon.maameow.data.core.CoreMountPlanner
import com.aliothmoon.maameow.utils.JsonUtils
import com.aliothmoon.maameow.utils.log.RemoteLogRingSlots
import kotlinx.serialization.Serializable
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32

/**
 * 把 worker 写在 files/maa/out 的日志增量镜像到外置（用户可见、导出与取证读的位置）
 *
 * - asst 两槽：asst.ctl 的 gen 恰好加 1 时补完旧槽尾部、外置 asst.log 改名为 asst.bak.log，新槽从 0 写入，不重拷；
 *   gen 跳了 2 以上（App 冻结期间两槽都换过）按 current 全量重抄
 * - 已镜像字节数、槽头哈希记在 [stateFile]，App 重启后接着镜像；源被截断或换了内容就从 0 重抄
 * - crash.log 只追加
 */
internal class LogMirror(
    private val outDir: File,
    private val externalDebugDir: File,
    private val externalRootDir: File,
    private val stateFile: File = File(outDir, ".mirror.json"),
) {
    @Serializable
    data class State(
        val gen: Long = -1,
        val current: Int = 0,
        val asstBytes: Long = 0,
        val asstHead: String = "",
        val crashBytes: Long = 0,
        /** worker 与提权进程日志环各槽：已镜像字节数与槽头哈希 */
        val slots: Map<String, Slot> = emptyMap(),
    )

    @Serializable
    data class Slot(val bytes: Long = 0, val head: String = "")

    private val slots = listOf(File(outDir, CoreMountPlanner.ASST_SLOT0), File(outDir, CoreMountPlanner.ASST_SLOT1))
    private val asstLog get() = File(externalDebugDir, ASST_LOG)
    private val asstBak get() = File(externalDebugDir, ASST_BAK_LOG)

    fun run() {
        val prev = load()
        var next = mirrorAsst(prev)
        next = mirrorCrash(next)
        next = mirrorRing(next, CoreMountPlanner.coreLogSlots(outDir), File(externalDebugDir, CORE_LOG_DIR))
        next = mirrorRing(next, RemoteLogRingSlots.allSlotFiles(outDir), File(externalDebugDir, REMOTE_LOG_DIR))
        if (next != prev) save(next)
    }

    private fun mirrorAsst(prev: State): State {
        val (gen, current) = readCtl() ?: return prev
        var s = prev
        externalDebugDir.mkdirs()
        when {
            prev.gen < 0 -> {
                // 首次接管：外置原有 asst.log 是旧版直写的历史，内部 bak 槽为空时挪去 asst.bak.log 保留
                val bakSlot = slots[1 - current]
                if (bakSlot.length() > 0) {
                    copyWhole(bakSlot, asstBak)
                    asstLog.delete()
                } else if (asstLog.isFile && asstLog.length() > 0) {
                    replace(asstLog, asstBak)
                }
                s = State(gen = gen, current = current, crashBytes = prev.crashBytes)
            }

            gen == prev.gen + 1 -> {
                // 旧当前槽此时已是 bak，MaaCore 改名前已关文件，内容完整
                appendFrom(slots[prev.current], asstLog, prev.asstBytes)
                replace(asstLog, asstBak)
                s = prev.copy(gen = gen, current = current, asstBytes = 0, asstHead = "")
            }

            gen != prev.gen -> {
                copyWhole(slots[1 - current], asstBak)
                asstLog.delete()
                s = prev.copy(gen = gen, current = current, asstBytes = 0, asstHead = "")
            }
        }

        val src = slots[s.current]
        val size = src.length()
        val stale = size < s.asstBytes ||
            (s.asstBytes > 0 && headHash(src, s.asstBytes) != s.asstHead) ||
            (asstLog.isFile && asstLog.length() != s.asstBytes) ||
            (!asstLog.isFile && s.asstBytes > 0)
        val from = if (stale) {
            asstLog.delete()
            0L
        } else {
            s.asstBytes
        }
        val copied = appendFrom(src, asstLog, from)
        return s.copy(asstBytes = copied, asstHead = if (copied > 0) headHash(src, copied) else "")
    }

    private fun mirrorCrash(prev: State): State {
        val src = File(outDir, CoreMountPlanner.CRASH_LOG)
        val size = src.length()
        if (size == prev.crashBytes) return prev
        val from = if (size < prev.crashBytes) 0L else prev.crashBytes
        externalRootDir.mkdirs()
        return prev.copy(crashBytes = appendFrom(src, File(externalRootDir, CRASH_LOG), from))
    }

    /** 环形槽写满会被清空换下一个，内容变短或槽头变了就从 0 重抄 */
    private fun mirrorRing(prev: State, sources: List<File>, dir: File): State {
        val slots = prev.slots.toMutableMap()
        for (src in sources) {
            if (!src.isFile) continue
            val dst = File(dir, src.name)
            val old = slots[src.name] ?: Slot()
            val size = src.length()
            if (size == old.bytes && dst.isFile && dst.length() == old.bytes) continue
            val stale = size < old.bytes || (old.bytes > 0 && headHash(src, old.bytes) != old.head) ||
                dst.length() != old.bytes
            dir.mkdirs()
            val from = if (stale) {
                dst.delete()
                0L
            } else {
                old.bytes
            }
            val copied = appendFrom(src, dst, from)
            dst.setLastModified(src.lastModified())
            slots[src.name] = Slot(copied, if (copied > 0) headHash(src, copied) else "")
        }
        return prev.copy(slots = slots)
    }

    private fun readCtl(): Pair<Long, Int>? {
        val f = File(outDir, CoreMountPlanner.ASST_CTL)
        // worker 还没写过初始帧
        if (f.length() < CTL_SIZE) return 0L to 0
        val raw = ByteArray(CTL_SIZE)
        RandomAccessFile(f, "r").use { it.readFully(raw) }
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val magic = buf.getInt(0)
        val gen = buf.getInt(4).toLong() and 0xFFFFFFFFL
        val current = buf.getInt(8)
        val crc = buf.getInt(28).toLong() and 0xFFFFFFFFL
        val expected = CRC32().apply { update(raw, 0, 28) }.value
        // 撕裂的帧这一轮跳过，下一轮再读
        if (magic != CTL_MAGIC || crc != expected || current !in 0..1) return null
        return gen to current
    }

    /** 把 src 从 [from] 到当前末尾追加到 dst（要从头写的调用方先删 dst），返回已镜像的源字节数 */
    private fun appendFrom(src: File, dst: File, from: Long): Long {
        if (!src.isFile) return from
        val end = src.length()
        if (end <= from) {
            if (!dst.exists() && end == 0L) dst.createNewFile()
            return end.coerceAtLeast(from)
        }
        RandomAccessFile(src, "r").use { input ->
            FileOutputStream(dst, true).use { output ->
                input.seek(from)
                val buf = ByteArray(COPY_BUFFER)
                var left = end - from
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    left -= n
                }
                return end - left
            }
        }
    }

    private fun copyWhole(src: File, dst: File) {
        dst.delete()
        appendFrom(src, dst, 0)
    }

    private fun replace(from: File, to: File) {
        to.delete()
        if (!from.renameTo(to)) {
            copyWhole(from, to)
            from.delete()
        }
    }

    private fun headHash(file: File, bytes: Long): String {
        val n = minOf(HEAD_BYTES, bytes).toInt()
        if (n <= 0) return ""
        val raw = ByteArray(n)
        RandomAccessFile(file, "r").use { it.readFully(raw) }
        return MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) }
    }

    private fun load(): State =
        runCatching { JsonUtils.common.decodeFromString<State>(stateFile.readText()) }.getOrDefault(State())

    private fun save(state: State) {
        val tmp = File(stateFile.parentFile, "${stateFile.name}.tmp")
        tmp.writeText(JsonUtils.common.encodeToString(State.serializer(), state))
        tmp.renameTo(stateFile)
    }

    companion object {
        const val ASST_LOG = "asst.log"
        const val ASST_BAK_LOG = "asst.bak.log"
        const val CRASH_LOG = "crash.log"
        const val CORE_LOG_DIR = "logcat/core"
        const val REMOTE_LOG_DIR = "logcat/remote"
        private const val CTL_SIZE = 32
        private const val CTL_MAGIC = 0x4C544341 // 'ACTL'
        private const val HEAD_BYTES = 256L
        private const val COPY_BUFFER = 256 * 1024
    }
}
