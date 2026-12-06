package com.aliothmoon.maameow.data.resource

import com.aliothmoon.maameow.domain.service.MaaVfsPaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 内置作业资源扫描器（直接读 MaaFileSystem 索引，无需落盘解压）
 */
class CopilotResourceProvider(
    private val fileSystem: MaaFileSystem,
) {
    /**
     * 作业树节点
     * @param fullPath 叶子节点为只读 VFS 绝对路径；目录节点为 null
     * @param relativePath 相对 copilot 根目录的路径（用作展开态/列表 key）
     */
    data class Node(
        val name: String,
        val fullPath: String?,
        val relativePath: String,
        val isFolder: Boolean,
        val children: List<Node> = emptyList(),
    )

    suspend fun loadTree(): List<Node> = withContext(Dispatchers.IO) {
        buildLevel(COPILOT_DIR, "")
    }

    private fun buildLevel(vfsDir: String, relPrefix: String): List<Node> {
        val entries = fileSystem.list(vfsDir)
        if (entries.isEmpty()) return emptyList()

        val files = entries.asSequence()
            .filter { !it.isDir && it.name.endsWith(".json", ignoreCase = true) }
            .sortedBy { it.name }
            .map { child ->
                val rel = if (relPrefix.isEmpty()) child.name else "$relPrefix/${child.name}"
                Node(
                    name = child.name,
                    fullPath = MaaVfsPaths.baseResourcePath("$COPILOT_DIR/$rel"),
                    relativePath = rel,
                    isFolder = false,
                )
            }
            .toList()

        val folders = entries.asSequence()
            .filter { it.isDir }
            // `old` 目录排在最后，其余按名称升序
            .sortedWith(compareBy({ it.name.equals(OLD_DIR, ignoreCase = true) }, { it.name }))
            .mapNotNull { sub ->
                val rel = if (relPrefix.isEmpty()) sub.name else "$relPrefix/${sub.name}"
                val children = buildLevel("$vfsDir/${sub.name}", rel)
                if (children.isEmpty()) {
                    null
                } else {
                    Node(
                        name = sub.name,
                        fullPath = null,
                        relativePath = rel,
                        isFolder = true,
                        children = children,
                    )
                }
            }
            .toList()

        return files + folders
    }

    companion object {
        private const val COPILOT_DIR = "copilot"
        private const val OLD_DIR = "old"
    }
}
