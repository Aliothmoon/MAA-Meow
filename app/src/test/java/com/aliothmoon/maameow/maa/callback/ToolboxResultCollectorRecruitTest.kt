package com.aliothmoon.maameow.maa.callback

import com.alibaba.fastjson2.JSONArray
import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.data.model.toolbox.OperBoxOperator
import com.aliothmoon.maameow.data.model.toolbox.RecruitOperator
import com.aliothmoon.maameow.data.repository.OperBoxRepository
import com.aliothmoon.maameow.data.repository.OperBoxSnapshot
import com.aliothmoon.maameow.data.resource.CharacterInfo
import com.aliothmoon.maameow.data.resource.ResourceDataManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** 公招结果里干员与干员箱比对「是否已获得 + 潜能」，对齐上游 ToolboxViewModel */
class ToolboxResultCollectorRecruitTest {

    private val silverAsh = CharacterInfo(id = "char_172_svrash", name = "银灰", profession = "WARRIOR", rarity = 6)
    private val amiya = CharacterInfo(id = "char_002_amiya", name = "阿米娅", profession = "CASTER", rarity = 5)
    private val amiyaGuard = CharacterInfo(id = "char_1001_amiya2", name = "阿米娅", profession = "WARRIOR", rarity = 5)
    private val kroos = CharacterInfo(id = "char_124_kroos", name = "克洛丝", profession = "SNIPER", rarity = 2)

    private val all = listOf(silverAsh, amiya, amiyaGuard, kroos).associateBy { it.id }

    private val operBoxRepository = mockk<OperBoxRepository>()
    private val loaded = MutableStateFlow(true)
    private val collector = ToolboxResultCollector(
        resourceDataManager = mockk<ResourceDataManager>(relaxed = true) {
            every { operators } returns MutableStateFlow(listOf(silverAsh, amiya, kroos).associateBy { it.id })
            every { getCharacterById(any()) } answers { all[firstArg<String>()] }
            every { getCharacterByNameOrAlias(any()) } answers {
                all.values.firstOrNull { it.name == firstArg<String>() }
            }
        },
        achievementRepository = mockk(relaxed = true),
        depotRepository = mockk(relaxed = true),
        operBoxRepository = operBoxRepository,
    )

    @Before
    fun setUp() {
        loaded.value = true
        every { operBoxRepository.isLoaded } returns loaded
    }

    private fun syncedWith(vararg pairs: Pair<CharacterInfo, Int>) {
        every { operBoxRepository.snapshotOf(any()) } returns OperBoxSnapshot(
            owned = pairs.map { (info, potential) ->
                OperBoxOperator(
                    id = info.id,
                    name = info.name,
                    rarity = info.rarity,
                    elite = 2,
                    level = 60,
                    potential = potential,
                    own = true,
                )
            },
            syncTimeMillis = 1_000L,
            version = OperBoxSnapshot.CURRENT_VERSION,
        )
    }

    private fun synced(vararg infos: CharacterInfo) = syncedWith(*infos.map { it to 1 }.toTypedArray())

    private fun oper(id: String?, name: String, level: Int) =
        JSONObject().apply {
            if (id != null) put("id", id)
            put("name", name)
            put("level", level)
        }

    private fun recruitResult(vararg opers: JSONObject) = recruitResultAt(6, *opers)

    /** [tagLevel] 是组合星级，决定哪些干员在比对范围内（上游：`tagLevel >= 4 || operLevel == 1`） */
    private fun recruitResultAt(tagLevel: Int, vararg opers: JSONObject) = JSONObject.of(
        "level", tagLevel,
        "result", JSONArray.of(
            JSONObject.of("level", tagLevel, "tags", JSONArray.of("高级资深干员"), "opers", JSONArray.of(*opers))
        ),
    )

    private fun onlyOperator() = collector.recruitResults.value.single().operators.single()

    @Test
    fun highRarityNotInOperBox_isNotOwned() {
        synced(kroos)

        collector.onRecruitResult(recruitResult(oper(silverAsh.id, silverAsh.name, 6)))

        assertEquals(false, onlyOperator().owned)
        assertNull(onlyOperator().potential)
    }

    @Test
    fun highRarityInOperBox_isOwned() {
        synced(silverAsh)

        collector.onRecruitResult(recruitResult(oper(silverAsh.id, silverAsh.name, 6)))

        assertEquals(true, onlyOperator().owned)
    }

    @Test
    fun potentialIsCarried() {
        syncedWith(silverAsh to 4)

        collector.onRecruitResult(recruitResult(oper(silverAsh.id, silverAsh.name, 6)))

        assertEquals(4, onlyOperator().potential)
    }

    /** 满潜的干员潜能要原样带出来，UI 才画得成 MAX */
    @Test
    fun fullPotentialIsCarried() {
        syncedWith(silverAsh to 6)

        collector.onRecruitResult(recruitResult(oper(silverAsh.id, silverAsh.name, 6)))

        assertEquals(6, onlyOperator().potential)
    }

    /** 升变形态潜能共享：干员箱里只有近卫阿米娅，本体查到的潜能就是它的 */
    @Test
    fun potentialIsSharedAcrossPromotedForms() {
        syncedWith(amiyaGuard to 5)

        collector.onRecruitResult(recruitResult(oper(amiya.id, amiya.name, 5)))

        assertEquals(true, onlyOperator().owned)
        assertEquals(5, onlyOperator().potential)
    }

    /** 1 星支援机械不在 tagLevel>=4 的组合里也照样比对，对齐上游 */
    @Test
    fun robotIsComparedInLowLevelCombo() {
        synced()

        collector.onRecruitResult(recruitResultAt(1, oper(kroos.id, kroos.name, 1)))

        assertEquals(false, onlyOperator().owned)
    }

    @Test
    fun fiveStarIsComparedToo() {
        synced(amiya)

        collector.onRecruitResult(recruitResult(oper(silverAsh.id, silverAsh.name, 5)))

        assertEquals(false, onlyOperator().owned)
    }

    /** tagLevel < 4 且不是 1 星：上游不标，这里也不比 */
    @Test
    fun lowRarity_isUnknown() {
        synced()

        collector.onRecruitResult(recruitResultAt(3, oper(kroos.id, kroos.name, 3)))

        assertNull(onlyOperator().owned)
    }

    /** tagLevel >= 4 的组合里，低星干员也在比对范围内（上游条件看的是组合星级） */
    @Test
    fun lowStarInHighLevelCombo_isCompared() {
        synced(kroos)

        collector.onRecruitResult(recruitResult(oper(kroos.id, kroos.name, 3)))

        assertEquals(true, onlyOperator().owned)
    }

    @Test
    fun operBoxNeverSynced_isUnknown() {
        every { operBoxRepository.snapshotOf(any()) } returns OperBoxSnapshot()

        collector.onRecruitResult(recruitResult(oper(silverAsh.id, silverAsh.name, 6)))

        assertNull(onlyOperator().owned)
        assertNull(onlyOperator().potential)
    }

    /** 升变形态同名不同 ID：干员箱里只有近卫阿米娅，本体也算已获得 */
    @Test
    fun ownedPromotedForm_coversBaseForm() {
        synced(amiyaGuard)

        collector.onRecruitResult(recruitResult(oper(amiya.id, amiya.name, 5)))

        assertEquals(true, onlyOperator().owned)
    }

    /** core 旧版本不带 id，退化成按名查 */
    @Test
    fun missingId_fallsBackToName() {
        synced(silverAsh)

        collector.onRecruitResult(recruitResult(oper(null, silverAsh.name, 6)))

        assertEquals(true, onlyOperator().owned)
    }

    @Test
    fun operIdIsRetainedForAvatar() {
        synced()

        collector.onRecruitResult(recruitResult(oper(silverAsh.id, silverAsh.name, 6)))

        assertEquals(silverAsh.id, onlyOperator().id)
    }

    @Test
    fun readsOperBoxOfTheGivenProfile() {
        synced(silverAsh)

        collector.onRecruitResult(recruitResult(oper(silverAsh.id, silverAsh.name, 6)), profileId = "profile-a")

        verify { operBoxRepository.snapshotOf("profile-a") }
    }

    /** 对齐上游 ThenBy(Potential)：同星级里未获得的排最前，潜能低的在前 */
    @Test
    fun sameStarIsSortedByPotentialWithNotOwnedFirst() {
        syncedWith(silverAsh to 4, amiya to 1)

        collector.onRecruitResult(
            recruitResult(
                oper(silverAsh.id, silverAsh.name, 6),
                oper(kroos.id, kroos.name, 6),
                oper(amiya.id, amiya.name, 6),
            )
        )

        assertEquals(
            listOf(kroos.id, amiya.id, silverAsh.id),
            collector.recruitResults.value.single().operators.map { it.id },
        )
    }

    @Test
    fun lookupReusesOneSnapshotForEveryOperator() {
        synced()

        val lookup = collector.recruitOwnedLookup("profile-a")
        lookup.of(silverAsh.id, silverAsh.name, 6, 6)
        lookup.of(amiya.id, amiya.name, 5, 5)

        verify(exactly = 1) { operBoxRepository.snapshotOf("profile-a") }
    }

    /**
     * 未知潜能要有独立排序键：未知既不能抢在「未获得」前面，也不能靠 -1 哨兵混进未获得那一档。
     *
     * 走不到真实回调（`of()` 只在组合 < 4 星且干员非 1 星时返回未知，那种干员星级必然与
     * 被比对的 1 星不同），所以直接验比较器。
     */
    @Test
    fun unknownOwnership_hasItsOwnSortRank() {
        val notOwned = RecruitOperator(name = "未获得", level = 6, owned = false, potential = null)
        val ownedLow = RecruitOperator(name = "已拥有低潜", level = 6, owned = true, potential = 1)
        val ownedHigh = RecruitOperator(name = "已拥有高潜", level = 6, owned = true, potential = 5)
        val unknown = RecruitOperator(name = "未知", level = 6, owned = null, potential = null)
        val fiveStar = RecruitOperator(name = "五星", level = 5, owned = true, potential = 0)

        val sorted = listOf(ownedHigh, unknown, fiveStar, ownedLow, notOwned)
            .sortedWith(recruitOperOrder({ it.level }, { it.owned }, { it.potential }))

        assertEquals(
            listOf("未获得", "已拥有低潜", "已拥有高潜", "未知", "五星"),
            sorted.map { it.name },
        )
    }

    /** 结果先到、干员箱后装载：装载完成后要补算一次，不能永远停在未知 */
    @Test
    fun rosterLoadedAfterResult_recomputesOwnership() = runBlocking {
        // 未装载时读到的就是没识别过的空快照
        every { operBoxRepository.snapshotOf(any()) } returns OperBoxSnapshot()
        loaded.value = false

        collector.onRecruitResult(recruitResult(oper(silverAsh.id, silverAsh.name, 6)))

        assertNull(onlyOperator().owned)
        // 先把名单备好再放行装载，避免协程在两步之间醒来读到旧快照
        synced(silverAsh)
        loaded.value = true
        withTimeout(5_000L) {
            while (onlyOperator().owned == null) delay(10L)
        }
        assertEquals(true, onlyOperator().owned)
    }

    @Test
    fun unknownIdAndUnknownName_staysNotOwned() {
        synced(silverAsh)

        collector.onRecruitResult(recruitResult(oper("char_999_unknown", "查无此人", 6)))

        val operator = onlyOperator()
        assertEquals(false, operator.owned)
        assertNull(operator.potential)
    }
}
