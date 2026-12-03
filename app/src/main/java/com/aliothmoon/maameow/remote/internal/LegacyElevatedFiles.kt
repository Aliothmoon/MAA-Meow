package com.aliothmoon.maameow.remote.internal

import android.os.Process
import android.system.Os
import java.io.File
import java.nio.file.Files

/**
 * 旧版 MaaCore 跑在提权进程里，往 App 外置目录写下的 asst.log、debug/、cache/ 等属主是 shell 或 root
 * 删掉后由 App UID 重新创建；只看 MaaCore 自己写过的位置，用户经 adb / root 放进 copilot/ 等目录的文件不动
 */
internal object LegacyElevatedFiles {

    private val TARGETS = listOf("asst.log", "asst.bak.log", "crash.log", "debug", "cache")

    /** 自底向上删属主为本进程或 root 的条目，目录只在已空时删；不跟随目录符号链接 */
    fun purge(root: File): Int {
        if (!root.isDirectory) return 0
        val owners = setOf(Process.myUid(), 0)
        var deleted = 0
        TARGETS.map { File(root, it) }.forEach { target ->
            target.walkBottomUp()
                .onEnter { dir -> !Files.isSymbolicLink(dir.toPath()) }
                .forEach { file ->
                    val uid = runCatching { Os.lstat(file.path).st_uid }.getOrNull() ?: return@forEach
                    if (uid in owners && file.delete()) deleted++
                }
        }
        return deleted
    }
}
