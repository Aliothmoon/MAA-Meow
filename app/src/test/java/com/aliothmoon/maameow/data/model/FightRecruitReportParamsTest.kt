package com.aliothmoon.maameow.data.model

import com.aliothmoon.maameow.domain.models.DropTarget
import com.aliothmoon.maameow.domain.models.ReportOptions
import com.aliothmoon.maameow.data.model.toolbox.OperBoxOperator
import com.aliothmoon.maameow.data.repository.OperBoxRepository
import com.aliothmoon.maameow.data.repository.OperBoxSnapshot
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FightRecruitReportParamsTest {

    @Test
    fun fight_emitsReportFlagsAndOmitsBlankIds() {
        val json = fightJson(ReportOptions.DEFAULT)
        assertTrue(json["report_to_penguin"]!!.jsonPrimitive.boolean)
        assertTrue(json["report_to_yituliu"]!!.jsonPrimitive.boolean)
        assertEquals("CN", json["server"]!!.jsonPrimitive.content)
        assertNull(json["penguin_id"])
        assertNull(json["yituliu_id"])
    }

    @Test
    fun fight_writesSharedIdWhenPresent() {
        val json = fightJson(
            ReportOptions(true, true, "4242", "JP"),
        )
        assertEquals("4242", json["penguin_id"]!!.jsonPrimitive.content)
        assertEquals("4242", json["yituliu_id"]!!.jsonPrimitive.content)
        assertEquals("JP", json["server"]!!.jsonPrimitive.content)
    }

    @Test
    fun fight_canDisableReporting() {
        val json = fightJson(
            ReportOptions(false, false, "1", "CN"),
        )
        assertFalse(json["report_to_penguin"]!!.jsonPrimitive.boolean)
        assertFalse(json["report_to_yituliu"]!!.jsonPrimitive.boolean)
        assertNull(json["penguin_id"])
        assertNull(json["yituliu_id"])
    }

    @Test
    fun fight_yituliuOnly_writesYituliuId() {
        val json = fightJson(ReportOptions(false, true, "55", "CN"))
        assertNull(json["penguin_id"])
        assertEquals("55", json["yituliu_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun recruit_emitsSameReportFields() {
        val json = Json.parseToJsonElement(
            RecruitConfig().toTaskParams(
                testTaskParamContext(
                    activityManager = alwaysOpenActivityManager(),
                    report = ReportOptions(true, false, "9", "US"),
                ),
            ).single().params,
        ).jsonObject
        assertTrue(json["report_to_penguin"]!!.jsonPrimitive.boolean)
        assertFalse(json["report_to_yituliu"]!!.jsonPrimitive.boolean)
        assertEquals("9", json["penguin_id"]!!.jsonPrimitive.content)
        assertNull(json["yituliu_id"])
        assertEquals("US", json["server"]!!.jsonPrimitive.content)
    }

    @Test
    fun recruit_smartEnabled_includesOnlyOwnedOperatorsWithPotential() {
        val repo = mockk<OperBoxRepository>()
        every { repo.snapshotOf("profile-1") } returns OperBoxSnapshot(
            owned = listOf(
                OperBoxOperator("char_a", "甲", 6, 0, 1, 1, true),
                OperBoxOperator("char_b", "乙", 5, 0, 1, 3, true),
                OperBoxOperator("char_c", "丙", 4, 0, 1, 2, false),
            ),
        )
        val json = Json.parseToJsonElement(
            RecruitConfig().toTaskParams(
                testTaskParamContext(operBoxRepository = repo, profileId = "profile-1"),
            ).single().params,
        ).jsonObject

        val box = json["recruit_box"]!!.jsonObject
        assertEquals(setOf("char_a", "char_b"), box.keys)
        assertEquals("1", box["char_a"]!!.jsonPrimitive.content)
        assertEquals("3", box["char_b"]!!.jsonPrimitive.content)
    }

    @Test
    fun recruit_smartDisabled_omitsBoxEvenWhenAvailable() {
        val json = Json.parseToJsonElement(
            RecruitConfig(smartRecruit = false).toTaskParams(
                testTaskParamContext(),
                mapOf("char_a" to 1),
            ).single().params,
        ).jsonObject
        assertNull(json["recruit_box"])
        assertNull(json["use_latest_recruit_box"])
    }

    @Test
    fun recruit_noBoxData_keepsLegacyParamsWithoutNewField() {
        val repo = mockk<OperBoxRepository>()
        every { repo.snapshotOf(any()) } returns OperBoxSnapshot()
        val json = Json.parseToJsonElement(
            RecruitConfig().toTaskParams(
                testTaskParamContext(operBoxRepository = repo, profileId = "profile-1"),
            ).single().params,
        ).jsonObject
        assertNull(json["recruit_box"])
    }

    @Test
    fun recruit_refreshesAfterScanWithoutLoggingRoster() {
        val repo = mockk<OperBoxRepository>()
        val operator = OperBoxOperator("char_private", "甲", 6, 0, 1, 3, true)
        every { repo.snapshotOf("profile-1") } returnsMany listOf(
            OperBoxSnapshot(), OperBoxSnapshot(owned = listOf(operator)),
            OperBoxSnapshot(owned = listOf(operator.copy(potential = 5))),
        )
        val task = RecruitConfig().toTaskParams(
            testTaskParamContext(operBoxRepository = repo, profileId = "profile-1"),
        ).single()
        val initial = Json.parseToJsonElement(task.params).jsonObject
        assertNull(initial["recruit_box"])
        assertTrue(initial["use_latest_recruit_box"]!!.jsonPrimitive.boolean)
        for (potential in listOf(3, 5)) {
            val fresh = task.resolveForAppend()
            val actual = Json.parseToJsonElement(fresh.params).jsonObject
            assertEquals(potential.toString(), actual["recruit_box"]!!.jsonObject["char_private"]!!.jsonPrimitive.content)
            assertEquals(actual - "recruit_box", Json.parseToJsonElement(fresh.paramsForSessionLog()).jsonObject)
        }
        assertNull(RecruitConfig(smartRecruit = false).toTaskParams(testTaskParamContext()).single().paramsAtAppend)
    }

    @Test
    fun recruit_explicitBoxOverload_emitsRecruitBox() {
        val json = Json.parseToJsonElement(
            RecruitConfig().toTaskParams(
                testTaskParamContext(),
                mapOf("char_a" to 2),
            ).single().params,
        ).jsonObject
        assertEquals("2", json["recruit_box"]!!.jsonObject["char_a"]!!.jsonPrimitive.content)
    }

    @Test
    fun dropTarget_keepsReportFieldsOnRefreshJson() {
        val json = Json.parseToJsonElement(
            DropTarget(
                dropId = "30011",
                dropCount = 10,
                stage = "1-7",
                medicine = 0,
                stone = 0,
                series = 0,
                logLabel = "1",
                report = ReportOptions(true, true, "77", "CN"),
            ).toFightParamsJson(need = 3),
        ).jsonObject
        assertEquals("77", json["penguin_id"]!!.jsonPrimitive.content)
        assertTrue(json["report_to_penguin"]!!.jsonPrimitive.boolean)
    }

    private fun fightJson(report: ReportOptions) = Json.parseToJsonElement(
        FightConfig(stage1 = "1-7").toTaskParams(
            testTaskParamContext(
                activityManager = alwaysOpenActivityManager(),
                report = report,
            ),
        ).single().params,
    ).jsonObject
}
