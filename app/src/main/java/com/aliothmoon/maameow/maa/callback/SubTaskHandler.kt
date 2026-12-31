package com.aliothmoon.maameow.maa.callback

import android.content.Context
import com.alibaba.fastjson2.JSONArray
import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.achievement.AchievementEvents
import com.aliothmoon.maameow.data.achievement.AchievementRepository
import com.aliothmoon.maameow.data.model.DepotMaintainConfig
import com.aliothmoon.maameow.data.model.FightConfig
import com.aliothmoon.maameow.data.model.LogItem
import com.aliothmoon.maameow.data.model.LogLevel
import com.aliothmoon.maameow.data.model.MonthlyExchangeStore
import com.aliothmoon.maameow.data.model.RecruitCombination
import com.aliothmoon.maameow.data.model.RecruitOper
import com.aliothmoon.maameow.data.model.RecruitOperOwnership
import com.aliothmoon.maameow.data.model.RecruitTagsLog
import com.aliothmoon.maameow.data.model.RecruitTagsKind
import com.aliothmoon.maameow.data.model.RoguelikeConfig
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.data.repository.DepotDelta
import com.aliothmoon.maameow.data.repository.DepotRepository
import com.aliothmoon.maameow.data.repository.delta
import com.aliothmoon.maameow.data.resource.ActivityManager
import com.aliothmoon.maameow.data.resource.ResourceDataManager
import com.aliothmoon.maameow.data.resource.ServerTimezone
import com.aliothmoon.maameow.domain.orchestration.OrchestrationExecution
import com.aliothmoon.maameow.domain.service.MaaNotificationCenter
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import com.aliothmoon.maameow.utils.i18n.formatToolboxSyncTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

// 英文标签自带空格，不能只用空格分隔
private const val RECRUIT_TAG_SEPARATOR = " · "

/**
 * SubTask 级别回调处理器
 * 处理 SubTaskError(20000)、SubTaskStart(20001)、SubTaskCompleted(20002)、SubTaskExtraInfo(20003)
 */
class SubTaskHandler(
    applicationContext: Context,
    private val sessionLogger: MaaSessionLogger,
    private val copilotRuntimeStateStore: CopilotRuntimeStateStore,
    private val resourceDataManager: ResourceDataManager,
    private val toolboxResultCollector: ToolboxResultCollector,
    private val notificationCenter: MaaNotificationCenter,
    private val chainState: TaskChainState,
    private val activityManager: ActivityManager,
    private val achievementRepository: AchievementRepository,
    private val depotRepository: DepotRepository,
    private val statusTracker: TaskChainStatusTracker,
) {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val resources = applicationContext.resources
    private val packageName = applicationContext.packageName
    private val operProgressHandler: OperProgressHandler
            by inject(OperProgressHandler::class.java)
    private val appSettings: AppSettingsManager by inject(AppSettingsManager::class.java)

    // 懒取：实现方 MaaCompositionService 反过来依赖本类，构造注入会成环
    private val executionStateHolder: MaaExecutionStateHolder
            by inject(MaaExecutionStateHolder::class.java)

    // 战斗进度临时暂存（FightTimes/SanityBeforeStage 先于 StartButton2/AnnihilationConfirm 到达）
    private data class PendingFightState(
        val timesFinished: Int? = null,
        val series: Int? = null,
        val sanityCost: Int? = null,
        val sanity: Int? = null,
        val sanityMax: Int? = null,
    )

    private var pendingFight = PendingFightState()
    private val themeTargets = ConcurrentHashMap<Int, String>()

    // 最近一条设施行的 facility#序号，同房间的原因提示据此省掉重复的设施行
    private var lastFacilityKey: String? = null

    /** 开跑时的配置档 id，掉落与识别结果都记在这一档上，中途切档不串写 */
    @Volatile
    var runProfileId: String? = null
        private set

    // 本次会话累计用药数（跨战斗累计，session 开始时重置）
    private var medicineUsedTotal = 0
    private var expiringMedicineUsedTotal = 0

    // 掉落写入失败每场会话只提醒一次；跨线程读写要可见
    @Volatile
    private var dropWriteWarned = false

    // 会话级理智快照（最近一次 SanityBeforeStage），供 AllTasksCompleted 消费
    data class SanitySnapshot(
        val current: Int,
        val max: Int,
        val reportTimeMillis: Long = System.currentTimeMillis(),
    )

    /** 最近一次 SanityBeforeStage 的快照，跨战斗保留，session 结束时清空 */
    var lastSanitySnapshot: SanitySnapshot? = null
        private set

    /** 每次新 session 开始时调用，重置跨任务状态 */
    fun resetSessionState() {
        pendingFight = PendingFightState()
        themeTargets.clear()
        medicineUsedTotal = 0
        expiringMedicineUsedTotal = 0
        lastSanitySnapshot = null
        lastFacilityKey = null
        runProfileId = null
        dropWriteWarned = false
    }

    /**
     * session 开始时钉住配置档，在 [resetSessionState] 之后、预检之前调用
     *
     * 预检可能耗时几十秒，晚定会让参数按 A 档算、掉落写进 B 档；
     * [onTaskChainStart] 的懒采集兜底不走预检的入口
     */
    fun beginSession(profileId: String) {
        if (runProfileId == null && profileId.isNotEmpty()) runProfileId = profileId
    }

    /** 新任务链开始，上一链的主题目标与设施行标识不再有效 */
    fun onTaskChainStart(taskId: Int) {
        clearThemeTarget(taskId)
        lastFacilityKey = null
        // 只认第一次：每个任务链都会发 TaskChainStart，覆盖会把剩下的掉落写到新档
        // 包一层 runCatching：单测里 chainState 是 relaxed mock，profileId.value 不是字符串
        if (runProfileId == null) {
            runProfileId = runCatching {
                chainState.profileId.value.ifEmpty { null }
            }.getOrNull()
        }
    }

    fun clearThemeTarget(taskId: Int) {
        themeTargets.remove(taskId)
    }

    // ==================== SubTaskError (20000) ====================

    fun onSubTaskError(details: JSONObject) {
        val subtask = details.getString("subtask") ?: return

        when (subtask) {
            "StartGameTask" -> {
                append(str("FailedToOpenClient"), LogLevel.ERROR)
            }

            "StopGameTask" -> {
                append(str("CloseArknightsFailed"), LogLevel.ERROR)
            }

            "AutoRecruitTask" -> {
                val why = details.getString("why") ?: str("ErrorOccurred")
                append("${localizedWhy(why)}, ${str("HasReturned")}", LogLevel.ERROR)
            }

            "RecognizeDrops" -> {
                append(str("DropRecognitionError"), LogLevel.ERROR)
            }

            "ReportToPenguinStats" -> {
                val why = details.getString("why") ?: ""
                append("${localizedWhy(why)}, ${str("GiveUpUploadingPenguins")}", LogLevel.WARNING)
            }

            "CheckStageValid" -> {
                append(str("TheEx"), LogLevel.ERROR)
            }

            "BattleFormationTask" -> {
                val innerDetails = details.getJSONObject("details")
                val opers = innerDetails?.getJSONObject("opers")
                if (opers.isNullOrEmpty()) {
                    append(str("MissingOperators"), LogLevel.ERROR)
                } else {
                    val sb = StringBuilder(str("MissingOperators")).append("\n")
                    opers.forEach { (groupName, value) ->
                        val arr = value as? JSONArray
                        if (arr == null || arr.size <= 1) {
                            sb.append("$groupName\n")
                        } else {
                            val names = arr.mapNotNull { (it as? JSONObject)?.getString("name") }
                            sb.append("$groupName=> ${names.joinToString(" / ")}\n")
                        }
                    }
                    append(sb.trimEnd().toString(), LogLevel.ERROR)
                }
                reportSubTaskError(subtask)
            }

            "CopilotTask" -> {
                reportSubTaskError(subtask)
                // what 与 details 同级，details 里只有附加字段
                val innerDetails = details.getJSONObject("details")
                when (details.getString("what")) {
                    "UserAdditionalOperInvalid" -> {
                        val name = innerDetails?.getString("name") ?: ""
                        append(str("CopilotUserAdditionalNameInvalid", name), LogLevel.ERROR)
                    }

                    "CopilotFileReadError" -> append(
                        resources.getString(R.string.copilot_file_read_error),
                        LogLevel.ERROR
                    )

                    "CopilotStageNotSupported" -> {
                        val stage = innerDetails?.getString("stage_name") ?: ""
                        append(
                            resources.getString(R.string.copilot_unsupported_stage, stage),
                            LogLevel.ERROR
                        )
                    }

                    "OperboxDataParseFailed" -> append(
                        str("CopilotOperboxDataParseFailed"),
                        LogLevel.ERROR
                    )
                }
            }

            "DepotRecognitionTask" -> {
                if (details.getString("what") == "DepotTemplateLoadError") {
                    stopForBrokenResource(str("DepotTemplateLoadError", detailNames(details, "item_ids")))
                }
                reportSubTaskError(subtask)
            }

            "AccountSwitchTask" -> {
                reportSubTaskError(subtask)
                if (OrchestrationExecution.isActive) {
                    // 编排里切号失败不等待 Core 反复重试：记下错误并让 Runner 结束本档、继续下一档
                    OrchestrationExecution.noteTaskError("切号失败")
                    OrchestrationExecution.requestSkip()
                }
            }

            "ProcessTask" -> {
                val preTask = details.getString("pre_task").orEmpty()
                if (OrchestrationExecution.isActive && preTask.startsWith("SwitchAccount@")) {
                    OrchestrationExecution.noteTaskError("切号失败")
                    OrchestrationExecution.requestSkip()
                }
                // 匹配列表引用了未定义任务，说明资源与 core 不匹配，按资源损坏处理
                if (details.getString("what") == "UnknownTask") {
                    stopForBrokenResource(str("UnknownTaskInChain", detailNames(details, "tasks")))
                } else if (details.getString("taskchain") == "Mall"
                    && details.getJSONArray("first")?.contains("VisitBegin") == true
                ) {
                    // 访问好友失败被 Core 忽略、任务链仍报完成，单独提示（只认最外层 VisitBegin）
                    append(str("TaskError") + str("Visiting"), LogLevel.WARNING)
                } else if (preTask.substringAfterLast('@') == "UsePrts" && !preTask.startsWith("StageQueue@")) {
                    // UsePrts 点满次数仍未勾上，代理指挥被锁；关卡队列由 core 另报 StageQueueUnableToAgent
                    append(resources.getString(R.string.fight_prts_locked), LogLevel.ERROR)
                }
                reportSubTaskError(subtask)
            }

            "InfrastInfoTask" -> {
                // 常规模式下布局识别失败会中止整个基建任务
                val what = details.getString("what")
                if (what == "FacilityLayoutRecognitionFailed") {
                    append(str("InfrastFacilityLayoutRecognitionFailed"), LogLevel.ERROR)
                }
                reportSubTaskError(subtask)
            }

            else -> {
                reportSubTaskError(subtask)
                Timber.d("SubTaskError unhandled subtask=$subtask")
            }
        }
    }

    // ==================== SubTaskStart (20001) ====================

    fun onSubTaskStart(details: JSONObject) {
        val subtask = details.getString("subtask") ?: return

        when (subtask) {
            "ProcessTask" -> {
                val innerDetails = details.getJSONObject("details")
                val task = innerDetails?.getString("task") ?: return
                handleProcessTaskStart(task, innerDetails, details)
            }

            "CombatRecordRecognitionTask" -> {
                val what = details.getString("what") ?: return
                sessionLogger.append(what, LogLevel.MESSAGE)
            }

            else -> {
                // 其他 subtask 不处理
            }
        }
    }

    private fun handleProcessTaskStart(
        task: String,
        innerDetails: JSONObject?,
        details: JSONObject
    ) {
        when (task) {
            "StartButton2", "AnnihilationConfirm" -> {
                val sb = StringBuilder(str("MissionStart"))
                val pf = pendingFight
                if (pf.timesFinished != null) {
                    val series = pf.series ?: 1
                    val times = if (series > 1)
                        "${pf.timesFinished + 1}~${pf.timesFinished + series}"
                    else
                        "${pf.timesFinished + 1}"
                    val cost = pf.sanityCost?.toString() ?: "???"
                    sb.append(" $times ($cost)")
                }
                if (pf.sanity != null && pf.sanityMax != null)
                    sb.append("  ${str("Sanity")}: ${pf.sanity}/${pf.sanityMax}")
                append(sb.toString(), LogLevel.INFO)
                pendingFight = PendingFightState()
            }

            "StoneConfirm" -> {
                val times = innerDetails?.getIntValue("exec_times") ?: 0
                append("${str("StoneUsed")} $times ${str("UnitTime")}", LogLevel.INFO)
            }

            "AbandonAction" -> {
                append(str("ActingCommandError"), LogLevel.ERROR)
            }

            "FightMissionFailedAndStop" -> {
                val message = str("FightMissionFailedAndStop")
                append(message, LogLevel.ERROR)
                notificationCenter.notifySubTaskFailure(message, sendExternal = true)
            }

            // Annihilation@UnableToAgent2 无后继，命中即剿灭失败；资源关同名任务是降级流程，不提示
            "UnableToAgent2" -> {
                val preTask = details.getString("pre_task").orEmpty()
                if (preTask.substringAfterLast('@') == "Annihilation") {
                    append(resources.getString(R.string.fight_annihilation_prts_locked), LogLevel.ERROR)
                }
            }

            // 奇象巡展遇到暂未收录的奇象，core 已停任务，交给玩家手动战斗
            "CheckEncounter-Uncollected" -> {
                val title = resources.getString(R.string.runlog_exhibition_uncollected_title)
                val content = resources.getString(R.string.runlog_exhibition_uncollected_content)
                append(resources.getString(R.string.runlog_title_content, title, content), LogLevel.WARNING)
                notificationCenter.notifyHandoverRequired(title, content)
            }

            "RecruitRefreshConfirm" -> {
                append(str("LabelsRefreshed"), LogLevel.INFO)
                ioScope.launch {
                    achievementRepository.report {
                        event = AchievementEvents.PROCESS_TASK_STARTED
                        "task" to task
                    }
                }
            }

            "RecruitConfirm" -> {
                append(str("RecruitConfirm"), LogLevel.INFO)
                ioScope.launch {
                    achievementRepository.report {
                        event = AchievementEvents.PROCESS_TASK_STARTED
                        "task" to task
                    }
                }
            }

            "InfrastDormDoubleConfirmButton" -> {
                // 待进驻干员已进驻其他设施，Core 会自动点确认，仅提示
                append(str("InfrastDormDoubleConfirmed"), LogLevel.INFO)
            }

            "MissionCompletedFlag" -> {
                append(str("FightCompleted"), LogLevel.ROGUELIKE_SUCCESS)
            }

            "MissionFailedFlag" -> {
                append(str("FightFailed"), LogLevel.ERROR)
            }

            // HD 已深化 / CR 可重建，萨卡兹专属
            "StageTrader", "StageTraderHD", "StageTraderCR" -> {
                append(str("Trader"), LogLevel.INFO)
            }

            "StageSafeHouse", "StageSafeHouseHD", "StageSafeHouseCR" -> {
                append(str("SafeHouse"), LogLevel.INFO)
            }

            "StageFilterTruth", "StageFilterTruthHD", "StageFilterTruthCR" -> {
                append(str("FilterTruth"), LogLevel.INFO)
            }

            "StageCombatOps" -> {
                append(str("CombatOps"), LogLevel.ROGUELIKE_COMBAT)
            }

            "StageEmergencyOps" -> {
                append(str("EmergencyOps"), LogLevel.ROGUELIKE_EMERGENCY)
            }

            "StageDreadfulFoe", "StageDreadfulFoe-5" -> {
                append(str("DreadfulFoe"), LogLevel.ROGUELIKE_BOSS)
            }

            "StageTraderInvestSystemFull" -> {
                append(str("UpperLimit"), LogLevel.INFO)
                ioScope.launch {
                    achievementRepository.report {
                        event = AchievementEvents.PROCESS_TASK_STARTED
                        "task" to task
                    }
                }
            }

            // 上游移除掉线重连后 core 检测到掉线弹窗即 Stop 当前任务链，
            // 队列剩余任务要在这里一起中止
            "OfflineConfirm", "OfflineConfirmAfterBattle" -> {
                // 开始唤醒自己会点确认重连，属正常启动流程，不按掉线停机
                // core 回调已剥掉 @ 前缀，StartUp@OfflineConfirm 同样报 OfflineConfirm，只能按任务链区分
                if (details.getString("taskchain") == "StartUp") return

                val message = str("GameDrop")
                append(message, LogLevel.ERROR)
                notificationCenter.notifySubTaskFailure(message, sendExternal = true)
                executionStateHolder.requestStopFromCallback()
            }

            "GamePass" -> {
                append(str("RoguelikeGamePass"), LogLevel.RARE)
                ioScope.launch {
                    achievementRepository.report {
                        event = AchievementEvents.PROCESS_TASK_STARTED
                        "task" to task
                        "difficulty" to currentRoguelikeConfig()?.difficulty
                    }
                }
            }

            "StageTraderSpecialShoppingAfterRefresh" -> {
                append(str("RoguelikeSpecialItemBought"), LogLevel.RARE)
            }

            "DeepExplorationNotUnlockedComplain" -> {
                append(str("DeepExplorationNotUnlockedComplain"), LogLevel.WARNING)
            }

            "PNS-Resume" -> {
                append(str("ReclamationPnsModeError"), LogLevel.ERROR)
            }

            "PIS-Commence" -> {
                append(str("ReclamationPisModeError"), LogLevel.ERROR)
            }

            "BattleStartAll" -> {
                append(str("MissionStart"), LogLevel.INFO)
            }

            "StageDrops-Stars-3", "StageDrops-Stars-Adverse" -> {
                append(str("CompleteCombat"), LogLevel.INFO)
                ioScope.launch {
                    achievementRepository.report {
                        event = AchievementEvents.PROCESS_TASK_STARTED
                        "task" to task
                        "sanityAfter" to (lastSanitySnapshot?.current ?: -1)
                    }
                }
                copilotRuntimeStateStore.markTaskSuccess()
            }

            else -> {
                // 大量 ProcessTask task 不需要日志
            }
        }
    }

    // ==================== SubTaskCompleted (20002) ====================

    fun onSubTaskCompleted(details: JSONObject) {
        val subtask = details.getString("subtask") ?: return

        if (subtask == "ProcessTask") {
            val taskchain = details.getString("taskchain")
            val innerDetails = details.getJSONObject("details")
            val task = innerDetails?.getString("task")

            when (taskchain) {
                "SwitchTheme" -> {
                    val taskId = details.getIntValue("taskid", 0)
                    when (task) {
                        "SwitchThemeByNameSelectTheme" -> {
                            themeTargets[taskId] = innerDetails.getJSONObject("result")
                                ?.getString("text").orEmpty()
                        }

                        "SwitchThemeByNameConfirmTheme" -> {
                            append(
                                str("SwitchThemeSucceeded", themeTargets.remove(taskId).orEmpty()),
                                LogLevel.SUCCESS,
                            )
                        }

                        "SwitchThemeByNameAlreadySet" -> {
                            append(
                                str("SwitchThemeAlreadySet", themeTargets.remove(taskId).orEmpty()),
                                LogLevel.SUCCESS,
                            )
                        }

                        "SwitchThemeByNameLockedTheme" -> {
                            append(
                                str("SwitchThemeLocked", themeTargets.remove(taskId).orEmpty()),
                                LogLevel.ERROR,
                            )
                        }
                    }
                }

                "Infrast" if task == "UnlockClues" -> {
                    append(str("ClueExchangeUnlocked"), LogLevel.TRACE)
                    ioScope.launch {
                        achievementRepository.report {
                            event = AchievementEvents.PROCESS_TASK_COMPLETED
                            "taskchain" to taskchain
                            "task" to task
                        }
                    }
                }

                "Infrast" if task == "SendClues" -> {
                    append(str("CluesSent"), LogLevel.TRACE)
                    ioScope.launch {
                        achievementRepository.report {
                            event = AchievementEvents.PROCESS_TASK_COMPLETED
                            "taskchain" to taskchain
                            "task" to task
                        }
                    }
                }

                "Roguelike" if task == "StartExplore" -> {
                    val times = innerDetails.getIntValue("exec_times", 0)
                    append("${str("BegunToExplore")} $times ${str("UnitTime")}", LogLevel.INFO)
                    ioScope.launch {
                        val coreChars = normalizedRoguelikeCoreChars()
                        achievementRepository.report {
                            event = AchievementEvents.PROCESS_TASK_COMPLETED
                            "taskchain" to taskchain
                            "task" to task
                            "coreChars" to coreChars
                        }
                    }
                }

                // 确认放弃后才算撤退，ExitThenAbandon 可能没真放弃
                "Roguelike" if task == "AbandonConfirm" -> {
                    append(str("ExplorationAbandoned"), LogLevel.ROGUELIKE_ABANDON)
                    ioScope.launch {
                        achievementRepository.report {
                            event = AchievementEvents.PROCESS_TASK_COMPLETED
                            "taskchain" to taskchain
                            "task" to task
                        }
                    }
                }

                // 上游 dev-v2 22f3175b4: Core 移除 EndOfActionThenStop 任务,
                // OF-1 信用战完成现在会触发 Copilot@StageDrops-Stars-3
                "Mall" if task == "StageDrops-Stars-3" -> {
                    append("${str("CompleteTask")}${str("CreditFight")}", LogLevel.TRACE)
                    val nodeId = statusTracker.getNodeId(details.getIntValue("taskid", 0))
                    val date = runningYjDate()
                    ioScope.launch {
                        if (nodeId != null) {
                            chainState.recordCreditFightCompleted(nodeId, date)
                        }
                        achievementRepository.report {
                            event = AchievementEvents.PROCESS_TASK_COMPLETED
                            "taskchain" to taskchain
                            "task" to task
                        }
                    }
                }

                "Mall" if (task == "VisitLimited" || task == "VisitNextBlack") -> {
                    append("${str("CompleteTask")}${str("Visiting")}", LogLevel.TRACE)
                    val nodeId = statusTracker.getNodeId(details.getIntValue("taskid", 0))
                    val date = runningYjDate()
                    if (nodeId != null) {
                        ioScope.launch {
                            chainState.recordVisitFriendsCompleted(nodeId, date)
                        }
                    }
                }

                "Award" -> onMonthlyExchange(task, details.getIntValue("taskid", 0))
            }
        }
    }

    /** 对齐 WPF AwardTaskUserControlModel.ProcSubTaskMsg；凭证不足不算完成，下次接着换 */
    private fun onMonthlyExchange(task: String?, taskId: Int) {
        val (store, messageRes) = when (task) {
            "MonthlyGreenTicketCompleted" ->
                MonthlyExchangeStore.GREEN_TICKET to R.string.runlog_award_exchange_completed

            "MonthlyYellowTicketCompleted" ->
                MonthlyExchangeStore.YELLOW_TICKET to R.string.runlog_award_exchange_completed

            "MonthlyRedTicketCompleted" ->
                MonthlyExchangeStore.RED_TICKET to R.string.runlog_award_exchange_completed

            "MonthlyGreenTicketUnderfunded" ->
                MonthlyExchangeStore.GREEN_TICKET to R.string.runlog_award_exchange_underfunded

            "MonthlyYellowTicketUnderfunded" ->
                MonthlyExchangeStore.YELLOW_TICKET to R.string.runlog_award_exchange_underfunded

            "MonthlyRedTicketUnderfunded" ->
                MonthlyExchangeStore.RED_TICKET to R.string.runlog_award_exchange_underfunded

            "MonthlyYellowTicketBalanceUnrecognized" ->
                MonthlyExchangeStore.YELLOW_TICKET to R.string.runlog_award_exchange_unrecognized

            else -> return
        }
        val completed = messageRes == R.string.runlog_award_exchange_completed
        append(
            resources.getString(messageRes, resources.getString(store.nameRes)),
            if (completed) LogLevel.SUCCESS else LogLevel.WARNING,
        )
        if (!completed) return
        val nodeId = statusTracker.getNodeId(taskId) ?: return
        val date = runningYjDate()
        ioScope.launch { chainState.recordMonthlyExchangeCompleted(nodeId, store, date) }
    }

    /** 按本次会话的服务器换日，运行中切到别的服务器的 Profile 也不受影响 */
    private fun runningYjDate(): String =
        ServerTimezone.getYjDate(chainState.lastUsedClientType ?: chainState.clientType).toString()

    // ==================== SubTaskExtraInfo (20003) ====================

    fun onSubTaskExtraInfo(details: JSONObject) {
        // Depot / OperBox 通过 taskchain 路由（与 WPF 一致）
        val taskchain = details.getString("taskchain")
        val subDetails = details.getJSONObject("details")
        when (taskchain) {
            "Depot" -> {
                toolboxResultCollector.onDepotResult(subDetails, runProfileId)?.delta()?.let(::appendDepotDelta)
                return
            }

            "OperBox" -> {
                toolboxResultCollector.onOperBoxResult(subDetails, runProfileId)
                return
            }

            "OperProgress" -> {
                if (details.getString("what") in setOf("OperProgressDetail", "OperProgressSummary")) {
                    operProgressHandler.onExtraInfo(details)
                    return
                }
            }
        }

        val what = details.getString("what") ?: return

        // 材料合成整组消息（与 WPF ProcMaterialSynthesisMsg 一致，按前缀路由）
        if (what.startsWith("MaterialSynthesis")) {
            logMaterialSynthesis(what, subDetails)
            return
        }

        when (what) {
            "SwitchThemeSkipped" -> {
                clearThemeTarget(details.getIntValue("taskid", 0))
                append(str("SwitchThemeSkipped"), LogLevel.INFO)
            }

            "SwitchThemeNotFound" -> {
                clearThemeTarget(details.getIntValue("taskid", 0))
                append(str("SwitchThemeNotFound", subDetails?.getString("theme").orEmpty()), LogLevel.ERROR)
            }

            "PixelPaintProgress" -> logPixelPaintProgress(
                toolboxResultCollector.onPixelPaintProgress(subDetails)
            )

            "AutoRaisePotentialTotal" ->
                append(str("AutoRaisePotentialTotalLog", subDetails?.getIntValue("total") ?: 0), LogLevel.INFO)

            "AutoRaisePotentialProgress" -> {
                val current = subDetails?.getIntValue("current") ?: 0
                val total = subDetails?.getIntValue("total") ?: 0
                val hasPotential = subDetails?.getBooleanValue("has_potential") ?: false
                append(
                    str(
                        if (hasPotential) "AutoRaisePotentialPotentialFoundLog"
                        else "AutoRaisePotentialNoPotentialLog",
                        current,
                        total,
                    ),
                    if (hasPotential) LogLevel.SUCCESS else LogLevel.TRACE,
                )
            }

            "FightTimes" -> {
                pendingFight = pendingFight.copy(
                    timesFinished = subDetails?.getIntValue("times_finished"),
                    series = subDetails?.getIntValue("series"),
                    sanityCost = subDetails?.getIntValue("sanity_cost"),
                )
            }

            "SanityBeforeStage" -> {
                val cur = subDetails?.getIntValue("current_sanity")
                val max = subDetails?.getIntValue("max_sanity")
                pendingFight = pendingFight.copy(sanity = cur, sanityMax = max)
                if (cur != null && max != null) {
                    lastSanitySnapshot = SanitySnapshot(cur, max)
                }
            }

            "RoguelikeEvent" ->
                append("${str("RoguelikeEvent")} ${subDetails?.getString("name").orEmpty()}", LogLevel.INFO)

            "RoguelikeEncounterOptions" -> handleRoguelikeEncounterOptions(subDetails)
            "RoguelikeEventSelected" -> handleRoguelikeEventSelected(subDetails)

            "BlackFlowStrategyStarted" -> {
                val profile = resources.getString(
                    BlackFlowLogText.profile(subDetails?.getString("profile"))
                )
                append(
                    resources.getString(R.string.blackflow_strategy_started, profile),
                    LogLevel.INFO,
                )
            }

            "BlackFlowStrategyResult" -> handleBlackFlowStrategyResult(subDetails)
            "BlackFlowRoutingDecision" -> handleBlackFlowRoutingDecision(subDetails)
            "BlackFlowRoutingWarning" -> {
                append(
                    resources.getString(
                        BlackFlowLogText.warning(subDetails?.getString("code"))
                    ),
                    LogLevel.WARNING,
                )
            }

            "BlackFlowStartRun" -> handleBlackFlowStartRun(subDetails)
            "BlackFlowMilestoneChanged" -> handleBlackFlowMilestoneChanged(subDetails)
            "BlackFlowInventoryCleanup" -> handleBlackFlowInventoryCleanup(subDetails)

            "StageDrops" -> handleStageDrops(subDetails)
            "AccountSwitch" -> {
                val accountName = subDetails?.getString("account_name") ?: ""
                append("${str("AccountSwitch")} -->> $accountName", LogLevel.INFO)
            }

            "StageInfoError" -> append(str("StageInfoError"), LogLevel.ERROR)
            "AnnihilationEntryNotFound" -> append(str("AnnihilationEntryNotFound"), LogLevel.INFO)
            "StageQueueUnableToAgent" -> {
                val code = subDetails?.getString("stage_code") ?: ""
                append("${str("StageQueue")} $code ${str("UnableToAgent")}", LogLevel.INFO)
            }

            "StageQueueMissionCompleted" -> {
                val code = subDetails?.getString("stage_code") ?: ""
                val stars = subDetails?.getIntValue("stars") ?: 0
                append("${str("StageQueue")} $code - $stars ★", LogLevel.INFO)
            }

            "EnterFacility" -> {
                val facility = subDetails?.getString("facility") ?: ""
                val index = (subDetails?.getIntValue("index") ?: 0) + 1
                append(facilityLine(facility, index), LogLevel.TRACE)
                lastFacilityKey = "$facility#$index"
            }

            "InfrastRecycleProduct" -> handleInfrastRecycleProduct(subDetails)
            "ProductIncorrect" -> append(str("ProductIncorrect"), LogLevel.ERROR)
            "ProductUnknown" -> append(str("ProductUnknown"), LogLevel.ERROR)
            "ProductChanged" -> append(str("ProductChanged"), LogLevel.INFO)
            "ProductChangeFail" -> append(str("ProductChangeFail"), LogLevel.ERROR)
            "CustomInfrastRoomGroupsMatch" -> {
                val group = subDetails?.getString("group") ?: ""
                append("${str("RoomGroupsMatch")}$group", LogLevel.TRACE)
            }

            "CustomInfrastRoomGroupsMatchFailed" -> {
                // 识别失败时 core 不带组名列表
                if (subDetails?.getString("reason") == "recognition_failed") {
                    append(str("RoomGroupsMatchRecogFailed"), LogLevel.TRACE)
                } else {
                    val groups = subDetails?.getJSONArray("groups")?.joinToString(", ") ?: ""
                    append("${str("RoomGroupsMatchFailed")}$groups", LogLevel.TRACE)
                }
            }

            "CustomInfrastRoomOperators" -> {
                val names = subDetails?.getJSONArray("names")?.joinToString(", ") ?: ""
                append("${str("RoomOperators")}$names", LogLevel.TRACE)
            }

            "CustomInfrastTraineeNotFound" -> {
                val names = localizedOperNames(subDetails?.getJSONArray("candidates"))
                append(str("InfrastTraineeNotFound", names.joinToString(", ")), LogLevel.WARNING)
            }

            "CustomInfrastAssistantNotFound" -> handleInfrastAssistantNotFound(subDetails)
            "CustomInfrastRoomKeptUnchanged" -> handleInfrastRoomKeptUnchanged(subDetails)
            "CustomInfrastRoomsNotConfigured" -> {
                val index = subDetails?.getIntValue("index") ?: 0
                appendFacilityReason(
                    subDetails?.getString("facility").orEmpty(),
                    index,
                    str("InfrastRoomsNotConfigured", String.format(Locale.US, "%02d", index + 1)),
                )
            }

            "InfrastTrainingIdle" -> append(str("TrainingIdle"), LogLevel.TRACE)
            "InfrastTrainingCompleted" -> handleInfrastTrainingCompleted(subDetails)
            "InfrastTrainingTimeLeft" -> handleInfrastTrainingTimeLeft(subDetails)
            "RecruitTagsDetected" -> {
                val tags = subDetails?.getJSONArray("tags")?.map { it.toString() }.orEmpty()
                val label = str("RecruitingResults")
                sessionLogger.append(
                    LogItem(
                        content = "$label ${tags.joinToString(RECRUIT_TAG_SEPARATOR)}",
                        level = LogLevel.TRACE,
                        recruitTags = RecruitTagsLog(label.trimEnd(':', '：', ' '), tags, RecruitTagsKind.DETECTED),
                    )
                )
                toolboxResultCollector.onRecruitTagsDetected(subDetails)
            }

            "RecruitSpecialTag" -> {
                val tag = subDetails?.getString("tag") ?: ""
                appendRecruitTip(tag, LogLevel.RARE, RecruitTagsKind.SPECIAL)
                notificationCenter.notifyRecruitSpecialTag(tag)
            }

            "RecruitRobotTag" -> {
                val tag = subDetails?.getString("tag") ?: ""
                appendRecruitTip(tag, LogLevel.RECRUIT_ROBOT, RecruitTagsKind.ROBOT)
                notificationCenter.notifyRecruitRobotTag(tag)
            }

            "RecruitResult" -> {
                val level = subDetails?.getIntValue("level") ?: 0
                val recruitTooltip = buildRecruitResultTooltip(subDetails, recruitOwnedLookup())
                sessionLogger.append(
                    LogItem(
                        content = "$level ★ Tags",
                        level = if (level >= 5) LogLevel.RARE else LogLevel.INFO,
                        recruitTooltip = recruitTooltip,
                    )
                )
                toolboxResultCollector.onRecruitResult(recruitTooltip.orEmpty())
                if (level >= 5) {
                    notificationCenter.notifyRecruitHighRarity(level)
                }
                ioScope.launch {
                    achievementRepository.report {
                        event = AchievementEvents.RECRUIT_RESULT
                        "level" to level
                    }
                }
            }

            "RecruitSupportOperator" -> {
                val name = subDetails?.getString("name") ?: ""
                append(str("RecruitSupportOperator", name), LogLevel.INFO)
            }

            "RecruitTagsSelected" -> {
                val tags = subDetails?.getJSONArray("tags")?.map { it.toString() }
                val text = tags?.joinToString(RECRUIT_TAG_SEPARATOR) ?: str("NoDrop")
                sessionLogger.append(
                    LogItem(
                        content = str("RecruitTagsSelectedLog", text),
                        level = LogLevel.TRACE,
                        recruitTags = tags?.takeIf { it.isNotEmpty() }?.let {
                            RecruitTagsLog(str("RecruitTagsSelectedLog", "").trimEnd(':', '：', ' '), it, RecruitTagsKind.SELECTED)
                        },
                    )
                )
            }

            "RecruitTagsRefreshed" -> {
                val count = subDetails?.getIntValue("count") ?: 0
                append("${str("Refreshed")}$count${str("UnitTime")}", LogLevel.TRACE)
            }

            "RecruitNoPermit" -> {
                val cont = subDetails?.getBooleanValue("continue") ?: false
                append(str(if (cont) "ContinueRefresh" else "NoRecruitmentPermit"), LogLevel.TRACE)
            }

            "RecruitPermitReserved" -> {
                val current = subDetails?.getIntValue("current") ?: 0
                append(str("RecruitPermitReserved", current), LogLevel.INFO)
            }

            "RecruitPermitCountRecognitionFailed" ->
                append(str("RecruitPermitCountRecognitionFailed"), LogLevel.WARNING)

            "NotEnoughStaff" -> append(str("NotEnoughStaff"), LogLevel.ERROR)
            "CreditFullOnlyBuyDiscount" -> {
                val credit = subDetails?.getString("credit") ?: ""
                append("${str("CreditFullOnlyBuyDiscount")}$credit", LogLevel.MESSAGE)
            }

            "StageInfo" -> {
                val name = subDetails?.getString("name") ?: ""
                append("${str("StartCombat")}$name", LogLevel.TRACE)
            }

            "UseMedicine" -> handleUseMedicine(details.getIntValue("taskid", 0), subDetails)
            "ReclamationReport" -> handleReclamationReport(subDetails)
            "ReclamationProcedureStart" -> {
                val times = subDetails?.getIntValue("times") ?: 0
                append("${str("MissionStart")} $times ${str("UnitTime")}", LogLevel.INFO)
            }

            "ReclamationSmeltGold" -> {
                val times = subDetails?.getIntValue("times") ?: 0
                append("${str("AlgorithmDoneSmeltGold")} $times ${str("UnitTime")}", LogLevel.TRACE)
            }

            "StrongholdStrategy" -> append(
                str(
                    "StrongholdStrategyLog",
                    subDetails?.getString("name").orEmpty(),
                    subDetails?.getIntValue("passed") ?: 0,
                    subDetails?.getIntValue("target") ?: 0,
                ),
                LogLevel.INFO,
            )

            "StrongholdSettlement" -> {
                val cleared = subDetails?.getBooleanValue("cleared") ?: false
                append(
                    str(
                        "StrongholdSettlementLog",
                        str(if (cleared) "StrongholdCleared" else "StrongholdFailed"),
                        subDetails?.getIntValue("progress") ?: 0,
                        subDetails?.getIntValue("total") ?: 0,
                    ),
                    if (cleared) LogLevel.SUCCESS else LogLevel.WARNING,
                )
            }

            // WPF 未处理；策略全部达标时任务提前结束，留一条说明
            "StrongholdStrategiesCompleted" -> append(
                str("StrongholdStrategiesCompleted", subDetails?.getIntValue("target") ?: 0),
                LogLevel.SUCCESS,
            )

            // 多作业模式辅助编队预匹配前报一次，core 传的是绝对路径，只显示文件名
            "CopilotPrecheckFile" -> {
                val navName = subDetails?.getString("nav_name").orEmpty()
                val filename = subDetails?.getString("filename").orEmpty().substringAfterLast('/')
                append("$navName - $filename", LogLevel.INFO)
            }

            "BattleFormation" -> {
                val formation = subDetails?.getJSONArray("formation")?.joinToString(", ") ?: ""
                append("${str("BattleFormation")}\n[$formation]", LogLevel.TRACE)
            }

            "BattleFormationParseFailed" -> append(
                str("BattleFormationParseFailed"),
                LogLevel.TRACE
            )

            "BattleFormationSelected" -> {
                val selected = subDetails?.getString("selected") ?: ""
                append("${str("BattleFormationSelected")}$selected", LogLevel.TRACE)
            }

            "BattleFormationOperUnavailable" -> {
                val name = subDetails?.getString("oper_name") ?: ""
                val reqType = subDetails?.getString("requirement_type") ?: ""
                val reason = when (reqType) {
                    "elite" -> resources.getString(R.string.maa_oper_unavailable_elite)
                    "level" -> resources.getString(R.string.maa_oper_unavailable_level)
                    "skill_level" -> resources.getString(R.string.maa_oper_unavailable_skill_level)
                    "module" -> resources.getString(R.string.maa_oper_unavailable_module)
                    else -> reqType
                }
                append(str("BattleFormationOperUnavailable", name, reason), LogLevel.ERROR)
                copilotRuntimeStateStore.markRequirementIgnored()
            }

            // 一图流数据辅助编队的预检结果，set_params 阶段发出
            "BattleFormationOperboxMatched" -> {
                val lines = subDetails?.getJSONArray("matched_groups").orEmpty().mapNotNull {
                    val group = it as? JSONObject ?: return@mapNotNull null
                    "${group.getString("group_name").orEmpty()} => ${group.getString("oper_name").orEmpty()}"
                }
                append(
                    (listOf(str("BattleFormationOperboxMatched")) + lines).joinToString("\n"),
                    LogLevel.INFO
                )
            }

            "BattleFormationOperbox1Unmatched" -> {
                val group = subDetails?.getString("group_name").orEmpty()
                val borrow = subDetails?.getString("may_borrow_oper").orEmpty()
                append(str("BattleFormationOperbox1Unmatched", group, borrow), LogLevel.WARNING)
            }

            "CopilotAction" -> handleCopilotAction(subDetails)
            "CopilotListLoadTaskFileSuccess" -> {
                val fileName = subDetails?.getString("file_name") ?: ""
                val stageName = subDetails?.getString("stage_name") ?: ""
                // 上游 #16985: core 回传当前作业在列表中的下标(普通/悖论均发), 用于跳过失败后正确归属
                val id = subDetails?.getInteger("id") ?: -1
                append("Parse $fileName[$stageName] Success", LogLevel.INFO)
                copilotRuntimeStateStore.resetRequirementIgnored()
                copilotRuntimeStateStore.setCurrentCopilotIndex(id)
            }

            "SSSStage" -> {
                val stage = subDetails?.getString("stage") ?: ""
                append(str("CurrentStage", stage), LogLevel.INFO)
            }

            "SSSSettlement" -> {
                val why = details.getString("why") ?: ""
                append(why, LogLevel.INFO)
            }

            "SSSGamePass" -> append(str("SSSGamePass"), LogLevel.RARE)
            "UnsupportedLevel" -> {
                val level = subDetails?.getString("level") ?: ""
                append("${str("UnsupportedLevel")}$level", LogLevel.ERROR)
                ioScope.launch {
                    achievementRepository.report {
                        event = AchievementEvents.SUB_TASK_EXTRA_INFO
                        "what" to what
                        "level" to level
                    }
                }
            }

            else -> {
                Timber.d("SubTaskExtraInfo unhandled what=$what")
            }
        }
    }

    // ==================== 辅助格式化方法 ====================

    private fun handleStageDrops(subDetails: JSONObject?) {
        val stageCode = subDetails?.getJSONObject("stage")?.getString("stageCode") ?: ""
        val stats = subDetails?.getJSONArray("stats")
        val curTimes = subDetails?.getIntValue("cur_times") ?: -1
        val sb = StringBuilder("$stageCode ${str("TotalDrop")}\n")
        val drops = mutableListOf<Pair<String, Int>>()

        if (stats.isNullOrEmpty()) {
            sb.append(str("NoDrop"))
        } else {
            for (i in 0 until stats.size) {
                val item = stats.getJSONObject(i)
                val itemId = item.getString("itemId") ?: ""
                val itemName = item.getString("itemName") ?: ""
                val displayName = if (itemName == "furni") str("FurnitureDrop") else itemName
                val quantity = item.getIntValue("quantity")
                val addQuantity = item.getIntValue("addQuantity")
                if (itemId.isNotEmpty() && addQuantity > 0) {
                    drops += itemId to addQuantity
                }
                sb.append("$displayName : $quantity")
                if (addQuantity > 0) sb.append(" (+$addQuantity)")
                if (i < stats.size - 1) sb.append("\n")
            }
        }

        if (curTimes > 0) sb.append("\n${str("CurTimes")} : $curTimes")

        // 剿灭周进度 (v6.9.0+): annihilation_weekly_process = [当前, 上限]
        val annihilationProcess = subDetails?.getJSONArray("annihilation_weekly_process")
        if (annihilationProcess != null && annihilationProcess.size == 2) {
            val cur = annihilationProcess.getIntValue(0)
            val total = annihilationProcess.getIntValue(1)
            if (cur >= 0 && total > 0) {
                sb.append("\n${str("AnnihilationMode")} : $cur / $total")
            }
        }

        sessionLogger.append(sb.toString(), LogLevel.TRACE)

        if (drops.isNotEmpty()) {
            // 同步写穿内存，下一关 TaskChainStart 立刻能 countOf 到本场掉落；
            // 目标档用开跑时捕获的那一档，避免中途切档串写，杂项由 DepotRepository.merge 统一过滤
            val written = depotRepository.merge(drops, runProfileId)
            // 开跑档在运行中被删时写不进去，每场会话只提醒一次
            if (!written && !dropWriteWarned) {
                dropWriteWarned = true
                append(
                    resources.getString(R.string.runlog_depot_drop_write_skipped),
                    LogLevel.WARNING,
                )
            }
        }
    }

    private fun appendDepotDelta(delta: DepotDelta) {
        val since = formatToolboxSyncTime(delta.fromMillis)
        val text = if (delta.changes.isEmpty()) {
            resources.getString(R.string.runlog_depot_delta_none, since)
        } else {
            resources.getString(R.string.runlog_depot_delta_summary, since, delta.changes.size)
        }
        append(text, LogLevel.TRACE)
    }

    // 对齐 WPF 只记日志不入库
    private fun handleInfrastRecycleProduct(subDetails: JSONObject?) {
        val lines = subDetails?.getJSONArray("drops").orEmpty().mapNotNull { drop ->
            (drop as? JSONObject)?.let { "${it.getString("itemName").orEmpty()} : ${it.getIntValue("quantity")}" }
        }
        append((listOf(str("InfrastRecycleProduct")) + lines).joinToString("\n"), LogLevel.TRACE)
    }

    private fun handleInfrastTrainingCompleted(subDetails: JSONObject?) {
        val operator = subDetails?.getString("operator") ?: ""
        val skill = subDetails?.getString("skill") ?: ""
        val level = subDetails?.getIntValue("level") ?: 0
        append(
            "[$operator] $skill\n${str("TrainingLevel")}: $level ${str("TrainingCompleted")}",
            LogLevel.INFO
        )
    }

    private fun handleInfrastTrainingTimeLeft(subDetails: JSONObject?) {
        val operator = subDetails?.getString("operator") ?: ""
        val skill = subDetails?.getString("skill") ?: ""
        val level = subDetails?.getIntValue("level") ?: 0
        val time = subDetails?.getString("time") ?: ""
        append(
            "[$operator] $skill\n${str("TrainingLevel")}: $level\n${str("TrainingTimeLeft")}: $time",
            LogLevel.INFO
        )
    }

    private fun handleUseMedicine(taskId: Int, subDetails: JSONObject?) {
        val count = subDetails?.getIntValue("count") ?: 0
        val isExpiring = subDetails?.getBooleanValue("is_expiring") ?: false
        if (count > 0) medicineUsedTotal += count

        if (count == -1) {
            append("${str("MedicineUsed")} Unknown times", LogLevel.ERROR)
            return
        }

        val baseLog = if (isExpiring) {
            if (count > 0) expiringMedicineUsedTotal += count
            // 上游 dev-v2 925ff331a: 回调不带 expire_days, 反查当前任务的配置计算天数
            val days = expireDaysOf(taskId)
            val prefix = if (days > 0) {
                str("ExpiringMedicineUsedDays", days)
            } else {
                str("ExpiringMedicineUsed")
            }
            "$prefix (+$count, ${str("Total")}: $medicineUsedTotal)"
        } else {
            "${str("MedicineUsed")} (+$count, ${str("Total")}: $medicineUsedTotal)"
        }

        // 上游 #17034: medicines 数组逐种打印 使用量/库存 (expire_days 上游亦未使用)
        val medicines = subDetails?.getJSONArray("medicines")
        val suffix = buildString {
            if (medicines != null) {
                for (i in 0 until medicines.size) {
                    val m = medicines.getJSONObject(i) ?: continue
                    append("\n").append(
                        str(
                            "UseMedicine.MedicineInfo",
                            m.getIntValue("use"),
                            m.getIntValue("inventory")
                        )
                    )
                }
            }
        }

        append(baseLog + suffix, LogLevel.INFO)
        if (count > 0) {
            ioScope.launch {
                achievementRepository.report {
                    event = AchievementEvents.MEDICINE_USED
                    "isExpiring" to isExpiring
                    "expiringTotal" to expiringMedicineUsedTotal
                    amount = count
                }
            }
        }
    }

    /** 找不到节点为 0，对齐 WPF FightTaskUserControlModel.Callback */
    private fun expireDaysOf(taskId: Int): Int {
        val nodeId = statusTracker.getNodeId(taskId) ?: return 0
        return when (val config = chainState.chain.value.firstOrNull { it.id == nodeId }?.config) {
            is FightConfig -> config.effectiveExpireDays(activityManager)
            is DepotMaintainConfig -> config.effectiveExpireDays(activityManager)
            else -> 0
        }
    }

    private fun currentRoguelikeConfig(): RoguelikeConfig? =
        chainState.chain.value.firstNotNullOfOrNull { it.config as? RoguelikeConfig }

    /**
     * 生效顺位的开局干员名，逗号分隔
     * 任一顺位命中都该算数（对齐 WPF isPallasStarter 的 Any），成就侧用 HAS_ITEM 取元素
     */
    private fun normalizedRoguelikeCoreChars(): String =
        currentRoguelikeConfig()?.normalizedStartingOperNames(resourceDataManager)
            .orEmpty().joinToString(",")

    private fun handleReclamationReport(subDetails: JSONObject?) {
        val totalBadges = subDetails?.getIntValue("total_badges") ?: 0
        val badges = subDetails?.getIntValue("badges") ?: 0
        val totalCp = subDetails?.getIntValue("total_construction_points") ?: 0
        val cp = subDetails?.getIntValue("construction_points") ?: 0
        append(
            "${str("AlgorithmFinish")}\n${str("AlgorithmBadge")}: $totalBadges(+$badges)\n${str("AlgorithmConstructionPoint")}: $totalCp(+$cp)",
            LogLevel.TRACE
        )
    }

    private fun handleCopilotAction(subDetails: JSONObject?) {
        val doc = subDetails?.getString("doc")
        if (!doc.isNullOrEmpty()) {
            append(doc, LogLevel.MESSAGE)
        } else {
            val action = subDetails?.getString("action") ?: ""
            val target = subDetails?.getString("target") ?: ""
            append(str("CurrentSteps", str(action), target), LogLevel.TRACE)
        }

        val elapsedTime = subDetails?.getIntValue("elapsed_time") ?: -1
        if (elapsedTime >= 0) {
            append(str("ElapsedTime", elapsedTime), LogLevel.MESSAGE)
        }
    }

    // ==================== 公招干员信息解析 ====================

    /**
     * 参考 WPF ToolboxViewModel.UpdateRecruitResult，颜色由 UI 层按主题渲染
     * JSON：details.result = [{ level, tags[], opers[{ id, name, level }] }, ...]
     */
    private fun buildRecruitResultTooltip(
        details: JSONObject?,
        owned: RecruitOwnedLookup?,
    ): List<RecruitCombination>? {
        val resultArray = details?.getJSONArray("result") ?: return null
        if (resultArray.isEmpty()) return null

        val combos = resultArray.mapNotNull { entry ->
            val comb = entry as? JSONObject ?: return@mapNotNull null
            val tagLevel = comb.getIntValue("level")
            val tags = comb.getJSONArray("tags")?.mapNotNull { it?.toString() } ?: emptyList()
            val opers = comb.getJSONArray("opers")?.mapNotNull { operEntry ->
                val oper = operEntry as? JSONObject ?: return@mapNotNull null
                val operName = oper.getString("name") ?: return@mapNotNull null
                val operId = oper.getString("id").orEmpty()
                val operLevel = oper.getIntValue("level")
                RecruitOper(
                    starLevel = operLevel,
                    name = resourceDataManager.getLocalizedCharacterName(operName) ?: operName,
                    id = operId,
                    ownership = owned?.of(operId, operName, operLevel, tagLevel)
                        ?: RecruitOperOwnership.Unknown,
                )
            }?.sortedWith(recruitOperOrder) ?: emptyList()
            RecruitCombination(starLevel = tagLevel, tags = tags, opers = opers)
        }

        return combos.takeIf { it.isNotEmpty() }
    }

    private fun recruitOwnedLookup(): RecruitOwnedLookup? =
        runCatching { toolboxResultCollector.recruitOwnedLookup(runProfileId) }
            .onFailure { Timber.w(it, "读取公招比对用干员箱失败，本条结果不标拥有状态") }
            .getOrNull()

    /**
     * 像素画进度写运行日志
     * Core 每满 10 格报一次、每色收尾再报一次，最后一色画满即为完成
     */
    private fun logPixelPaintProgress(progress: PixelPaintProgress?) {
        progress ?: return
        if (progress.total > 0 && progress.done >= progress.total) {
            append(resources.getString(R.string.pixel_art_log_done), LogLevel.SUCCESS)
        } else {
            append(
                resources.getString(R.string.pixel_art_progress, progress.done, progress.total),
                LogLevel.TRACE,
            )
        }
    }

    /**
     * 材料合成日志
     * Core 递归补齐下级材料，depth 从 0 起，展示时 +1；Failed 的 result 映射为原因文案
     */
    private fun logMaterialSynthesis(what: String, subDetails: JSONObject?) {
        val material = subDetails?.getString("material").orEmpty()
        when (what) {
            "MaterialSynthesisStart" -> append(
                resources.getString(R.string.material_synthesis_log_start), LogLevel.INFO
            )

            "MaterialSynthesisMaterial" -> append(
                resources.getString(
                    R.string.material_synthesis_log_material,
                    material,
                    subDetails?.getIntValue("count") ?: 0,
                    (subDetails?.getIntValue("depth") ?: 0) + 1,
                ),
                LogLevel.INFO,
            )

            "MaterialSynthesisIngredient" -> append(
                resources.getString(
                    R.string.material_synthesis_log_ingredient,
                    material,
                    subDetails?.getIntValue("ingredient") ?: 0,
                ),
                LogLevel.INFO,
            )

            "MaterialSynthesisIngredientUnavailable" -> append(
                resources.getString(
                    R.string.material_synthesis_log_ingredient_unavailable,
                    material,
                    subDetails?.getIntValue("ingredient") ?: 0,
                ),
                LogLevel.WARNING,
            )

            "MaterialSynthesisOperator" -> append(
                resources.getString(R.string.material_synthesis_log_operator, material),
                LogLevel.INFO,
            )

            "MaterialSynthesisCraft" -> append(
                resources.getString(
                    R.string.material_synthesis_log_craft,
                    material,
                    subDetails?.getIntValue("count") ?: 0,
                ),
                LogLevel.INFO,
            )

            "MaterialSynthesisReturn" -> append(
                resources.getString(R.string.material_synthesis_log_return, material),
                LogLevel.INFO,
            )

            "MaterialSynthesisCompleted" -> append(
                resources.getString(R.string.material_synthesis_log_done), LogLevel.SUCCESS
            )

            "MaterialSynthesisFailed" -> {
                val reasonRes = when (subDetails?.getString("result")) {
                    "insufficient_resources" -> R.string.material_synthesis_reason_insufficient_resources
                    "operator_unavailable" -> R.string.material_synthesis_reason_operator_unavailable
                    "unsupported" -> R.string.material_synthesis_reason_unsupported
                    "navigation_failed" -> R.string.material_synthesis_reason_navigation_failed
                    else -> R.string.material_synthesis_reason_unknown
                }
                append(
                    resources.getString(
                        R.string.material_synthesis_log_failed,
                        resources.getString(reasonRes),
                    ),
                    LogLevel.ERROR,
                )
            }
        }
    }

    // ==================== 肉鸽事件回调 ====================

    private fun handleRoguelikeEncounterOptions(subDetails: JSONObject?) {
        val options = subDetails?.getJSONArray("options") ?: return
        val lines = buildList {
            add(str("RoguelikeEncounterOptions", options.size))
            for (i in options.indices) {
                val option = options.getJSONObject(i) ?: continue
                val key = if (option.getBooleanValue("enabled")) {
                    "RoguelikeEncounterEnabledOption"
                } else {
                    "RoguelikeEncounterDisabledOption"
                }
                add(str(key, option.getString("text").orEmpty()))
            }
        }
        append(lines.joinToString("\n"), LogLevel.INFO)
    }

    // 理由取自策略文件里命中规则的 description，兜底选择不显示
    private fun handleRoguelikeEventSelected(subDetails: JSONObject?) {
        val optionText = subDetails?.getString("option_text").orEmpty()
        val reason = subDetails?.getString("rule_description")
        val message = when {
            subDetails?.getBooleanValue("used_fallback") == true ->
                str("RoguelikeEventSelectedFallback", optionText)

            reason.isNullOrBlank() -> str("RoguelikeEventSelected", optionText)
            else -> str("RoguelikeEventSelectedWithReason", optionText, reason)
        }
        append(message, LogLevel.INFO)
    }

    // ==================== 黑流树海回调 ====================

    private fun handleBlackFlowStrategyResult(subDetails: JSONObject?) {
        val outcome = resources.getString(
            BlackFlowLogText.outcome(subDetails?.getString("outcome"))
        )
        val reason = resources.getString(
            BlackFlowLogText.terminationReason(subDetails?.getString("termination_reason"))
        )
        append(
            resources.getString(R.string.blackflow_strategy_result, outcome, reason),
            if (subDetails?.getBooleanValue("succeeded") == true) LogLevel.INFO else LogLevel.WARNING,
        )
    }

    // 零件箱超载清理，name 仅 discarded 时有值
    private fun handleBlackFlowInventoryCleanup(subDetails: JSONObject?) {
        when (subDetails?.getString("status")) {
            "started" -> append(
                resources.getString(R.string.blackflow_inventory_cleanup_started), LogLevel.WARNING
            )

            "discarded" -> append(
                resources.getString(
                    R.string.blackflow_inventory_cleanup_discarded,
                    subDetails.getString("name").orEmpty(),
                ),
                LogLevel.INFO,
            )

            "completed" -> append(
                resources.getString(R.string.blackflow_inventory_cleanup_completed), LogLevel.SUCCESS
            )

            "failed" -> append(
                resources.getString(R.string.blackflow_inventory_cleanup_failed), LogLevel.ERROR
            )
        }
    }

    private fun handleBlackFlowRoutingDecision(subDetails: JSONObject?) {
        val movement = resources.getString(
            BlackFlowLogText.movement(subDetails?.getString("movement"))
        )
        // 节点有具名就用具名，没有才退回类型；core 只给简体中文名，其他语言界面一律按类型取
        val isChinese = resources.configuration.locales[0].language == "zh"
        val nodeName = subDetails?.getString("node_name")?.takeIf { isChinese && it.isNotBlank() }
            ?: resources.getString(BlackFlowLogText.nodeType(subDetails?.getString("node_type")))
        // 上游不再显示决策原因，core 也不再上报 reason_detail
        append(
            resources.getString(
                R.string.blackflow_routing_decision,
                subDetails?.getIntValue("floor") ?: 0,
                subDetails?.getIntValue("action_points_before") ?: 0,
                subDetails?.getIntValue("action_points_after") ?: 0,
                movement,
                nodeName,
                subDetails?.getIntValue("safety_margin") ?: 0,
            ),
            LogLevel.INFO,
        )
    }

    // 支援页认出的奖励名随状态一起显示，方便看出有没有认错
    private fun handleBlackFlowStartRun(subDetails: JSONObject?) {
        val status = subDetails?.getString("status")
        val textRes = BlackFlowLogText.startRunStatus(status) ?: return
        val rewards = subDetails?.getJSONArray("rewards")?.joinToString("、").orEmpty()
        val message = resources.getString(textRes) + if (rewards.isEmpty()) "" else
            "\n" + resources.getString(R.string.blackflow_start_run_rewards_seen, rewards)
        val level = when (status) {
            "completed" -> LogLevel.SUCCESS
            "reward_recognition_failed", "reward_page_missing", "reward_unrecognized" -> LogLevel.ERROR
            else -> LogLevel.INFO
        }
        append(message, level)
    }

    private fun handleBlackFlowMilestoneChanged(subDetails: JSONObject?) {
        val statusCode = subDetails?.getString("status")
        // inactive 是纯状态位翻转，上游也不打日志
        if (statusCode == "inactive") return
        val id = subDetails?.getString("milestone_id").orEmpty()
        val milestone = BlackFlowLogText.milestone(id)?.let { resources.getString(it) }
            ?: id.takeIf { it.isNotBlank() }
            ?: resources.getString(R.string.blackflow_milestone_unknown)
        val status = resources.getString(BlackFlowLogText.milestoneStatus(statusCode))
        val level = when (statusCode) {
            "satisfied" -> LogLevel.SUCCESS
            "missed", "impossible" -> LogLevel.WARNING
            else -> LogLevel.INFO
        }
        append(resources.getString(R.string.blackflow_milestone_changed, milestone, status), level)
    }

    // ==================== 基建自定义排班提示 ====================

    /** 命中但在班/心情不足被排除时 core 单独带名单，有名单就提示计划内排除，不误报成名单错误 */
    private fun handleInfrastAssistantNotFound(subDetails: JSONObject?) {
        val working = localizedOperNames(subDetails?.getJSONArray("working_excluded"))
        val lowMood = localizedOperNames(subDetails?.getJSONArray("low_mood_excluded"))
        val (key, names) = when {
            working.isNotEmpty() -> "InfrastAssistantWorkingExcluded" to working
            lowMood.isNotEmpty() -> "InfrastAssistantLowMood" to lowMood
            else -> "InfrastAssistantNotFound" to
                    localizedOperNames(subDetails?.getJSONArray("candidates"))
        }
        append(str(key, names.joinToString(", ")), LogLevel.WARNING)
    }

    private fun handleInfrastRoomKeptUnchanged(subDetails: JSONObject?) {
        val facility = subDetails?.getString("facility").orEmpty()
        val reason = subDetails?.getString("reason")
        // 整设施未配置房间，没有有意义的房间序号
        if (reason == "facility_empty") {
            append(facilityLine(facility, null), LogLevel.TRACE)
            append(str("InfrastFacilityKeptUnchanged"), LogLevel.TRACE)
            return
        }
        val reasonKey = when (reason) {
            "candidates_working" -> "InfrastCandidatesWorking"
            "candidates_low_mood" -> "InfrastCandidatesLowMood"
            "candidates_unavailable" -> "InfrastCandidatesUnavailable"
            else -> "InfrastRoomKeptUnchanged"
        }
        appendFacilityReason(facility, subDetails?.getIntValue("index") ?: 0, str(reasonKey))
    }

    /** 同房间已打过设施行时只追加原因，进设施前的拦截没有设施行，先补一行 */
    private fun appendFacilityReason(facility: String, index: Int, reason: String) {
        val displayIndex = index + 1
        val key = "$facility#$displayIndex"
        if (key != lastFacilityKey) {
            append(facilityLine(facility, displayIndex), LogLevel.TRACE)
            lastFacilityKey = key
        }
        append(reason, LogLevel.TRACE)
    }

    private fun facilityLine(facility: String, displayIndex: Int?): String {
        val head = "${str("ThisFacility")}${str(facility)}"
        return displayIndex?.let { "$head ${String.format(Locale.US, "%02d", it)}" } ?: head
    }

    /** 未收录的干员保留配置原名 */
    private fun localizedOperNames(names: JSONArray?): List<String> =
        names.orEmpty().mapNotNull { it?.toString()?.takeIf(String::isNotBlank) }.map {
            resourceDataManager.getLocalizedCharacterName(it, appSettings.displayLanguage) ?: it
        }

    // ==================== 字符串资源辅助方法 ====================

    /** core 回调 why -> 本地化文案，未收录的原样返回 */
    private fun localizedWhy(why: String): String = when (why) {
        "recognition error" -> str("IdentifyTheMistakes")
        "refresh count reached the limit" -> str("RecruitRefreshLimitReached")
        "UnknownStage" -> str("PenguinUploadUnknownStage")
        "NotThreeStars" -> str("PenguinUploadNotThreeStars")
        "UnknownTimes" -> str("PenguinUploadUnknownTimes")
        "UnknownDropType" -> str("PenguinUploadUnknownDropType")
        "UnknownDrops" -> str("PenguinUploadUnknownDrops")
        else -> why
    }

    private fun str(key: String): String = MaaStringRes.getString(resources, packageName, key)

    private fun str(key: String, vararg args: Any): String =
        MaaStringRes.getString(resources, packageName, key, *args)

    /** 资源损坏：队列剩余任务一并停下，并推送通知，同掉线停机 */
    private fun stopForBrokenResource(message: String) {
        append(message, LogLevel.ERROR)
        notificationCenter.notifySubTaskFailure(message, sendExternal = true)
        executionStateHolder.requestStopFromCallback()
    }

    /** details.details.<key> 字符串数组，跳过空项后逗号拼接 */
    private fun detailNames(details: JSONObject, key: String): String =
        details.getJSONObject("details")?.getJSONArray(key)
            ?.mapNotNull { (it as? String)?.ifEmpty { null } }
            .orEmpty()
            .joinToString(", ")

    private fun reportSubTaskError(subtask: String) {
        ioScope.launch {
            achievementRepository.report {
                event = AchievementEvents.SUB_TASK_ERROR
                "subtask" to subtask
            }
        }
    }

    private fun append(content: String, level: LogLevel) {
        sessionLogger.append(content, level)
    }

    private fun appendRecruitTip(tag: String, level: LogLevel, kind: RecruitTagsKind) {
        val label = str("RecruitingTips")
        sessionLogger.append(
            LogItem(
                content = "$label\n$tag",
                level = level,
                recruitTags = RecruitTagsLog(label, listOf(tag), kind),
            )
        )
    }
}
