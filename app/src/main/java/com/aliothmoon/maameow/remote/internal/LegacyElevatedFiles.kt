package com.aliothmoon.maameow.remote.internal

import android.os.Process
import android.system.Os
import java.io.File
import java.nio.file.Files

/**
 * 旧版 MaaCore 跑在提权进程里，往 App 外置目录写下的 asst.log、interface/ 等属主是 shell 或 root
 * 一次性删掉，之后这些文件只由 App UID 的 :maacore 重新创建
 */
internal object LegacyElevatedFiles {

    /** 自底向上删 [root] 之下属主为本进程或 root 的条目，目录只在已空时删；不跟随目录符号链接 */
    fun purge(root: File): Int {
        if (!root.isDirectory) return 0
        val owners = setOf(Process.myUid(), 0)
        var deleted = 0
        root.walkBottomUp()
            .onEnter { dir -> dir == root || !Files.isSymbolicLink(dir.toPath()) }
            .filter { it != root }
            .forEach { file ->
                val uid = runCatching { Os.lstat(file.path).st_uid }.getOrNull() ?: return@forEach
                if (uid in owners && file.delete()) deleted++
            }
        return deleted
    }
}
