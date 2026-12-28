package com.aliothmoon.maameow.data.resource

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import timber.log.Timber

/**
 * 关卡理智消耗查询，数据来自 MaaFileSystem（资源更新包 > maa_base.pak）
 */
class StageApCostHelper(
    private val fileSystem: MaaFileSystem,
) {
    private val lock = Any()
    private var apCosts: Map<String, Int>? = null
    private var loadedRevision: Int = -1

    /** 关卡单次进图理智消耗；关卡不在表里（手输活动关、复刻前缀等）返回 null */
    fun getApCost(stage: String): Int? {
        if (stage.isBlank()) return null
        synchronized(lock) {
            val rev = fileSystem.revision.value
            if (apCosts == null || rev != loadedRevision) {
                loadedRevision = rev
                apCosts = load()
            }
            // stages.json 不带难度后缀
            var code = stage
            for (suffix in DIFFICULTY_SUFFIXES) {
                if (code.endsWith(suffix, ignoreCase = true)) code = code.dropLast(suffix.length)
            }
            return apCosts?.get(code)
        }
    }

    private fun load(): Map<String, Int> {
        val content = fileSystem.readUtf8(STAGES_FILE)
        if (content == null) {
            Timber.w("stages.json 不存在")
            return emptyMap()
        }
        return runCatching {
            val result = HashMap<String, Int>()
            JSON.parseArray(content).forEach { item ->
                val obj = item as? JSONObject ?: return@forEach
                val code = obj.getString("code")
                val apCost = obj.getIntValue("apCost", 0)
                if (!code.isNullOrBlank() && apCost > 0) {
                    result[code] = apCost
                }
            }
            // 资源关前缀取同系列最低消耗：连最低一关都进不去才算理智不足
            StageOpenDays.RESOURCE_OPEN_DAYS.keys.forEach { prefix ->
                result.filterKeys { it.startsWith("$prefix-") }.values.minOrNull()?.let { result[prefix] = it }
            }
            Timber.i("已加载 %d 个关卡的理智消耗", result.size)
            result as Map<String, Int>
        }.getOrElse {
            Timber.e(it, "解析 stages.json 失败")
            emptyMap()
        }
    }

    private companion object {
        const val STAGES_FILE = "stages.json"
        val DIFFICULTY_SUFFIXES = listOf("-Hard", "-Normal")
    }
}
