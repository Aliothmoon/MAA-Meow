package com.aliothmoon.maameow.data.log

import com.aliothmoon.maameow.remote.DebugEntry
import com.aliothmoon.maameow.utils.log.LogCatalog
import com.aliothmoon.maameow.utils.scanFiles
import java.io.File
import kotlin.math.abs

/**
 * worker 本地调试产物与外置 Maa/debug 的对账：缺失或变化的拉取，多出来的删除
 * 范围只限 worker 产生的子目录；App 自有目录与 debug 根下的文件一概不碰
 */
internal object DebugReconcile {

    /** 外置存储的修改时间可能只精确到秒 */
    private const val MTIME_TOLERANCE_MS = 2_000L

    class Plan(val pull: List<DebugEntry>, val delete: List<String>)

    fun plan(remote: List<DebugEntry>, localRoot: File): Plan {
        val managed = remote.mapNotNull { topDir(it.path) }.toSet() - LogCatalog.APP_OWNED_DIRS
        val wanted = remote.filter { topDir(it.path) in managed }.associateBy { it.path }
        // 外置走 FUSE：每个目录遍历一次拿全属性，不逐个文件 stat
        val local = managed.flatMap { dir -> scanFiles(File(localRoot, dir)).map { "$dir/${it.path}" to it } }.toMap()
        val pull = wanted.values.filter { entry ->
            val f = local[entry.path]
            f == null || f.size != entry.size || abs(f.mtime - entry.mtime) > MTIME_TOLERANCE_MS
        }
        val delete = local.keys.filter { it !in wanted && !it.endsWith(PART_SUFFIX) }
        return Plan(pull.sortedBy { it.path }, delete.sorted())
    }

    private fun topDir(path: String): String? = path.substringBefore('/', "").takeIf { it.isNotEmpty() }

    const val PART_SUFFIX = ".part"
}
