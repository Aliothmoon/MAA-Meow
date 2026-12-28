package com.aliothmoon.maameow.data.model

import com.aliothmoon.maameow.data.resource.ItemHelper
import com.aliothmoon.maameow.data.resource.ItemInfo
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MallCatalogTest {
    private val catalog = MallCatalog()
    private val empty = MallConfig(buyFirst = emptyList(), blacklist = emptyList())

    private fun item(key: String) = catalog.items.single { it.key == key }

    @Test
    fun categoriesStayWithTheSameItemsAcrossClients() {
        val localized = MallCatalog { id -> "client-$id" }
        assertEquals(catalog.items.map { it.id to it.category }, localized.items.map { it.id to it.category })
        val groups = catalog.items.groupBy({ it.category }, { it.key })
        assertEquals(listOf("基础作战记录", "初级作战记录", "技巧概要·卷1", "技巧概要·卷2"), groups[MallCategory.TRAINING])
        assertEquals(listOf("招聘许可", "龙门币", "加急许可", "赤金", "家具零件"), groups[MallCategory.OTHER])
        assertEquals(14, groups.getValue(MallCategory.MATERIAL).size)
    }

    @Test
    fun pickerCountsReflectAvailableItemsAndEmptyCategories() {
        val config = MallConfig()
        val preferred = catalog.choices(config, MallList.PRIORITY)
        val blocked = catalog.choices(config, MallList.BLACKLIST)
        assertEquals(17, preferred.size)
        assertEquals(18, blocked.size)
        assertEquals(12, preferred.count { it.category == MallCategory.MATERIAL })
        assertEquals(13, blocked.count { it.category == MallCategory.MATERIAL })
        val added = catalog.add(config, MallList.PRIORITY, item("赤金"))
        for (target in MallList.entries) {
            val choices = catalog.choices(added, target)
            assertFalse(choices.any { it.category == MallCategory.OTHER })
            assertEquals(catalog.choices(config, target) - item("赤金"), choices)
        }
    }

    @Test
    fun savedRowsResolveTheSameIconAsThePickerAcrossClients() {
        val localized = MallCatalog { id -> "client-$id" }
        for (product in catalog.items) {
            val key = localized.keys(listOf("client-${product.id}")).single()
            assertEquals(product.key, key)
            assertEquals(product.id, localized.idOf(key))
            assertEquals("client-${product.id}", localized.nameOf(key))
        }
        assertEquals("3401", localized.idOf(localized.keys(listOf("家具")).single()))
        assertEquals(null, localized.idOf("旧关键词"))
        assertEquals("旧关键词", localized.nameOf("旧关键词"))
    }

    @Test
    fun everyPresetIsExclusiveInBothDirectionsAndCanBeReassignedAfterRemoval() {
        assertEquals(23, catalog.items.map { it.id }.distinct().size)
        assertEquals(23, catalog.items.map { it.key }.distinct().size)
        for (product in catalog.items) {
            val preferred = catalog.add(empty, MallList.PRIORITY, product)
            assertEquals(listOf(product.key), preferred.buyFirst)
            assertFalse(product in catalog.choices(preferred, MallList.PRIORITY))
            assertFalse(product in catalog.choices(preferred, MallList.BLACKLIST))
            assertEquals(preferred, catalog.add(preferred, MallList.BLACKLIST, product))

            val removed = preferred.copy(buyFirst = preferred.buyFirst - product.key)
            assertTrue(product in catalog.choices(removed, MallList.BLACKLIST))
            val blocked = catalog.add(removed, MallList.BLACKLIST, product)
            assertEquals(listOf(product.key), blocked.blacklist)
            assertFalse(product in catalog.choices(blocked, MallList.BLACKLIST))
            assertFalse(product in catalog.choices(blocked, MallList.PRIORITY))
            assertEquals(blocked, catalog.add(blocked, MallList.PRIORITY, product))
            assertTrue(product in catalog.choices(blocked.copy(blacklist = emptyList()), MallList.PRIORITY))
        }
    }

    @Test
    fun eachTapAppendsOneItemAndRejectsDuplicatesConflictsAndNonPresets() {
        val first = catalog.add(MallConfig(), MallList.PRIORITY, item("装置"))
        assertEquals(listOf("招聘许可", "龙门币", "装置"), first.buyFirst)
        assertEquals(first, catalog.add(first, MallList.PRIORITY, item("家具零件")))
        assertEquals(first, catalog.add(first, MallList.PRIORITY, item("装置")))
        assertEquals(first, catalog.add(first, MallList.PRIORITY, item("赤金").copy(id = "x")))
        val result = catalog.add(first, MallList.PRIORITY, item("赤金"))
        assertEquals(listOf("招聘许可", "龙门币", "装置", "赤金"), result.buyFirst)
        assertEquals(MallConfig().blacklist, result.blacklist)
    }

    @Test
    fun pickingAppendsToBothTailsWithoutChangingExistingOrder() {
        val start = MallConfig(buyFirst = listOf("龙门币", "招聘许可"))
        val preferred = catalog.add(start, MallList.PRIORITY, item("赤金"))
        val blocked = catalog.add(preferred, MallList.BLACKLIST, item("初级作战记录"))
        val result = catalog.add(blocked, MallList.BLACKLIST, item("基础作战记录"))

        assertEquals(start.buyFirst + "赤金", result.buyFirst)
        assertEquals(start.blacklist + listOf("初级作战记录", "基础作战记录"), result.blacklist)
    }

    @Test
    fun bothPickersHideUnavailableItemsAndDisableWhenThereIsNothingToAdd() {
        val disabled = empty.copy(shopping = false)
        val full = empty.copy(blacklist = catalog.items.map { it.key })
        for (target in MallList.entries) {
            assertTrue(catalog.choices(disabled, target).isEmpty())
            assertTrue(catalog.choices(full, target).isEmpty())
            assertEquals(disabled, catalog.add(disabled, target, item("赤金")))
            val choices = catalog.choices(MallConfig(), target)
            assertTrue(item("赤金") in choices)
            assertFalse(item("龙门币") in choices)
            assertFalse(item("家具零件") in choices)
        }
    }

    @Test
    fun keywordsThatWouldMatchTheSameProductCannotBeAddedAcrossLists() {
        assertFalse(catalog.canAdd(MallConfig(), MallList.PRIORITY, item("碳素")))
        val priority = empty.copy(buyFirst = listOf("固源岩", "作战记录"))
        assertFalse(catalog.canAdd(priority, MallList.BLACKLIST, item("源岩")))
        assertFalse(catalog.canAdd(priority, MallList.BLACKLIST, item("初级作战记录")))
        assertTrue(catalog.canAdd(priority, MallList.BLACKLIST, item("异铁")))
    }

    @Test
    fun legacyDataKeepsCustomKeywordsAndResolvesDuplicatesWithoutChangingOrder() {
        val config = Json.decodeFromString<MallConfig>("""{
            "buyFirst":[" 龙门币 ", "", "  ", "招聘许可", "龙门币", "旧关键词", "讯使"],
            "blacklist":["家具", "龙门币", " 家具零件 ", "旧关键词", "其他", " "]
        }""").migrate()
        assertEquals(listOf("龙门币", "招聘许可", "旧关键词"), config.buyFirst)
        assertEquals(listOf("家具零件", "其他"), config.blacklist)
        assertEquals(config, Json.decodeFromString<MallConfig>(Json.encodeToString(config)).migrate())
    }

    @Test
    fun directDispatchUsesClientNamesAndProtectsFixedOperatorsEvenWithoutOpeningPanel() {
        val names = mapOf("7001" to "Recruitment Permit", "4001" to "LMD", "3401" to "Furniture Part")
        val helper = mockk<ItemHelper> {
            every { getItemInfo(any()) } answers {
                val id = firstArg<String>()
                names[id]?.let { ItemInfo(id, it) }
            }
        }
        val ctx = testTaskParamContext(clientType = "YoStarEN", itemHelper = helper)
        val config = MallConfig(
            buyFirst = listOf(" LMD", "龙门币", "招聘许可", "Courier", ""),
            blacklist = listOf("LMD", "Recruitment Permit", "家具", "招募", "Gavial", "家具零件"),
        )
        val params = Json.parseToJsonElement(config.toTaskParams(ctx).single().params).jsonObject
        fun namesOf(key: String) = params.getValue(key).jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("LMD", "Recruitment Permit"), namesOf("buy_first"))
        assertEquals(listOf("Furniture Part", "招募", "Gavial", "Courier", "Dur-nar"), namesOf("blacklist"))
        assertFalse("buy_first" in Json.parseToJsonElement(empty.toTaskParams(ctx).single().params).jsonObject)
    }
}
