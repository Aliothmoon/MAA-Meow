package com.aliothmoon.maameow.data.resource

/**
 * 关卡分类
 */
enum class StageCategory {
    MAIN,           // 主线关卡
    RESOURCE_CE,    // CE 系列
    RESOURCE_LS,    // LS 系列
    RESOURCE_CA,    // CA 系列
    RESOURCE_AP,    // AP 系列（芯片材料）
    RESOURCE_SK,    // SK 系列
    CHIP_PR,        // PR 系列（芯片本）
    ANNIHILATION,   // 剿灭模式
    EVENT,          // 活动关卡
    OTHER;          // 其他

    companion object {
        val MAIN_REG = Regex("^\\d+-\\d+$")
        val EVENT_REG = Regex("^[A-Z]{2}-\\d+$")
        fun fromCode(code: String): StageCategory {
            return when {
                code.substringBefore('-') == "CE" -> RESOURCE_CE
                code.substringBefore('-') == "LS" -> RESOURCE_LS
                code.substringBefore('-') == "CA" -> RESOURCE_CA
                code.substringBefore('-') == "AP" -> RESOURCE_AP
                code.substringBefore('-') == "SK" -> RESOURCE_SK
                code.startsWith("PR-") -> CHIP_PR
                code == "Annihilation" || code.contains("@Annihilation") -> ANNIHILATION
                code.matches(MAIN_REG) -> MAIN  // 如 1-7, 10-17
                code.matches(EVENT_REG) -> EVENT  // 如 SN-10
                else -> OTHER
            }
        }
    }
}
