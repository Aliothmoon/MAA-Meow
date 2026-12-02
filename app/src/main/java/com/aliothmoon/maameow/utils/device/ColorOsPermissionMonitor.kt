package com.aliothmoon.maameow.utils.device

/**
 * ColorOS「权限监控」（新版称「禁用系统优化」）：开启时系统会拦截 shell 身份的权限授予与 AppOps 修改
 * 先读 persist.sys.permission.enable（true=开启受限，false=已禁止监控）；
 * 读不到（空串，如 SELinux 拒读或新版改名）时再由调用方走 Shizuku 能力探测兜底
 */
internal object ColorOsPermissionMonitor {

    const val PROP_PERMISSION_ENABLE = "persist.sys.permission.enable"

    private val HIDDEN_SINCE = intArrayOf(16, 0, 7)

    // 版本号必须从字符串开头起（允许前缀 V/v），且至少有一段小数或带 V 前缀，
    // 免得构建号、日期之类的数字被当成版本号
    private val VERSION_PREFIX = Regex("""^([Vv])?(\d+)(?:\.(\d+))?(?:\.(\d+))?""")

    enum class Source {
        NON_COLOROS,
        PROP,
        SHIZUKU_GRANT_DENIED,
        PROP_EMPTY,
        PROP_UNKNOWN,
    }

    data class DetectionResult(
        val isRestricted: Boolean,
        val source: Source,
        val rawProp: String,
    )

    fun detect(
        rom: Rom = RomDetector.current,
        prop: (String) -> String = SystemProps::get,
        shizukuGrantDenied: () -> Boolean = { false },
    ): DetectionResult {
        if (!rom.isColorOs) return DetectionResult(false, Source.NON_COLOROS, "")
        val raw = prop(PROP_PERMISSION_ENABLE).trim()
        return when {
            raw.equals("true", ignoreCase = true) -> DetectionResult(true, Source.PROP, raw)
            raw.equals("false", ignoreCase = true) -> DetectionResult(false, Source.PROP, raw)
            raw.isEmpty() -> if (shizukuGrantDenied()) {
                DetectionResult(true, Source.SHIZUKU_GRANT_DENIED, raw)
            } else {
                DetectionResult(false, Source.PROP_EMPTY, raw)
            }

            else -> DetectionResult(false, Source.PROP_UNKNOWN, raw)
        }
    }

    fun isRestricted(
        shizukuGrantDenied: () -> Boolean = { false },
    ): Boolean = detect(shizukuGrantDenied = shizukuGrantDenied).isRestricted

    fun isToggleHidden(rom: Rom = RomDetector.current): Boolean {
        if (!rom.isColorOs) return false
        val match = VERSION_PREFIX.find(rom.version) ?: return false
        val hasPrefix = match.groupValues[1].isNotEmpty()
        if (!hasPrefix && !match.value.contains('.')) return false
        val parts = match.groupValues.drop(2).filter { it.isNotEmpty() }.mapNotNull { it.toIntOrNull() }
        if (parts.isEmpty()) return false
        for (index in HIDDEN_SINCE.indices) {
            val actual = parts.getOrElse(index) { 0 }
            if (actual != HIDDEN_SINCE[index]) return actual > HIDDEN_SINCE[index]
        }
        return true
    }
}
