package com.aliothmoon.maameow.utils.device

/**
 * ColorOS「权限监控」（新版称「禁用系统优化」）：开启时系统会拦截 shell 身份的权限授予与 AppOps 修改
 * 先读 persist.sys.permission.enable（true=开启受限，false=已禁止监控）；
 * 读不到（空串，如 SELinux 拒读或新版改名）时再由调用方走 Shizuku 能力探测兜底
 */
internal object ColorOsPermissionMonitor {

    const val PROP_PERMISSION_ENABLE = "persist.sys.permission.enable"
    const val PROP_OPLUSROM_DISPLAY = "ro.build.version.oplusrom.display"

    private val HIDDEN_SINCE = intArrayOf(16, 0, 7)

    // 允许 V/v 前缀 + 1~3 位分段版本，结尾须为末尾或非字母数字点分隔符，防日期/构建号误判
    private val VERSION_PATTERN =
        Regex("""^([Vv])?(\d{1,3})(?:\.(\d{1,3})(?:\.(\d{1,3})(?:\.\d+)*)?)?(?:$|[^A-Za-z0-9.])""")
    private val COLOROS_PREFIX = Regex("""^ColorOS\s+""", RegexOption.IGNORE_CASE)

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
        val shouldRemind: Boolean = false,
    )

    fun detect(
        rom: Rom = RomDetector.current,
        prop: (String) -> String = SystemProps::get,
        shizukuGrantDenied: () -> Boolean = { false },
    ): DetectionResult {
        if (!rom.isColorOs) return DetectionResult(false, Source.NON_COLOROS, "")
        val raw = prop(PROP_PERMISSION_ENABLE).trim()
        val (restricted, source) = when {
            raw.equals("true", ignoreCase = true) -> true to Source.PROP
            raw.equals("false", ignoreCase = true) -> false to Source.PROP
            raw.isEmpty() -> if (shizukuGrantDenied()) {
                true to Source.SHIZUKU_GRANT_DENIED
            } else {
                false to Source.PROP_EMPTY
            }

            else -> false to Source.PROP_UNKNOWN
        }
        return DetectionResult(
            isRestricted = restricted,
            source = source,
            rawProp = raw,
            shouldRemind = restricted && isToggleHidden(rom, prop),
        )
    }

    fun isRestricted(
        shizukuGrantDenied: () -> Boolean = { false },
    ): Boolean = detect(shizukuGrantDenied = shizukuGrantDenied).isRestricted

    // oplusrom 仅报大版本（如 V16.0.0），16.0.7 等 OTA 小版本在 oplusrom.display
    fun isToggleHidden(
        rom: Rom = RomDetector.current,
        prop: (String) -> String = SystemProps::get,
    ): Boolean {
        if (!rom.isColorOs) return false
        val version = parseVersion(prop(PROP_OPLUSROM_DISPLAY))
            ?: parseVersion(rom.version)
            ?: return false
        for (index in HIDDEN_SINCE.indices) {
            if (version[index] != HIDDEN_SINCE[index]) return version[index] > HIDDEN_SINCE[index]
        }
        return true
    }

    private fun parseVersion(raw: String): IntArray? {
        val text = raw.trim().replaceFirst(COLOROS_PREFIX, "")
        val match = VERSION_PATTERN.find(text) ?: return null
        val hasPrefix = match.groupValues[1].isNotEmpty()
        val minorText = match.groupValues[3]
        if (!hasPrefix && minorText.isEmpty()) return null
        val major = match.groupValues[2].toIntOrNull() ?: return null
        val minor = if (minorText.isEmpty()) 0 else minorText.toIntOrNull() ?: return null
        val patchText = match.groupValues[4]
        val patch = if (patchText.isEmpty()) 0 else patchText.toIntOrNull() ?: return null
        return intArrayOf(major, minor, patch)
    }
}
