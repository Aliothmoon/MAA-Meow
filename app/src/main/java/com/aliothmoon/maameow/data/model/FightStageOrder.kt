package com.aliothmoon.maameow.data.model

internal fun FightConfig.stageOrder(): List<String> = listOf(stage1) + alternateStages

internal fun FightConfig.moveStage(expectedOrder: List<String>, from: Int, to: Int): FightConfig {
    if (!useAlternateStage || from == to || from !in expectedOrder.indices ||
        to !in expectedOrder.indices || stageOrder() != expectedOrder
    ) return this
    val reordered = expectedOrder.toMutableList().apply { add(to, removeAt(from)) }
    return copy(stage1 = reordered.first(), alternateStages = reordered.drop(1))
}
