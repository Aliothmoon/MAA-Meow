package com.aliothmoon.maameow.domain.models

import androidx.annotation.StringRes
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.utils.device.RomDetector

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
    // 提权进程按 id 查 RemoteLabFlags，用 const 免得触发 all 的初始化
    const val MAGICOS_SKIP_PROXIMITY_WND = "magicos_skip_proximity_wnd"

    val all: List<LabFeature> = listOf(
        LabFeature(
            id = MAGICOS_SKIP_PROXIMITY_WND,
            titleRes = R.string.lab_magicos_skip_proximity_wnd_title,
            descriptionRes = R.string.lab_magicos_skip_proximity_wnd_desc,
            syncToRemote = true,
            applicable = { RomDetector.current.isMagicOrEmui },
        ),
    )
}
