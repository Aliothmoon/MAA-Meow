package com.aliothmoon.maameow.manager

import com.aliothmoon.maameow.data.preferences.LabSettingsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import timber.log.Timber

class LabRemoteSync(
    private val labSettings: LabSettingsManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start() {
        scope.launch {
            combine(labSettings.remoteEnabledIds, RemoteServiceManager.state) { ids, state ->
                ids to (state as? RemoteServiceManager.ServiceState.Connected)?.service
            }.collect { (ids, service) ->
                if (service != null) {
                    runCatching { service.setLabFlags(ids.toTypedArray()) }
                        .onFailure { Timber.w(it, "sync lab flags failed") }
                }
            }
        }
    }
}
