package com.aliothmoon.maameow.data.model

import com.aliothmoon.maameow.data.resource.PermanentStages
import com.aliothmoon.maameow.data.resource.ResourceStageCode
import com.aliothmoon.maameow.utils.JsonUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Core v6.24.0 起 CE-6 不再降级，旧档里从列表选的要换成 CE；对齐 WPF ResourceStageMigrationConverter */
class ResourceStageMigrationTest {

    private val listed = listOf("CE-6", "LS-6", "CA-5", "AP-5", "SK-5")
    private val prefixes = listOf("CE", "LS", "CA", "AP", "SK")

    private fun depot(vararg stages: String, custom: Boolean = false) =
        DepotMaintainConfig(customStageCode = custom, plans = stages.map { DepotMaintainPlan(stage = it) })

    private fun DepotMaintainConfig.stages() = plans.map { it.stage }

    @Test
    fun fight_listedStagesBecomePrefixes() {
        val migrated = FightConfig(stage1 = "CE-6", alternateStages = listed + listOf("1-7", "", "CE-5")).migrate()
        assertEquals("CE", migrated.stage1)
        assertEquals(prefixes + listOf("1-7", "", "CE-5"), migrated.alternateStages)
    }

    @Test
    fun fight_manualStagesAreKept_untilManualEntryIsTurnedOff() {
        val manual = FightConfig(stage1 = "CE-6", alternateStages = listOf("AP-5"), customStageCode = true)
        assertEquals(manual, manual.migrate())
        assertEquals(manual.copy(customStageCode = true), manual.withCustomStageCode(true))

        val off = manual.withCustomStageCode(false)
        assertEquals(FightConfig(stage1 = "CE", alternateStages = listOf("AP")), off)
    }

    @Test
    fun fight_bothMigrationsApplyTogether() {
        val old = FightConfig(stage1 = "LS-6", useExpiringMedicine = true, legacyUseExpireMedicineForActivity = true)
        val migrated = old.migrate()
        assertEquals("LS", migrated.stage1)
        assertTrue(migrated.useExpireMedicineForActivity)
        assertNull(migrated.legacyUseExpireMedicineForActivity)
    }

    @Test
    fun depot_listedStagesBecomePrefixes() {
        assertEquals(prefixes, depot(*listed.toTypedArray()).migrate().stages())
        assertEquals(listOf("CE-6"), depot("CE-6", custom = true).migrate().stages())
        assertEquals(listOf("CE"), depot("CE-6", custom = true).withCustomStageCode(false).stages())
    }

    /** 计划编辑页可单独手输 CE-6，不经过总开关，重启后不能被改成 CE */
    @Test
    fun depot_numberedStageEnteredAfterMigration_survivesReload() {
        val json = JsonUtils.common
        val old = """{"plans":[{"stage":"CE-6","dropId":"4001","dropCount":1}]}"""
        val migrated = json.decodeFromString(DepotMaintainConfig.serializer(), old).migrate()
        assertEquals(listOf("CE"), migrated.stages())

        val fresh = TaskTypeInfo.DEPOT_MAINTAIN.defaultConfig() as DepotMaintainConfig
        listOf(migrated, fresh).forEach { config ->
            val edited = config.copy(plans = listOf(DepotMaintainPlan(stage = "CE-6")))
            val saved = json.encodeToString(DepotMaintainConfig.serializer(), edited)
            val reloaded = json.decodeFromString(DepotMaintainConfig.serializer(), saved).migrate()
            assertEquals(listOf("CE-6"), reloaded.stages())
        }
    }

    /** 迁移目标都得是列表里有的关 */
    @Test
    fun prefixes_areAllListedStages() {
        val codes = PermanentStages.STAGES.map { it.code }
        assertTrue(codes.containsAll(listed.map(ResourceStageCode::fromLegacyListed)))
        assertEquals(emptyList<String>(), codes.filter { ResourceStageCode.prefixOf(it) != null })
    }
}
