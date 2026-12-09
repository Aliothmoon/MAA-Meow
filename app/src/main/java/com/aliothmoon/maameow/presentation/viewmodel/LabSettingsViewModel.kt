package com.aliothmoon.maameow.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aliothmoon.maameow.data.preferences.LabSettingsManager
import com.aliothmoon.maameow.domain.models.LabFeature
import com.aliothmoon.maameow.domain.models.LabFeatures
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class LabFeatureUiItem(
    val feature: LabFeature,
    val enabled: Boolean,
    val applicable: Boolean,
)

class LabSettingsViewModel(
    private val labSettingsManager: LabSettingsManager,
) : ViewModel() {

    val items: StateFlow<List<LabFeatureUiItem>> = labSettingsManager.enabledIds
        .map(::buildItems)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            buildItems(labSettingsManager.enabledIds.value),
        )

    fun setEnabled(feature: LabFeature, enabled: Boolean) {
        viewModelScope.launch {
            labSettingsManager.setEnabled(feature, enabled)
        }
    }

    fun resetAll() {
        viewModelScope.launch {
            labSettingsManager.resetAll()
        }
    }

    private fun buildItems(enabledIds: Set<String>): List<LabFeatureUiItem> =
        LabFeatures.all.map { feature ->
            LabFeatureUiItem(
                feature = feature,
                enabled = feature.id in enabledIds,
                applicable = feature in labSettingsManager.applicableFeatures,
            )
        }
}
