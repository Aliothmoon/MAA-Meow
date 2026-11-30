package com.aliothmoon.maameow.data.resource

import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.domain.service.MaaVfs
import com.aliothmoon.maameow.domain.service.MaaVfsPaths
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

/** 测试用纯磁盘 VFS 替身 */
internal val LocalDiskVfs: MaaVfs = object : MaaVfs {
    override fun canonicalize(path: String): String = path
    override fun readUtf8(path: String): String? =
        File(path).takeIf { it.isFile }?.readText()
}

/** 测试辅助：把临时目录包装为 [MaaFileSystem]（供 JVM 单测复用） */
internal fun dirBackedFileSystem(
    resourceDir: File,
    pathConfig: MaaPathConfig? = null,
): MaaFileSystem {
    val rev = MutableStateFlow(0)
    fun canonical(path: String): String = pathConfig?.normalizeResourcePath(path) ?: path
    fun read(path: String, includeSync: Boolean): ByteArray? {
        val norm = canonical(path)
        val rel = when {
            norm.startsWith(MaaVfsPaths.BASE_RESOURCE_PREFIX) ->
                norm.removePrefix(MaaVfsPaths.BASE_RESOURCE_PREFIX)
            norm.startsWith("/") || File(norm).isAbsolute -> {
                val f = File(norm)
                return if (f.isFile) f.readBytes() else null
            }
            else -> norm.replace('\\', '/').trim('/')
        }
        if (includeSync && pathConfig != null) {
            val syncFile = File(pathConfig.syncResourceDir, rel)
            if (syncFile.isFile) return syncFile.readBytes()
        }
        val f = File(resourceDir, rel)
        return if (f.isFile) f.readBytes() else null
    }

    return mockk<MaaFileSystem>(relaxed = true) {
        every { revision } returns rev
        every { isReady() } returns true
        every { overlayPackPath() } returns null
        every { canonicalize(any()) } answers { canonical(firstArg()) }
        every { isReadOnlyPath(any()) } answers { MaaVfsPaths.isVfsPath(canonical(firstArg())) }
        every { readBytes(any(), any()) } answers { read(firstArg(), secondArg()) }
        every { readUtf8(any()) } answers { read(firstArg(), includeSync = false)?.toString(Charsets.UTF_8) }
        every { readUtf8(any(), any()) } answers { read(firstArg(), secondArg())?.toString(Charsets.UTF_8) }
        every { list(any()) } answers {
            val rel = firstArg<String>().replace('\\', '/').trim('/')
            val dir = if (rel.isEmpty()) resourceDir else File(resourceDir, rel)
            dir.listFiles().orEmpty()
                .sortedWith { a, b -> PackFormat.compareUnsignedUtf8(a.name, b.name) }
                .map { MaaFileSystem.DirEntry(it.name, it.isDirectory) }
        }
    }
}
