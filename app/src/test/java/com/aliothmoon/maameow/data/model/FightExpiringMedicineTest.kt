package com.aliothmoon.maameow.data.model

import com.aliothmoon.maameow.utils.JsonUtils
import io.mockk.every
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 理智作战临期药天数与旧档迁移 */
class FightExpiringMedicineTest {

    private fun expireDays(config: FightConfig, activityDays: Int = 0): Int? {
        val activityManager = alwaysOpenActivityManager().apply {
            every { getActivityAwareExpireDays() } returns activityDays
        }
        val params = config.toTaskParams(testTaskParamContext(activityManager = activityManager)).single().params
        return Json.parseToJsonElement(params).jsonObject["medicine_expire_days"]?.jsonPrimitive?.int
    }

    @Test
    fun bothOff_omitsExpireDays() {
        assertNull(expireDays(FightConfig(stage1 = "1-7"), activityDays = 5))
    }

    @Test
    fun activityOnly_followsTheActivityWindow() {
        val config = FightConfig(stage1 = "1-7", useExpireMedicineForActivity = true)
        assertEquals(3, expireDays(config, activityDays = 3))
        assertNull(expireDays(config, activityDays = 0))
    }

    @Test
    fun expiringOnly_ignoresTheActivityWindow() {
        val config = FightConfig(stage1 = "1-7", useExpiringMedicine = true, medicineExpireDays = 4)
        assertEquals(4, expireDays(config, activityDays = 6))
    }

    @Test
    fun bothOn_takesTheLarger() {
        val config = FightConfig(
            stage1 = "1-7",
            useExpiringMedicine = true,
            medicineExpireDays = 2,
            useExpireMedicineForActivity = true,
        )
        assertEquals(5, expireDays(config, activityDays = 5))
        assertEquals(2, expireDays(config, activityDays = 1))
    }

    // --- 旧档迁移 ---

    @Test
    fun legacyActivityFlag_survivesOnlyWhenItUsedToTakeEffect() {
        val hidden = FightConfig(useExpiringMedicine = false, legacyUseExpireMedicineForActivity = true).migrate()
        assertFalse(hidden.useExpireMedicineForActivity)
        assertNull(hidden.legacyUseExpireMedicineForActivity)

        val effective = FightConfig(useExpiringMedicine = true, legacyUseExpireMedicineForActivity = true).migrate()
        assertTrue(effective.useExpireMedicineForActivity)
        assertNull(effective.legacyUseExpireMedicineForActivity)
    }

    @Test
    fun configWithoutLegacyKey_isLeftAlone() {
        val config = FightConfig(useExpiringMedicine = false, useExpireMedicineForActivity = true)
        assertSame(config, config.migrate())
    }

    /** 存盘后换成新 key，之后再打开活动选项不会被迁移改回去 */
    @Test
    fun oldJson_migratesOnce_thenTheNewKeyWins() {
        val json = JsonUtils.common
        val old = """{"useExpiringMedicine":false,"useExpireMedicineForActivity":true}"""
        val migrated = json.decodeFromString(FightConfig.serializer(), old).migrate()
        assertFalse(migrated.useExpireMedicineForActivity)

        val saved = json.encodeToString(FightConfig.serializer(), migrated.copy(useExpireMedicineForActivity = true))
        assertFalse(saved.contains("\"useExpireMedicineForActivity\""))
        assertTrue(saved.contains("\"useExpireMedicineForActivityV2\":true"))
        assertTrue(json.decodeFromString(FightConfig.serializer(), saved).migrate().useExpireMedicineForActivity)
    }
}
