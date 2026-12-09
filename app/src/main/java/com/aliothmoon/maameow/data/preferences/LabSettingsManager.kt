package com.aliothmoon.maameow.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aliothmoon.maameow.domain.models.LabFeature
import com.aliothmoon.maameow.domain.models.LabFeatures
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 独立 DataStore，不进 ConfigBackup 与系统备份
 * 构造不阻塞读盘，启动阶段读 `.value` 前须先 [awaitLoaded]
 */
class LabSettingsManager(
    private val dataStore: DataStore<Preferences>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val applicableFeatures: List<LabFeature> = LabFeatures.all.filter { it.isApplicable() }

    private val applicableIds: Set<String> = applicableFeatures.mapTo(LinkedHashSet()) { it.id }
    private val remoteApplicableIds: Set<String> = applicableFeatures
        .filter { it.syncToRemote }
        .mapTo(LinkedHashSet()) { it.id }

    private val _enabledIds = MutableStateFlow<Set<String>>(emptySet())
    val enabledIds: StateFlow<Set<String>> = _enabledIds.asStateFlow()

    private val _remoteEnabledIds = MutableStateFlow<Set<String>>(emptySet())
    val remoteEnabledIds: StateFlow<Set<String>> = _remoteEnabledIds.asStateFlow()

    private val loaded = CompletableDeferred<Unit>()

    suspend fun awaitLoaded() = loaded.await()

    fun isEnabled(feature: LabFeature): Boolean = feature.id in _enabledIds.value

    suspend fun setEnabled(feature: LabFeature, enabled: Boolean) {
        if (enabled && feature.id !in applicableIds) return
        val prefs = dataStore.edit { prefs ->
            val current = prefs[ENABLED_IDS_KEY].orEmpty()
            prefs[ENABLED_IDS_KEY] = if (enabled) current + feature.id else current - feature.id
        }
        publish(prefs[ENABLED_IDS_KEY].orEmpty())
    }

    suspend fun resetAll() {
        dataStore.edit { it.remove(ENABLED_IDS_KEY) }
        publish(emptySet())
    }

    /** 仅含当前设备适用的实验项 */
    fun states(): Map<LabFeature, Boolean> = buildMap {
        val active = _enabledIds.value
        for (feature in applicableFeatures) {
            put(feature, feature.id in active)
        }
    }

    private fun publish(persisted: Set<String>) {
        val active = persisted.filterTo(LinkedHashSet()) { it in applicableIds }
        _enabledIds.value = active
        _remoteEnabledIds.value = active.filterTo(LinkedHashSet()) { it in remoteApplicableIds }
    }

    init {
        scope.launch {
            dataStore.data.collect { prefs ->
                publish(prefs[ENABLED_IDS_KEY].orEmpty())
                loaded.complete(Unit)
            }
        }.invokeOnCompletion { cause ->
            if (cause != null) loaded.completeExceptionally(cause)
        }
    }

    companion object {
        private val Context.labDataStore: DataStore<Preferences> by preferencesDataStore(
            name = "lab_settings",
            corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
        )

        internal val ENABLED_IDS_KEY = stringSetPreferencesKey("enabled_ids")

        fun create(context: Context): LabSettingsManager = LabSettingsManager(context.labDataStore)
    }
}
