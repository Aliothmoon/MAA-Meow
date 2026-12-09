package com.aliothmoon.maameow.manager

import com.aliothmoon.maameow.overlay.screensaver.ScreenSaverOverlayManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import timber.log.Timber

/** 汇总 App 侧主屏 FLAG_KEEP_SCREEN_ON 来源并随提权连接同步给远端 */
class PrimaryScreenKeepOnSync(
    private val screenSaver: ScreenSaverOverlayManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activityKeepOn = MutableStateFlow(false)

    fun setActivityKeepOn(enabled: Boolean) {
        activityKeepOn.value = enabled
    }

    fun start() {
        val keepOnFlow = combine(activityKeepOn, screenSaver.showing) { activity, saver ->
            activity || saver
        }.distinctUntilChanged()
        scope.launch {
            combine(keepOnFlow, RemoteServiceManager.state) { keepOn, state ->
                keepOn to (state as? RemoteServiceManager.ServiceState.Connected)?.service
            }.collect { (keepOn, service) ->
                if (service != null) {
                    runCatching { service.setPrimaryScreenKeepOn(keepOn) }
                        .onFailure { Timber.w(it, "setPrimaryScreenKeepOn(%s) failed", keepOn) }
                }
            }
        }
    }
}
