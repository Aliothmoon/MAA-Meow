package com.aliothmoon.maameow.presentation.viewmodel

import android.content.Context
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.achievement.AchievementEvents
import com.aliothmoon.maameow.data.achievement.AchievementRepository
import com.aliothmoon.maameow.data.model.EventShopBlacklist
import com.aliothmoon.maameow.data.model.EventShopPreset
import com.aliothmoon.maameow.data.model.LogLevel
import com.aliothmoon.maameow.data.model.ReclamationConfig
import com.aliothmoon.maameow.data.model.StrongholdProtocolConfig
import com.aliothmoon.maameow.data.model.activity.MiniGame
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.resource.ActivityManager
import com.aliothmoon.maameow.data.resource.StrongholdPriority
import com.aliothmoon.maameow.domain.service.MaaCompositionService
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import com.aliothmoon.maameow.maa.task.MaaTaskParams
import com.aliothmoon.maameow.maa.task.MaaTaskType
import com.aliothmoon.maameow.utils.i18n.UiText
import com.aliothmoon.maameow.utils.i18n.resolve
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import timber.log.Timber

private const val SECRET_FRONT_VALUE = "MiniGame@SecretFront"

/** 热更的 StageActivityV2 下发的是带 @Begin 的写法，两种都认，对齐上游 IsPixelPaint */
private val PIXEL_PAINT_VALUES = setOf("MiniGame@PixelPaint", "MiniGame@PixelPaint@Begin")

/** 实际下发的任务名固定，与选中项的 Value 无关，对齐上游 AsstPixelPaint */
private const val PIXEL_PAINT_TASK = "MiniGame@PixelPaint@Begin"
/** 活动商店，黑名单非空时带 params.event_shop.blacklist */
private const val EVENT_SHOP_VALUE = "SS@Store@Begin"
private const val DEFAULT_TASK_NAME = EVENT_SHOP_VALUE

/** 黄票商店，按勾选下发寻访凭证与模组数据块两个任务，对齐上游 StartYellowTicketStore */
private const val YELLOW_TICKET_STORE_VALUE = "YellowTicket@Store@Begin"
private const val YELLOW_TICKET_MODULE_TASK = "YellowTicketModuleDataBlock@Store@Begin"

/** 自动提升潜能，勾选后带 params.auto_raise_potential.use_normal_token */
private const val AUTO_RAISE_POTENTIAL_VALUE = "MiniGame@AutoRaisePotential@Begin"

/** 生息演算不走 CustomTask，直接以 Reclamation 任务类型下发，对齐上游 AsstReclamation */
private const val RECLAMATION_VALUE = "Reclamation"

/** 卫戍协议以 StrongholdProtocol 任务类型下发，对齐上游 AsstStrongholdProtocol */
private const val STRONGHOLD_PROTOCOL_VALUE = "StrongholdProtocol@Farm@Begin"

data class MiniGameUiState(
    val selectedTaskName: String = DEFAULT_TASK_NAME,
    val selectedEnding: String = "A",
    val selectedEvent: String = "",
    val useNormalToken: Boolean = false,
    val statusMessage: UiText = UiText.Empty,
)

class MiniGameDelegate(
    private val appContext: Context,
    activityManager: ActivityManager,
    private val compositionService: MaaCompositionService,
    private val scope: CoroutineScope,
    private val achievementRepository: AchievementRepository,
    private val pixelArt: PixelArtDelegate,
    private val sessionLogger: MaaSessionLogger,
    private val appSettingsManager: AppSettingsManager,
    val clientType: StateFlow<String>,
    val strongholdPriority: StateFlow<StrongholdPriority>,
) {

    private val _state = MutableStateFlow(MiniGameUiState())
    val state: StateFlow<MiniGameUiState> = _state.asStateFlow()

    val miniGames: StateFlow<List<MiniGame>> = activityManager.miniGames

    val eventShopPresets: StateFlow<Set<EventShopPreset>> = appSettingsManager.eventShopBlacklistPresets
    val eventShopCustom: StateFlow<String> = appSettingsManager.eventShopBlacklistCustom

    val yellowTicketHeadhuntingPermit: StateFlow<Boolean> = appSettingsManager.yellowTicketHeadhuntingPermit
    val yellowTicketModuleDataBlock: StateFlow<Boolean> = appSettingsManager.yellowTicketModuleDataBlock

    val reclamationConfig: StateFlow<ReclamationConfig> = appSettingsManager.reclamationConfig

    val strongholdProtocolConfig: StateFlow<StrongholdProtocolConfig> = appSettingsManager.strongholdProtocolConfig

    // 设置异步落盘，点「开始任务」时等完已提交的写入，避免发出旧值
    private var pendingSave: Job? = null

    fun isSecretFront(selectedTaskName: String): Boolean =
        selectedTaskName == SECRET_FRONT_VALUE

    fun isPixelPaint(selectedTaskName: String): Boolean =
        selectedTaskName in PIXEL_PAINT_VALUES

    fun isAutoRaisePotential(selectedTaskName: String): Boolean =
        selectedTaskName == AUTO_RAISE_POTENTIAL_VALUE

    fun isEventShop(selectedTaskName: String): Boolean =
        selectedTaskName == EVENT_SHOP_VALUE

    fun isYellowTicketStore(selectedTaskName: String): Boolean =
        selectedTaskName == YELLOW_TICKET_STORE_VALUE

    fun isReclamation(selectedTaskName: String): Boolean =
        selectedTaskName == RECLAMATION_VALUE

    fun isStrongholdProtocol(selectedTaskName: String): Boolean =
        selectedTaskName == STRONGHOLD_PROTOCOL_VALUE

    fun onTaskSelected(value: String) {
        _state.update { it.copy(selectedTaskName = value) }
        logCurrentSelection("onTaskSelected")
    }

    fun onEndingSelected(ending: String) {
        _state.update { it.copy(selectedEnding = ending) }
    }

    fun onEventSelected(event: String) {
        _state.update { it.copy(selectedEvent = event) }
    }

    fun onUseNormalTokenChanged(useNormalToken: Boolean) {
        _state.update { it.copy(useNormalToken = useNormalToken) }
    }

    fun onEventShopPresetChanged(preset: EventShopPreset, checked: Boolean) {
        scope.launch { appSettingsManager.setEventShopBlacklistPreset(preset, checked) }
    }

    fun onEventShopCustomChanged(custom: String) {
        scope.launch { appSettingsManager.setEventShopBlacklistCustom(custom) }
    }

    fun onYellowTicketHeadhuntingPermitChanged(enabled: Boolean) {
        launchSave { appSettingsManager.setYellowTicketHeadhuntingPermit(enabled) }
    }

    fun onYellowTicketModuleDataBlockChanged(enabled: Boolean) {
        launchSave { appSettingsManager.setYellowTicketModuleDataBlock(enabled) }
    }

    fun onReclamationConfigChanged(transform: (ReclamationConfig) -> ReclamationConfig) {
        scope.launch { appSettingsManager.updateReclamationConfig(transform) }
    }

    fun onStrongholdProtocolConfigChanged(transform: (StrongholdProtocolConfig) -> StrongholdProtocolConfig) {
        launchSave { appSettingsManager.updateStrongholdProtocolConfig(transform) }
    }

    private fun launchSave(save: suspend () -> Unit) {
        val prev = pendingSave
        pendingSave = scope.launch {
            prev?.join()
            save()
        }
    }

    fun findGame(selectedTaskName: String): MiniGame? =
        miniGames.value.find { it.value == selectedTaskName }

    private fun yellowTicketTasks(): List<String> = buildList {
        if (yellowTicketHeadhuntingPermit.value) add(YELLOW_TICKET_STORE_VALUE)
        if (yellowTicketModuleDataBlock.value) add(YELLOW_TICKET_MODULE_TASK)
    }

    private fun buildTaskNames(): List<String> {
        val selected = _state.value.selectedTaskName
        return if (isYellowTicketStore(selected)) yellowTicketTasks() else listOf(buildTaskName())
    }

    private fun buildTaskName(): String {
        val snapshot = _state.value
        if (isPixelPaint(snapshot.selectedTaskName)) {
            return PIXEL_PAINT_TASK
        }
        if (snapshot.selectedTaskName == SECRET_FRONT_VALUE) {
            val base = "${snapshot.selectedTaskName}@Begin@Ending${snapshot.selectedEnding}"
            return if (snapshot.selectedEvent.isNotBlank()) "$base@${snapshot.selectedEvent}" else base
        }
        return snapshot.selectedTaskName
    }

    internal fun buildTaskParams(): MaaTaskParams {
        if (isReclamation(_state.value.selectedTaskName)) {
            return reclamationConfig.value.toTaskParams(clientType.value)
        }
        if (isStrongholdProtocol(_state.value.selectedTaskName)) {
            return strongholdProtocolConfig.value.toTaskParams()
        }
        val taskNames = buildTaskNames()
        val params = buildJsonObject {
            putJsonArray("task_names") { taskNames.forEach { add(JsonPrimitive(it)) } }
            // 不带时 Core 只执行第一个匹配上的；带上后前一项失败即中止，寻访凭证买不成不会去买模组数据块
            if (taskNames.size > 1) put("sequential", true)
            buildExtraParams()?.let { put("params", it) }
        }.toString()
        return MaaTaskParams(MaaTaskType.CUSTOM, params)
    }

    /** 各玩法的附加参数，同一时间只有一种；null 表示整个 params 不下发 */
    private fun buildExtraParams(): JsonObject? {
        val snapshot = _state.value
        val selected = snapshot.selectedTaskName
        return when {
            // 黑名单为空时 Core 走原流程全买
            isEventShop(selected) ->
                EventShopBlacklist.keywords(eventShopPresets.value, eventShopCustom.value, clientType.value)
                    .takeIf { it.isNotEmpty() }
                    ?.let { blacklist ->
                        buildJsonObject {
                            putJsonObject("event_shop") {
                                putJsonArray("blacklist") { blacklist.forEach { add(JsonPrimitive(it)) } }
                            }
                        }
                    }

            // 不勾选时 Core 默认点 × 放弃本次提升
            isAutoRaisePotential(selected) && snapshot.useNormalToken -> buildJsonObject {
                putJsonObject("auto_raise_potential") {
                    put("use_normal_token", true)
                }
            }

            // 由 Core 的 PixelPaintTaskPlugin 消费
            isPixelPaint(selected) -> {
                val pixelArtState = pixelArt.state.value
                pixelArtState.plan?.let { plan ->
                    buildJsonObject {
                        putJsonObject("pixel_paint") {
                            put("swipe", pixelArtState.swipeEnabled)
                            put("grid_delay", pixelArtState.gridDelayMs)
                            putJsonArray("groups") {
                                plan.groups.forEach { group ->
                                    addJsonObject {
                                        put("color", group.color)
                                        putJsonArray("points") {
                                            group.points.forEach { point ->
                                                addJsonArray {
                                                    add(point[0])
                                                    add(point[1])
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            else -> null
        }
    }

    fun onStart() {
        val selectedTaskName = _state.value.selectedTaskName
        val pixelPaint = isPixelPaint(selectedTaskName)
        if (pixelPaint) {
            val plan = pixelArt.state.value.plan
            if (plan == null) {
                _state.update { it.copy(statusMessage = uiTextOf(R.string.pixel_art_need_image)) }
                return
            }
            if (plan.groups.isEmpty()) {
                _state.update { it.copy(statusMessage = uiTextOf(R.string.pixel_art_nothing_to_paint)) }
                return
            }
        }
        if (findGame(selectedTaskName)?.isUnsupported == true) {
            _state.update {
                it.copy(statusMessage = uiTextOf(R.string.panel_mini_game_not_supported))
            }
            return
        }

        scope.launch {
            awaitPendingSave()
            if (isYellowTicketStore(selectedTaskName) && yellowTicketTasks().isEmpty()) {
                _state.update { it.copy(statusMessage = uiTextOf(R.string.mini_game_yellow_ticket_need_target)) }
                return@launch
            }
            val task = buildTaskParams()
            _state.update { it.copy(statusMessage = uiTextOf(R.string.toolbox_status_starting)) }
            val result = compositionService.startCopilot(listOf(task), clientType.value)
            if (result is MaaCompositionService.StartResult.Success) {
                achievementRepository.report {
                    event = AchievementEvents.MINI_GAME_STARTED
                    "task" to selectedTaskName
                }
                // 面板可能被收起，格数/色数只有客户端知道，写进运行日志留痕
                if (pixelPaint) {
                    pixelArt.state.value.plan?.let { plan ->
                        sessionLogger.append(
                            appContext.getString(
                                R.string.pixel_art_status_started,
                                plan.paintedCellCount,
                                plan.groups.size,
                            ),
                            LogLevel.INFO,
                        )
                    }
                }
            }
            _state.update {
                it.copy(
                    statusMessage = appContext.formatStartResult(
                        result,
                        uiTextOf(R.string.panel_mini_game_started),
                    ),
                )
            }
        }
    }

    private suspend fun awaitPendingSave() {
        while (true) {
            val save = pendingSave ?: return
            save.join()
            if (pendingSave === save) return
        }
    }

    fun onStop() {
        scope.launch {
            _state.update { it.copy(statusMessage = uiTextOf(R.string.toolbox_status_stopping)) }
            compositionService.stop()
            _state.update { it.copy(statusMessage = uiTextOf(R.string.toolbox_status_stopped)) }
        }
    }

    private fun logCurrentSelection(source: String) {
        val selectedTaskName = _state.value.selectedTaskName
        val game = miniGames.value.find { it.value == selectedTaskName }
        Timber.d(
            "MiniGame[%s]: selectedTaskName=%s, matchedDisplay=%s, matchedValue=%s, tipKey=%s, tip=%s, listSize=%d",
            source,
            selectedTaskName,
            game?.display?.resolve(appContext),
            game?.value,
            game?.tipKey,
            game?.tip?.resolve(appContext)?.replace("\n", "\\n"),
            miniGames.value.size
        )
    }

    companion object {
        val ENDINGS = listOf("A", "B", "C", "D", "E")

        // value 是拼入任务名的流水线片段，必须保持简中；display 走资源本地化
        val EVENTS: List<Pair<String, UiText>> = listOf(
            "" to uiTextOf(R.string.mini_game_sf_event_none),
            "支援作战平台" to uiTextOf(R.string.mini_game_sf_event_support_platform),
            "游侠" to uiTextOf(R.string.mini_game_sf_event_knight_errant),
            "诡影迷踪" to uiTextOf(R.string.mini_game_sf_event_sly_shadows),
        )
    }
}
