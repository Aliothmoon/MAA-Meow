package com.aliothmoon.maameow.data.resource

/**
 * 资源关代码，Core v6.24.0 起分两种写法
 * - 前缀 CE：自动打当天开放且可代理的最高一关
 * - 编号 CE-6：只打这一关，打不了就失败
 */
object ResourceStageCode {
    private val exactRegex = Regex("(CE|LS)-[1-6]|(CA|AP|SK)-[1-5]")

    /** 旧版列表项，当时 Core 会自动降级，等价于现在的前缀 */
    private val legacyListed = mapOf(
        "CE-6" to "CE",
        "LS-6" to "LS",
        "CA-5" to "CA",
        "AP-5" to "AP",
        "SK-5" to "SK",
    )

    /** CE-1 → CE，不是编号资源关返回 null */
    fun prefixOf(code: String): String? =
        if (exactRegex.matches(code)) code.substringBefore('-') else null

    fun fromLegacyListed(code: String): String = legacyListed[code] ?: code
}
