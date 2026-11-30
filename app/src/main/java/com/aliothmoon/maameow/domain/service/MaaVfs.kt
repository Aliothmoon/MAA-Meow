package com.aliothmoon.maameow.domain.service

/**
 * `/maa_vfs` 虚拟路径规范单一真源（与 libmaavfs.so vfs_mount.cpp 严格对齐）
 */
object MaaVfsPaths {
    const val ROOT = "/maa_vfs"
    const val BASE_ROOT = "$ROOT/base"
    const val BASE_RESOURCE_DIR = "$BASE_ROOT/resource"
    const val BASE_RESOURCE_PREFIX = "$BASE_RESOURCE_DIR/"
    const val WORK_ROOT = "$ROOT/work"

    fun baseResourcePath(relPath: String): String =
        "$BASE_RESOURCE_DIR/${relPath.trimStart('/')}"

    fun globalRoot(clientType: String): String =
        "$ROOT/global/$clientType"

    fun isVfsPath(path: String): Boolean =
        path == ROOT || path.startsWith("$ROOT/")
}

/**
 * App 侧统一 VFS 路径门面（Okio 风格）：屏蔽内置只读 .pak 虚拟路径、旧版路径归一化与磁盘读取差异
 */
interface MaaVfs {
    /** 规范化路径（将旧版 Maa/resource/ 透明映射为 /maa_vfs/base/resource/） */
    fun canonicalize(path: String): String

    /** 是否为只读虚拟路径（禁止原地删除或覆写） */
    fun isReadOnlyPath(path: String): Boolean = MaaVfsPaths.isVfsPath(canonicalize(path))

    /** 读取 UTF-8 文本（支持相对资源路径、/maa_vfs/...、旧版路径与普通磁盘路径） */
    fun readUtf8(path: String): String?
}
