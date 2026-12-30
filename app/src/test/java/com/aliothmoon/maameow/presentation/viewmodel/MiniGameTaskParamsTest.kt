package com.aliothmoon.maameow.presentation.viewmodel

import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.EventShopPreset
import com.aliothmoon.maameow.data.model.ReclamationConfig
import com.aliothmoon.maameow.data.model.StrongholdProtocolConfig
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.resource.ActivityManager
import com.aliothmoon.maameow.data.resource.StrongholdPriority
import com.aliothmoon.maameow.domain.service.MaaCompositionService
import com.aliothmoon.maameow.maa.task.MaaTaskParams
import com.aliothmoon.maameow.maa.task.MaaTaskType
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** 牛杂任务参数；活动商店黑名单（上游 v6.19.0-beta.1）走 params.event_shop.blacklist，对齐 WPF StartEventShop */
class MiniGameTaskParamsTest {

    private val presets = MutableStateFlow(emptySet<EventShopPreset>())
    private val custom = MutableStateFlow("")
    private val headhuntingPermit = MutableStateFlow(true)
    private val moduleDataBlock = MutableStateFlow(false)
    private val reclamation = MutableStateFlow(ReclamationConfig())
    private val stronghold = MutableStateFlow(StrongholdProtocolConfig())
    private val clientType = MutableStateFlow("Official")
    private val testScope = TestScope()
    private val compositionService = mockk<MaaCompositionService>(relaxed = true)
    private val appSettingsManager = mockk<AppSettingsManager> {
        every { eventShopBlacklistPresets } returns presets
        every { eventShopBlacklistCustom } returns custom
        every { yellowTicketHeadhuntingPermit } returns headhuntingPermit
        every { yellowTicketModuleDataBlock } returns moduleDataBlock
        every { reclamationConfig } returns reclamation
        every { strongholdProtocolConfig } returns stronghold
    }

    private val delegate = MiniGameDelegate(
        appContext = mockk(relaxed = true),
        activityManager = mockk<ActivityManager> {
            every { miniGames } returns MutableStateFlow(emptyList())
        },
        compositionService = compositionService,
        scope = testScope,
        achievementRepository = mockk(relaxed = true),
        pixelArt = mockk {
            every { state } returns MutableStateFlow(PixelArtUiState())
        },
        sessionLogger = mockk(relaxed = true),
        appSettingsManager = appSettingsManager,
        clientType = clientType,
        strongholdPriority = MutableStateFlow(StrongholdPriority.EMPTY),
    )

    private fun params() = Json.parseToJsonElement(delegate.buildTaskParams().params).jsonObject

    private fun blacklist() = params().getValue("params").jsonObject
        .getValue("event_shop").jsonObject
        .getValue("blacklist").jsonArray
        .map { it.jsonPrimitive.content }

    @Test
    fun reclamation_isSubmittedAsOwnTaskType_withClientDefaultTool() {
        reclamation.value = ReclamationConfig(theme = "Tales", mode = ReclamationConfig.MODE_PROSPERITY_IN_SAVE)
        clientType.value = "YoStarEN"
        delegate.onTaskSelected("Reclamation")

        val task = delegate.buildTaskParams()

        assertEquals(MaaTaskType.RECLAMATION, task.type)
        val json = Json.parseToJsonElement(task.params).jsonObject
        assertEquals("Tales", json.getValue("theme").jsonPrimitive.content)
        assertEquals(listOf("Glow Stick"), json.getValue("tools_to_craft").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun strongholdProtocol_badge_sendsRegulationParams() {
        stronghold.value = StrongholdProtocolConfig(target = StrongholdProtocolConfig.TARGET_COLOR, runs = 12)
        delegate.onTaskSelected("StrongholdProtocol@Farm@Begin")

        val task = delegate.buildTaskParams()

        assertEquals(MaaTaskType.STRONGHOLD_PROTOCOL, task.type)
        assertEquals(
            Json.parseToJsonElement("""{"mode":"badge","theme":"Regulation","target":6,"runs":12,"attempts":0}"""),
            Json.parseToJsonElement(task.params),
        )
    }

    @Test
    fun strongholdProtocol_score_sendsModeOnly() {
        stronghold.value = StrongholdProtocolConfig(mode = StrongholdProtocolConfig.MODE_SCORE)
        delegate.onTaskSelected("StrongholdProtocol@Farm@Begin")

        assertEquals(Json.parseToJsonElement("""{"mode":"score"}"""), Json.parseToJsonElement(delegate.buildTaskParams().params))
    }

    /** core 对越界 target / runs 直接拒绝追加任务 */
    @Test
    fun strongholdProtocol_outOfRangeValues_areCoerced() {
        stronghold.value = StrongholdProtocolConfig(target = 5, runs = 0)
        delegate.onTaskSelected("StrongholdProtocol@Farm@Begin")

        val json = Json.parseToJsonElement(delegate.buildTaskParams().params).jsonObject
        assertEquals(3, json.getValue("target").jsonPrimitive.content.toInt())
        assertEquals(1, json.getValue("runs").jsonPrimitive.content.toInt())
    }

    /** 失焦写入与立刻点「开始任务」并发时，必须等本次写入落定后再读取参数 */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun strongholdProtocol_onStart_awaitsPendingConfigSave() {
        val gate = CompletableDeferred<Unit>()
        coEvery { appSettingsManager.updateStrongholdProtocolConfig(any()) } coAnswers {
            gate.await()
            val transform = firstArg<(StrongholdProtocolConfig) -> StrongholdProtocolConfig>()
            stronghold.value = transform(stronghold.value)
        }
        val startedTasks = slot<List<MaaTaskParams>>()
        coEvery {
            compositionService.startCopilot(capture(startedTasks), any())
        } returns MaaCompositionService.StartResult.Success("v6.23.0-beta.1")

        delegate.onTaskSelected("StrongholdProtocol@Farm@Begin")
        delegate.onStrongholdProtocolConfigChanged { it.copy(runs = 10) }
        delegate.onStart()
        testScope.runCurrent()

        coVerify(exactly = 0) { compositionService.startCopilot(any(), any()) }

        gate.complete(Unit)
        testScope.advanceUntilIdle()

        coVerify(exactly = 1) { compositionService.startCopilot(any(), any()) }
        val json = Json.parseToJsonElement(startedTasks.captured.single().params).jsonObject
        assertEquals(10, json.getValue("runs").jsonPrimitive.content.toInt())
    }

    @Test
    fun emptyBlacklist_sendsNoParams() {
        val task = delegate.buildTaskParams()

        assertEquals(MaaTaskType.CUSTOM, task.type)
        assertEquals(listOf("SS@Store@Begin"), params().getValue("task_names").jsonArray.map { it.jsonPrimitive.content })
        assertFalse("params" in params())
    }

    @Test
    fun customFirst_thenPresetsInFixedOrder_deduplicated() {
        presets.value = setOf(EventShopPreset.FURNITURE_PART, EventShopPreset.LMD)
        custom.value = " 技巧概要 ;; 龙门币 ;碳"

        assertEquals(listOf("技巧概要", "龙门币", "碳", "家具"), blacklist())
    }

    @Test
    fun presetKeywords_followGameClientLanguage() {
        presets.value = setOf(EventShopPreset.DATA_SUPPLEMENT_INSTRUMENT, EventShopPreset.DATA_SUPPLEMENT_STICK)

        clientType.value = "YoStarEN"
        assertEquals(listOf("Data Supplement Instrument", "Data Supplement Stick"), blacklist())
        clientType.value = "txwy"
        assertEquals(listOf("數據增補儀", "數據增補條"), blacklist())
        clientType.value = "Bilibili"
        assertEquals(listOf("数据增补仪", "数据增补条"), blacklist())
    }

    /** 上游 v6.24.0-beta.2 黄票商店合并入口，对齐 WPF StartYellowTicketStore */
    @Test
    fun yellowTicketStore_sendsCheckedItems_sequentialOnlyForBoth() {
        delegate.onTaskSelected("YellowTicket@Store@Begin")

        assertEquals(Json.parseToJsonElement("""{"task_names":["YellowTicket@Store@Begin"]}"""), params())

        moduleDataBlock.value = true
        assertEquals(
            Json.parseToJsonElement(
                """{"task_names":["YellowTicket@Store@Begin","YellowTicketModuleDataBlock@Store@Begin"],"sequential":true}"""
            ),
            params(),
        )

        headhuntingPermit.value = false
        assertEquals(
            Json.parseToJsonElement("""{"task_names":["YellowTicketModuleDataBlock@Store@Begin"]}"""),
            params(),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun yellowTicketStore_nothingChecked_doesNotStart() {
        headhuntingPermit.value = false
        delegate.onTaskSelected("YellowTicket@Store@Begin")

        delegate.onStart()
        testScope.advanceUntilIdle()

        assertEquals(uiTextOf(R.string.mini_game_yellow_ticket_need_target), delegate.state.value.statusMessage)
        coVerify(exactly = 0) { compositionService.startCopilot(any(), any()) }
    }

    /** 刚改完勾选就点「开始任务」，按改后的勾选下发，黄票花掉不能退 */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun yellowTicketStore_onStart_awaitsPendingSave() {
        val gate = CompletableDeferred<Unit>()
        coEvery { appSettingsManager.setYellowTicketHeadhuntingPermit(any()) } coAnswers {
            gate.await()
            headhuntingPermit.value = firstArg()
        }
        coEvery { appSettingsManager.setYellowTicketModuleDataBlock(any()) } coAnswers {
            moduleDataBlock.value = firstArg()
        }
        val startedTasks = slot<List<MaaTaskParams>>()
        coEvery {
            compositionService.startCopilot(capture(startedTasks), any())
        } returns MaaCompositionService.StartResult.Success("v6.24.0-beta.2")

        delegate.onTaskSelected("YellowTicket@Store@Begin")
        delegate.onYellowTicketHeadhuntingPermitChanged(false)
        delegate.onYellowTicketModuleDataBlockChanged(true)
        delegate.onStart()
        testScope.runCurrent()

        coVerify(exactly = 0) { compositionService.startCopilot(any(), any()) }

        gate.complete(Unit)
        testScope.advanceUntilIdle()

        assertEquals(
            Json.parseToJsonElement("""{"task_names":["YellowTicketModuleDataBlock@Store@Begin"]}"""),
            Json.parseToJsonElement(startedTasks.captured.single().params),
        )
    }

    @Test
    fun otherMiniGames_ignoreBlacklist() {
        presets.value = setOf(EventShopPreset.LMD)
        delegate.onTaskSelected("GreenTicket@Store@Begin")

        assertFalse("params" in params())
    }
}
