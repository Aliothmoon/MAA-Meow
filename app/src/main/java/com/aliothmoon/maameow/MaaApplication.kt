package com.aliothmoon.maameow

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.Build
import android.util.Log
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.aliothmoon.maameow.constant.Packages
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.datasource.AppDownloader
import com.aliothmoon.maameow.data.datasource.ResourcePackRepacker
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.LabSettingsManager
import com.aliothmoon.maameow.data.repository.DepotRepository
import com.aliothmoon.maameow.data.repository.OperBoxRepository
import com.aliothmoon.maameow.data.repository.YituliuTokenRepository
import com.aliothmoon.maameow.data.resource.BackgroundImageStore
import com.aliothmoon.maameow.data.resource.GameMetadataLoader
import com.aliothmoon.maameow.data.resource.HotUpdateSync
import com.aliothmoon.maameow.data.migration.UpgradeMigrations
import com.aliothmoon.maameow.domain.service.DeviceShutdown
import com.aliothmoon.maameow.domain.service.GameMuteCoordinator
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import com.aliothmoon.maameow.domain.service.TaskEndRegistry
import com.aliothmoon.maameow.domain.service.UnifiedStateDispatcher
import com.aliothmoon.maameow.koin.appModule
import com.aliothmoon.maameow.koin.floatingWindowModule
import com.aliothmoon.maameow.koin.useCaseModule
import com.aliothmoon.maameow.koin.viewModelModule
import com.aliothmoon.maameow.manager.LogcatRetention
import com.aliothmoon.maameow.manager.LabRemoteSync
import com.aliothmoon.maameow.manager.PrimaryScreenKeepOnSync
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.overlay.OverlayController
import com.aliothmoon.maameow.schedule.data.ScheduleStrategyRepository
import com.aliothmoon.maameow.schedule.service.ScheduleAlarmManager
import com.aliothmoon.maameow.schedule.service.ScheduleDaemonSync
import com.aliothmoon.maameow.schedule.service.ScheduleFailureReporter
import com.aliothmoon.maameow.schedule.service.ShizukuDownMonitor
import com.aliothmoon.maameow.telemetry.TelemetryController
import com.aliothmoon.maameow.utils.CrashHandler
import com.aliothmoon.maameow.utils.NightModeBootstrap
import com.aliothmoon.maameow.utils.i18n.LocaleBootstrap
import com.aliothmoon.maameow.core.CoreWorkerManager
import com.aliothmoon.maameow.core.OutputMirror
import com.aliothmoon.maameow.data.log.ApplicationLogWriter
import com.aliothmoon.maameow.data.log.ProcessExitRecorder
import com.aliothmoon.maameow.utils.log.LogCatalog
import com.aliothmoon.maameow.utils.log.LogTreeHolder
import com.aliothmoon.maameow.utils.log.NativeLogLib
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.android.ext.android.get
import org.koin.android.ext.android.inject
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.context.startKoin
import org.koin.core.logger.Level
import timber.log.Timber

class MaaApplication : Application() {

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initialization = CompletableDeferred<Unit>()
    private val appSettingsManager: AppSettingsManager by inject()
    private val labSettingsManager: LabSettingsManager by inject()
    private val pathConfig: MaaPathConfig by inject()
    private val crashHandler: CrashHandler by inject()
    private val unifiedStateDispatcher: UnifiedStateDispatcher by inject()
    private val taskEndRegistry: TaskEndRegistry by inject()
    private val gameMuteCoordinator: GameMuteCoordinator by inject()
    private val overlayController: OverlayController by inject()
    private val appDownloader: AppDownloader by inject()
    private val treeHolder: LogTreeHolder by inject()
    private val scheduleRepository: ScheduleStrategyRepository by inject()
    private val scheduleAlarmManager: ScheduleAlarmManager by inject()
    private val depotRepository: DepotRepository by inject()
    private val operBoxRepository: OperBoxRepository by inject()
    private val telemetry: TelemetryController by inject()

    suspend fun awaitReady() = initialization.await()

    override fun onCreate() {
        super.onCreate()
        // 重启中转等子进程不初始化
        if (getProcessName() != packageName) return
        disableSmartSelection()
        val app = this
        startKoin {
            androidLogger(if (BuildConfig.DEBUG) Level.DEBUG else Level.NONE)
            androidContext(app)
            modules(appModule, useCaseModule, viewModelModule, floatingWindowModule)
        }
        Packages.bindOverrides(appSettingsManager.gamePackages)
        // 不等设置读盘，冷启动 receiver / FGS 的日志与崩溃才接得住
        treeHolder.setup()
        registerTimezoneWatcher()
        crashHandler.init(this)
        NightModeBootstrap.applyCached(this)

        applicationScope.launch(Dispatchers.Main) {
            // 提前触发注入，让两份 DataStore 并行读盘
            val lab = labSettingsManager
            appSettingsManager.awaitLoaded()
            lab.awaitLoaded()
            LocaleBootstrap.applyPersisted(app, appSettingsManager)
            NightModeBootstrap.follow(app, applicationScope, appSettingsManager)
            // 背景图解码与后续初始化并行，首帧就能带上
            if (appSettingsManager.customBackgroundEnabled.value) get<BackgroundImageStore>()
            postCreateApplication()
            initialization.complete(Unit)
        }.invokeOnCompletion { cause ->
            if (cause != null) initialization.completeExceptionally(cause)
        }
    }

    // 长按 / 双击选字时 Compose 可能带越界选区请求系统选词，直接崩
    @OptIn(ExperimentalFoundationApi::class)
    private fun disableSmartSelection() {
        ComposeFoundationFlags.isSmartSelectionEnabled = false
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 系统配置变化会重置回系统语言
        LocaleBootstrap.syncApplicationResources(this)
    }

    private fun postCreateApplication() {
        observeDebugModeLogging()
        get<OutputMirror>().start()
        telemetry.setup()
        applicationScope.launch { get<ProcessExitRecorder>().recordSelf() }
        RemoteServiceManager.initialize(this, appSettingsManager, labSettingsManager, pathConfig)
        get<LabRemoteSync>().start()
        get<ScheduleDaemonSync>().start()
        get<PrimaryScreenKeepOnSync>().start()
        overlayController.setup()
        unifiedStateDispatcher.start()
        get<GameMetadataLoader>().start()
        get<HotUpdateSync>().start()
        taskEndRegistry.start()
        get<DeviceShutdown>().start()
        gameMuteCoordinator.startAutoRestore()
        depotRepository.start()
        operBoxRepository.start()
        get<YituliuTokenRepository>().start()
        cleanCachedUpdateApks()
        get<ShizukuDownMonitor>().start(applicationScope)
        applicationScope.launch {
            get<UpgradeMigrations>().runAppMigrations()
            get<ResourcePackRepacker>().deleteStaleStaging(pathConfig.overlayPackFile)
            // 关掉调试模式后不再抓 logcat，旧文件只能在这里收
            runCatching { LogcatRetention.prune(File(pathConfig.debugDir, LogCatalog.LOGCAT_DIR)) }
                .onFailure { Timber.w(it, "prune logcat captures failed") }
            crashHandler.cleanOldCrashLogs()
            get<MaaSessionLogger>().cleanupOldLogs()
        }
        doSyncScheduleAlarms()
    }

    private fun registerTimezoneWatcher() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val offset = NativeLogLib.currentTzOffsetSeconds()
                NativeLogLib.setTzOffsetSeconds(offset)
                runCatching { RemoteServiceManager.getInstanceOrNull()?.setLogTzOffsetSeconds(offset) }
                runCatching { get<CoreWorkerManager>().getOrNull()?.setLogTzOffsetSeconds(offset) }
            }
        }
        val filter = IntentFilter(Intent.ACTION_TIMEZONE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }
    }

    private fun observeDebugModeLogging() {
        val writer = get<ApplicationLogWriter>()
        val coreWorker = get<CoreWorkerManager>()
        applicationScope.launch {
            appSettingsManager.debugMode.collect { enabled ->
                val minPrio = if (enabled) Log.VERBOSE else Log.WARN
                writer.setDebugMode(enabled)
                runCatching { RemoteServiceManager.getInstanceOrNull()?.setLogMinPriority(minPrio) }
                runCatching { coreWorker.getOrNull()?.setLogMinPriority(minPrio) }
            }
        }
        // 日志 fd 被拒收时提权侧拿不到握手里的日志等级，每次连上再补一遍
        applicationScope.launch {
            RemoteServiceManager.state.filterIsInstance<RemoteServiceManager.ServiceState.Connected>().collect { state ->
                val minPrio = if (appSettingsManager.debugMode.value) Log.VERBOSE else Log.WARN
                runCatching { state.service.setLogMinPriority(minPrio) }
            }
        }
    }

    private fun cleanCachedUpdateApks() {
        applicationScope.launch {
            appDownloader.cleanInstalledApks()
        }
    }

    // BootReceiver 依赖 ACTION_MY_PACKAGE_REPLACED / BOOT_COMPLETED 恢复闹钟，
    // 但国产 ROM 在自启动未开启时会拦截该广播，导致闹钟丢失后无法恢复。
    // 每次应用启动时执行一次幂等同步，作为兜底保障。
    private fun doSyncScheduleAlarms() {
        val initialSyncDone = AtomicBoolean(false)
        // 进程长期存活时每次回到前台都巡检一次，修掉被系统吞掉而断链的策略
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                if (!initialSyncDone.get()) return
                applicationScope.launch {
                    scheduleRepository.isLoaded.first { it }
                    scheduleAlarmManager.reconcile(scheduleRepository.strategies.value)
                }
            }
        })
        applicationScope.launch {
            scheduleRepository.isLoaded.first { it }
            scheduleAlarmManager.rescheduleAll(scheduleRepository.strategies.value)
            initialSyncDone.set(true)
            // 遥测没就绪时的上报会被丢
            withTimeoutOrNull(10_000L) { telemetry.awaitConfigured() }
            val reporter = get<ScheduleFailureReporter>()
            scheduleAlarmManager.missedQueued
                .onStart { emit(Unit) }
                .collect { reporter.reportMissed() }
        }
    }
}
