package com.aliothmoon.maameow.data.resource

import android.content.Context
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.activity.ActivityStage
import com.aliothmoon.maameow.data.model.activity.MiniGame
import com.aliothmoon.maameow.data.model.activity.StageActivityInfo
import com.aliothmoon.maameow.utils.i18n.UiText
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.DayOfWeek

class ActivityManagerTest {

    private fun manager(
        context: Context = mockk(relaxed = true),
        itemHelper: ItemHelper = mockk(relaxed = true),
    ) = ActivityManager(
        context = context,
        chainState = mockk(relaxed = true),
        itemHelper = itemHelper,
    )

    @Suppress("UNCHECKED_CAST")
    private fun <T> ActivityManager.setFlow(field: String, value: T) = apply {
        val f = ActivityManager::class.java.getDeclaredField(field).apply { isAccessible = true }
        (f.get(this) as MutableStateFlow<T>).value = value
    }

    // ==================== 按客户端加载 ====================
    // 同一份 StageActivityV2.json 按客户端取各自那段，切客户端不残留上一个的活动

    private val loader by lazy { manager() }

    private fun open(stage: String) = loader.isStageOpen(stage, DayOfWeek.MONDAY)

    @Test
    fun switchingClientProjectsItsOwnSection() {
        loader.load("YoStarJP", ACTIVITY_JSON)
        assertFalse(open("YW-6"))

        loader.load("Official", ACTIVITY_JSON)
        assertTrue(open("YW-6"))
    }

    @Test
    fun missingSectionDropsPreviousClientStages() {
        loader.load("Official", ACTIVITY_JSON)
        loader.load("YoStarKR", ACTIVITY_JSON)

        assertFalse(open("YW-6"))
        assertTrue(loader.activityStages.value.isEmpty())
    }

    /** Core 版本不够也保留关卡，同 WPF */
    @Test
    fun lowCoreVersionStage_isKeptWithoutDrop() {
        mockkObject(MaaCoreVersion)
        try {
            every { MaaCoreVersion.meetsMinimumRequired(any(), any()) } answers { firstArg<String?>() != "v99.0.0" }
            loader.load("Official", ACTIVITY_JSON.replace("\"YW\": {", "\"YW\": { \"MinimumRequired\": \"v99.0.0\","))

            val stage = loader.activityStages.value.single()
            assertEquals("YW-6", stage.value)
            assertEquals("v99.0.0", stage.unmetCoreVersion)
            assertNull(stage.drop)
            assertTrue(open("YW-6"))
        } finally {
            unmockkObject(MaaCoreVersion)
        }
    }

    @Test
    fun noCacheYet_permanentStagesStillOpen() {
        loader.load("Official", null)

        assertTrue(open("1-7"))
        assertFalse(open("YW-6"))
    }

    // ==================== 活动关 ====================

    /** 热更只列了 YW-6，手输的其它普通关与复刻代理跟着活动开放 */
    @Test
    fun unlistedSideStoryStages_followTheActivityWithTheSamePrefix() {
        loader.load("Official", ACTIVITY_JSON)
        listOf("YW-1", "yw-8", "SSReopen-YW").forEach { assertTrue(it, open(it)) }
        listOf("UR-5", "SSReopen-UR").forEach { assertFalse(it, open(it)) }
        assertFalse(loader.isPermanentStage("SSReopen-YW"))

        loader.load("Official", ACTIVITY_JSON.replace("2099/01/01", "2001/01/01"))
        listOf("YW-6", "YW-1", "SSReopen-YW").forEach { assertFalse(it, open(it)) }
    }

    /** 热更可能只给复刻代理入口 */
    @Test
    fun sideStoryStages_canFollowTheReopenEntry() {
        loader.load(
            "Official",
            ACTIVITY_JSON.replace("\"Value\": \"YW-6\"", "\"Value\": \"SSReopen-YW\""),
        )
        assertTrue(open("YW-6"))
    }

    @Test
    fun openActivity_winsOverAnExpiredOneWithTheSamePrefix() {
        val open = sideStory.copy(name = "复刻", utcExpireTime = threeDaysLater)
        val expired = sideStory.copy(name = "首次", utcExpireTime = 1L)
        val stages = mapOf(
            "SSReopen-TA" to MergedStageInfo(code = "SSReopen-TA", displayName = "", activity = open),
            "TA-EX" to MergedStageInfo(code = "TA-EX", displayName = "", activity = expired),
        )
        listOf(stages.entries.toList(), stages.entries.reversed()).forEach { entries ->
            val info = manager().setFlow("_stages", entries.associate { it.key to it.value }).getStageInfo("TA-3")
            assertEquals(open, info.activity)
        }
    }

    /** 数字与字符串都有可能下发，非正数当没有 */
    @Test
    fun orundumEfficiency_acceptsNumbersAndNumericStrings() {
        fun parsed(raw: String): String? {
            loader.load("Official", ACTIVITY_JSON.replace("\"30063\"", "\"30063\", \"OrundumEfficiency\": $raw"))
            return loader.getStageInfo("YW-6").orundumEfficiency?.toPlainString()
        }
        assertEquals("1.09", parsed("1.09"))
        assertEquals("1.10", parsed("\"1.10\""))
        listOf("0", "-1", "\"\"", "null", "{}").forEach { assertNull(it, parsed(it)) }
    }

    @Test
    fun orundumEfficiency_replacesDropInTips() {
        every { tipsContext.getString(R.string.panel_fight_stage_tip_orundum_efficiency, any()) } answers {
            "${secondArg<Array<Any?>>()[0]} 合成玉/理智"
        }
        val stage = MergedStageInfo(
            code = "TA-1", displayName = "TA-1", activity = sideStory,
            drop = "30011", orundumEfficiency = BigDecimal("1.10"),
        )
        assertEquals(
            listOf("｢测试活动｣ 剩余天数: 3", "TA-1: 1.1 合成玉/理智"),
            tipsManager(mapOf("TA-1" to stage)).getStageTips(DayOfWeek.MONDAY),
        )
    }

    // ==================== 资源关 ====================

    @Test
    fun numberedResourceStage_followsItsSeriesOpenDays() {
        loader.load("Official", null)

        listOf("CE", "CE-1", "CE-6").forEach {
            assertFalse(it, loader.isStageOpen(it, DayOfWeek.MONDAY))
            assertTrue(it, loader.isStageOpen(it, DayOfWeek.TUESDAY))
        }
        assertTrue(open("LS-5"))
        // 没有这一关，按过期活动处理
        assertFalse(open("CA-6"))
    }

    @Test
    fun resourceCollection_opensNumberedAndPrefixStages() {
        loader.load("Official", RESOURCE_COLLECTION_JSON)

        listOf("CE", "CE-5", "AP-5", "PR-C-1").forEach {
            assertTrue(it, DayOfWeek.entries.all { day -> loader.isStageOpen(it, day) })
        }
    }

    // ==================== 常驻判定 ====================

    /**
     * [ActivityManager.isPermanentStage] 单测。
     *
     * 常驻判定 = `openDays 为空 && (activity == null || activity.isResourceCollection)`，
     * 迁移自 WPF FightSettingsUserControlModel.IsPermanentStage。覆盖：
     * 无周期/无活动、每日资源本、周期资源本、限时活动、当前·上次（空串）、字典外过期活动关卡。
     */
    private val permanent by lazy {
        val resourceCollection = StageActivityInfo(
            name = "资源收集", tip = "", utcStartTime = 0L, utcExpireTime = 0L,
            isResourceCollection = true,
        )
        val limitedActivity = StageActivityInfo(
            name = "限时活动", tip = "", utcStartTime = 0L, utcExpireTime = Long.MAX_VALUE,
            isResourceCollection = false,
        )
        manager().setFlow(
            "_stages",
            mapOf(
                // 常驻主线：无周期限制、无活动
                "1-7" to MergedStageInfo(code = "1-7", displayName = "1-7"),
                // 每日资源本：无周期限制、活动为资源收集
                "LS" to MergedStageInfo(code = "LS", displayName = "LS", activity = resourceCollection),
                // 周期资源本：有周期限制（即便活动为资源收集，也非常驻）
                "CE" to MergedStageInfo(
                    code = "CE", displayName = "CE",
                    openDays = listOf(DayOfWeek.TUESDAY, DayOfWeek.THURSDAY, DayOfWeek.SATURDAY, DayOfWeek.SUNDAY),
                    activity = resourceCollection,
                ),
                // 限时活动关卡：无周期限制，但活动为限时（非资源收集）
                "SW-9" to MergedStageInfo(code = "SW-9", displayName = "SW-9", activity = limitedActivity),
            ),
        )
    }

    @Test
    fun permanentMainlineStage_isPermanent() {
        assertTrue(permanent.isPermanentStage("1-7"))
    }

    @Test
    fun dailyResourceStage_isPermanent() {
        assertTrue(permanent.isPermanentStage("LS"))
        assertTrue(permanent.isPermanentStage("LS-6"))
    }

    @Test
    fun periodicResourceStage_isNotPermanent() {
        assertFalse(permanent.isPermanentStage("CE"))
        assertFalse(permanent.isPermanentStage("CE-6"))
    }

    @Test
    fun limitedActivityStage_isNotPermanent() {
        assertFalse(permanent.isPermanentStage("SW-9"))
    }

    @Test
    fun currentOrLastStage_emptyCode_isPermanent() {
        // 空串经 getStageInfo fallback 后无周期、无活动 → 视为常驻（当前/上次同样会阻断备选）
        assertTrue(permanent.isPermanentStage(""))
    }

    @Test
    fun unknownExpiredActivityStage_isNotPermanent() {
        // 字典外、匹配 "XX-N" 的过期活动关卡 → getStageInfo 赋予一个非资源收集活动 → 非常驻
        assertFalse(permanent.isPermanentStage("UR-5"))
    }

    // ==================== 关卡显示名 ====================
    // 关卡代码 → 显示名，剿灭等底层代码不得原样露出

    private val named by lazy {
        val context = mockk<Context> {
            every { getString(any<Int>()) } answers { "res:${firstArg<Int>()}" }
        }
        manager(context = context).setFlow(
            "_activityStages",
            listOf(ActivityStage(display = "YW-8", value = "YW-8", activityKey = "act")),
        )
    }

    @Test
    fun blank_isCurrentOrLast() {
        assertEquals("res:${R.string.panel_fight_stage_reset_current}", named.getStageDisplayName(""))
    }

    @Test
    fun annihilationCodes_useLocalizedNames() {
        assertEquals(
            "res:${R.string.panel_fight_annihilation_current}",
            named.getStageDisplayName("Annihilation"),
        )
        assertEquals(
            "res:${R.string.panel_fight_annihilation_outskirts}",
            named.getStageDisplayName("LungmenOutskirts@Annihilation"),
        )
    }

    @Test
    fun permanentAndActivityStages_resolve_unknownFallsBackToCode() {
        assertEquals("res:${R.string.panel_fight_stage_name_ce}", named.getStageDisplayName("CE"))
        assertEquals("CE-6", named.getStageDisplayName("CE-6"))
        assertEquals("YW-8", named.getStageDisplayName("YW-8"))
        assertEquals("16-14", named.getStageDisplayName("16-14"))
    }

    // ==================== 关卡提示 ====================
    // [ActivityManager.getStageTips] 文本契约，对齐 WPF StageManager.GetStageTips

    private val tipsContext by lazy {
        mockk<Context> {
            every { getString(R.string.panel_fight_stage_tip_inventory) } returns "库存"
            every { getString(R.string.panel_fight_activity_days_left_open) } returns "剩余天数: "
            every { getString(R.string.panel_fight_activity_less_than_one_day) } returns "不到 1 天"
            every { getString(R.string.panel_fight_stage_tip_affiliated_mini_game, any()) } answers {
                "小工具→牛杂→${secondArg<Array<Any?>>()[0]}"
            }
        }
    }

    private val itemHelper by lazy {
        mockk<ItemHelper> {
            every { getItemInfo("30011") } returns ItemInfo(id = "30011", name = "源岩")
            every { getItemInfo("99999") } returns null
        }
    }

    private val threeDaysLater = System.currentTimeMillis() + 3L * 24 * 60 * 60 * 1000 + 60_000

    private val sideStory = StageActivityInfo(
        name = "测试活动", tip = "", utcStartTime = 0L, utcExpireTime = threeDaysLater,
    )

    private fun tipsManager(
        stages: Map<String, MergedStageInfo>,
        miniGames: List<MiniGame> = emptyList(),
    ) = manager(context = tipsContext, itemHelper = itemHelper)
        .setFlow("_stages", stages)
        .setFlow("_miniGames", miniGames)

    @Test
    fun activityLine_usesLocalizedDaysLeft() {
        val tips = tipsManager(
            mapOf("TA-1" to MergedStageInfo(code = "TA-1", displayName = "TA-1", activity = sideStory))
        ).getStageTips(DayOfWeek.MONDAY)
        assertEquals(listOf("｢测试活动｣ 剩余天数: 3"), tips)
    }

    @Test
    fun dropLine_appendsInventoryOnlyWhenRecognized() {
        val stages = mapOf(
            "TA-1" to MergedStageInfo(code = "TA-1", displayName = "TA-1", activity = sideStory, drop = "30011"),
        )
        assertEquals(
            listOf("｢测试活动｣ 剩余天数: 3", "TA-1: 源岩"),
            tipsManager(stages).getStageTips(DayOfWeek.MONDAY),
        )
        assertEquals(
            listOf("｢测试活动｣ 剩余天数: 3", "TA-1: 源岩 (库存 42)"),
            tipsManager(stages).getStageTips(DayOfWeek.MONDAY, inventory = mapOf("30011" to 42)),
        )
    }

    @Test
    fun dropLine_fallsBackToItemIdWhenUnknown() {
        val tips = tipsManager(
            mapOf("TA-2" to MergedStageInfo(code = "TA-2", displayName = "TA-2", activity = sideStory, drop = "99999"))
        ).getStageTips(DayOfWeek.MONDAY, inventory = mapOf("99999" to 0))
        assertEquals(listOf("｢测试活动｣ 剩余天数: 3", "TA-2: 99999 (库存 0)"), tips)
    }

    @Test
    fun lowVersionStage_showsVersionTipInsteadOfDrop() {
        every { tipsContext.getString(R.string.panel_fight_stage_tip_low_version, any()) } answers {
            "版本过低，最低需求: ${secondArg<Array<Any?>>()[0]}"
        }
        val tips = tipsManager(
            mapOf(
                "TD-6" to MergedStageInfo(
                    code = "TD-6", displayName = "TD-6", activity = sideStory, unmetCoreVersion = "v6.23.5",
                )
            )
        ).getStageTips(DayOfWeek.MONDAY)
        assertEquals(listOf("｢测试活动｣ 剩余天数: 3", "TD-6: 版本过低，最低需求: v6.23.5"), tips)
    }

    @Test
    fun affiliatedMiniGame_isListedUnderItsActivity_onlyWhenOpen() {
        val open = MiniGame(
            display = UiText.Dynamic("测试小游戏"), value = "MiniGame@Test",
            utcStartTime = 0L, utcExpireTime = Long.MAX_VALUE, activity = "测试活动",
            category = UiText.Empty,
        )
        val closed = open.copy(display = UiText.Dynamic("已结束"), utcStartTime = 1L, utcExpireTime = 2L)
        val other = open.copy(display = UiText.Dynamic("别的活动"), activity = "别的活动")
        val tips = tipsManager(
            mapOf("TA-1" to MergedStageInfo(code = "TA-1", displayName = "TA-1", activity = sideStory)),
            miniGames = listOf(open, closed, other),
        ).getStageTips(DayOfWeek.MONDAY)
        assertEquals(listOf("｢测试活动｣ 剩余天数: 3", "小工具→牛杂→测试小游戏"), tips)
    }

    /** CA / PR-x-1 这类带分组库存的常驻关（openDays 为空 = 每天开放） */
    private fun groupedStage(
        code: String = "CA",
        groups: List<List<String>> = listOf(listOf("3301", "3302", "3303")),
    ) = MergedStageInfo(code = code, displayName = code, dropGroups = groups)

    @Test
    fun dropGroupLine_unsyncedShowsDashesForUnknownItems() {
        assertEquals(
            emptyList<String>(),
            tipsManager(mapOf("CA" to groupedStage())).getStageTips(DayOfWeek.MONDAY),
        )
        assertEquals(
            listOf(" (库存 -- & -- & 7)"),
            tipsManager(mapOf("CA" to groupedStage()))
                .getStageTips(DayOfWeek.MONDAY, inventory = mapOf("3303" to 7)),
        )
    }

    @Test
    fun dropGroupLine_fillsMissingItemsWithZeroAfterSync() {
        val tips = tipsManager(mapOf("CA" to groupedStage()))
            .getStageTips(DayOfWeek.MONDAY, inventory = mapOf("3303" to 7), hasSyncedInventory = true)
        assertEquals(listOf(" (库存 0 & 0 & 7)"), tips)
    }

    @Test
    fun dropGroupLine_staysVisibleWhenEveryItemIsZeroAfterSync() {
        val tips = tipsManager(mapOf("CA" to groupedStage()))
            .getStageTips(DayOfWeek.MONDAY, hasSyncedInventory = true)
        assertEquals(listOf(" (库存 0 & 0 & 0)"), tips)
    }

    /** 常驻关卡提示走字符串资源，随界面语言切换（issue #281） */
    @Test
    fun permanentStageTip_isResolvedFromResources() {
        every { tipsContext.getString(R.string.panel_fight_stage_tip_ce) } returns "CE: LMD"
        val tips = tipsManager(
            mapOf(
                "CE" to MergedStageInfo(
                    code = "CE", displayName = "CE", tipRes = R.string.panel_fight_stage_tip_ce,
                )
            )
        ).getStageTips(DayOfWeek.MONDAY)
        assertEquals(listOf("CE: LMD"), tips)
    }

    private fun weightedTips(inventory: Map<String, Int>, hasSynced: Boolean = true): List<String> {
        every { tipsContext.getString(R.string.panel_fight_stage_tip_ce) } returns "CE: 龙门币"
        every { tipsContext.getString(R.string.panel_fight_stage_tip_ls) } returns "LS: 经验"
        val stages = PermanentStages.STAGES.filter { it.code == "CE" || it.code == "LS" }.associate {
            it.code to MergedStageInfo(
                code = it.code, displayName = it.code, tipRes = it.tipRes, weightedDrops = it.weightedDrops,
            )
        }
        return tipsManager(stages).getStageTips(DayOfWeek.MONDAY, inventory, hasSynced)
    }

    /** 上游 v6.24.0-beta.2：作战记录按经验值折算汇总 */
    @Test
    fun weightedInventory_isConvertedAndAppendedToTip() {
        assertEquals(
            listOf("CE: 龙门币 (库存 9999)", "LS: 经验 (库存 3600)"),
            weightedTips(mapOf("4001" to 9999, "2001" to 1, "2002" to 1, "2003" to 1, "2004" to 1)),
        )
        // 只识别到部分作战记录时按已有的算
        assertEquals(
            listOf("CE: 龙门币 (库存 0)", "LS: 经验 (库存 4000)"),
            weightedTips(mapOf("4001" to 0, "2004" to 2)),
        )
    }

    /** 龙门币单独识别，失败时 Core 照样报识别完成，补 0 会误报 */
    @Test
    fun weightedInventory_isHiddenWhenNothingRecognized_evenAfterSync() {
        assertEquals(listOf("CE: 龙门币", "LS: 经验"), weightedTips(mapOf("3303" to 7)))
    }

    @Test
    fun weightedInventory_isAbbreviatedFromTenThousand() {
        assertEquals(
            listOf("CE: 龙门币 (库存 10k)", "LS: 经验 (库存 12.3M)"),
            weightedTips(mapOf("4001" to 10_000, "2004" to 6_125)),
        )
        // 权重相乘会超出 Int
        assertEquals(
            listOf("CE: 龙门币 (库存 999.9k)", "LS: 经验 (库存 4B)"),
            weightedTips(mapOf("4001" to 999_900, "2004" to 2_000_000)),
        )
    }

    @Test
    fun dropGroupLine_joinsItemsWithAmpersandAndGroupsWithSlash() {
        val tips = tipsManager(
            mapOf("PR-A-1" to groupedStage("PR-A-1", listOf(listOf("3261", "3231"), listOf("3262", "3232"))))
        ).getStageTips(DayOfWeek.MONDAY, inventory = mapOf("3261" to 3), hasSyncedInventory = true)
        assertEquals(listOf(" (库存 3 & 0 / 0 & 0)"), tips)
    }

    private companion object {
        val RESOURCE_COLLECTION_JSON = """
            {
              "Official": {
                "resourceCollection": {
                  "Tip": "资源收集", "TimeZone": 8,
                  "UtcStartTime": "2000/01/01 00:00:00", "UtcExpireTime": "2099/01/01 00:00:00"
                }
              }
            }
        """.trimIndent()
        val ACTIVITY_JSON = """
            {
              "Official": {
                "sideStoryStage": {
                  "YW": {
                    "Activity": {
                      "Tip": "", "StageName": "测试活动", "TimeZone": 8,
                      "UtcStartTime": "2000/01/01 00:00:00", "UtcExpireTime": "2099/01/01 00:00:00"
                    },
                    "Stages": [{ "Display": "YW-6", "Value": "YW-6", "Drop": "30063" }]
                  }
                }
              },
              "YoStarJP": { "sideStoryStage": {} }
            }
        """.trimIndent()
    }
}
