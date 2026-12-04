package com.aliothmoon.maameow.domain.service

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.core.MaaCoreProcessManager
import com.aliothmoon.maameow.domain.notification.LiveCategory
import com.aliothmoon.maameow.domain.notification.LiveNotifyIds
import com.aliothmoon.maameow.domain.notification.LiveSession
import com.aliothmoon.maameow.domain.notification.LiveSessionCoordinator
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.maa.callback.TaskChainStatusTracker
import com.aliothmoon.maameow.maa.callback.TaskRunInfo
import com.aliothmoon.maameow.maa.callback.TaskRunStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

class TaskExecutionService : Service() {

    companion object {
        private const val MIN_UPDATE_INTERVAL_MS = 1000L
        private const val TERMINAL_SETTLE_DELAY_MS = 150L
        private const val FLUSH_TIMEOUT_MS = 2_000L
        private const val ACTION_RECLAIM_ORPHAN_FGS = "com.aliothmoon.maameow.action.RECLAIM_ORPHAN_FGS"

        private val VISIBLE_TASK_TITLE_RES = mapOf(
            "Fight" to R.string.maa_fight,
            "Recruit" to R.string.maa_recruit,
            "Infrast" to R.string.maa_infrast,
            "Mall" to R.string.maa_mall,
            "Award" to R.string.maa_award,
            "Roguelike" to R.string.maa_roguelike,
            "Copilot" to R.string.maa_copilot,
            "SSSCopilot" to R.string.maa_sss_copilot,
            "ParadoxCopilot" to R.string.maa_paradox_copilot,
            "Reclamation" to R.string.maa_reclamation,
            "StrongholdProtocol" to R.string.maa_stronghold_protocol,
            "Custom" to R.string.maa_custom,
            "CloseDown" to R.string.maa_close_down,
            "StartUp" to R.string.maa_start_up,
            "Depot" to R.string.maa_depot,
            "OperBox" to R.string.maa_oper_box,
            "SwitchTheme" to R.string.maa_switch_theme,
        )

        // 只提供 start 不提供外部 stop：startForegroundService 后若 stopService
        // 抢在服务创建前到达，系统会因 startForeground 未调用直接杀进程；
        // 终态退出由服务观察状态流自行 stopSelf 完成
        fun start(context: Context) {
            startRequestedAt = SystemClock.elapsedRealtime()
            val intent = Intent(context, TaskExecutionService::class.java)
            context.startForegroundService(intent)
        }

        /** 本进程没开过任务：进程被杀后系统按未投递完的 start 重建的（#302） */
        internal fun isSystemRestart(runToken: Long): Boolean = runToken == 0L

        internal fun isAllTasksFinished(tasks: List<TaskRunInfo>): Boolean =
            tasks.isNotEmpty() && tasks.all {
                it.status == TaskRunStatus.COMPLETED || it.status == TaskRunStatus.ERROR
            }

        internal fun hasOrphanForegroundNotification(
            notifications: Array<StatusBarNotification>?,
        ): Boolean = notifications.orEmpty().any { sbn ->
            sbn.id == LiveNotifyIds.PROGRESS &&
                (sbn.notification.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0
        }

        /** App 撤不掉带 FGS 标记的残留 9003，只能 startForeground 认领后再撤 */
        fun reclaimOrphanForegroundIfNeeded(context: Context, state: MaaExecutionState) {
            if (state != MaaExecutionState.IDLE && state != MaaExecutionState.ERROR) return
            if (serviceActive || SpecialUseFgsGate.isDenied(context)) return
            val manager = context.getSystemService(NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val hasOrphan = runCatching {
                hasOrphanForegroundNotification(manager.activeNotifications)
            }.getOrDefault(false)
            if (!hasOrphan) return
            Timber.w("TaskExecutionService: orphan FGS progress notification detected, reclaiming")
            startRequestedAt = SystemClock.elapsedRealtime()
            val intent = Intent(context, TaskExecutionService::class.java).setAction(ACTION_RECLAIM_ORPHAN_FGS)
            runCatching { context.startForegroundService(intent) }
                .onFailure { Timber.w(it, "TaskExecutionService: orphan FGS reclaim start failed") }
        }

        @Volatile
        private var serviceActive = false
        @Volatile
        private var startRequestedAt = 0L
        @Volatile
        private var enteredAt = 0L
        @Volatile
        private var foregroundAt = 0L

        /** 最近一次 start 请求、进入服务回调、挂上前台各距今多久；本进程没到过的不给 */
        fun fgsTimeline(now: Long = SystemClock.elapsedRealtime()): Map<String, Long> = buildMap {
            if (startRequestedAt > 0) put("since_start_ms", now - startRequestedAt)
            if (enteredAt > 0) put("since_entered_ms", now - enteredAt)
            if (foregroundAt > 0) put("since_foreground_ms", now - foregroundAt)
        }
    }

    private val compositionService: MaaCompositionService by inject()
    private val coreProcessManager: MaaCoreProcessManager by inject()
    private val sessionLogger: MaaSessionLogger by inject()
    private val taskChainStatusTracker: TaskChainStatusTracker by inject()
    private val liveCoordinator: LiveSessionCoordinator by inject()

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var progressJob: Job? = null
    private var renderJob: Job? = null
    private var coreSyncJob: Job? = null
    private var boundToken: Long = 0L
    private var observeToken: Long = 0L
    private var corePromotedToken: Long = 0L
    private var lastStartId: Int = 0

    /** startForeground 被系统拒绝后本实例已 stopSelf，排队中的 start 不再重试 */
    private var foregroundDenied = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        serviceActive = true
        enteredAt = SystemClock.elapsedRealtime()
        bindToken()
        if (isSystemRestart(boundToken)) {
            stopRestarted()
            return
        }
        // 必须先 startForeground，再做任何可能读到 IDLE/ERROR 并 stop 的逻辑，
        // 避免与 Composition 快速失败/stopService 竞态触发
        // ForegroundServiceDidNotStartInTimeException。
        // postForegroundNotification 只负责构建+notify，耗时的断网闸门已在 STARTING 时拿过
        val initial = currentSnapshot()
        val notification = if (isTerminal(initial.state)) {
            fallbackForegroundNotification(initial)
        } else {
            postForegroundNotification(initial, firstFloat = true)
        }
        if (!startAsForeground(notification)) return
        if (isTerminal(initial.state)) {
            handleTerminalState(boundToken, initial)
            return
        }
        launchProgressAndCoreSync(boundToken, notification)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        enteredAt = SystemClock.elapsedRealtime()
        lastStartId = startId
        if (foregroundDenied) return START_NOT_STICKY
        bindToken()
        val snapshot = currentSnapshot()
        if (isSystemRestart(boundToken) ||
            (intent?.action == ACTION_RECLAIM_ORPHAN_FGS && isTerminal(snapshot.state))
        ) {
            stopRestarted()
            return START_NOT_STICKY
        }
        // 系统可能只走 onStartCommand；再保证一次 FGS 提升
        // onCreate 若因终态提前 return 未启动观察，随后竞态进入 STARTING 时须在此补上
        val notification = if (isTerminal(snapshot.state)) {
            fallbackForegroundNotification(snapshot)
        } else {
            postForegroundNotification(snapshot, firstFloat = false)
        }
        if (!startAsForeground(notification)) {
            return START_NOT_STICKY
        }
        if (isTerminal(snapshot.state)) {
            handleTerminalState(boundToken, snapshot)
        } else {
            launchProgressAndCoreSync(boundToken, notification)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // 先停 collector 再撤通知，免得撤完又发一条
        serviceActive = false
        coreSyncJob = null
        progressJob = null
        renderJob = null
        serviceScope.cancel()
        removeActiveNotification(boundToken)
        super.onDestroy()
    }

    private fun bindToken() {
        boundToken = liveCoordinator.currentToken()
    }

    /** 系统重建或回收残留时没有进度可展示；不先 startForeground 就停会崩，挂上即撤 */
    private fun stopRestarted() {
        Timber.i("TaskExecutionService: reclaiming/stopping foreground without an active run")
        try {
            val notification = fallbackForegroundNotification(currentSnapshot())
            SpecialUseFgsGate.startForeground(this, LiveNotifyIds.PROGRESS, notification)
            foregroundAt = SystemClock.elapsedRealtime()
            clearProgressNotification()
        } catch (e: RuntimeException) {
            // 12+ 后台可能被拒，抛出前系统已清 fgRequired，直接停不会崩
            Timber.w(e, "TaskExecutionService: restarted startForeground denied")
        }
        if (lastStartId > 0) stopSelfResult(lastStartId) else stopSelf()
    }

    private fun currentSnapshot(): TaskNotificationSnapshot = TaskNotificationSnapshot(
        state = compositionService.state.value,
        statusText = sessionLogger.logs.value.lastOrNull()?.content,
        tasks = taskChainStatusTracker.tasks.value,
    )

    private fun ensureObserveProgress() {
        if (progressJob?.isActive == true && observeToken == boundToken) return
        progressJob?.cancel()
        observeToken = boundToken
        val token = observeToken
        progressJob = serviceScope.launch {
            var lastUpdateTime = 0L
            var pending: TaskNotificationSnapshot? = null
            var scheduledJob: Job? = null

            fun resetSchedule() {
                scheduledJob?.cancel()
                scheduledJob = null
                pending = null
            }

            fun forceUpdate(snapshot: TaskNotificationSnapshot) {
                resetSchedule()
                lastUpdateTime = SystemClock.elapsedRealtime()
                updateNotification(token, snapshot)
            }

            fun throttledUpdate(snapshot: TaskNotificationSnapshot) {
                val now = SystemClock.elapsedRealtime()
                val elapsed = now - lastUpdateTime
                val allFinished = isAllTasksFinished(snapshot.tasks)
                // 全部结束后 IDLE 紧随而至，稍等免得这条通知和 stopForeground 撞上
                val minDelay = if (allFinished) TERMINAL_SETTLE_DELAY_MS else 0L
                val remaining = maxOf(MIN_UPDATE_INTERVAL_MS - elapsed, minDelay)
                if (remaining <= 0L) {
                    lastUpdateTime = now
                    updateNotification(token, snapshot)
                    return
                }
                pending = snapshot
                if (scheduledJob?.isActive == true) {
                    if (!allFinished) return
                    scheduledJob?.cancel()
                }
                scheduledJob = launch {
                    delay(remaining)
                    pending?.let {
                        lastUpdateTime = SystemClock.elapsedRealtime()
                        updateNotification(token, it)
                    }
                    pending = null
                    scheduledJob = null
                }
            }

            // 三个数据源合并为单一 Snapshot 流，distinctUntilChanged 避免无意义刷新
            combine(
                compositionService.state,
                taskChainStatusTracker.tasks,
                sessionLogger.logs
                    .map { it.lastOrNull()?.content }
                    .distinctUntilChanged(),
            ) { state, tasks, lastLog ->
                TaskNotificationSnapshot(state, lastLog, tasks)
            }
                .distinctUntilChanged()
                .collect { snapshot ->
                    when (snapshot.state) {
                        MaaExecutionState.IDLE,
                        MaaExecutionState.ERROR -> {
                            resetSchedule()
                            handleTerminalState(token, snapshot)
                        }

                        MaaExecutionState.STARTING -> forceUpdate(
                            snapshot.copy(
                                statusText = getString(R.string.notification_task_starting)
                            )
                        )

                        MaaExecutionState.STOPPING -> forceUpdate(
                            snapshot.copy(
                                statusText = getString(R.string.notification_task_stopping)
                            )
                        )

                        MaaExecutionState.RUNNING -> throttledUpdate(
                            snapshot.copy(
                                statusText = snapshot.statusText
                                    ?: getString(R.string.notification_task_running)
                            )
                        )
                    }
                }
        }
    }

    private fun handleTerminalState(token: Long, snapshot: TaskNotificationSnapshot) {
        if (!liveCoordinator.isCurrent(token)) return
        if (!isTerminal(compositionService.state.value)) return
        val targetStartId = lastStartId
        Timber.i("TaskExecutionService: state=%s token=%s startId=%s, stopping", snapshot.state, token, targetStartId)
        progressJob?.cancel()
        progressJob = null
        renderJob?.cancel()
        renderJob = null
        liveCoordinator.cancelProgress(token)
        // notify 晚于 stopForeground 落地会留下撤不掉的 FGS 通知；超时防提权进程卡死
        val settled = AtomicBoolean(false)
        val timeoutJob = serviceScope.launch {
            delay(FLUSH_TIMEOUT_MS)
            if (settled.compareAndSet(false, true)) {
                Timber.w("TaskExecutionService: flushProgress timed out after %dms, forcing stop", FLUSH_TIMEOUT_MS)
                finishTerminalStopOnMain(targetStartId)
            }
        }
        liveCoordinator.flushProgress {
            serviceScope.launch(Dispatchers.Main.immediate) {
                if (settled.compareAndSet(false, true)) {
                    timeoutJob.cancel()
                    finishTerminalStopOnMain(targetStartId)
                }
            }
        }
    }

    // 不核对 token：等待期间 rejectStart 会换 token 却不起服务
    private fun finishTerminalStopOnMain(targetStartId: Int) {
        if (targetStartId != lastStartId) return
        if (!isTerminal(compositionService.state.value)) return
        clearProgressNotification()
        if (targetStartId > 0) stopSelfResult(targetStartId) else stopSelf()
    }

    /** 被拒时停服务，onDestroy 撤掉已发出的进度通知；任务本身仍在提权进程继续 */
    private fun startAsForeground(notification: Notification): Boolean {
        try {
            SpecialUseFgsGate.startForeground(this, LiveNotifyIds.PROGRESS, notification)
            foregroundAt = SystemClock.elapsedRealtime()
            return true
        } catch (e: SecurityException) {
            // 预检放行但系统仍拒（如 appop 为 FOREGROUND）；AOSP 抛出前已清 fgRequired，stopSelf 不会触发未启动超时
            Timber.w(e, "TaskExecutionService: startForeground denied, run without FGS")
            foregroundDenied = true
            SpecialUseFgsGate.appendDeniedLog(this, sessionLogger)
            stopSelf()
            return false
        }
    }

    private fun postForegroundNotification(
        snapshot: TaskNotificationSnapshot,
        firstFloat: Boolean,
    ): Notification {
        val session = toSession(snapshot, firstFloat)
        return liveCoordinator.postProgressForeground(boundToken, session)
            ?: liveCoordinator.fallbackBuild(session)
    }

    /** 只构建普通通知：不占进度槽、不触发超级岛、不碰断网闸门 */
    private fun fallbackForegroundNotification(snapshot: TaskNotificationSnapshot): Notification =
        liveCoordinator.fallbackPlainBuild(toSession(snapshot, firstFloat = false))

    private fun toSession(
        snapshot: TaskNotificationSnapshot,
        firstFloat: Boolean,
    ): LiveSession {
        val statusText = snapshot.statusText ?: defaultStatusText(snapshot.state)
        val progress = progressOf(snapshot)
        val activeName = activeTaskName(snapshot)
        val title = activeName ?: getString(R.string.notification_task_running_title)
        val label = progress.label
        val contentText = if (label != null) "$label · $statusText" else statusText
        // AOSP 胶囊只有一个字符串：任务名在前，系统从尾部截断时先保住它
        // 不预截断（8 字上限只是超级岛摘要态的要求）；任务链未登记时留空，由下游决定不设胶囊
        val capsule = listOfNotNull(activeName, label).joinToString(" ")
        return LiveSession(
            sessionId = LiveNotifyIds.PROGRESS_SESSION,
            category = LiveCategory.PROGRESS,
            title = title,
            text = contentText,
            capsuleText = capsule,
            taskName = activeName,
            progressCurrent = progress.current,
            progressMax = progress.max,
            progressLabel = progress.label,
            ongoing = true,
            firstFloat = firstFloat,
            timeoutSec = 86_400,
            isError = snapshot.state == MaaExecutionState.ERROR || progress.hasTaskError,
        )
    }

    /** 先让 :maacore 挂上前台，再启动进度观察，保证后续进度刷新严格晚于 core 提升 */
    private fun launchProgressAndCoreSync(token: Long, notification: Notification) {
        if (corePromotedToken == token) {
            if (coreSyncJob?.isActive == true) return
            ensureObserveProgress()
            ensureObserveRenderChanges()
            return
        }
        coreSyncJob?.cancel()
        corePromotedToken = token
        coreSyncJob = serviceScope.launch {
            var enterDone = false
            try {
                withContext(Dispatchers.IO) {
                    if (liveCoordinator.isCurrent(token) && !isTerminal(compositionService.state.value)) {
                        coreProcessManager.enterForeground(LiveNotifyIds.PROGRESS, notification)
                    }
                }
                enterDone = true
            } finally {
                if (!enterDone && liveCoordinator.isCurrent(token)) {
                    clearProgressNotification()
                }
            }
            if (!liveCoordinator.isCurrent(token)) return@launch
            val snapshot = currentSnapshot()
            if (isTerminal(snapshot.state)) {
                handleTerminalState(token, snapshot)
                return@launch
            }
            ensureObserveProgress()
            ensureObserveRenderChanges()
        }
    }

    /** 样式或后端设置变化时重发当前进度，不等下一次任务事件 */
    private fun ensureObserveRenderChanges() {
        if (renderJob?.isActive == true) return
        renderJob = serviceScope.launch {
            liveCoordinator.renderChanges.collect { liveCoordinator.republishProgress(boundToken) }
        }
    }

    private fun defaultStatusText(state: MaaExecutionState): String = when (state) {
        MaaExecutionState.STARTING -> getString(R.string.notification_task_starting)
        MaaExecutionState.STOPPING -> getString(R.string.notification_task_stopping)
        MaaExecutionState.RUNNING -> getString(R.string.notification_task_running)
        MaaExecutionState.IDLE -> getString(R.string.notification_task_completed)
        MaaExecutionState.ERROR -> getString(R.string.notification_task_error)
    }

    private fun progressOf(snapshot: TaskNotificationSnapshot): ProgressNumbers {
        val tasks = snapshot.tasks
        val total = tasks.size
        // 任务链还没登记时 max=0，交给下游渲染成不确定态而不是停在 0%
        if (total == 0) {
            return ProgressNumbers(0, 0, null, hasTaskError = false)
        }
        val completedCount = tasks.count { it.status == TaskRunStatus.COMPLETED }
        val activeIndex = tasks.indexOfFirst { it.status == TaskRunStatus.IN_PROGRESS }
            .takeIf { it >= 0 }
        val taskErrorIndex = tasks.indexOfFirst { it.status == TaskRunStatus.ERROR }
            .takeIf { it >= 0 }

        fun progressFor(finishedCount: Int): Int =
            (finishedCount.toLong() * LiveNotifyIds.PROGRESS_STYLE_MAX / total).toInt()

        val current = when {
            taskErrorIndex != null -> progressFor(taskErrorIndex + 1)
            snapshot.state == MaaExecutionState.ERROR -> progressFor(completedCount)
            snapshot.state == MaaExecutionState.IDLE -> LiveNotifyIds.PROGRESS_STYLE_MAX
            snapshot.state == MaaExecutionState.STOPPING -> {
                val idx = completedCount.coerceAtLeast(activeIndex ?: completedCount)
                    .coerceIn(0, total)
                progressFor(idx)
            }

            activeIndex != null -> {
                progressFor(activeIndex) + (LiveNotifyIds.PROGRESS_STYLE_MAX / total) / 2
            }

            completedCount > 0 -> progressFor(completedCount)
            else -> 0
        }.coerceIn(0, LiveNotifyIds.PROGRESS_STYLE_MAX)

        return ProgressNumbers(
            current = current,
            max = LiveNotifyIds.PROGRESS_STYLE_MAX,
            label = "$completedCount/$total",
            hasTaskError = taskErrorIndex != null,
        )
    }

    private fun activeTaskName(snapshot: TaskNotificationSnapshot): String? =
        snapshot.tasks
            .firstOrNull { it.status == TaskRunStatus.IN_PROGRESS }
            ?.taskChain
            ?.trim()
            ?.let { taskChain ->
                // 未映射的任务类型回退原始名，避免进度数字失去任务名参照
                VISIBLE_TASK_TITLE_RES[taskChain]?.let(::getString) ?: taskChain
            }

    private fun updateNotification(token: Long, snapshot: TaskNotificationSnapshot) {
        if (!liveCoordinator.isCurrent(token)) return
        liveCoordinator.publishProgress(token, toSession(snapshot, firstFloat = false))
    }

    private fun removeActiveNotification(token: Long) {
        if (liveCoordinator.isCurrent(token)) {
            liveCoordinator.cancelProgress(token)
        }
        clearProgressNotification()
    }

    private fun clearProgressNotification() {
        coreProcessManager.exitForeground()
        stopForeground(STOP_FOREGROUND_REMOVE)
        cancelProgressNotificationSafely()
    }

    private fun cancelProgressNotificationSafely() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        try {
            manager.cancel(LiveNotifyIds.PROGRESS)
        } catch (e: SecurityException) {
            Timber.w(e, "cancel blocked by POST_NOTIFICATIONS denial")
        }
    }

    private fun isTerminal(state: MaaExecutionState): Boolean =
        state == MaaExecutionState.IDLE || state == MaaExecutionState.ERROR

    private data class TaskNotificationSnapshot(
        val state: MaaExecutionState,
        val statusText: String?,
        val tasks: List<TaskRunInfo>,
    )

    private data class ProgressNumbers(
        val current: Int,
        val max: Int,
        val label: String?,
        /** 任务链里有子任务失败，进度条与强调色转红，即使整条链还在继续 */
        val hasTaskError: Boolean,
    )
}
