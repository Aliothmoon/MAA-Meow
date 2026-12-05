package com.aliothmoon.maameow.data.model

import com.aliothmoon.maameow.utils.JsonUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FightStageOrderTest {

    @Test
    fun movesAdjacentStagesInEitherDirectionWithoutMutatingInput() {
        val original = listOf("1-7", "DS-6", "CE-6")
        val first = moveFightStage(original, 2, 1)
        val second = moveFightStage(first, 1, 0)
        assertEquals(listOf("1-7", "CE-6", "DS-6"), first)
        assertEquals(listOf("CE-6", "1-7", "DS-6"), second)
        assertEquals(original, moveFightStage(moveFightStage(second, 0, 1), 1, 2))
        assertEquals(listOf("1-7", "DS-6", "CE-6"), original)
    }

    @Test
    fun ignoresInvalidIndicesAndNonAdjacentMoves() {
        val original = listOf("1-7", "DS-6", "CE-6")
        assertEquals(original, moveFightStage(original, 0, -1))
        assertEquals(original, moveFightStage(original, 2, 3))
        assertEquals(original, moveFightStage(original, -1, 0))
        assertEquals(original, moveFightStage(original, 0, 2))
        assertEquals(listOf("1-7"), moveFightStage(listOf("1-7"), 0, 1))
        assertEquals(emptyList<String>(), moveFightStage(emptyList(), 0, 1))
    }

    @Test
    fun swapsEmptyStageAcrossPrimaryInEitherDirection() {
        val initial = FightConfig(stage1 = "", useAlternateStage = true, alternateStages = listOf("1-7", "CE-6"))
        val moved = initial.reorderTo(moveFightStage(initial.stageOrder(), 0, 1))
        requireNotNull(moved)
        assertEquals("1-7", moved.stage1)
        assertEquals(listOf("", "CE-6"), moved.alternateStages)
        assertEquals(initial, moved.reorderTo(moveFightStage(moved.stageOrder(), 1, 0)))
        assertEquals(listOf("1-7", "CE-6", ""), moveFightStage(moved.stageOrder(), 1, 2))
    }

    @Test
    fun retainsDuplicatesAndRawValues() {
        val stages = listOf("1-7", "1-7", "", "", "ce-6", " ", "Annihilation", "龙门币")
        assertEquals(stages, moveFightStage(stages, 0, 1))
        assertEquals(stages, moveFightStage(stages, 2, 3))
        val config = FightConfig(stage1 = stages.first(), alternateStages = stages.drop(1), useAlternateStage = true)
        val reordered = listOf("1-7", "ce-6", "1-7", "", " ", "龙门币", "", "Annihilation")
        assertEquals(reordered, config.reorderTo(reordered)?.stageOrder())
    }

    @Test
    fun rejectsStaleOrInvalidOrderAndDisabledAlternates() {
        val config = FightConfig(stage1 = "1-7", alternateStages = listOf("DS-6", "DS-6"), useAlternateStage = true)
        val change = FightStageOrderChange("profile", "node", config.stageOrder(), listOf("DS-6", "1-7", "DS-6"))
        assertNull(change.applyTo(config.copy(stage1 = "CE-6")))
        assertNull(change.applyTo(config.copy(useAlternateStage = false)))
        assertNull(change.copy(reordered = emptyList()).applyTo(config))
        assertNull(change.copy(reordered = listOf("DS-6", "1-7")).applyTo(config))
        assertNull(change.copy(reordered = listOf("DS-6", "1-7", "1-7")).applyTo(config))
        assertEquals(config, change.copy(reordered = config.stageOrder()).applyTo(config))
    }

    @Test
    fun onlyUpdatesTheOriginalFightNodeInTheActiveProfile() {
        val config = FightConfig(stage1 = "1-7", alternateStages = listOf("DS-6"), useAlternateStage = true)
        val node = TaskChainNode(id = "node", name = "Fight", enabled = false, order = 3, config = config)
        val change = FightStageOrderChange("profile", node.id, config.stageOrder(), listOf("DS-6", "1-7"))
        assertNull(change.applyTo("other-profile", node))
        assertNull(change.applyTo("profile", node.copy(id = "other-node")))
        assertNull(change.applyTo("profile", node.copy(config = AwardConfig())))
        assertEquals(
            node.copy(config = config.copy(stage1 = "DS-6", alternateStages = listOf("1-7"))),
            change.applyTo("profile", node),
        )
    }

    @Test
    fun preservesLatestOtherFieldsAndExistingJsonFormat() {
        val config = JsonUtils.common.decodeFromString<FightConfig>(
            """{"stage1":"1-7","alternateStages":["DS-6","","DS-6"],"useAlternateStage":true}"""
        )
        val change = FightStageOrderChange("profile", "node", config.stageOrder(), listOf("DS-6", "", "1-7", "DS-6"))
        val latest = config.copy(medicineNumber = 3, stoneNumber = 2, dropsItemId = "30012", useWeeklySchedule = true)
        val expected = latest.copy(stage1 = "DS-6", alternateStages = listOf("", "1-7", "DS-6"))
        val result = requireNotNull(change.applyTo(latest))
        assertEquals(expected, result)
        assertEquals(expected, JsonUtils.common.decodeFromString<FightConfig>(JsonUtils.common.encodeToString(result)))
    }

    @Test
    fun lateSettingsEditPreservesReorderedStagesAndStillAllowsSelectingStages() {
        val original = FightConfig(stage1 = "1-7", alternateStages = listOf("DS-8"), useAlternateStage = true)
        val node = TaskChainNode(id = "fight", name = "Fight", config = original)
        val reorder = FightStageOrderChange("profile", node.id, original.stageOrder(), listOf("DS-8", "1-7"))
        val reordered = requireNotNull(reorder.applyTo("profile", node))

        val updated = reordered.withConfigEdit(original.copy(medicineNumber = 3), original)
        val expected = original.copy(stage1 = "DS-8", alternateStages = listOf("1-7"), medicineNumber = 3)
        assertEquals(expected, updated.config)

        val selected = expected.copy(stage1 = "CE-6", alternateStages = listOf("DS-8"))
        assertEquals(selected, updated.withConfigEdit(selected, expected).config)
    }

    private fun FightConfig.reorderTo(order: List<String>): FightConfig? =
        FightStageOrderChange("profile", "node", stageOrder(), order).applyTo(this)
}
