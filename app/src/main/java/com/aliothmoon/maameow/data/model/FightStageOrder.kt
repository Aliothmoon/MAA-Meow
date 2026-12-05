package com.aliothmoon.maameow.data.model

internal fun FightConfig.stageOrder(): List<String> = listOf(stage1) + alternateStages

internal fun moveFightStage(order: List<String>, from: Int, to: Int): List<String> {
    if (from !in order.indices || to !in order.indices || kotlin.math.abs(from - to) != 1) return order
    return order.toMutableList().apply {
        this[from] = order[to]
        this[to] = order[from]
    }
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
