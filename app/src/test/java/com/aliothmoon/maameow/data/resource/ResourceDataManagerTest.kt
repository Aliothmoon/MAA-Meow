package com.aliothmoon.maameow.data.resource

import com.aliothmoon.maameow.domain.models.GameMetadataKey
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ResourceDataManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val resourceDir by lazy { tempFolder.newFolder("resource") }

    private val manager by lazy {
        ResourceDataManager(dirBackedFileSystem(resourceDir))
    }

    private fun write(path: String, text: String) {
        File(resourceDir, path).apply {
            parentFile!!.mkdirs()
            writeText(text)
        }
    }

    // ==================== 升变阿米娅 ====================
    // 上游 #18190 去掉了升变阿米娅的职业后缀，旧配置里存的带后缀名要能落回本体

    private fun loadAmiya(): ResourceDataManager {
        write(
            "battle_data.json",
            """
            {
              "chars": {
                "char_002_amiya": { "name": "阿米娅", "name_en": "Amiya", "profession": "CASTER", "rarity": 5 },
                "char_1001_amiya2": { "name": "阿米娅", "name_en": "Amiya", "profession": "WARRIOR", "rarity": 5 },
                "char_197_poca": { "name": "早露", "name_en": "Rosa", "profession": "SNIPER", "rarity": 6 }
              }
            }
            """.trimIndent()
        )
        return manager.also { runBlocking { it.load() } }
    }

    @Test
    fun duplicateAmiyaNameResolvesToTheCasterOriginal() {
        val manager = loadAmiya()

        assertEquals("char_002_amiya", manager.getCharacterByNameOrAlias("阿米娅")?.id)
    }

    @Test
    fun legacyMorphSuffixFallsBackToTheBaseOperator() {
        val manager = loadAmiya()

        assertEquals("阿米娅", manager.getCharacterByNameOrAlias("阿米娅-WARRIOR")?.name)
        assertEquals("阿米娅", manager.getCharacterByNameOrAlias("阿米娅-MEDIC")?.name)
        assertEquals("Amiya", manager.getCharacterByNameOrAlias("Amiya-MEDIC")?.nameEn)
    }

    @Test
    fun anUnknownNameStaysUnknownEvenWithAMorphSuffix() {
        val manager = loadAmiya()

        assertNull(manager.getCharacterByNameOrAlias("不存在的干员-WARRIOR"))
        assertNull(manager.getCharacterByNameOrAlias("-WARRIOR"))
    }

    // ==================== 加载与重解 ====================
    // 干员表与地图只随资源版本重解，切语言或客户端只重做投影

    private fun writeBattleData(vararg names: Pair<String, String>) {
        val chars = names.joinToString(",") { (id, name) ->
            """"$id": { "name": "$name", "name_en": "${name}_en", "profession": "CASTER", "rarity": 6 }"""
        }
        write("battle_data.json", """{ "chars": { $chars } }""")
    }

    @Test
    fun languageSwitchReusesParsedBattleData() = runBlocking {
        writeBattleData("char_001_alpha" to "甲")
        manager.load("Official", "zh-cn", revision = 0)

        // 同版本内文件不会变，这里改它只为看出有没有重读
        writeBattleData("char_002_beta" to "乙")
        manager.load("Official", "en-us", revision = 0)

        val snapshot = manager.snapshot.value
        assertEquals(GameMetadataKey("Official", "en-us", 0), snapshot.key)
        assertEquals(setOf("char_001_alpha"), snapshot.characters.keys)
        assertEquals(setOf("甲_en", "甲"), snapshot.characterNames)
    }

    @Test
    fun revisionChangeReparses() = runBlocking {
        writeBattleData("char_001_alpha" to "甲")
        manager.load("Official", "zh-cn", revision = 0)

        writeBattleData("char_002_beta" to "乙")
        manager.load("Official", "zh-cn", revision = 1)

        assertEquals(setOf("char_002_beta"), manager.characters.value.keys)
        assertEquals("乙", manager.getCharacterByNameOrAlias("乙")?.name)
    }

    @Test
    fun missingBattleDataFailsLoadAndIsRetried() = runBlocking {
        val error = runCatching { manager.load("Official", "zh-cn", revision = 0) }.exceptionOrNull()
        assertTrue("干员表读空必须让本次加载失败，否则同一 key 不再重试", error is IllegalStateException)
        assertEquals(emptyMap<String, CharacterInfo>(), manager.characters.value)

        writeBattleData("char_001_alpha" to "甲")
        manager.load("Official", "zh-cn", revision = 0)

        assertEquals(setOf("char_001_alpha"), manager.characters.value.keys)
    }

    // ==================== 肉鸽开局干员 ====================
    // 肉鸽推荐开局干员依赖干员索引，首次加载就要按客户端过滤并本地化

    private fun roguelikeManager(): ResourceDataManager {
        write(
            "battle_data.json",
            """
            {
              "chars": {
                "char_001_alpha": { "name": "甲", "name_en": "Alpha", "profession": "CASTER", "rarity": 6 },
                "char_002_beta": { "name": "乙", "name_en": "Beta", "name_en_unavailable": true, "profession": "SNIPER", "rarity": 6 }
              }
            }
            """.trimIndent()
        )
        write(
            "roguelike/Sami/recruitment.json",
            """
            {"priority":[{"opers":[
              {"name":"甲","is_start":true},
              {"name":"乙","is_start":true},
              {"name":"丙","is_start":false},
              {"name":"未收录","is_start":true}
            ]}]}
            """.trimIndent()
        )
        return manager
    }

    @Test
    fun globalClientFiltersUnavailableAndLocalizesOnFirstLoad() {
        val manager = roguelikeManager()

        runBlocking { manager.load("YoStarEN", "en-us") }

        assertEquals(listOf("Alpha", "未收录"), manager.roguelikeCoreCharacters.value["Sami"])
    }

    @Test
    fun officialClientKeepsEveryStartingOperator() {
        val manager = roguelikeManager()

        runBlocking { manager.load("Official", "zh-cn") }

        assertEquals(listOf("甲", "乙", "未收录"), manager.roguelikeCoreCharacters.value["Sami"])
    }

    // ==================== 卫戍协议推荐干员 ====================
    // 卫戍协议刷角标说明里的推荐干员，对齐 WPF GetRegulationBadgeTip

    private fun strongholdManager(purchase: String?): ResourceDataManager {
        write(
            "battle_data.json",
            """
            {
              "chars": {
                "char_001_alpha": { "name": "甲", "name_en": "Alpha", "profession": "CASTER", "rarity": 6 },
                "char_002_beta": { "name": "乙", "name_en": "Beta", "profession": "SNIPER", "rarity": 6 }
              }
            }
            """.trimIndent()
        )
        purchase?.let { write("stronghold_protocol/regulation/purchase.json", it) }
        return manager
    }

    @Test
    fun priorityKeepsOrder_localizes_andSkipsUnknownIds() {
        val manager = strongholdManager(
            """
            {"priority":[
              {"id":"char_002_beta"},
              {"id":"char_999_missing","squad":true},
              {"id":"char_001_alpha","squad":true}
            ]}
            """.trimIndent()
        )

        runBlocking { manager.load("Official", "en-us") }

        assertEquals(listOf("Alpha"), manager.strongholdPriority.value.squad)
        assertEquals(listOf("Beta", "Alpha"), manager.strongholdPriority.value.shop)
    }

    @Test
    fun missingFile_isEmpty() {
        val manager = strongholdManager(purchase = null)

        runBlocking { manager.load("Official", "zh-cn") }

        assertTrue(manager.strongholdPriority.value.shop.isEmpty())
    }
}
