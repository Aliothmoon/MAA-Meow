package com.aliothmoon.maameow.data.model

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
data class TaskChainNode(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val enabled: Boolean = true,
    val order: Int = 0,
    val config: TaskParamProvider
) {
    internal fun withConfigEdit(edited: TaskParamProvider, original: TaskParamProvider?): TaskChainNode {
        val current = config
        if (current !is FightConfig || original !is FightConfig || edited !is FightConfig) {
            return copy(config = edited)
        }

        // A panel edit may carry the pre-reorder values for fields the user did not touch.
        return copy(config = edited.copy(
            stage1 = if (edited.stage1 == original.stage1) current.stage1 else edited.stage1,
            alternateStages = if (edited.alternateStages == original.alternateStages) {
                current.alternateStages
            } else {
                edited.alternateStages
            },
        ))
    }
}
