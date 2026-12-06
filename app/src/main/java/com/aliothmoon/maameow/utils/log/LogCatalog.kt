package com.aliothmoon.maameow.utils.log

import android.os.ParcelFileDescriptor
import com.aliothmoon.maameow.constant.LogConfig
import com.aliothmoon.maameow.constant.MaaFiles
import java.io.File
import java.io.FileNotFoundException

/**
 * 日志文件名登记：镜像、导出、取证、崩溃补写、调试产物对账都按这里找文件
 * worker 与提权进程是 shell 域，写不了 App 内部文件，写的日志全在外置：
 * 日志环直接写 Maa/debug/logcat/<name>/，crash.log 在 Maa 根，asst 两槽在 Maa/.out 由 App 镜像成 asst.log
 */
object LogCatalog {

    // Maa/.out：asst 两槽，asst.ctl 记当前槽与代际
    const val ASST_SLOT0 = "asst.0.log"
    const val ASST_SLOT1 = "asst.1.log"
    const val ASST_CTL = "asst.ctl"

    /** MaaCore 崩溃日志，在 Maa 根 */
    const val CRASH_LOG = "crash.log"

    // 以下相对外置 Maa/debug
    const val ASST_LOG = "asst.log"
    const val ASST_BAK_LOG = "asst.bak.log"
    const val SESSION_DIR = "gui"
    const val SCHEDULE_DIR = "schedule"
    const val APP_ERROR_DIR = "error_logs"
    const val APP_ERROR_LOG = "$APP_ERROR_DIR/error.log"
    const val APP_CRASH_DIR = "crash_logs"
    const val LOGCAT_DIR = "logcat"
    const val EXPORT_DIR = "export"

    // 输出 fd 被拒时 worker 写在本地 userdir 的输出，相对 userdir，App 经 pullOutput 拉取
    const val LOCAL_ASST_LOG = "debug/$ASST_LOG"
    const val LOCAL_ASST_BAK_LOG = "debug/$ASST_BAK_LOG"
    val LOCAL_OUTPUTS = setOf(LOCAL_ASST_LOG, LOCAL_ASST_BAK_LOG, CRASH_LOG)

    val CORE = Ring("core", LogConfig.CORE_LOG_MAX_FILES, LogConfig.CORE_LOG_SEGMENT_BYTES)
    val REMOTE = Ring("remote", LogConfig.REMOTE_LOG_RING_SLOTS, LogConfig.REMOTE_LOG_SEGMENT_BYTES)

    /** worker 意外退出后从系统 logcat 补写 */
    val CORE_RECOVERED_LOG = "${CORE.dir}/core.log"

    /** 导出只留近几天 */
    val ROLLING_DIRS = listOf(SESSION_DIR, SCHEDULE_DIR, APP_ERROR_DIR, APP_CRASH_DIR, LOGCAT_DIR)

    /** App 自己写的目录，调试产物对账不碰 */
    val APP_OWNED_DIRS = setOf(
        SESSION_DIR, SCHEDULE_DIR, APP_ERROR_DIR, APP_CRASH_DIR, LOGCAT_DIR, EXPORT_DIR, MaaFiles.SCREENSHOTS,
    )

    /** 日志环：按槽轮写，槽号不代表新旧 */
    class Ring(val name: String, val slots: Int, val segmentBytes: Long) {

        /** 相对外置 Maa/debug */
        val dir = "$LOGCAT_DIR/$name"

        private val slotRegex = Regex("""^${Regex.escape(name)}\.\d+\.log$""")

        fun slotNames(): List<String> = (0 until slots).map { "$name.$it.log" }

        fun slotFiles(dir: File): List<File> = slotNames().map { File(dir, it) }

        fun isSlot(fileName: String) = slotRegex.matches(fileName)

        /** [rel] 相对外置 Maa/debug */
        fun contains(rel: String) = rel.substringBeforeLast('/', "") == dir && isSlot(rel.substringAfterLast('/'))

        /** 空/未建槽排最前，最新槽排最后作续写槽 */
        fun oldestToNewest(dir: File): List<File> = slotFiles(dir).sortedWith(
            compareBy<File> { if (it.isFile && it.length() > 0L) it.lastModified() else 0L }.thenBy { it.name },
        )

        fun newestSlot(dir: File): File = oldestToNewest(dir).last()

        /** 旧→新追加打开；严禁 O_TRUNC，重连不抹崩前日志 */
        fun openAppend(dir: File): ArrayList<ParcelFileDescriptor> =
            openAppend(dir) { file, mode -> ParcelFileDescriptor.open(file, mode) }

        internal fun <T : AutoCloseable> openAppend(
            dir: File,
            opener: (File, Int) -> T,
        ): ArrayList<T> {
            dir.mkdirs()
            val mode = ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_WRITE_ONLY or
                ParcelFileDescriptor.MODE_APPEND
            val opened = ArrayList<T>(slots)
            try {
                oldestToNewest(dir).forEach { opened.add(openWithDeleteRetry(it, mode, opener)) }
                return opened
            } catch (t: Throwable) {
                opened.forEach { runCatching { it.close() } }
                throw t
            }
        }

        private fun <T> openWithDeleteRetry(file: File, mode: Int, opener: (File, Int) -> T): T = try {
            opener(file, mode)
        } catch (e: FileNotFoundException) {
            if (!e.isAccessDenied() || !file.exists() || !file.delete()) throw e
            opener(file, mode)
        }
    }
}

/** 只有旧属主无权写才该删重建，临时错误不能抹掉崩前日志 */
internal fun FileNotFoundException.isAccessDenied() =
    message.orEmpty().let { "EACCES" in it || "EPERM" in it }
