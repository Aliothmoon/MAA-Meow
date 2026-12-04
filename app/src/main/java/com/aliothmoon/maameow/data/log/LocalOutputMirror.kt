package com.aliothmoon.maameow.data.log

import com.aliothmoon.maameow.utils.log.LogCatalog
import java.io.File

/**
 * 输出 fd 被拒收（SELinux）时 worker 把 asst.log、crash.log 写在本地，按偏移从提权进程增量拉到外置
 * 进度只在内存：本进程第一次拉时本地 asst.bak.log 整份拉成外置 bak（本地没有就把外置 asst.log 挪过去），asst.log 从头拉
 * 本地 crash.log 在每次起 worker 时被提权侧清掉，只含上一个死掉的 worker 的崩溃记录，从头拉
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

    /** 提权侧起 worker 前清掉了本地 crash.log */
    fun onWorkerRestarted() {
        pulled.remove(CRASH)
    }

    /** 轮转只看长度认不出（新文件可能不比旧进度短），以 asst.bak.log 长度变化为准 */
    private fun syncAsst() {
        val dst = File(externalDebugDir, LogCatalog.ASST_LOG)
        val bak = File(externalDebugDir, LogCatalog.ASST_BAK_LOG)
        val bakLen = pull(ASST_BAK, Long.MAX_VALUE, null) ?: return
        val from = pulled[ASST]
        if (from == null) {
            // 外置 asst.log 多半是上个 App 进程镜像的本地 asst.log 前缀，本地 bak 才是真正的上一份
            if (bakLen > 0) {
                val part = File(externalDebugDir, "${LogCatalog.ASST_BAK_LOG}.part")
                part.delete()
                if (pull(ASST_BAK, 0, part) == null) {
                    part.delete()
                    return
                }
                rotate(part, bak)
                dst.delete()
            } else {
                rotate(dst, bak)
            }
        } else if (bakLen != pulled[ASST_BAK]) {
            // MaaCore 已把 asst.log 改名为 asst.bak.log：先补完旧文件的尾巴再从新文件开头拉，补不上下一轮再来
            pull(ASST_BAK, from, dst) ?: return
            rotate(dst, bak)
        } else {
            val len = pull(ASST, from, dst) ?: return
            if (len >= from) {
                pulled[ASST] = len
                return
            }
            // 变短了：两次调用之间刚轮转的话 bak 长度已变，留给下一轮按轮转补完旧文件尾巴
            if (pull(ASST_BAK, Long.MAX_VALUE, null) != bakLen) return
            rotate(dst, bak)
        }
        pulled[ASST_BAK] = bakLen
        // 拉失败也得记成从头开始，否则下一轮按旧进度续到刚清空的文件上，或再轮转一次把 bak 盖掉
        pulled[ASST] = 0
        pulled[ASST] = pull(ASST, 0, dst) ?: return
    }

    private fun syncCrash() {
        val dst = File(externalRootDir, LogCatalog.CRASH_LOG)
        val from = pulled[CRASH] ?: 0L
        val len = pull(CRASH, from, dst) ?: return
        pulled[CRASH] = if (len >= from) len else pull(CRASH, 0, dst) ?: return
    }

    private fun rotate(dst: File, bak: File) {
        if (!dst.isFile) return
        bak.delete()
        if (!dst.renameTo(bak)) {
            runCatching { dst.copyTo(bak, overwrite = true) }
            dst.delete()
        }
    }

    private companion object {
        const val ASST = LogCatalog.LOCAL_ASST_LOG
        const val ASST_BAK = LogCatalog.LOCAL_ASST_BAK_LOG
        const val CRASH = LogCatalog.CRASH_LOG
    }
}
