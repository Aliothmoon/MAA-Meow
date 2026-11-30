package com.aliothmoon.maameow.telemetry

import java.io.File
import java.io.RandomAccessFile

/** App 与 :maacore 同 UID 共享 debug/，直接本地读取证据文件 */
internal class LocalEvidenceStore(
    private val debugDir: File,
) : EvidenceStore {

    // release 版 MaaCore 把 crash.log 写在 UserDir 根，即 debug/ 的上一级
    private fun resolve(file: EvidenceFile): File =
        if (file.path == MAACORE_CRASH_LOG) File(debugDir.parentFile, file.path) else File(debugDir, file.path)

    override fun length(file: EvidenceFile): Long? =
        resolve(file).takeIf { it.isFile && it.canRead() }?.length()

    override fun read(file: EvidenceFile, from: Long, length: Int): ByteArray =
        RandomAccessFile(resolve(file), "r").use { raf ->
            raf.seek(from)
            readUpTo(length, raf::read)
        }

    override fun list(dir: String): List<String>? {
        val directory = File(debugDir, dir)
        if (!directory.exists()) return emptyList()
        return directory.listFiles()?.filter { it.isFile }?.map { it.name }
    }

    companion object {
        const val MAACORE_CRASH_LOG = "crash.log"
    }
}

/** 文件可能在量完之后被截短，读到多少算多少 */
private inline fun readUpTo(length: Int, read: (ByteArray, Int, Int) -> Int): ByteArray {
    val buffer = ByteArray(length)
    var filled = 0
    while (filled < length) {
        val count = read(buffer, filled, length - filled)
        if (count < 0) break
        filled += count
    }
    return if (filled == length) buffer else buffer.copyOf(filled)
}
