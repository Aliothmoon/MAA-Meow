package com.aliothmoon.maameow.presentation.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.model.LogItem
import com.aliothmoon.maameow.data.model.MallConfigEdit
import com.aliothmoon.maameow.data.model.TaskParamProvider
import com.aliothmoon.maameow.data.model.TaskTypeInfo
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.launch.PlanSideTaskRunner
import com.aliothmoon.maameow.domain.service.AchievementReporter
import com.aliothmoon.maameow.domain.service.MaaCompositionService
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import com.aliothmoon.maameow.domain.usecase.PrepareTaskStartUseCase
import com.aliothmoon.maameow.domain.usecase.TaskStartContext
import com.aliothmoon.maameow.domain.usecase.TaskStartDecision
import com.aliothmoon.maameow.domain.usecase.TaskStartMode
import com.aliothmoon.maameow.overlay.OverlayController
import com.aliothmoon.maameow.presentation.state.UiEffect
import com.aliothmoon.maameow.presentation.view.panel.FloatingPanelState
import com.aliothmoon.maameow.presentation.view.panel.PanelDialogConfirmAction
import com.aliothmoon.maameow.presentation.view.panel.PanelDialogUiState
import com.aliothmoon.maameow.presentation.view.panel.PanelTab
import com.aliothmoon.maameow.utils.i18n.resolve
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber


class ExpandedControlPanelViewModel(
    val chainState: TaskChainState,
    private val application: Context,
    private val prepareTaskStart: PrepareTaskStartUseCase,
    private val compositionService: MaaCompositionService,
    private val overlayController: OverlayController,
    private val sessionLogger: MaaSessionLogger,
    private val achievementReporter: AchievementReporter,
    private val sideTaskRunner: PlanSideTaskRunner,
    private val appSettingsManager: AppSettingsManager,
) : ViewModel() {

    private val _state = MutableStateFlow(FloatingPanelState())
    val state: StateFlow<FloatingPanelState> = _state.asStateFlow()
    val runtimeLogs: StateFlow<List<LogItem>> = sessionLogger.logs

    private val _effects = Channel<UiEffect>(Channel.BUFFERED)
    val effects = _effects.receiveAsFlow()

    private var pendingStartContext: TaskStartContext? = null

    init {
        viewModelScope.launch {
            overlayController.signal.collect { endState ->
                Timber.d("Overlay result received: $endState")
                showDialog(application.createExecutionEndDialog(endState))
            }
        }
        observeDefaultTaskSelection()
    }

    /**
     * 首次展开 / 选中失效时默认打开任务链第一项，避免右侧一直停在空占位
     * 新增任务、配置管理模式下不自动改写选中
     */
    private fun observeDefaultTaskSelection() {
        viewModelScope.launch {
            combine(chainState.chain, _state) { nodes, ui ->
                resolveTaskPanelSelectedNodeId(
                    nodes = nodes,
                    selectedNodeId = ui.selectedNodeId,
                    isAddingTask = ui.isAddingTask,
                    isProfileMode = ui.isProfileMode,
                )
            }
                .distinctUntilChanged()
                .collect { resolved ->
                    if (_state.value.selectedNodeId != resolved) {
                        _state.update { it.copy(selectedNodeId = resolved) }
                    }
                }
        }
    }

    fun onNodeEnabledChange(nodeId: String, enabled: Boolean) {
        viewModelScope.launch {
            runCatching { chainState.setNodeEnabled(nodeId, enabled) }
                .onSuccess {
                    Timber.d("Updated node %s enabled: %s", nodeId, enabled)
                }
                .onFailure { e ->
                    Timber.e(e, "Failed to update node enabled: ${e.message}")
                }
        }
    }

    fun onNodeMove(fromIndex: Int, toIndex: Int) {
        viewModelScope.launch {
            runCatching { chainState.reorderNodes(fromIndex, toIndex) }
                .onSuccess {
                    Timber.d("Moved node from %d to %d", fromIndex, toIndex)
                }
                .onFailure { e ->
                    Timber.e(e, "Failed to reorder nodes: ${e.message}")
                }
        }
    }

    fun onNodeSelected(nodeId: String) {
        _state.update { it.copy(selectedNodeId = nodeId, isAddingTask = false) }
        Timber.d("Selected node: %s", nodeId)
    }

    fun onToggleEditMode() {
        _state.update {
            it.copy(
                isEditMode = !it.isEditMode,
                isAddingTask = false,
                isProfileMode = false
            )
        }
        Timber.d("Edit mode toggled: %s", _state.value.isEditMode)
    }

    fun onToggleProfileMode() {
        _state.update {
            it.copy(
                isProfileMode = !it.isProfileMode,
                isEditMode = false,
                isAddingTask = false
            )
        }
        Timber.d("Profile mode toggled: %s", _state.value.isProfileMode)
    }

    fun onSwitchProfile(profileId: String) {
        viewModelScope.launch {
            chainState.switchProfile(profileId)
            // 切换后清除选中状态
            _state.update { it.copy(selectedNodeId = null) }
        }
    }

    fun onCreateProfile() {
        viewModelScope.launch {
            chainState.createProfile()
            _state.update { it.copy(selectedNodeId = null) }
        }
    }

    fun onDeleteProfile(profileId: String) {
        viewModelScope.launch {
            chainState.removeProfile(profileId)
            _state.update { it.copy(selectedNodeId = null) }
        }
    }

    fun onRenameProfile(profileId: String, name: String) {
        viewModelScope.launch {
            chainState.renameProfile(profileId, name)
        }
    }

    fun onDuplicateProfile(profileId: String) {
        viewModelScope.launch {
            chainState.duplicateProfile(profileId)
        }
    }

    fun onProfileRunDurationLimitChange(profileId: String, minutes: Int) {
        viewModelScope.launch {
            chainState.setProfileRunDurationLimit(profileId, minutes)
        }
    }

    /** 开启时从全局时长起步，再按需微调 */
    fun onProfileRunDurationLimitEnabledChange(profileId: String, enabled: Boolean) {
        val minutes = appSettingsManager.runDurationLimitMinutes.value.takeIf { enabled }
        viewModelScope.launch {
            chainState.setProfileRunDurationLimit(profileId, minutes)
        }
    }

    fun onReorderProfile(fromIndex: Int, toIndex: Int) {
        viewModelScope.launch {
            runCatching { chainState.reorderProfiles(fromIndex, toIndex) }
                .onFailure { e -> Timber.e(e, "Failed to reorder profile: ${e.message}") }
        }
    }

    fun onToggleAddingTask() {
        _state.update { it.copy(isAddingTask = !it.isAddingTask, selectedNodeId = null) }
        Timber.d("Adding task mode toggled: %s", _state.value.isAddingTask)
    }

    fun onAddNode(typeInfo: TaskTypeInfo) {
        viewModelScope.launch {
            val nodeId = chainState.addNode(typeInfo)
            _state.update { it.copy(isAddingTask = false, selectedNodeId = nodeId) }
        }
    }

    fun onRemoveNode(nodeId: String) {
        viewModelScope.launch {
            chainState.removeNode(nodeId)
            if (_state.value.selectedNodeId == nodeId) {
                _state.update { it.copy(selectedNodeId = null) }
            }
        }
    }

    fun onDuplicateNode(nodeId: String) {
        viewModelScope.launch {
            val newId = chainState.duplicateNode(nodeId)
            if (newId.isNotEmpty()) {
                _state.update { it.copy(selectedNodeId = newId) }
            }
        }
    }

    fun onRenameNode(nodeId: String, newName: String) {
        viewModelScope.launch {
            chainState.renameNode(nodeId, newName)
        }
    }

    fun onNodeConfigChange(nodeId: String, config: TaskParamProvider, originalConfig: TaskParamProvider) {
        viewModelScope.launch {
            chainState.updateNodeConfig(nodeId, config, originalConfig)
        }
    }

    fun onMallConfigEdit(profileId: String, nodeId: String, edit: MallConfigEdit) {
        viewModelScope.launch { chainState.editMallConfig(profileId, nodeId, edit) }
    }

    fun onFightStageMove(profileId: String, nodeId: String, order: List<String>, from: Int, to: Int) {
        viewModelScope.launch { chainState.moveFightStage(profileId, nodeId, order, from, to) }
    }

    fun onTabChange(tab: PanelTab) {
        _state.update { it.copy(currentTab = tab) }
        Timber.d("Selected tab: %s", tab.name)
    }

    private fun showDialog(dialog: PanelDialogUiState) {
        _state.update { it.copy(dialog = dialog) }
    }

    fun onDialogDismiss() {
        pendingStartContext = null
        _state.update { it.copy(dialog = null) }
    }

    fun onDialogConfirm() {
        when (state.value.dialog?.confirmAction) {
            PanelDialogConfirmAction.DISMISS_ONLY -> {
                onDialogDismiss()
            }

            PanelDialogConfirmAction.CONFIRM_PENDING_START -> {
                val pending = pendingStartContext
                _state.update { it.copy(dialog = null) }
                pendingStartContext = null
                if (pending != null) {
                    launchManualStart(pending)
                }
            }

            PanelDialogConfirmAction.GO_LOG -> {
                onTabChange(PanelTab.LOG)
                onDialogDismiss()
            }

            PanelDialogConfirmAction.GO_LOG_AND_STOP -> {
                onTabChange(PanelTab.LOG)
                onDialogDismiss()
                viewModelScope.launch {
                    compositionService.stop()
                }
            }

            null -> Unit
        }
    }

    fun onClearLogs() {
        sessionLogger.clearRuntimeLogs()
    }

    fun onStartTasks() {
        launchManualStart(TaskStartContext(mode = TaskStartMode.MANUAL))
    }

    fun onStartTasksFrom(nodeId: String) {
        launchManualStart(TaskStartContext(mode = TaskStartMode.MANUAL, fromNodeId = nodeId))
    }

    /** 等热更期间 Core 仍是 IDLE，不拦会叠出第二次启动 */
    private fun launchManualStart(context: TaskStartContext) {
        if (_state.value.isStartPending) return
        _state.update { it.copy(isStartPending = true) }
        viewModelScope.launch {
            try {
                // 与链同时取，准备期间切换配置不串
                val runProfileId = context.profileId ?: chainState.profileId.value
                val profileRunDurationLimit = chainState.activeRunDurationLimitMinutes
                val plan = when (
                    val decision = prepareTaskStart(
                        chain = chainState.chain.value,
                        context = context.copy(profileId = runProfileId),
                    )
                ) {
                    is TaskStartDecision.Ready -> {
                        pendingStartContext = null
                        decision.plan
                    }

                    is TaskStartDecision.Blocked -> {
                        pendingStartContext = null
                        val message = decision.message
                        Timber.w("Validation failed: %s", message.resolve(application))
                        showDialog(application.createStartBlockedDialog(message))
                        return@launch
                    }

                    is TaskStartDecision.RequiresConfirmation -> {
                        pendingStartContext = context.acknowledged(decision.acknowledgement)
                        showDialog(
                            application.createStartWarningDialog(decision.acknowledgement, decision.message)
                        )
                        return@launch
                    }
                }

                if (plan.params.isEmpty()) {
                    // 只有旁路任务，不起 Core；界面上没运行态，靠 Toast 报开始与结果
                    // 旁路任务跑完才返回，先切页才能边跑边看日志
                    onTabChange(PanelTab.LOG)
                    sideTaskRunner.runWithoutCore(plan.sideTasks) { _effects.send(UiEffect.toast(it)) }
                    return@launch
                }

                Timber.i("=== Task JSON List (%d tasks) ===", plan.params.size)
                plan.params.forEachIndexed { index, params ->
                    Timber.i("[%d] Type: %s", index, params.type.value)
                    Timber.i("    Params: %s", params.params)
                }
                Timber.i("=== End Task JSON List ===")

                val result = compositionService.start(
                    tasks = plan.params,
                    clientType = plan.clientType,
                    profileRunDurationLimitMinutes = profileRunDurationLimit,
                    preflightLogs = plan.logs,
                    fallbacks = plan.fallbacks,
                    profileId = plan.profileId,
                )
                val message = application.formatStartResult(result)
                if (result is MaaCompositionService.StartResult.Success) {
                    // 晚于 startSession 发出，拉取日志才有会话接住
                    sideTaskRunner.launch(plan.sideTasks)
                    achievementReporter.reportTaskStarted(
                        taskCount = plan.params.size,
                        launchesGame = plan.launchesGame,
                        gameAliveBeforeStart = plan.gameAliveBeforeStart,
                    )
                    // 成功时用 Toast 简短提示
                    _effects.send(UiEffect.toast(message))
                    onTabChange(PanelTab.LOG)
                } else {
                    // 失败时通过 StateFlow 通知 UI 展示 OverlayDialog
                    Timber.w("Start failed: %s", message.resolve(application))
                    showDialog(application.createStartFailedDialog(message))
                }
            } finally {
                _state.update { it.copy(isStartPending = false) }
            }
        }
    }
}
