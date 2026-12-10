package com.aliothmoon.maameow.domain.service

import android.content.Context
import com.aliothmoon.maameow.domain.launch.LaunchMutex
import com.aliothmoon.maameow.domain.models.ShutdownOnTaskEnd
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.schedule.service.ScheduleWakeLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/** 任务自动结束后倒计时关机；倒计时内点了取消或开了新一轮就作罢 */
class DeviceShutdown(
    private val context: Context,
    private val taskEndRegistry: TaskEndRegistry,
    private val compositionService: MaaCompositionService,
    private val mutex: LaunchMutex,
    private val externalNotification: ExternalNotificationService,
    private val telemetry: RunTelemetry,
    private val notice: ShutdownNotice,
    /** 已折算实验项，没开恒为 OFF */
    private val mode: () -> ShutdownOnTaskEnd,
    private val setMode: suspend (ShutdownOnTaskEnd) -> Unit,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    @Volatile
    private var job: Job? = null

    fun armedFor(reason: TaskEndRegistry.Reason): Boolean =
        reason != TaskEndRegistry.Reason.MANUAL && mode() != ShutdownOnTaskEnd.OFF

    fun start() {
        scope.launch {
            taskEndRegistry.taskEnded.collect { reason ->
                if (reason == TaskEndRegistry.Reason.MANUAL && mode() == ShutdownOnTaskEnd.ONCE) {
                    setMode(ShutdownOnTaskEnd.OFF)
                    return@collect
                }
                if (!armedFor(reason) || job?.isActive == true) return@collect
                job = scope.launch { run() }
            }
        }
    }

    private suspend fun run() {
        if (mode() == ShutdownOnTaskEnd.ONCE) setMode(ShutdownOnTaskEnd.OFF)
        Timber.i("DeviceShutdown: countdown started")
        val wakeLock = ScheduleWakeLock.acquire(context, WAKE_TIMEOUT_MS)
        val cancelled = MutableStateFlow(false)
        var failed = false
        notice.showCountdown(COUNTDOWN_MS) { cancelled.value = true }
        try {
            val aborted = withTimeoutOrNull(COUNTDOWN_MS) {
                combine(cancelled, compositionService.state) { c, s -> c || !s.isTerminal() }
                    .first { it }
            } != null
            if (!aborted) externalNotification.awaitPendingSends(NOTIFY_FLUSH_TIMEOUT_MS)
            if (aborted || cancelled.value || !compositionService.state.value.isTerminal()) {
                Timber.i("DeviceShutdown: aborted, cancelled=%s", cancelled.value)
                return
            }
            // 占住启动锁，后到的定时按忙碌跳过
            if (!mutex.tryAcquire(HOLDER_ID, "shutdown")) {
                Timber.i("DeviceShutdown: launch mutex busy, aborted")
                return
            }
            try {
                telemetry.onAppExit()
                Timber.i("DeviceShutdown: requesting shutdown")
                if (requestShutdown()) {
                    // 关成了进程会先被杀，等不到这里
                    delay(SHUTDOWN_GRACE_MS)
                    Timber.w("DeviceShutdown: accepted but device still running")
                }
                failed = true
            } finally {
                mutex.release(HOLDER_ID)
            }
        } finally {
            if (failed) notice.showFailed() else notice.dismiss()
            ScheduleWakeLock.release(wakeLock)
        }
    }

    private suspend fun requestShutdown(): Boolean = try {
        RemoteServiceManager.useRemoteService(timeoutMs = IPC_TIMEOUT_MS, reason = "shutdown") {
            it.shutdown()
        }
    } catch (e: Exception) {
        // 等连接超时不算取消
        if (e is CancellationException && e !is TimeoutCancellationException) throw e
        Timber.w(e, "DeviceShutdown: IPC failed")
        false
    }

    private fun MaaExecutionState.isTerminal() =
        this == MaaExecutionState.IDLE || this == MaaExecutionState.ERROR

    private companion object {
        const val HOLDER_ID = "device-shutdown"
        const val COUNTDOWN_MS = 60_000L
        const val NOTIFY_FLUSH_TIMEOUT_MS = 30_000L
        const val IPC_TIMEOUT_MS = 10_000L
        const val SHUTDOWN_GRACE_MS = 60_000L
        const val WAKE_TIMEOUT_MS = 180_000L
    }
}
