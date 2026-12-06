package com.aliothmoon.maameow.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class FightStageOrderTest {
    @Test
    fun movesAcrossRowsWithoutLosingDuplicateStagesOrEmptySlots() {
        val original = FightConfig(
            stage1 = "1-7",
            alternateStages = listOf("", "1-7", "DS-7"),
            useAlternateStage = true,
            medicineNumber = 3,
        )
        val fromLast = original.moveStage(original.stageOrder(), 3, 0)
        assertEquals(
            original.copy(stage1 = "DS-7", alternateStages = listOf("1-7", "", "1-7")),
            fromLast,
        )
        val emptyFirst = fromLast.moveStage(fromLast.stageOrder(), 2, 0)
        assertEquals(listOf("", "DS-7", "1-7", "1-7"), emptyFirst.stageOrder())
        assertEquals(fromLast, emptyFirst.moveStage(emptyFirst.stageOrder(), 0, 2))
    }

    @Test
    fun ignoresMovesThatNoLongerMatchTheCurrentOrder() {
        val original = FightConfig(stage1 = "1-7", alternateStages = listOf("DS-7"), useAlternateStage = true)
        val order = original.stageOrder()
        val changed = original.copy(stage1 = "CE-6")
        val disabled = original.copy(useAlternateStage = false)
        assertSame(changed, changed.moveStage(order, 1, 0))
        assertSame(disabled, disabled.moveStage(order, 1, 0))
        assertSame(original, original.moveStage(order, -1, 0))
        assertSame(original, original.moveStage(order, 1, 2))
        assertSame(original, original.moveStage(order, 1, 1))
    }

    @Test
    fun lateSettingsEditPreservesReorderedStagesAndStillAllowsSelectingStages() {
        val original = FightConfig(stage1 = "1-7", alternateStages = listOf("DS-7"), useAlternateStage = true)
        val reordered = original.moveStage(original.stageOrder(), 1, 0)
        val node = TaskChainNode(id = "fight", name = "Fight", config = reordered)

        val updated = node.withConfigEdit(original.copy(medicineNumber = 3), original)
        val expected = reordered.copy(medicineNumber = 3)
        assertEquals(expected, updated.config)

        val selected = expected.copy(stage1 = "CE-6")
        assertEquals(selected, updated.withConfigEdit(selected, expected).config)
    }

    @Test
    fun staleStageEditAfterReorderDoesNotMixOldAndNewOrder() {
        val original = FightConfig(stage1 = "A", alternateStages = listOf("B", "C"), useAlternateStage = true)
        val reordered = original.moveStage(original.stageOrder(), 2, 0)
        val node = TaskChainNode(id = "fight", name = "Fight", config = reordered)

        val removedB = original.copy(alternateStages = listOf("C"))
        assertEquals(removedB, node.withConfigEdit(removedB, original).config)
    }
}
