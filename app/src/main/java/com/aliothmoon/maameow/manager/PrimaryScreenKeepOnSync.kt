package com.aliothmoon.maameow.manager

import com.aliothmoon.maameow.RemoteService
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
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val activityKeepOn = MutableStateFlow(false)
    private var started = false

    fun setActivityKeepOn(enabled: Boolean) {
        activityKeepOn.value = enabled
    }

    @Synchronized
    fun start() {
        if (started) return
        started = true
        val keepOnFlow = combine(activityKeepOn, screenSaver.showing) { activity, saver ->
            activity || saver
        }.distinctUntilChanged()
        scope.launch {
            var lastService: RemoteService? = null
            var lastSent: Boolean? = null
            combine(keepOnFlow, RemoteServiceManager.state) { keepOn, state ->
                keepOn to (state as? RemoteServiceManager.ServiceState.Connected)?.service
            }.collect { (keepOn, service) ->
                if (service == null) {
                    lastService = null
                    lastSent = null
                    return@collect
                }
                // 新连上且当前未持常亮锁时远端默认就是 false，省掉一次无意义 IPC
                if (lastService == null && !keepOn) {
                    lastService = service
                    lastSent = false
                    return@collect
                }
                if (service === lastService && keepOn == lastSent) return@collect
                val ok = runCatching { service.setPrimaryScreenKeepOn(keepOn) }
                    .onFailure { Timber.w(it, "setPrimaryScreenKeepOn(%s) failed", keepOn) }
                    .isSuccess
                if (ok) {
                    lastService = service
                    lastSent = keepOn
                } else {
                    lastService = null
                    lastSent = null
                }
            }
        }
    }
}
