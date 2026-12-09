package com.aliothmoon.maameow.domain.models

import androidx.annotation.StringRes

/**
 * [id] 发布后不可改：同时是持久化键、提权同步键与 Sentry tag（`lab.<id>`）
 * [applicable] 为 false 时隐藏、不生效、不上报
 */
class LabFeature(
    val id: String,
    @param:StringRes val titleRes: Int,
    @param:StringRes val descriptionRes: Int,
    val syncToRemote: Boolean = false,
    val telemetryEnabled: Boolean = true,
    private val applicable: () -> Boolean = { true },
) {
    init {
        require(ID_PATTERN.matches(id)) { "LabFeature id must match ^[a-z0-9_]+$: $id" }
    }

    val telemetryTagKey: String get() = "$TELEMETRY_TAG_PREFIX$id"

    fun isApplicable(): Boolean = applicable()

    companion object {
        const val TELEMETRY_TAG_PREFIX = "lab."
        private val ID_PATTERN = Regex("^[a-z0-9_]+$")
    }
}

object LabFeatures {
    val all: List<LabFeature> = emptyList()
}
