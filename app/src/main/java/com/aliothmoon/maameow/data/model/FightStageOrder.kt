package com.aliothmoon.maameow.data.model

internal fun FightConfig.stageOrder(): List<String> = listOf(stage1) + alternateStages

internal fun <T> moveFightStage(order: List<T>, from: Int, to: Int): List<T> {
    if (from !in order.indices || to !in order.indices || from == to) return order
    return order.toMutableList().apply { add(to, removeAt(from)) }
}

data class FightStageOrderChange(
    val profileId: String,
    val nodeId: String,
    val original: List<String>,
    val reordered: List<String>,
) {
    internal fun applyTo(activeProfileId: String, node: TaskChainNode): TaskChainNode? {
        if (profileId != activeProfileId || nodeId != node.id) return null
        val config = node.config as? FightConfig ?: return null
        val updated = applyTo(config) ?: return null
        return node.copy(config = updated)
    }

    internal fun applyTo(config: FightConfig): FightConfig? {
        if (!config.useAlternateStage || config.stageOrder() != original) return null
        if (original.sorted() != reordered.sorted()) return null
        return config.copy(stage1 = reordered.first(), alternateStages = reordered.drop(1))
    }
}
