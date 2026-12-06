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

        // 关卡整体没改才沿用当前顺序，逐字段拼会丢关卡
        if (edited.stageOrder() != original.stageOrder()) return copy(config = edited)
        return copy(config = edited.copy(stage1 = current.stage1, alternateStages = current.alternateStages))
    }
}
