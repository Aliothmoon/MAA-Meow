package com.aliothmoon.maameow.domain.service

/**
 * `/maa_vfs` 虚拟路径规范单一真源
 */
object MaaVfsPaths {
    const val ROOT = "/maa_vfs"
    const val BASE_ROOT = "$ROOT/base"
    const val BASE_RESOURCE_DIR = "$BASE_ROOT/resource"
    const val BASE_RESOURCE_PREFIX = "$BASE_RESOURCE_DIR/"

    fun baseResourcePath(relPath: String): String =
        "$BASE_RESOURCE_DIR/${relPath.trimStart('/')}"

    fun globalRoot(clientType: String): String =
        "$BASE_RESOURCE_DIR/global/$clientType"

    // ---- worker 挂载点（App 生成挂载表，worker 只按表执行）----
    const val GAME_PACKAGE_ROOT = "$ROOT/game_package"
    const val HOT_UPDATE_ROOT = "$ROOT/hot_update"
    const val OVERRIDES_ROOT = "$ROOT/overrides"
    const val USER_DIR = "$ROOT/userdir"
    const val ASST_LOG = "$USER_DIR/debug/asst.log"
    const val ASST_BAK_LOG = "$USER_DIR/debug/asst.bak.log"
    const val ASST_CTL = "$USER_DIR/debug/asst.ctl"
    const val CRASH_LOG = "$USER_DIR/crash.log"

    fun hotUpdateGlobalRoot(clientType: String): String =
        "$HOT_UPDATE_ROOT/resource/global/$clientType"

    /** 任务参数引用的文件：按内容哈希暂存，同名文件改了内容也不会改到已入队任务要读的那份 */
    fun stagedFile(bucket: String, hash: String, name: String): String =
        "$ROOT/$bucket/$hash/$name"

    /** /maa_vfs 下的资源路径换成 pak 内相对路径；不是资源路径返回 null */
    fun packRelPath(path: String): String? = when {
        path.startsWith(BASE_RESOURCE_PREFIX) -> path.removePrefix(BASE_RESOURCE_PREFIX)
        else -> null
    }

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
