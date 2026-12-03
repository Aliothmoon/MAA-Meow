package com.aliothmoon.maameow.data.log

import com.aliothmoon.maameow.utils.log.LogCatalog
import java.io.File

/**
 * 输出 fd 被拒收（SELinux）时 worker 把 asst.log、crash.log 写在本地，按偏移从提权进程增量拉到外置
 * 进度只在内存：本进程第一次拉时外置 asst.log 挪成 asst.bak.log 后从头拉，crash.log 只拉之后新增的
 *
 * [pull] 把源文件从 offset 起的内容追加到 dest（dest 为 null 只取长度），返回源文件长度，取不到为 null
 */
internal class LocalOutputMirror(
    private val externalDebugDir: File,
    private val externalRootDir: File,
    private val pull: (name: String, offset: Long, dest: File?) -> Long?,
) {
    private val pulled = HashMap<String, Long>()

    fun run() {
        syncAsst()
        syncCrash()
    }

    /** 轮转只看长度认不出（新文件可能不比旧进度短），以 asst.bak.log 长度变化为准 */
    private fun syncAsst() {
        val dst = File(externalDebugDir, LogCatalog.ASST_LOG)
        val bak = File(externalDebugDir, LogCatalog.ASST_BAK_LOG)
        val bakLen = pull(ASST_BAK, Long.MAX_VALUE, null) ?: return
        val from = pulled[ASST]
        if (from == null) {
            rotate(dst, bak)
        } else if (bakLen != pulled[ASST_BAK]) {
            // MaaCore 已把 asst.log 改名为 asst.bak.log：先补完旧文件的尾巴再从新文件开头拉
            pull(ASST_BAK, from, dst)
            rotate(dst, bak)
        } else {
            val len = pull(ASST, from, dst) ?: return
            pulled[ASST] = len
            if (len >= from) return
            rotate(dst, bak)
        }
        pulled[ASST_BAK] = bakLen
        pulled[ASST] = pull(ASST, 0, dst) ?: return
    }

    private fun syncCrash() {
        val dst = File(externalRootDir, LogCatalog.CRASH_LOG)
        val from = pulled[CRASH] ?: run {
            pulled[CRASH] = pull(CRASH, Long.MAX_VALUE, null) ?: return
            return
        }
        val len = pull(CRASH, from, dst) ?: return
        pulled[CRASH] = if (len >= from) len else pull(CRASH, 0, dst) ?: return
    }

    private fun rotate(dst: File, bak: File) {
        if (!dst.isFile) return
        bak.delete()
        if (!dst.renameTo(bak)) dst.delete()
    }

    companion object {
        const val ASST = "debug/asst.log"
        const val ASST_BAK = "debug/asst.bak.log"
        const val CRASH = "crash.log"
    }
}
