package com.aliothmoon.maameow.domain.service

import android.os.RemoteException
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.data.migration.UpgradeMigrations
import com.aliothmoon.maameow.data.model.WakeUpConfig
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.models.WorkerStartException
import com.aliothmoon.maameow.domain.state.isIdle
import com.aliothmoon.maameow.manager.PermissionManager
import com.aliothmoon.maameow.manager.RemoteAccessCoordinator
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.manager.ServiceBootLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import java.util.concurrent.Executors

class UnifiedStateDispatcher(
    private val appSettingsManager: AppSettingsManager,
    private val resourceLoader: MaaResourceLoader,
    private val permissionManager: PermissionManager,
    private val chainState: TaskChainState,
    private val coreSession: CoreSession,
    private val processExitJournal: ProcessExitJournal,
    private val crashRecovery: CrashRecoveryRecorder,
    private val upgradeMigrations: UpgradeMigrations,
    private val hotUpdate: HotUpdateGate,
    private val telemetry: RunTelemetry,
) {
    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    // MaaCompositionService 反向依赖本类，只能懒取
    private val compositionService: MaaCompositionService by inject(MaaCompositionService::class.java)

    private val _serviceDiedEvent = MutableSharedFlow<ServiceDeathInfo>(extraBufferCapacity = 4)
    val serviceDiedEvent: SharedFlow<ServiceDeathInfo> = _serviceDiedEvent.asSharedFlow()

    fun start() {
        scope.launch {
            RemoteServiceManager.state
                .drop(1)
                .collect { state ->
                    when (state) {
                        is RemoteServiceManager.ServiceState.Connected -> {
                            Timber.d("Service connected")
                            onServiceConnected(state.service)
                        }

                        is RemoteServiceManager.ServiceState.Died -> {
                            Timber.e("Service died unexpectedly")
                            onServiceDied()
                        }

                        is RemoteServiceManager.ServiceState.Error -> {
                            Timber.e(state.exception, "Service error")
                            onServiceError(state.exception)
                        }

                        is RemoteServiceManager.ServiceState.Connecting -> {
                            Timber.d("Service connecting")
                        }

                        is RemoteServiceManager.ServiceState.Disconnected -> {
                            Timber.d("Service disconnected")
                            onServiceDisconnected()
                        }
                    }
                }
        }
        Timber.i("Started observing unified state")

        scope.launch {
            coreSession.unexpectedDeath.collect { death ->
                val exit = death.exit.describe()
                Timber.w("MaaCore worker died unexpectedly (pid=%d, %s)", death.pid, exit)
                if (death.pid > 0) {
                    crashRecovery.recordUnexpectedCoreDeath(death.pid, death.diedAtMs, exit)
                }
                resourceLoader.onCoreProcessDied()
                if (!compositionService.state.value.isIdle) {
                    _serviceDiedEvent.tryEmit(
                        ServiceDeathInfo(
                            cause = ServiceDeathInfo.Cause.CORE_DIED,
                            pid = death.pid.takeIf { it > 0 },
                            diedAtMs = death.diedAtMs,
                            exit = death.exit,
                        )
                    )
                }
            }
        }

        // 连上即预加载资源；worker 跑在特权进程下，连上之前无从预热
        // 无界面的后台拉起不预加载，留给任务启动或回到前台
        scope.launch {
            val visibleFlow = ProcessLifecycleOwner.get().lifecycle.currentStateFlow
                .map { it.isAtLeast(Lifecycle.State.STARTED) }
                .distinctUntilChanged()
            var prevServiceState: RemoteServiceManager.ServiceState? = null
            var preloadJob: Job? = null
            combine(RemoteServiceManager.state, visibleFlow) { serviceState, visible ->
                serviceState to visible
            }.collect { (serviceState, visible) ->
                val serviceChanged = serviceState !== prevServiceState
                prevServiceState = serviceState
                when (serviceState) {
                    is RemoteServiceManager.ServiceState.Connected -> {
                        if (serviceChanged && resourceLoader.resetIfStale(serviceState.service)) {
                            onServiceReplaced()
                        }
                        if (!visible) return@collect
                        val loaderState = resourceLoader.state.value
                        val shouldPreload = if (serviceChanged) {
                            loaderState !is MaaResourceLoader.State.Ready
                        } else {
                            loaderState is MaaResourceLoader.State.NotLoaded
                        }
                        if (shouldPreload && (serviceChanged || preloadJob?.isActive != true)) {
                            Timber.i(
                                if (serviceChanged) "Service connected, loading resources via VFS"
                                else "App visible, loading deferred resources via VFS"
                            )
                            preloadJob = preload()
                        }
                    }

                    else -> Unit
                }
            }
        }

        // 切换客户端时重新加载资源（只重启 worker）
        scope.launch {
            chainState.firstEnabledConfigFlow<WakeUpConfig>()
                .map { it?.clientType }
                .distinctUntilChanged()
                .drop(1)
                .collect { newClientType ->
                    if (newClientType == null || resourceLoader.state.value !is MaaResourceLoader.State.Ready) {
                        return@collect
                    }
                    Timber.i("Client type changed to $newClientType, preparing resources")
                    withContext(Dispatchers.IO) {
                        compositionService.prepareResources(newClientType)
                    }
                }
        }
    }

    // 另起协程，不能挡住状态收集器判断换进程
    private fun preload(): Job = scope.launch(Dispatchers.IO) {
        loadWhenIdle { clientType ->
            // 等热更与空闲期间服务可能已死；预加载不负责把它拉起来，否则起来就崩时会无限重连
            if (RemoteServiceManager.getInstanceOrNull() == null) return@loadWhenIdle
            val result = resourceLoader.ensureLoaded(clientType)
            if (result.isFailure) {
                reportPreloadFailure(result.exceptionOrNull())
            }
        }
    }

    /**
     * 后台预加载：先在锁外等热更落盘（落盘与加载共用 startMutex），免得刚装完又因热更重启 worker
     * 客户端只取一次快照，等热更与加载用同一档
     */
    private suspend fun loadWhenIdle(block: suspend (clientType: String) -> Unit) {
        val clientType = chainState.clientType
        // busy 时落盘要等任务结束，等了也白等
        if (compositionService.state.value.isIdle) {
            hotUpdate.awaitFresh(clientType, HotUpdateGate.PRELOAD_BUDGET)
        }
        compositionService.whenIdle { block(clientType) }
    }

    suspend fun onServiceConnected(srv: RemoteService) {
        withContext(Dispatchers.IO) {
            try {
                srv.setup()
                ServiceBootLogger.syncFromRemoteAsync(srv)
                crashRecovery.onRemoteConnected(srv)
                upgradeMigrations.onRemoteConnected(srv)
                permissionManager.grantRequiredPermissions(srv)
                val mode = appSettingsManager.runMode.value
                srv.setVirtualDisplayMode(mode.displayMode)
            } catch (e: RemoteException) {
                Timber.w(e, "onServiceConnected: remote call failed")
            }
        }
        processExitJournal.recordGames()
    }

    private fun reportPreloadFailure(error: Throwable?) {
        if (error == null || (error is CancellationException && error !is TimeoutCancellationException)) return
        val access = RemoteAccessCoordinator.refresh()
        if (!access.isAvailable(access.configuredBackend) || !access.isGranted(access.configuredBackend)) return
        if (error is MaaResourceLoader.RemoteServiceConnectException) {
            telemetry.onPreloadFailed("REMOTE_ACCESS_UNAVAILABLE", error.cause ?: error)
        } else if (error is WorkerStartException && error.environmentUnsupported) {
            telemetry.onPreloadFailed("ENVIRONMENT_UNSUPPORTED", error)
        } else {
            telemetry.onPreloadFailed("PRELOAD_RESOURCE_ERROR", error)
        }
    }

    fun onServiceDied() {
        val deadPid = RemoteServiceManager.lastServicePid
        val diedAtMs = System.currentTimeMillis()
        deadPid?.let { crashRecovery.recordUnexpectedRemoteDeath(it, diedAtMs) }
        resourceLoader.onRemoteServiceDisconnected()
        _serviceDiedEvent.tryEmit(
            ServiceDeathInfo(
                cause = ServiceDeathInfo.Cause.REMOTE_DIED,
                pid = deadPid,
                diedAtMs = diedAtMs,
            )
        )
    }

    /** 换进程不经过 Died，旧进程的死讯被当过期丢弃；任务在跑就补发，否则卡在 RUNNING */
    private fun onServiceReplaced() {
        val state = compositionService.state.value
        if (state.isIdle) return
        Timber.w("Elevated service replaced while %s", state)
        _serviceDiedEvent.tryEmit(ServiceDeathInfo(cause = ServiceDeathInfo.Cause.REMOTE_REPLACED))
    }

    fun onServiceDisconnected() {
        resourceLoader.onRemoteServiceDisconnected()
    }

    fun onServiceError(exception: Throwable) {
        _serviceDiedEvent.tryEmit(ServiceDeathInfo(cause = ServiceDeathInfo.Cause.REMOTE_ERROR))
    }

    private companion object {
    }
}
