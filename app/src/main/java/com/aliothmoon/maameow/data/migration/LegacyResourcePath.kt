package com.aliothmoon.maameow.data.migration

import com.aliothmoon.maameow.domain.service.MaaVfsPaths

/**
 * 解压式资源时代存下的内置作业 / 基建预设路径（外置 Maa/resource/...）改写成 /maa_vfs/base/resource/...
 * 只在配置载入与备份导入时改写一次，运行时不再映射；旧备份随时可能被导入，这条规则不随迁移到期删除
 */
object LegacyResourcePath {

    private val LEGACY = Regex("""^.*/Android/data/[^/]+/files/Maa/resource/(.+)$""")

    fun rewrite(path: String): String {
        if (path.isBlank() || MaaVfsPaths.isVfsPath(path)) return path
        val m = LEGACY.matchEntire(path.replace('\\', '/')) ?: return path
        return MaaVfsPaths.baseResourcePath(m.groupValues[1])
    }
}
