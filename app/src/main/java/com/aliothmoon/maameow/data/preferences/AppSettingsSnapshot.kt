package com.aliothmoon.maameow.data.preferences

import com.aliothmoon.maameow.domain.models.AppSettings
import com.aliothmoon.maameow.domain.models.LabFeature
import com.aliothmoon.maameow.utils.JsonUtils
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject


object AppSettingsSnapshot {

    const val ENTRY_NAME = "app_settings.txt"

    internal val MASKED = setOf(
        "mirrorChyanCdk",
        "githubProxy",
        "wakeCredential",
        "yituliuOpenApiToken",
        "penguinId",
        "customBackgroundToken",
    )

    private val OMITTED = setOf(
        "pendingChangelogContent",
        "currentChangelogContent",
        // 设备本地图标路径：跨设备无意义，导出日志里只是噪音
        "liveUpdateCustomTrackerPath",
    )

    fun format(
        settings: AppSettings,
        labStates: Map<LabFeature, Boolean> = emptyMap(),
    ): String {
        val all = JsonUtils.common
            .encodeToJsonElement(AppSettings.serializer(), settings)
            .jsonObject
            .mapValues { (_, v) -> (v as? JsonPrimitive)?.content.orEmpty() }
        val omitted = all.keys.filter { it in OMITTED }
        val values = all.filterKeys { it !in OMITTED }
        val labValues = labStates
            .mapKeys { (feature, _) -> feature.telemetryTagKey }
            .mapValues { (_, enabled) -> enabled.toString() }

        val line = "=".repeat(60)
        val pad = (values.keys + labValues.keys).maxOfOrNull { it.length } ?: 0
        return buildString {
            append(line).append("\n")
            append("=== MaaMeow App Settings ===\n")
            for ((key, value) in values) {
                append(key.padEnd(pad)).append(" = ").append(display(key, value)).append("\n")
            }
            if (labValues.isNotEmpty()) {
                append("--- Lab Features ---\n")
                for ((key, value) in labValues) {
                    append(key.padEnd(pad)).append(" = ").append(value).append("\n")
                }
            }
            if (omitted.isNotEmpty()) {
                append("(omitted: ${omitted.joinToString()})\n")
            }
            append(line).append("\n")
        }
    }

    private fun display(key: String, value: String): String = when {
        key !in MASKED -> value
        value.isBlank() -> "<empty>"
        else -> "<set>"
    }
}
