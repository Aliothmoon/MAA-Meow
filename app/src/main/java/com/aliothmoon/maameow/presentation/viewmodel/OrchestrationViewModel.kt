package com.aliothmoon.maameow.presentation.viewmodel

import androidx.lifecycle.ViewModel
import com.aliothmoon.maameow.data.model.TaskProfile
import com.aliothmoon.maameow.data.preferences.OrchestrationStore
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.orchestration.OrchestrationRunner
import kotlinx.coroutines.flow.StateFlow

/** 「编排」页：管理按顺序执行的配置档列表，并驱动 OrchestrationRunner */
class OrchestrationViewModel(
    private val store: OrchestrationStore,
    private val runner: OrchestrationRunner,
    chainState: TaskChainState,
) : ViewModel() {

    val orchestrations = store.orchestrations
    val isLoaded = store.isLoaded
    val profiles: StateFlow<List<TaskProfile>> = chainState.profiles
    val activeProfileId: StateFlow<String> = chainState.profileId
    val runState = runner.state
    val events = runner.events
    val isRunning: Boolean get() = runner.isRunning

    fun create(name: String) = store.create(name)

    fun rename(id: String, name: String) = store.rename(id, name)

    fun delete(id: String) = store.delete(id)

    fun addStep(orchestrationId: String, profileId: String) = store.addStep(orchestrationId, profileId)

    fun removeStep(orchestrationId: String, stepId: String) = store.removeStep(orchestrationId, stepId)

    fun moveStep(orchestrationId: String, stepId: String, delta: Int) = store.moveStep(orchestrationId, stepId, delta)

    fun start(orchestrationId: String) = runner.start(orchestrationId)

    fun stop() = runner.stop()
}
