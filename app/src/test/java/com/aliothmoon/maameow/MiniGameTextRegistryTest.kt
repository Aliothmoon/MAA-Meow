package com.aliothmoon.maameow

import com.aliothmoon.maameow.data.resource.MiniGameTextRegistry
import com.aliothmoon.maameow.utils.i18n.UiText
import org.junit.Assert.assertEquals
import org.junit.Test

class MiniGameTextRegistryTest {

    @Test
    fun resolveDisplay_prefersLocalizedKey_overInlineApiText() {
        // 线上 PF 条目同时带内联中文 Display 和 DisplayKey，必须命中本地化资源
        val result = MiniGameTextRegistry.resolveDisplay(
            display = "阵地足球锦标赛",
            displayKey = "Toolbox.MiniGame.PF",
            value = "MiniGame@PF@Begin"
        )
        assertEquals(UiText.Resource(R.string.mini_game_name_pf), result)
    }

    @Test
    fun resolveDisplay_unknownKey_fallsBackToInlineApiText() {
        val result = MiniGameTextRegistry.resolveDisplay(
            display = "未来的新活动",
            displayKey = "Toolbox.MiniGame.FutureUnknown",
            value = "MiniGame@FutureUnknown@Begin"
        )
        assertEquals(UiText.Dynamic("未来的新活动"), result)
    }

    @Test
    fun resolveDisplay_valueOnly_usesValueMapping() {
        val result = MiniGameTextRegistry.resolveDisplay(
            display = null,
            displayKey = null,
            value = "SS@Store@Begin"
        )
        assertEquals(UiText.Resource(R.string.mini_game_name_ss_store), result)
    }

    @Test
    fun resolveTip_prefersLocalizedKey_overInlineApiText() {
        val result = MiniGameTextRegistry.resolveTip(
            tip = "API 内联中文提示",
            tipKey = "Toolbox.MiniGame.PF.Tip",
            display = UiText.Dynamic("阵地足球锦标赛"),
            displayKey = "Toolbox.MiniGame.PF",
            value = "MiniGame@PF@Begin"
        )
        assertEquals(UiText.Resource(R.string.mini_game_tip_pf), result)
    }

    @Test
    fun resolveTip_unknownKey_fallsBackToInlineApiText() {
        val result = MiniGameTextRegistry.resolveTip(
            tip = "API 内联中文提示",
            tipKey = "Toolbox.MiniGame.FutureUnknown.Tip",
            display = UiText.Dynamic("未来的新活动"),
            displayKey = "Toolbox.MiniGame.FutureUnknown",
            value = "MiniGame@FutureUnknown@Begin"
        )
        assertEquals(UiText.Dynamic("API 内联中文提示"), result)
    }

    @Test
    fun resolveTip_noTipSources_fallsBackToDisplay() {
        val display = UiText.Dynamic("未来的新活动")
        val result = MiniGameTextRegistry.resolveTip(
            tip = null,
            tipKey = null,
            display = display,
            displayKey = null,
            value = "MiniGame@FutureUnknown@Begin"
        )
        assertEquals(display, result)
    }

    @Test
    fun resolveDisplay_interactiveExhibition_usesLocalizedName() {
        // 上游 v6.17.0-beta.2 新增的奇象巡展，没登记会直接把 Key 显示到界面上
        assertEquals(
            UiText.Resource(R.string.mini_game_name_interactive_exhibition),
            MiniGameTextRegistry.resolveDisplay(
                display = "奇象巡展-找未收录生物",
                displayKey = "Toolbox.MiniGame.InteractiveExhibition",
                value = "MiniGame@InteractiveExhibition@Begin"
            )
        )
    }

    @Test
    fun resolveTip_interactiveExhibition_usesLocalizedTip() {
        assertEquals(
            UiText.Resource(R.string.mini_game_tip_interactive_exhibition),
            MiniGameTextRegistry.resolveTip(
                tip = "API 内联中文提示",
                tipKey = "Toolbox.MiniGame.InteractiveExhibition.Tip",
                display = UiText.Dynamic("奇象巡展-找未收录生物"),
                displayKey = "Toolbox.MiniGame.InteractiveExhibition",
                value = "MiniGame@InteractiveExhibition@Begin"
            )
        )
    }

    @Test
    fun resolveCursedRelic_usesLocalizedText() {
        // 上游 v6.18.0 新增的刷傀影维多利亚皇冠
        val display = MiniGameTextRegistry.resolveDisplay(
            display = "刷傀影维多利亚皇冠",
            displayKey = "Toolbox.MiniGame.CursedRelic",
            value = "MiniGame@CursedRelic@Begin"
        )
        assertEquals(UiText.Resource(R.string.mini_game_name_cursed_relic), display)
        assertEquals(
            UiText.Resource(R.string.mini_game_tip_cursed_relic),
            MiniGameTextRegistry.resolveTip(
                tip = null,
                tipKey = "Toolbox.MiniGame.CursedRelic.Tip",
                display = display,
                displayKey = "Toolbox.MiniGame.CursedRelic",
                value = "MiniGame@CursedRelic@Begin"
            )
        )
    }

    @Test
    fun resolveLiveTxwyEntries_useLocalizedText() {
        // 上游 v6.21.0-beta.2 起 API 下发 Toolbox.MiniGame.* 点分键，取自线上台服条目
        val spa = MiniGameTextRegistry.resolveDisplay(
            display = "衛戍協議：盟約",
            displayKey = "Toolbox.MiniGame.SPA",
            value = "MiniGame@SPA@Begin"
        )
        assertEquals(UiText.Resource(R.string.mini_game_name_spa), spa)
        assertEquals(
            UiText.Resource(R.string.mini_game_tip_spa),
            MiniGameTextRegistry.resolveTip(
                tip = null,
                tipKey = "Toolbox.MiniGame.SPA.Tip",
                display = spa,
                displayKey = "Toolbox.MiniGame.SPA",
                value = "MiniGame@SPA@Begin"
            )
        )

        val ivyVine = MiniGameTextRegistry.resolveDisplay(
            display = "爭鋒頻道：綠藤城",
            displayKey = "Toolbox.MiniGame.All.IvyVine",
            value = "MiniGame@ALL@GreenGrass@IvyVine@Begin"
        )
        assertEquals(UiText.Resource(R.string.mini_game_name_all_ivy_vine), ivyVine)
        assertEquals(
            UiText.Resource(R.string.mini_game_tip_all_duel_channel),
            MiniGameTextRegistry.resolveTip(
                tip = null,
                tipKey = "Toolbox.MiniGame.All.IvyVine.Tip",
                display = ivyVine,
                displayKey = "Toolbox.MiniGame.All.IvyVine",
                value = "MiniGame@ALL@GreenGrass@IvyVine@Begin"
            )
        )
    }

    @Test
    fun resolveWartimePressCommittee_liveOfficialEntry() {
        // 上游 v6.21.1 新增，v6.23.1 任务改名 MiniGame@TL；线上条目只带 DisplayKey + 内联 Tip，无 TipKey
        val display = MiniGameTextRegistry.resolveDisplay(
            display = "TL-战时新闻委员会",
            displayKey = "Toolbox.MiniGame.TL.WartimePressCommittee",
            value = "MiniGame@TL@Begin"
        )
        assertEquals(UiText.Resource(R.string.mini_game_name_tl_wartime_press_committee), display)
        assertEquals(
            UiText.Dynamic("API 内联中文提示"),
            MiniGameTextRegistry.resolveTip(
                tip = "API 内联中文提示",
                tipKey = null,
                display = display,
                displayKey = "Toolbox.MiniGame.TL.WartimePressCommittee",
                value = "MiniGame@TL@Begin"
            )
        )
        assertEquals(
            UiText.Resource(R.string.mini_game_tip_tl_wartime_press_committee),
            MiniGameTextRegistry.resolveTip(
                tip = null,
                tipKey = null,
                display = display,
                displayKey = "Toolbox.MiniGame.TL.WartimePressCommittee",
                value = "MiniGame@TL@Begin"
            )
        )
        assertEquals(
            UiText.Resource(R.string.mini_game_name_tl_wartime_press_committee),
            MiniGameTextRegistry.resolveDisplay(display = null, displayKey = null, value = "MiniGame@TL@Begin")
        )
        assertEquals(
            UiText.Resource(R.string.mini_game_tip_tl_wartime_press_committee),
            MiniGameTextRegistry.resolveTip(
                tip = null,
                tipKey = null,
                display = UiText.Empty,
                displayKey = null,
                value = "MiniGame@TL@Begin"
            )
        )
    }

    @Test
    fun resolveTip_noTipKey_usesDisplayKeyDotTipConvention() {
        assertEquals(
            UiText.Resource(R.string.mini_game_tip_rm_1),
            MiniGameTextRegistry.resolveTip(
                tip = null,
                tipKey = null,
                display = UiText.Dynamic("次生预案 RM-1"),
                displayKey = "Toolbox.MiniGame.RM1",
                value = "MiniGame@Unmapped@Begin"
            )
        )
    }

    @Test
    fun resolveTip_unknownDisplayKey_fallsBackToValueMapping() {
        // 约定键查不到时继续走 Value 映射，不能直接退化成显示名
        assertEquals(
            UiText.Resource(R.string.mini_game_tip_spa),
            MiniGameTextRegistry.resolveTip(
                tip = null,
                tipKey = null,
                display = UiText.Dynamic("衛戍協議：盟約"),
                displayKey = "MiniGame@SPA",
                value = "MiniGame@SPA@Begin"
            )
        )
    }

    @Test
    fun resolveCategory_dottedKey_usesLocalizedText() {
        assertEquals(
            UiText.Resource(R.string.mini_game_category_permanent_feature),
            MiniGameTextRegistry.resolveCategory(
                category = "常驻功能",
                categoryKey = "Toolbox.MiniGame.Category.PermanentFeature"
            )
        )
    }

    @Test
    fun resolveDisplay_strongholdProtocolKeyAndValue_mapToSpaName() {
        assertEquals(
            UiText.Resource(R.string.mini_game_name_spa),
            MiniGameTextRegistry.resolveDisplay(
                display = null,
                displayKey = "Toolbox.MiniGame.StrongholdProtocol",
                value = "StrongholdProtocol@Farm@Begin"
            )
        )
        assertEquals(
            UiText.Resource(R.string.mini_game_name_spa),
            MiniGameTextRegistry.resolveDisplay(
                display = null,
                displayKey = null,
                value = "StrongholdProtocol@Farm@Begin"
            )
        )
    }

    @Test
    fun resolveTip_allEmpty_returnsEmptyTip() {
        val result = MiniGameTextRegistry.resolveTip(
            tip = null,
            tipKey = null,
            display = UiText.Empty,
            displayKey = null,
            value = null
        )
        assertEquals(MiniGameTextRegistry.EMPTY_TIP, result)
    }

    /** v6.24.0 新增的两项牛杂，热更以 Key 下发 */
    @Test
    fun monthlyStoreEntries_resolveByKeyAndByValue() {
        listOf(
            Triple(
                "Toolbox.MiniGame.Name.YellowTicketModuleDataBlock",
                "YellowTicketModuleDataBlock@Store@Begin",
                R.string.mini_game_name_yellow_ticket_module to R.string.mini_game_tip_yellow_ticket_module,
            ),
            Triple(
                "Toolbox.MiniGame.Name.RedTicketStore",
                "Monthly@RedTicket@Store@Begin",
                R.string.mini_game_name_red_ticket_store to R.string.mini_game_tip_red_ticket_store,
            ),
        ).forEach { (key, value, texts) ->
            val name = UiText.Resource(texts.first)
            assertEquals(name, MiniGameTextRegistry.resolveDisplay("内联", key, value))
            assertEquals(name, MiniGameTextRegistry.resolveDisplay(null, null, value))
            val tip = UiText.Resource(texts.second)
            assertEquals(tip, MiniGameTextRegistry.resolveTip("内联", "$key.Tip", name, key, value))
            assertEquals(tip, MiniGameTextRegistry.resolveTip(null, null, name, null, value))
        }
    }
}
