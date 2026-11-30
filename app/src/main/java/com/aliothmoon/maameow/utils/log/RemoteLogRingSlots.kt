package com.aliothmoon.maameow.utils.log

import android.os.ParcelFileDescriptor
import com.aliothmoon.maameow.constant.LogConfig
import java.io.File

object RemoteLogRingSlots {

    private const val PREFIX = "remote"
    private const val EXT = "log"

    fun slotFile(remoteLogDir: File, index: Int): File =
        File(remoteLogDir, "$PREFIX.$index.$EXT")

    fun allSlotFiles(
        remoteLogDir: File,
        slotCount: Int = LogConfig.REMOTE_LOG_RING_SLOTS,
    ): List<File> = (0 until slotCount).map { slotFile(remoteLogDir, it) }

    /** 空/未建槽排最前，最新槽排最后作续写槽 */
    fun orderOldestToNewest(files: List<File>): List<File> =
        files.sortedWith(
            compareBy<File> { if (it.isFile && it.length() > 0L) it.lastModified() else 0L }
                .thenBy { it.name },
        )

    fun newestSlotFile(
        remoteLogDir: File,
        slotCount: Int = LogConfig.REMOTE_LOG_RING_SLOTS,
    ): File {
        val slots = allSlotFiles(remoteLogDir, slotCount)
        return orderOldestToNewest(slots).last()
    }

    /** 严禁 O_TRUNC，避免重连抹掉崩前日志 */
    fun openForHandshake(
        remoteLogDir: File,
        slotCount: Int = LogConfig.REMOTE_LOG_RING_SLOTS,
    ): ArrayList<ParcelFileDescriptor> {
        remoteLogDir.mkdirs()
        val ordered = orderOldestToNewest(allSlotFiles(remoteLogDir, slotCount))
        val mode = ParcelFileDescriptor.MODE_CREATE or
            ParcelFileDescriptor.MODE_WRITE_ONLY or
            ParcelFileDescriptor.MODE_APPEND
        val opened = ArrayList<ParcelFileDescriptor>(ordered.size)
        try {
            for (file in ordered) {
                opened.add(ParcelFileDescriptor.open(file, mode))
            }
            return opened
        } catch (t: Throwable) {
            opened.forEach { runCatching { it.close() } }
            throw t
        }
    }
}
