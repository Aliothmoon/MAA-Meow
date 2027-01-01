package com.aliothmoon.maameow.telemetry

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Works on the copy selected for upload, including JSON embedded in a log message. */
internal object RecruitPrivacyRedaction {
    private const val OMITTED = "[roster data omitted]"
    private fun sensitive(text: String) =
        text.contains("recruit_box") || text.contains("char_") || text.contains("\\u")

    fun redact(text: String): String {
        if (!sensitive(text)) return text
        val firstObject = text.indexOf('{')
        if (firstObject >= 0 && !sensitive(text.substring(0, firstObject))) {
            cleanObject(text.substring(firstObject), 0)?.let { return text.substring(0, firstObject) + it }
        }
        // A truncated or multiline record can span lines. Omit the whole fragment
        // if its boundaries cannot be recovered.
        val clean = mutableListOf<String>()
        for (line in text.lineSequence()) {
            if (!sensitive(line)) {
                clean.add(line)
                continue
            }
            val start = line.indexOf('{')
            if (start < 0 || sensitive(line.substring(0, start))) return OMITTED
            val obj = cleanObject(line.substring(start), 0) ?: return OMITTED
            clean.add(line.substring(0, start) + obj)
        }
        return clean.joinToString("\n")
    }

    private fun cleanObject(text: String, depth: Int): String? {
        if (depth > 16) return null
        val parsed = try {
            Json.parseToJsonElement(text) as? JsonObject ?: return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        return clean(parsed, depth).toString()
    }

    private fun clean(node: JsonElement, depth: Int): JsonElement {
        if (depth > 16) return JsonPrimitive(OMITTED)
        return when (node) {
            is JsonObject -> JsonObject(node.filterKeys { it != "recruit_box" && !it.contains("char_") }
                .mapValues { clean(it.value, depth + 1) })
            is JsonArray -> JsonArray(node.map { clean(it, depth + 1) })
            is JsonPrimitive -> {
                if (!node.isString || !sensitive(node.content)) return node
                JsonPrimitive(cleanObject(node.content, depth + 1) ?: OMITTED)
            }
        }
    }
}
