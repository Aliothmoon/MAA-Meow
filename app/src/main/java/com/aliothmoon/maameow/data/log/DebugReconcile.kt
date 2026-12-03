package com.aliothmoon.maameow.data.log

import com.aliothmoon.maameow.remote.DebugEntry
import java.io.File
import kotlin.math.abs

/**
 * worker 本地调试产物与外置 Maa/debug 的对账：缺失或变化的拉取，多出来的删除
 * 范围只限 worker 产生的子目录；App 自有目录与 debug 根下的文件一概不碰
 */
internal object DebugReconcile {

    val APP_OWNED = setOf("gui", "logcat", "screenshots", "export", "crash_logs", "error_logs", "remote")

    /** 外置存储的修改时间可能只精确到秒 */
    private const val MTIME_TOLERANCE_MS = 2_000L

    class Plan(val pull: List<DebugEntry>, val delete: List<String>)

    fun plan(remote: List<DebugEntry>, localRoot: File): Plan {
        val managed = remote.mapNotNull { topDir(it.path) }.toSet() - APP_OWNED
        val wanted = remote.filter { topDir(it.path) in managed }.associateBy { it.path }
        val pull = wanted.values.filter { entry ->
            val f = File(localRoot, entry.path)
            !f.isFile || f.length() != entry.size || abs(f.lastModified() - entry.mtime) > MTIME_TOLERANCE_MS
        }
        val delete = managed.flatMap { dir ->
            val root = File(localRoot, dir)
            root.walkTopDown().filter { it.isFile }
                .map { it.relativeTo(localRoot).invariantSeparatorsPath }
                .filter { it !in wanted && !it.endsWith(PART_SUFFIX) }
                .toList()
        }
        return Plan(pull.sortedBy { it.path }, delete.sorted())
    }

    private fun topDir(path: String): String? = path.substringBefore('/', "").takeIf { it.isNotEmpty() }

    const val PART_SUFFIX = ".part"
}
