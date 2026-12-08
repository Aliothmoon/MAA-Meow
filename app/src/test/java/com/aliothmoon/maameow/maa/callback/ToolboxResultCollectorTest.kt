package com.aliothmoon.maameow.maa.callback

import com.alibaba.fastjson2.JSONArray
import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.data.model.toolbox.DepotItem
import com.aliothmoon.maameow.data.model.toolbox.OperBoxOperator
import com.aliothmoon.maameow.data.repository.DepotRepository
import com.aliothmoon.maameow.data.repository.DepotSnapshot
import com.aliothmoon.maameow.data.repository.OperBoxRepository
import com.aliothmoon.maameow.data.resource.CharacterInfo
import com.aliothmoon.maameow.data.resource.ResourceDataManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ToolboxResultCollectorTest {

    private val amiya = CharacterInfo(id = "char_002_amiya", name = "阿米娅", profession = "CASTER", rarity = 5)
    private val amiyaGuard = CharacterInfo(id = "char_1001_amiya2", name = "阿米娅", profession = "WARRIOR", rarity = 5)
    private val amiyaMedic = CharacterInfo(id = "char_1037_amiya3", name = "阿米娅", profession = "MEDIC", rarity = 5)
    private val kroos = CharacterInfo(id = "char_124_kroos", name = "克洛丝", profession = "SNIPER", rarity = 2)

    private val all = listOf(amiya, amiyaGuard, amiyaMedic, kroos).associateBy { it.id }

    /** 花名册不含升变形态，同 ResourceDataManager.operators */
    private val roster = listOf(amiya, kroos).associateBy { it.id }

    private val depotRepository = mockk<DepotRepository>()
    private val operBoxRepository = mockk<OperBoxRepository>(relaxed = true)
    private val collector = ToolboxResultCollector(
        resourceDataManager = mockk<ResourceDataManager>(relaxed = true) {
            every { operators } returns MutableStateFlow(roster)
            every { getCharacterById(any()) } answers { all[firstArg<String>()] }
        },
        achievementRepository = mockk(relaxed = true),
        depotRepository = depotRepository,
        operBoxRepository = operBoxRepository,
    )

    // ==================== 仓库识别 ====================
    // 仓库识别结果落库：只收最终且非空的结果

    private fun result(done: Boolean, data: String) = JSONObject.of("done", done, "data", data)

    @Test
    fun finalResult_returnsStoredSnapshot() {
        val stored = DepotSnapshot(items = mapOf("30011" to 5), syncTimeMillis = 1L)
        every { depotRepository.set(any()) } returns stored

        assertEquals(stored, collector.onDepotResult(result(true, """{"30011":5,"30012":0}""")))
        verify { depotRepository.set(listOf(DepotItem("30011", 5))) }
    }

    @Test
    fun partialResult_isIgnored() {
        assertNull(collector.onDepotResult(result(false, """{"30011":5}""")))
        verify(exactly = 0) { depotRepository.set(any()) }
    }

    @Test
    fun emptyResult_keepsPreviousDepot() {
        assertNull(collector.onDepotResult(result(true, """{"30011":0}""")))
        verify(exactly = 0) { depotRepository.set(any()) }
    }

    @Test
    fun notWritten_returnsNull() {
        every { depotRepository.set(any()) } returns null

        assertNull(collector.onDepotResult(result(true, """{"30011":5}""")))
    }

    // ==================== 干员识别 ====================
    // 对齐上游 #17414：升变形态保留原 ID，未拥有按名字判

    private fun owned(info: CharacterInfo, elite: Int = 2) = OperBoxOperator(
        id = info.id,
        name = info.name,
        rarity = info.rarity,
        elite = elite,
        level = 50,
        potential = 1,
        own = true,
    )

    private fun applied(vararg opers: OperBoxOperator): Pair<List<OperBoxOperator>, List<OperBoxOperator>> {
        val ownedSlot = slot<List<OperBoxOperator>>()
        val notOwnedSlot = slot<List<OperBoxOperator>>()
        collector.applyOperBoxResult(opers.toList())
        verify { operBoxRepository.set(capture(ownedSlot), capture(notOwnedSlot)) }
        return ownedSlot.captured to notOwnedSlot.captured
    }

    @Test
    fun promotedFormsKeepTheirOwnIds() {
        val (ownedList, _) = applied(owned(amiya), owned(amiyaGuard, elite = 1), owned(amiyaMedic, elite = 0))

        assertEquals(
            setOf(amiya.id, amiyaGuard.id, amiyaMedic.id),
            ownedList.map { it.id }.toSet(),
        )
    }

    @Test
    fun ownedPromotedFormCoversBaseFormInNotOwned() {
        // 本地识别只回当前形态
        val (_, notOwned) = applied(owned(amiyaGuard))

        assertEquals(listOf(kroos.id), notOwned.map { it.id })
    }

    @Test
    fun duplicateIdsAreDroppedKeepingFirst() {
        val (ownedList, _) = applied(owned(kroos, elite = 1), owned(kroos, elite = 0))

        assertEquals(listOf(1), ownedList.map { it.elite })
    }

    /**
     * 空名单一律当识别失败：照常落库会把整张花名册写成「未拥有」，
     * 之后公招会把已有干员标成新的。对齐 onDepotResult 的空结果守卫。
     */
    @Test
    fun emptyResult_keepsPreviousOperBox() {
        collector.applyOperBoxResult(emptyList())

        verify(exactly = 0) { operBoxRepository.set(any(), any(), any()) }
    }

    /** core 报 done 但 own_opers 是空数组，同样不能落库 */
    @Test
    fun doneWithEmptyOwnOpers_isIgnored() {
        collector.onOperBoxResult(JSONObject.of("done", true, "own_opers", JSONArray()))

        verify(exactly = 0) { operBoxRepository.set(any(), any(), any()) }
    }
}
