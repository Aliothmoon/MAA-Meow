package com.aliothmoon.maameow.maa.callback

import com.aliothmoon.maameow.data.model.RecruitOper
import com.aliothmoon.maameow.data.model.RecruitOperOwnership
import com.aliothmoon.maameow.data.model.toolbox.OperBoxOperator
import com.aliothmoon.maameow.data.repository.OperBoxRepository
import com.aliothmoon.maameow.data.repository.OperBoxSnapshot
import com.aliothmoon.maameow.data.resource.CharacterInfo
import com.aliothmoon.maameow.data.resource.ResourceDataManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 公招结果里干员与干员箱比对「是否已获得 + 潜能」，对齐上游 ToolboxViewModel */
class ToolboxResultCollectorRecruitTest {

    private val silverAsh = CharacterInfo(id = "char_172_svrash", name = "银灰", profession = "WARRIOR", rarity = 6)
    private val amiya = CharacterInfo(id = "char_002_amiya", name = "阿米娅", profession = "CASTER", rarity = 5)
    private val amiyaGuard = CharacterInfo(id = "char_1001_amiya2", name = "阿米娅", profession = "WARRIOR", rarity = 5)
    private val kroos = CharacterInfo(id = "char_124_kroos", name = "克洛丝", profession = "SNIPER", rarity = 2)

    private val all = listOf(silverAsh, amiya, amiyaGuard, kroos).associateBy { it.id }

    private val operBoxRepository = mockk<OperBoxRepository>()
    private val collector = ToolboxResultCollector(
        resourceDataManager = mockk<ResourceDataManager>(relaxed = true) {
            every { operators } returns MutableStateFlow(listOf(silverAsh, amiya, kroos).associateBy { it.id })
            every { getCharacterById(any()) } answers { all[firstArg<String>()] }
            every { normalizeCharacterName(any()) } answers {
                all.values.firstOrNull { it.name == firstArg<String>() }?.name ?: firstArg()
            }
        },
        achievementRepository = mockk(relaxed = true),
        depotRepository = mockk(relaxed = true),
        operBoxRepository = operBoxRepository,
    )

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

    /** [tagLevel] 是组合星级，决定是否在比对范围内（上游：`tagLevel >= 4 || operLevel == 1`） */
    private fun ownershipOf(id: String, name: String, level: Int, tagLevel: Int = 6) =
        collector.recruitOwnedLookup().of(id, name, level, tagLevel)

    private fun ownershipOf(info: CharacterInfo, level: Int, tagLevel: Int = 6) =
        ownershipOf(info.id, info.name, level, tagLevel)

    @Test
    fun highRarityNotInOperBox_isNotOwned() {
        synced(kroos)

        assertEquals(RecruitOperOwnership.NotOwned, ownershipOf(silverAsh, 6))
    }

    @Test
    fun highRarityInOperBox_isOwned() {
        synced(silverAsh)

        assertEquals(RecruitOperOwnership.Owned(1), ownershipOf(silverAsh, 6))
    }

    @Test
    fun potentialIsCarried() {
        syncedWith(silverAsh to 4)

        assertEquals(RecruitOperOwnership.Owned(4), ownershipOf(silverAsh, 6))
    }

    /** 满潜原样透出，UI 据此画 MAX */
    @Test
    fun fullPotentialIsCarried() {
        syncedWith(silverAsh to 6)

        val ownership = ownershipOf(silverAsh, 6)

        assertEquals(RecruitOperOwnership.Owned(6), ownership)
        assertTrue((ownership as RecruitOperOwnership.Owned).isFullPotential)
    }

    /** 升变形态潜能共享：干员箱里只有近卫阿米娅，本体查到的潜能就是它的 */
    @Test
    fun potentialIsSharedAcrossPromotedForms() {
        syncedWith(amiyaGuard to 5)

        assertEquals(RecruitOperOwnership.Owned(5), ownershipOf(amiya, 5))
    }

    /** 多形态同时存在时取最高有效潜能，不被排在前面的 0 或低潜锁死 */
    @Test
    fun multiFormPotentials_takesMaxAndIgnoresZero() {
        syncedWith(amiya to 0, amiyaGuard to 5)
        assertEquals(RecruitOperOwnership.Owned(5), ownershipOf(amiya, 5))

        syncedWith(amiya to 3, amiyaGuard to 6)
        assertEquals(RecruitOperOwnership.Owned(6), ownershipOf(amiya, 5))
    }

    /** 已拥有但潜能缺失（0）时潜能为 null，避免展示 ( 0 ) */
    @Test
    fun ownedWithZeroPotential_mapsToNullPotential() {
        syncedWith(silverAsh to 0)

        assertEquals(RecruitOperOwnership.Owned(null), ownershipOf(silverAsh, 6))
    }

    /** 1 星支援机械不在 tagLevel>=4 的组合里也照样比对，对齐上游 */
    @Test
    fun robotIsComparedInLowLevelCombo() {
        synced(silverAsh)

        assertEquals(RecruitOperOwnership.NotOwned, ownershipOf(kroos, 1, tagLevel = 1))
    }

    @Test
    fun fiveStarIsComparedToo() {
        synced(amiya)

        assertEquals(RecruitOperOwnership.NotOwned, ownershipOf(silverAsh, 5))
    }

    /** tagLevel < 4 且不是 1 星：上游不标，这里也不比 */
    @Test
    fun lowRarity_isUnknown() {
        synced(silverAsh)

        assertEquals(RecruitOperOwnership.Unknown, ownershipOf(kroos, 3, tagLevel = 3))
    }

    /** tagLevel >= 4 的组合里，低星干员也在比对范围内（上游条件看的是组合星级） */
    @Test
    fun lowStarInHighLevelCombo_isCompared() {
        synced(kroos)

        assertEquals(RecruitOperOwnership.Owned(1), ownershipOf(kroos, 3))
    }

    @Test
    fun operBoxNeverSynced_isUnknown() {
        every { operBoxRepository.snapshotOf(any()) } returns OperBoxSnapshot()

        assertEquals(RecruitOperOwnership.Unknown, ownershipOf(silverAsh, 6))
    }

    /** 存量空名单快照（有 syncTimeMillis 但 owned 为空）仍判未知，避免全员标红 */
    @Test
    fun syncedWithEmptyOwned_isUnknown() {
        synced()

        assertEquals(RecruitOperOwnership.Unknown, ownershipOf(silverAsh, 6))
    }

    /** 升变形态同名不同 ID：干员箱里只有近卫阿米娅，本体也算已获得 */
    @Test
    fun ownedPromotedForm_coversBaseForm() {
        synced(amiyaGuard)

        assertEquals(RecruitOperOwnership.Owned(1), ownershipOf(amiya, 5))
    }

    /** core 旧版本不带 id，退化成按名查 */
    @Test
    fun missingId_fallsBackToName() {
        synced(silverAsh)

        assertEquals(RecruitOperOwnership.Owned(1), ownershipOf("", silverAsh.name, 6))
    }

    @Test
    fun unknownIdAndUnknownName_staysNotOwned() {
        synced(silverAsh)

        assertEquals(RecruitOperOwnership.NotOwned, ownershipOf("char_999_unknown", "查无此人", 6))
    }

    @Test
    fun readsOperBoxOfTheGivenProfile() {
        synced(silverAsh)

        collector.recruitOwnedLookup("profile-a")

        verify { operBoxRepository.snapshotOf("profile-a") }
    }

    @Test
    fun lookupReusesOneSnapshotForEveryOperator() {
        synced(silverAsh)

        val lookup = collector.recruitOwnedLookup("profile-a")
        lookup.of(silverAsh.id, silverAsh.name, 6, 6)
        lookup.of(amiya.id, amiya.name, 5, 5)

        verify(exactly = 1) { operBoxRepository.snapshotOf("profile-a") }
    }

    /** 同星级排序：未获得 → 已拥有（潜能升序 → 潜能未知） → 未知 */
    @Test
    fun unknownOwnership_hasItsOwnSortRank() {
        fun oper(name: String, star: Int, ownership: RecruitOperOwnership) =
            RecruitOper(starLevel = star, name = name, ownership = ownership)

        val sorted = listOf(
            oper("已拥有高潜", 6, RecruitOperOwnership.Owned(5)),
            oper("未知", 6, RecruitOperOwnership.Unknown),
            oper("五星", 5, RecruitOperOwnership.Owned(1)),
            oper("已拥有潜能未知", 6, RecruitOperOwnership.Owned(null)),
            oper("已拥有低潜", 6, RecruitOperOwnership.Owned(1)),
            oper("未获得", 6, RecruitOperOwnership.NotOwned),
        ).sortedWith(recruitOperOrder)

        assertEquals(
            listOf("未获得", "已拥有低潜", "已拥有高潜", "已拥有潜能未知", "未知", "五星"),
            sorted.map { it.name },
        )
    }
}
