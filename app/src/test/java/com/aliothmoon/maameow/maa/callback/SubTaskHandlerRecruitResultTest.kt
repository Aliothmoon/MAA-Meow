package com.aliothmoon.maameow.maa.callback

import android.content.Context
import android.content.res.Resources
import com.alibaba.fastjson2.JSONArray
import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.data.model.LogItem
import com.aliothmoon.maameow.data.model.RecruitCombination
import com.aliothmoon.maameow.data.model.RecruitOper
import com.aliothmoon.maameow.data.model.RecruitOperOwnership
import com.aliothmoon.maameow.data.resource.CharacterInfo
import com.aliothmoon.maameow.data.resource.ResourceDataManager
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** 运行日志里的公招结果：带头像 id，按干员箱标「是否已获得 + 潜能」 */
class SubTaskHandlerRecruitResultTest {

    private val pkg = "com.aliothmoon.maameow"
    private val resources: Resources = mockk()
    private val context: Context = mockk {
        every { resources } returns this@SubTaskHandlerRecruitResultTest.resources
        every { packageName } returns pkg
    }
    private val logger = mockk<MaaSessionLogger>(relaxed = true)
    private val collector = mockk<ToolboxResultCollector>(relaxed = true)

    private val silverAsh = CharacterInfo(id = "char_172_svrash", name = "银灰", profession = "WARRIOR", rarity = 6)
    private val amiya = CharacterInfo(id = "char_002_amiya", name = "阿米娅", profession = "CASTER", rarity = 5)
    private val kroos = CharacterInfo(id = "char_124_kroos", name = "克洛丝", profession = "SNIPER", rarity = 2)
    private val all = listOf(silverAsh, amiya, kroos).associateBy { it.id }

    private val handler = SubTaskHandler(
        applicationContext = context,
        statusTracker = mockk(relaxed = true),
        sessionLogger = logger,
        copilotRuntimeStateStore = mockk(relaxed = true),
        resourceDataManager = mockk<ResourceDataManager>(relaxed = true) {
            every { getCharacterById(any()) } answers { all[firstArg<String>()] }
            every { getCharacterByNameOrAlias(any()) } answers {
                all.values.firstOrNull { it.name == firstArg<String>() }
            }
            every { getLocalizedCharacterName(any<String>(), any<String>()) } answers { firstArg<String>() }
        },
        toolboxResultCollector = collector,
        notificationCenter = mockk(relaxed = true),
        chainState = mockk(relaxed = true),
        activityManager = mockk(relaxed = true),
        achievementRepository = mockk(relaxed = true),
        depotRepository = mockk(relaxed = true),
    )

    @Before
    fun setUp() {
        MaaStringRes.clearCacheForTest()
        every { resources.getIdentifier(any(), "string", pkg) } returns 0
    }

    private fun oper(id: String?, name: String, level: Int) = JSONObject().apply {
        if (id != null) put("id", id)
        put("name", name)
        put("level", level)
    }

    private fun recruit(vararg opers: JSONObject) = recruitAt(6, *opers)

    /** [tagLevel] 是组合星级，决定哪些干员在比对范围内（上游：`tagLevel >= 4 || operLevel == 1`） */
    private fun recruitAt(tagLevel: Int, vararg opers: JSONObject) = handler.onSubTaskExtraInfo(
        JSONObject.of(
            "what", "RecruitResult",
            "details", JSONObject.of(
                "level", tagLevel,
                "result", JSONArray.of(
                    JSONObject.of("level", tagLevel, "tags", JSONArray.of("高级资深干员"), "opers", JSONArray.of(*opers))
                ),
            ),
        )
    )

    private fun loggedOper(): RecruitOper {
        val slot = slot<LogItem>()
        verify { logger.append(capture(slot)) }
        return slot.captured.recruitTooltip!!.single().opers.single()
    }

    private fun ownedNames(
        vararg names: String,
        potentials: Map<String, Int> = emptyMap(),
    ): RecruitOwnedLookup =
        RecruitOwnedLookup(
            resourceDataManager = mockk(relaxed = true) {
                every { getCharacterById(any()) } answers { all[firstArg<String>()] }
                every { normalizeCharacterName(any()) } answers {
                    all.values.firstOrNull { it.name == firstArg<String>() }?.name ?: firstArg()
                }
            },
            owned = names.associateWith { potentials[it] ?: 0 },
        )

    @Test
    fun notOwnedHighRarity_isFlagged() {
        every { collector.recruitOwnedLookup(any()) } returns ownedNames("阿米娅")

        recruit(oper(silverAsh.id, silverAsh.name, 6))

        assertEquals(RecruitOperOwnership.NotOwned, loggedOper().ownership)
    }

    @Test
    fun ownedHighRarity_isFlagged() {
        every { collector.recruitOwnedLookup(any()) } returns ownedNames(silverAsh.name)

        recruit(oper(silverAsh.id, silverAsh.name, 6))

        assertEquals(RecruitOperOwnership.Owned(null), loggedOper().ownership)
    }

    @Test
    fun potentialIsCarried() {
        every { collector.recruitOwnedLookup(any()) } returns
            ownedNames(silverAsh.name, potentials = mapOf(silverAsh.name to 4))

        recruit(oper(silverAsh.id, silverAsh.name, 6))

        assertEquals(RecruitOperOwnership.Owned(4), loggedOper().ownership)
    }

    /** 满潜原样透出，UI 据此画 MAX */
    @Test
    fun fullPotentialIsCarried() {
        every { collector.recruitOwnedLookup(any()) } returns
            ownedNames(silverAsh.name, potentials = mapOf(silverAsh.name to 6))

        recruit(oper(silverAsh.id, silverAsh.name, 6))

        assertEquals(RecruitOperOwnership.Owned(6), loggedOper().ownership)
    }

    @Test
    fun operIdIsCarriedForAvatar() {
        every { collector.recruitOwnedLookup(any()) } returns ownedNames("阿米娅")

        recruit(oper(silverAsh.id, silverAsh.name, 6))

        assertEquals(silverAsh.id, loggedOper().id)
    }

    @Test
    fun missingOperId_becomesEmptyString() {
        every { collector.recruitOwnedLookup(any()) } returns ownedNames("阿米娅")

        recruit(oper(null, silverAsh.name, 6))

        assertEquals("", loggedOper().id)
    }

    @Test
    fun lookupFailure_stillLogsResultWithoutEmphasis() {
        every { collector.recruitOwnedLookup(any()) } throws IllegalStateException("干员箱读取失败")

        recruit(oper(silverAsh.id, silverAsh.name, 6))

        assertEquals(RecruitOperOwnership.Unknown, loggedOper().ownership)
    }

    /** tagLevel < 4 且不是 1 星：上游不标，这里也不比 */
    @Test
    fun lowRarity_isUnknown() {
        every { collector.recruitOwnedLookup(any()) } returns ownedNames("银灰")

        recruitAt(3, oper(kroos.id, kroos.name, 3))

        assertEquals(RecruitOperOwnership.Unknown, loggedOper().ownership)
    }

    /** tagLevel >= 4 的组合里，低星干员也在比对范围内（上游条件看的是组合星级） */
    @Test
    fun lowStarInHighLevelCombo_isCompared() {
        every { collector.recruitOwnedLookup(any()) } returns ownedNames(kroos.name)

        recruit(oper(kroos.id, kroos.name, 3))

        assertEquals(RecruitOperOwnership.Owned(null), loggedOper().ownership)
    }

    /** 1 星支援机械不在 tagLevel>=4 的组合里也照样比对，对齐上游 */
    @Test
    fun robotIsComparedInLowLevelCombo() {
        every { collector.recruitOwnedLookup(any()) } returns ownedNames("银灰")

        recruitAt(1, oper(kroos.id, kroos.name, 1))

        assertEquals(RecruitOperOwnership.NotOwned, loggedOper().ownership)
    }

    /** 对齐上游 ThenBy(Potential)：同星级里未获得的排最前，潜能低的在前 */
    @Test
    fun opersAreSortedByStarThenPotential() {
        every { collector.recruitOwnedLookup(any()) } returns
            ownedNames(amiya.name, potentials = mapOf(amiya.name to 1))

        // 传入顺序故意与期望相反（阿米娅已拥有却排最前），去掉排序会断言失败
        recruit(oper(amiya.id, amiya.name, 6), oper(kroos.id, kroos.name, 6), oper(silverAsh.id, silverAsh.name, 6))

        val slot = slot<LogItem>()
        verify { logger.append(capture(slot)) }
        val opers = slot.captured.recruitTooltip!!.single().opers
        // 克洛丝未获得 → 银灰未获得 → 阿米娅潜能 1；未获得之间保持 core 原序
        assertEquals(listOf(kroos.name, silverAsh.name, amiya.name), opers.map { it.name })
    }

    @Test
    fun starLevelWinsOverPotential() {
        every { collector.recruitOwnedLookup(any()) } returns
            ownedNames(silverAsh.name, potentials = mapOf(silverAsh.name to 1))

        recruit(oper(amiya.id, amiya.name, 5), oper(silverAsh.id, silverAsh.name, 6))

        val slot = slot<LogItem>()
        verify { logger.append(capture(slot)) }
        assertEquals(listOf(6, 5), slot.captured.recruitTooltip!!.single().opers.map { it.starLevel })
    }

    @Test
    fun emptyResult_logsNoTooltip() {
        handler.onSubTaskExtraInfo(
            JSONObject.of("what", "RecruitResult", "details", JSONObject.of("level", 0, "result", JSONArray()))
        )

        val slot = slot<LogItem>()
        verify { logger.append(capture(slot)) }
        assertNull(slot.captured.recruitTooltip)
        verify { collector.onRecruitResult(emptyList()) }
    }

    /** 计算面板与日志共用同一份解析结果 */
    @Test
    fun calcPanelReceivesTheLoggedCombos() {
        every { collector.recruitOwnedLookup(any()) } returns ownedNames(silverAsh.name)

        recruit(oper(silverAsh.id, silverAsh.name, 6))

        val slot = slot<LogItem>()
        verify { logger.append(capture(slot)) }
        verify { collector.onRecruitResult(slot.captured.recruitTooltip!!) }
    }

    @Test
    fun comboWithoutOpers_stillLogsCombo() {
        every { collector.recruitOwnedLookup(any()) } returns ownedNames("银灰")

        handler.onSubTaskExtraInfo(
            JSONObject.of(
                "what", "RecruitResult",
                "details", JSONObject.of(
                    "level", 4,
                    "result", JSONArray.of(JSONObject.of("level", 4, "tags", JSONArray.of("先锋"), "opers", JSONArray())),
                ),
            )
        )

        val slot = slot<LogItem>()
        verify { logger.append(capture(slot)) }
        val combo: RecruitCombination = slot.captured.recruitTooltip!!.single()
        assertEquals(4, combo.starLevel)
        assertEquals(emptyList<RecruitOper>(), combo.opers)
    }
}
