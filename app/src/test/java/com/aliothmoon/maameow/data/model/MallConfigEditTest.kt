package com.aliothmoon.maameow.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class MallConfigEditTest {
    private val catalog = MallCatalog()
    private val empty = MallConfig(buyFirst = emptyList(), blacklist = emptyList())

    private fun edit(change: MallConfig.() -> MallConfig) = MallConfigEdit("Official", catalog, change)

    private fun add(target: MallList, key: String): MallConfigEdit {
        val item = catalog.items.single { it.key == key }
        return edit { catalog.add(this, target, item) }
    }

    private fun MallConfig.applyEdits(vararg edits: MallConfigEdit) =
        edits.fold(this) { latest, edit -> edit.applyTo(latest, "Official") }

    @Test
    fun queuedListAndSettingsEditsKeepOtherChangesAndCompletionDates() {
        val addGold = add(MallList.PRIORITY, "赤金")
        val removeCarbon = edit { removeItem(MallList.BLACKLIST, "碳") }
        val discount = edit { copy(onlyBuyDiscount = true) }
        val formation = edit { copy(creditFightFormation = 2) }
        val latest = MallConfig(visitFriendsLastDate = "2026-01-02", creditFightLastDate = "2026-01-03")
        val expected = latest.copy(
            buyFirst = latest.buyFirst + "赤金",
            blacklist = latest.blacklist - "碳",
            onlyBuyDiscount = true,
            creditFightFormation = 2,
        )
        assertEquals(expected, latest.applyEdits(addGold, removeCarbon, discount, formation))
        assertEquals(expected, latest.applyEdits(formation, discount, removeCarbon, addGold))
    }

    @Test
    fun consecutiveEditsOfOneListKeepBothAddsAndBothRemovals() {
        for (target in MallList.entries) {
            val result = MallConfig().applyEdits(
                add(target, "赤金"), add(target, "基础作战记录"),
                edit { removeItem(target, "赤金") },
                edit { removeItem(target, if (target == MallList.PRIORITY) "招聘许可" else "碳") },
            )
            val expected = when (target) {
                MallList.PRIORITY -> MallConfig(buyFirst = listOf("龙门币", "基础作战记录"))
                MallList.BLACKLIST -> MallConfig(blacklist = listOf("家具零件", "加急许可", "基础作战记录"))
            }
            assertEquals(expected, result)
        }
    }

    @Test
    fun queuedSelectionRechecksDuplicatesOverlapsAndShoppingState() {
        val first = add(MallList.PRIORITY, "碳素")
        val block = add(MallList.BLACKLIST, "碳")
        assertEquals(empty.copy(buyFirst = listOf("碳素")), empty.applyEdits(first, first, block))
        assertEquals(empty.copy(blacklist = listOf("碳")), empty.applyEdits(block, first))
        val disable = edit { copy(shopping = false) }
        val remove = edit { removeItem(MallList.BLACKLIST, "碳") }
        val initial = empty.copy(blacklist = listOf("碳"))
        assertEquals(initial.copy(shopping = false), initial.applyEdits(disable, add(MallList.PRIORITY, "赤金"), remove))
    }

    @Test
    fun removalUsesCanonicalKeysAndIgnoresAnEditFromAnotherClient() {
        val en = MallCatalog("YoStarEN")
        val remove = MallConfigEdit("YoStarEN", en) { removeItem(MallList.PRIORITY, "龙门币") }
        val saved = empty.copy(buyFirst = listOf(" LMD ", "龙门币", "custom"))
        assertEquals(empty.copy(buyFirst = listOf("custom")), remove.applyTo(saved, "YoStarEN"))
        assertSame(saved, remove.applyTo(saved, "Official"))
    }

    @Test
    fun settingsAndRejectedEditsDoNotPersistTemporaryClientFiltering() {
        val saved = MallConfig(buyFirst = listOf("碳素"), blacklist = listOf("碳"))
        val result = saved.applyEdits(edit { copy(visitFriends = false) }, add(MallList.PRIORITY, "碳素"))
        assertEquals(saved.copy(visitFriends = false), result)
        assertEquals(emptyList<String>(), result.normalized(catalog).buyFirst)
        assertEquals(listOf("碳素"), result.normalized(MallCatalog("YoStarEN")).buyFirst)
    }

    @Test
    fun dropReordersSurvivorsWithoutRestoringRemovedRowsOrLosingNewOnes() {
        val original = listOf("招聘许可", "龙门币", "赤金")
        val drop = edit { reorderPriority(original, listOf("赤金", "招聘许可", "龙门币")) }
        val latest = empty.copy(buyFirst = listOf("龙门币", "赤金", "基础作战记录"))
        assertEquals(latest.copy(buyFirst = listOf("赤金", "龙门币", "基础作战记录")), latest.applyEdits(drop))
        val reordered = empty.copy(buyFirst = listOf("龙门币", "招聘许可", "赤金"))
        assertEquals(reordered, reordered.applyEdits(drop))
        val disabled = empty.copy(shopping = false, buyFirst = original)
        assertEquals(disabled, disabled.applyEdits(drop))
    }
}
