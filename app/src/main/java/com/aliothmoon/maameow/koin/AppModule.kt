package com.aliothmoon.maameow.koin
import com.aliothmoon.maameow.data.preferences.OrchestrationStore
import com.aliothmoon.maameow.domain.orchestration.OrchestrationRunner

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.view.Display
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.announcement.AnnouncementManager
import com.aliothmoon.maameow.data.achievement.AchievementRepository
import com.aliothmoon.maameow.data.achievement.PallasDrunkState
import com.aliothmoon.maameow.data.api.CopilotApiService
import com.aliothmoon.maameow.data.api.ETagCacheManager
import com.aliothmoon.maameow.data.api.GameDataReportService
import com.aliothmoon.maameow.data.api.HttpClientHelper
import com.aliothmoon.maameow.data.api.MaaApiService
import com.aliothmoon.maameow.data.api.MirrorChyanApiClient
import com.aliothmoon.maameow.data.api.MirrorChyanCdkStatus
import com.aliothmoon.maameow.data.api.YituliuApiService
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.core.CoreWorkerManager
import com.aliothmoon.maameow.domain.service.CoreSession
import com.aliothmoon.maameow.data.core.CoreMountPlanner
import com.aliothmoon.maameow.core.OutputMirror
import com.aliothmoon.maameow.data.datasource.AppDownloader
import com.aliothmoon.maameow.data.datasource.ResourceDownloader
import com.aliothmoon.maameow.data.datasource.ResourcePackRepacker
import com.aliothmoon.maameow.data.resource.MaaFileSystem
import com.aliothmoon.maameow.data.migration.UpgradeMigrations
import com.aliothmoon.maameow.data.datasource.update.AndroidUnmeteredNetworkChecker
import com.aliothmoon.maameow.data.datasource.update.MirrorChyanAppVersionChecker
import com.aliothmoon.maameow.data.datasource.update.MirrorChyanResourceVersionChecker
import com.aliothmoon.maameow.data.log.ApplicationLogWriter
import com.aliothmoon.maameow.data.notification.NotificationSettingsManager
import com.aliothmoon.maameow.data.notification.live.AospPromotedDetector
import com.aliothmoon.maameow.data.notification.live.FocusSequenceStore
import com.aliothmoon.maameow.data.notification.live.HyperOsFocusDetector
import com.aliothmoon.maameow.data.notification.live.LiveNotificationFactory
import com.aliothmoon.maameow.data.notification.live.LiveUpdateStyle
import com.aliothmoon.maameow.data.notification.live.TrackerIconStore
import com.aliothmoon.maameow.data.notification.live.LivePublisherRouter
import com.aliothmoon.maameow.data.notification.live.XmsfNetworkGate
import com.aliothmoon.maameow.data.notification.provider.BarkProvider
import com.aliothmoon.maameow.data.notification.provider.CustomWebhookProvider
import com.aliothmoon.maameow.data.notification.provider.DingTalkProvider
import com.aliothmoon.maameow.data.notification.provider.DiscordProvider
import com.aliothmoon.maameow.data.notification.provider.DiscordWebhookProvider
import com.aliothmoon.maameow.data.notification.provider.GotifyProvider
import com.aliothmoon.maameow.data.notification.provider.KookProvider
import com.aliothmoon.maameow.data.notification.provider.NotificationProvider
import com.aliothmoon.maameow.data.notification.provider.QmsgProvider
import com.aliothmoon.maameow.data.notification.provider.QmsgV3Provider
import com.aliothmoon.maameow.data.notification.provider.ServerChanProvider
import com.aliothmoon.maameow.data.notification.provider.SmtpProvider
import com.aliothmoon.maameow.data.notification.provider.TelegramProvider
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.LabSettingsManager
import com.aliothmoon.maameow.data.preferences.ConfigBackupManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.data.preferences.UnlockGestureStore
import com.aliothmoon.maameow.data.repository.CopilotRepository
import com.aliothmoon.maameow.data.repository.DepotRepository
import com.aliothmoon.maameow.data.repository.OperBoxRepository
import com.aliothmoon.maameow.data.repository.YituliuTokenRepository
import com.aliothmoon.maameow.data.resource.ActivityManager
import com.aliothmoon.maameow.data.resource.BackgroundImageStore
import com.aliothmoon.maameow.data.resource.CopilotResourceProvider
import com.aliothmoon.maameow.data.resource.GameMetadataLoader
import com.aliothmoon.maameow.data.resource.HotUpdateSync
import com.aliothmoon.maameow.data.resource.ItemHelper
import com.aliothmoon.maameow.data.resource.ItemIconLoader
import com.aliothmoon.maameow.data.resource.OperAvatarLoader
import com.aliothmoon.maameow.data.resource.OperRoleIconLoader
import com.aliothmoon.maameow.data.resource.ResourceDataManager
import com.aliothmoon.maameow.data.resource.StageApCostHelper
import com.aliothmoon.maameow.domain.launch.BackendBlock
import com.aliothmoon.maameow.domain.launch.CountdownUI
import com.aliothmoon.maameow.domain.launch.LaunchMutex
import com.aliothmoon.maameow.domain.launch.LaunchPipeline
import com.aliothmoon.maameow.domain.launch.PlanSideTaskRunner
import com.aliothmoon.maameow.domain.launch.ScheduleWaker
import com.aliothmoon.maameow.domain.launch.StartTaskChainUseCase
import com.aliothmoon.maameow.domain.models.LabFeatures
import com.aliothmoon.maameow.domain.models.RemoteBackend
import com.aliothmoon.maameow.domain.models.ShutdownOnTaskEnd
import com.aliothmoon.maameow.domain.notification.LiveSessionCoordinator
import com.aliothmoon.maameow.domain.notification.LiveUpdatePublisher
import com.aliothmoon.maameow.domain.service.AchievementReporter
import com.aliothmoon.maameow.domain.service.AppAliveChecker
import com.aliothmoon.maameow.domain.service.AppTerminator
import com.aliothmoon.maameow.domain.service.AppWatchdog
import com.aliothmoon.maameow.domain.service.CopilotManager
import com.aliothmoon.maameow.domain.service.CopilotOperBoxAssist
import com.aliothmoon.maameow.domain.service.CopilotOperatorMatching
import com.aliothmoon.maameow.domain.service.CoreFilesGate
import com.aliothmoon.maameow.domain.service.DeviceShutdown
import com.aliothmoon.maameow.domain.service.ExternalNotificationService
import com.aliothmoon.maameow.domain.service.FightDropsRefresher
import com.aliothmoon.maameow.domain.service.ForegroundScreenGate
import com.aliothmoon.maameow.domain.service.FrameSnapshotter
import com.aliothmoon.maameow.domain.service.GameDataReporter
import com.aliothmoon.maameow.domain.service.GameFpsReader
import com.aliothmoon.maameow.domain.service.GameFpsWatcher
import com.aliothmoon.maameow.domain.service.GameMetadataGate
import com.aliothmoon.maameow.domain.service.HotUpdateGate
import com.aliothmoon.maameow.domain.service.MaaVfs
import com.aliothmoon.maameow.domain.service.GameMuteCoordinator
import com.aliothmoon.maameow.domain.service.LogExportService
import com.aliothmoon.maameow.domain.service.MaaCompositionService
import com.aliothmoon.maameow.domain.service.MaaEventNotifier
import com.aliothmoon.maameow.domain.service.MaaNotificationCenter
import com.aliothmoon.maameow.domain.service.MaaResourceLoader
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import com.aliothmoon.maameow.domain.service.OperBoxYituliuSync
import com.aliothmoon.maameow.domain.service.RemoteAppAliveChecker
import com.aliothmoon.maameow.domain.service.RemoteFrameSnapshotter
import com.aliothmoon.maameow.domain.service.RemoteGameFpsReader
import com.aliothmoon.maameow.domain.service.RunTelemetry
import com.aliothmoon.maameow.domain.service.ScreenPowerController
import com.aliothmoon.maameow.domain.service.ScreenSaverController
import com.aliothmoon.maameow.domain.service.ShutdownNotice
import com.aliothmoon.maameow.domain.service.TaskEndRegistry
import com.aliothmoon.maameow.domain.service.ToolboxExportService
import com.aliothmoon.maameow.domain.service.UnifiedStateDispatcher
import com.aliothmoon.maameow.domain.service.ProcessExitJournal
import com.aliothmoon.maameow.data.log.CrashLogRecovery
import com.aliothmoon.maameow.data.log.ProcessExitRecorder
import com.aliothmoon.maameow.domain.service.CrashRecoveryRecorder
import com.aliothmoon.maameow.domain.service.UnlockGestureReader
import com.aliothmoon.maameow.domain.service.WakeCredentialSource
import com.aliothmoon.maameow.domain.service.WakeUnlockEngine
import com.aliothmoon.maameow.domain.service.update.UnmeteredNetworkChecker
import com.aliothmoon.maameow.domain.service.update.UpdateService
import com.aliothmoon.maameow.domain.service.update.checker.AppVersionChecker
import com.aliothmoon.maameow.domain.service.update.checker.ResourceVersionChecker
import com.aliothmoon.maameow.maa.callback.ConnectionInfoHandler
import com.aliothmoon.maameow.maa.callback.CopilotRuntimeStateStore
import com.aliothmoon.maameow.maa.callback.MaaCallbackDispatcher
import com.aliothmoon.maameow.maa.callback.MaaExecutionStateHolder
import com.aliothmoon.maameow.maa.callback.OperProgressHandler
import com.aliothmoon.maameow.maa.callback.SetParamsErrorSignal
import com.aliothmoon.maameow.maa.callback.SubTaskHandler
import com.aliothmoon.maameow.maa.callback.TaskChainHandler
import com.aliothmoon.maameow.maa.callback.TaskChainStatusTracker
import com.aliothmoon.maameow.maa.callback.ToolboxResultCollector
import com.aliothmoon.maameow.manager.PermissionManager
import com.aliothmoon.maameow.manager.PrimaryScreenKeepOnSync
import com.aliothmoon.maameow.manager.RemoteAccessCoordinator
import com.aliothmoon.maameow.manager.RemoteGameAudioAdapter
import com.aliothmoon.maameow.manager.RemoteScreenPowerController
import com.aliothmoon.maameow.manager.LabRemoteSync
import com.aliothmoon.maameow.manager.RemoteServiceManager
import com.aliothmoon.maameow.manager.ShizukuManager
import com.aliothmoon.maameow.manager.ShizukuReadinessProvider
import com.aliothmoon.maameow.overlay.OverlayController
import com.aliothmoon.maameow.overlay.OverlayViewModelOwner
import com.aliothmoon.maameow.overlay.border.BorderOverlayManager
import com.aliothmoon.maameow.overlay.screensaver.ScreenSaverOverlayManager
import com.aliothmoon.maameow.presentation.navigation.MainTabNavigator
import com.aliothmoon.maameow.presentation.search.SettingSearchNavigator
import com.aliothmoon.maameow.schedule.LaunchIntentMapper
import com.aliothmoon.maameow.schedule.data.ScheduleStrategyRepository
import com.aliothmoon.maameow.schedule.service.CountdownUIImpl
import com.aliothmoon.maameow.schedule.service.ScheduleAlarmManager
import com.aliothmoon.maameow.schedule.service.ScheduleDaemonSync
import com.aliothmoon.maameow.schedule.service.ScheduleFailureReporter
import com.aliothmoon.maameow.schedule.service.ScheduleTriggerHandler
import com.aliothmoon.maameow.schedule.service.ScheduleTriggerLogger
import com.aliothmoon.maameow.schedule.service.ShizukuDownMonitor
import com.aliothmoon.maameow.telemetry.TelemetryController
import com.aliothmoon.maameow.utils.CrashHandler
import com.aliothmoon.maameow.utils.LauncherApps
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import com.aliothmoon.maameow.utils.log.LogTreeHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import org.koin.android.ext.koin.androidApplication
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.bind
import org.koin.core.module.dsl.singleOf
import org.koin.core.qualifier.named
import org.koin.dsl.bind
import org.koin.dsl.module
import timber.log.Timber
import java.util.concurrent.TimeUnit

val appModule = module {


    singleOf(::CrashHandler)
    single {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    singleOf(::HttpClientHelper)
    single<GameDataReporter> {
        GameDataReportService(
            appContext = androidContext(),
            httpClient = get(),
            appSettings = get(),
            taskChainState = get(),
            sessionLogger = get(),
        )
    }
    singleOf(::ETagCacheManager)
    singleOf(::MaaApiService)
    // 与 MaaCompositionService 循环依赖，只能懒取
    single { HotUpdateSync(get(), get(), inject()) } bind HotUpdateGate::class
    singleOf(::YituliuApiService)
    singleOf(::AnnouncementManager)
    singleOf(::PermissionManager)
    singleOf(::ShizukuReadinessProvider)
    singleOf(::MainTabNavigator)
    singleOf(::SettingSearchNavigator)


    single { AppSettingsManager(androidContext(), get()) }
    single { LabSettingsManager.create(androidContext()) }
    singleOf(::LabRemoteSync)
    single { UnlockGestureStore(get()) } bind UnlockGestureReader::class
    singleOf(::BackgroundImageStore)
    singleOf(::AchievementRepository)
    singleOf(::AchievementReporter)
    single { PallasDrunkState(get()) }
    single { ScheduleStrategyRepository(androidContext()) }
    singleOf(::ScheduleTriggerLogger)
    singleOf(::ScheduleFailureReporter)
    single { ScheduleAlarmManager(androidContext()) }
    singleOf(::ScheduleDaemonSync)
    singleOf(::ShizukuDownMonitor)
    single { ScheduleTriggerHandler(get(), get(), get(), get(), get()) }
    singleOf(::LaunchMutex)
    singleOf(::StartTaskChainUseCase)
    single(named("launchPipeline")) {
        CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
    single<CountdownUI> {
        CountdownUIImpl(
            overlayController = get(),
            onUserEvent = { event -> get<LaunchPipeline>().submit(event) },
        )
    }
    single {
        val appContext = get<Context>()
        val km = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        ScheduleWaker(
            engine = get(),
            credentials = get(),
            screenSaver = get(),
            keyguardLocked = { km.isKeyguardLocked },
            deviceLocked = { km.isDeviceLocked },
            showIntent = { LaunchIntentMapper.toShowIntent(appContext, it) },
        )
    }
    single {
        val appContext = get<Context>()
        val km = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        LaunchPipeline(
            scope = get(named("launchPipeline")),
            mutex = get(),
            appSettingsManager = get(),
            wakeUnlockEngine = get(),
            waker = get(),
            chainState = get(),
            compositionService = get(),
            triggerLogger = get(),
            scheduleRepository = get(),
            startTaskChain = get(),
            orchestrationStore = get(),
            orchestrationRunner = get(),
            countdownUI = get(),
            screenSaver = get(),
            screenPower = get(),
            taskEndRegistry = get(),
            deviceShutdown = get(),
            notificationCenter = get(),
            keyguardLocked = { km.isKeyguardLocked },
            screenInteractive = {
                val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
                pm.isInteractive
            },
            // 与 MaaCompositionService 启动前检查同口径，免得倒计时走完才被拒
            remoteAccessBlocker = {
                var access = RemoteAccessCoordinator.refresh()
                val backend = access.configuredBackend
                ShizukuManager.launchWaitArrived = if (backend == RemoteBackend.SHIZUKU && !access.shizukuAvailable) {
                    RemoteAccessCoordinator.awaitShizuku().also { access = RemoteAccessCoordinator.refresh() }
                } else {
                    null
                }
                // 冷启动时 Root shell 还在异步申请，快照会误报未授权；和 useRemoteService 一样先申请一次
                if (access.isAvailable(backend) && !access.isGranted(backend)) {
                    RemoteAccessCoordinator.request(backend)
                    access = RemoteAccessCoordinator.refresh()
                }
                when {
                    !access.isAvailable(backend) ->
                        BackendBlock(uiTextOf(R.string.runlog_backend_unavailable, backend.display))

                    !access.isGranted(backend) ->
                        BackendBlock(uiTextOf(R.string.runlog_backend_not_granted, backend.display))

                    // 先连上，否则拉起失败会被报成锁屏或拉起界面失败
                    else -> RemoteServiceManager.awaitConnected("launch-check")?.let {
                        Timber.w(it, "launch: elevated service connect failed")
                        BackendBlock(
                            reason = uiTextOf(R.string.runlog_backend_connect_failed, backend.display),
                            detail = RemoteServiceManager.shortCause(it),
                        )
                    }
                }
            },
            foregroundPackages = {
                RemoteServiceManager.useRemoteService(timeoutMs = 3_000L) {
                    it.getVisiblePackages(Display.DEFAULT_DISPLAY)
                }
            },
            appLabel = { LauncherApps.label(appContext, it) ?: it },
            terminateApp = { sleep -> get<AppTerminator>().exit(sleep) },
        )
    }
    singleOf(::AppTerminator)
    singleOf(::TaskChainState)
    singleOf(::ConfigBackupManager)
    singleOf(::MaaPathConfig)
    singleOf(::MaaFileSystem) { bind<MaaVfs>() }
    singleOf(::ResourcePackRepacker)
    singleOf(::CoreMountPlanner)
    singleOf(::CoreWorkerManager) { bind<CoreSession>() }
    singleOf(::OutputMirror)
    singleOf(::UpgradeMigrations)
    singleOf(::ResourceDownloader)
    singleOf(::AppDownloader)

    // MirrorChyan API Client
    single { MirrorChyanCdkStatus(get()) }
    singleOf(::MirrorChyanApiClient)

    // Version Checkers
    single<AppVersionChecker> { MirrorChyanAppVersionChecker(get(), get()) }
    single<ResourceVersionChecker> { MirrorChyanResourceVersionChecker(get()) }

    single<UnmeteredNetworkChecker> { AndroidUnmeteredNetworkChecker(get()) }
    singleOf(::UpdateService)

    singleOf(::MaaResourceLoader)
    // scope 走构造默认值
    single {
        GameMetadataLoader(
            get(), get(), get(), get(), get(), get(), get(),
            templateImageLoaders = listOf(get<ItemIconLoader>(), get<OperAvatarLoader>(), get<OperRoleIconLoader>()),
        )
    } bind GameMetadataGate::class
    singleOf(::MaaSessionLogger)

    // 外部通知
    singleOf(::NotificationSettingsManager)
    single { ServerChanProvider(get(), get()) } bind NotificationProvider::class
    single { TelegramProvider(get(), get()) } bind NotificationProvider::class
    single { DiscordProvider(get(), get()) } bind NotificationProvider::class
    single { DingTalkProvider(get(), get()) } bind NotificationProvider::class
    single { KookProvider(get(), get()) } bind NotificationProvider::class
    single { DiscordWebhookProvider(get(), get()) } bind NotificationProvider::class
    single { SmtpProvider(androidContext(), get()) } bind NotificationProvider::class
    single { BarkProvider(get(), get()) } bind NotificationProvider::class
    single { QmsgProvider(get(), get()) } bind NotificationProvider::class
    single { QmsgV3Provider(get(), get()) } bind NotificationProvider::class
    single { GotifyProvider(get(), get()) } bind NotificationProvider::class
    single { CustomWebhookProvider(get(), get()) } bind NotificationProvider::class
    single { ExternalNotificationService(get(), get(), getAll()) }

    // 通知 / 实况
    singleOf(::LiveNotificationFactory)
    singleOf(::TrackerIconStore)
    singleOf(::LiveUpdateStyle)
    singleOf(::AospPromotedDetector)
    singleOf(::HyperOsFocusDetector)
    singleOf(::FocusSequenceStore)
    singleOf(::XmsfNetworkGate)
    singleOf(::LivePublisherRouter)
    single<LiveUpdatePublisher> { get<LivePublisherRouter>() }
    singleOf(::LiveSessionCoordinator)
    singleOf(::MaaEventNotifier)
    singleOf(::MaaNotificationCenter)

    // 仓库 / 干员箱持久化（按配置档分片）
    single { DepotRepository.create(get(), get()) }
    single { OperBoxRepository.create(get(), get()) }
    single { YituliuTokenRepository.create(get(), get(), get()) }

    // 回调处理链
    singleOf(::ConnectionInfoHandler)
    singleOf(::CopilotRuntimeStateStore)
    singleOf(::ToolboxResultCollector)
    singleOf(::OperBoxYituliuSync)
    singleOf(::CopilotOperBoxAssist)
    singleOf(::CopilotOperatorMatching)
    single { PlanSideTaskRunner(androidContext(), get(), get()) }
    singleOf(::TaskChainStatusTracker)
    single { OrchestrationStore(androidContext()) }
    singleOf(::OrchestrationRunner)
    singleOf(::FightDropsRefresher)
    singleOf(::TaskChainHandler)
    singleOf(::SubTaskHandler)
    single<AppAliveChecker> { RemoteAppAliveChecker() }
    singleOf(::AppWatchdog)
    single<GameFpsReader> { RemoteGameFpsReader() }
    single { GameFpsWatcher(reader = get(), sessionLogger = get(), context = androidApplication()) }
    singleOf(::TelemetryController) { bind<RunTelemetry>() }
    // 调用时才取 OverlayController：它依赖 MaaCompositionService，构造期取会成环
    single<ForegroundScreenGate> { ForegroundScreenGate { get<OverlayController>().awaitPanelCleared() } }
    single {
        MaaCompositionService(
            androidContext(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
            get(),
        )
    }
    single<MaaExecutionStateHolder> { get<MaaCompositionService>() }
    single<CoreFilesGate> { get<MaaCompositionService>() }
    single { GameMuteCoordinator(get(), RemoteGameAudioAdapter) }
    single<FrameSnapshotter> { RemoteFrameSnapshotter() }
    singleOf(::MaaCallbackDispatcher)
    singleOf(::SetParamsErrorSignal)
    single { OperProgressHandler(get(), get(), get(), get(), get(), get()) }

    // 定时唤醒 + 解锁
    singleOf(::WakeUnlockEngine)
    singleOf(::WakeCredentialSource)

    singleOf(::UnifiedStateDispatcher)
    singleOf(::CrashLogRecovery) { bind<CrashRecoveryRecorder>() }
    singleOf(::ProcessExitRecorder) { bind<ProcessExitJournal>() }
    // scope 走构造默认值，singleOf 会试图解析它
    single {
        val settings = get<AppSettingsManager>()
        TaskEndRegistry(
            compositionService = get(),
            closeGameOnEnd = { settings.closeAppOnTaskEnd.value },
        )
    }
    single { ShutdownNotice(get()) }
    single {
        val settings = get<AppSettingsManager>()
        val lab = get<LabSettingsManager>()
        DeviceShutdown(
            context = get(),
            taskEndRegistry = get(),
            compositionService = get(),
            mutex = get(),
            externalNotification = get(),
            telemetry = get(),
            notice = get(),
            mode = {
                if (LabFeatures.SHUTDOWN_ON_TASK_END in lab.enabledIds.value) {
                    settings.shutdownOnTaskEnd.value
                } else {
                    ShutdownOnTaskEnd.OFF
                }
            },
            setMode = settings::setShutdownOnTaskEnd,
        )
    }
    single { LogExportService(get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
    singleOf(::ToolboxExportService)


    singleOf(::BorderOverlayManager)
    singleOf(::ScreenSaverOverlayManager) { bind<ScreenSaverController>() }
    singleOf(::PrimaryScreenKeepOnSync)
    singleOf(::RemoteScreenPowerController) { bind<ScreenPowerController>() }
    singleOf(::OverlayViewModelOwner)
    singleOf(::OverlayController)


    singleOf(::ItemHelper)
    singleOf(::StageApCostHelper)
    singleOf(::ItemIconLoader)
    singleOf(::OperAvatarLoader)
    singleOf(::OperRoleIconLoader)
    singleOf(::ActivityManager)
    singleOf(::ResourceDataManager)
    // Copilot (自动战斗)
    // 弱网早点报错；readTimeout 是无数据间隔，不截断慢速大响应
    single {
        val client = get<OkHttpClient>().newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
        CopilotApiService(HttpClientHelper(client))
    }
    singleOf(::CopilotRepository)
    singleOf(::CopilotManager)
    singleOf(::CopilotResourceProvider)
    singleOf(::ApplicationLogWriter)
    singleOf(::LogTreeHolder)

    // 前台模式自动任务
}
