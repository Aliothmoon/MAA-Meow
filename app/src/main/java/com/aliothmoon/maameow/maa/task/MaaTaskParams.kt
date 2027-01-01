package com.aliothmoon.maameow.maa.task

import com.aliothmoon.maameow.utils.i18n.UiText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** AsstAppendTask 票根；[slot] 由 Analyze 注入，链外路径为 null。 */
data class MaaTaskParams(
    val type: MaaTaskType,
    val params: String,
    val slot: TaskSlot? = null,
    val logName: UiText? = null,
    val paramsAtAppend: (() -> String)? = null,
) {
    fun resolveForAppend(): MaaTaskParams =
        paramsAtAppend?.let { copy(params = it(), paramsAtAppend = null) } ?: this

    fun paramsForSessionLog(): String {
        if (type != MaaTaskType.RECRUIT) return params
        return runCatching {
            JsonObject(Json.parseToJsonElement(params).jsonObject - "recruit_box").toString()
        }.getOrDefault("{}")
    }
}
