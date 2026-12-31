package com.aliothmoon.maameow.data.preferences

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.datastore.core.DataStore
import com.aliothmoon.maameow.data.notification.live.LiveUpdateStyle
import com.aliothmoon.maameow.domain.notification.LiveBackend
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.constant.DefaultDisplayConfig
import com.aliothmoon.maameow.constant.Packages
import com.aliothmoon.maameow.data.achievement.AchievementEvents
import com.aliothmoon.maameow.data.achievement.AchievementRepository
import com.aliothmoon.maameow.data.datasource.update.GitHubUrlProxy
import com.aliothmoon.maameow.data.model.EventShopBlacklist
import com.aliothmoon.maameow.data.model.EventShopPreset
import com.aliothmoon.maameow.data.model.ReclamationConfig
import com.aliothmoon.maameow.data.model.StrongholdProtocolConfig
import com.aliothmoon.maameow.data.model.update.UpdateChannel
import com.aliothmoon.maameow.data.model.update.UpdateSource
import com.aliothmoon.maameow.data.preferences.AppSettingsManager.Companion.FONT_SIZE_SCALE_AUTO
import com.aliothmoon.maameow.data.resource.ResourceDataManager
import com.aliothmoon.maameow.domain.models.AppSettings
import com.aliothmoon.maameow.domain.models.AutoDownloadPolicy
import com.aliothmoon.maameow.domain.models.AppSettingsSchema
import com.aliothmoon.maameow.domain.models.OverlayControlMode
import com.aliothmoon.maameow.domain.models.RemoteBackend
import com.aliothmoon.maameow.domain.models.RunDurationLimit
import com.aliothmoon.maameow.domain.models.RunMode
import com.aliothmoon.maameow.domain.models.ShutdownOnTaskEnd
import com.aliothmoon.maameow.domain.models.UnlockCredential
import com.aliothmoon.maameow.domain.models.VirtualDisplayBackend
import com.aliothmoon.maameow.utils.JsonUtils
import com.aliothmoon.maameow.utils.i18n.LocaleBootstrap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList
import timber.log.Timber


/** 构造不等待读盘；启动时读取 .value 前须先 awaitLoaded */
class AppSettingsManager internal constructor(
    private val context: Context,
    private val achievementRepository: AchievementRepository,
    private val scope: CoroutineScope,
) {
    constructor(context: Context, achievementRepository: AchievementRepository) : this(
        context,
        achievementRepository,
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
    )

    companion object {
        val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "app_settings")

        /** 解锁方式：滑动 / 手动录制（录制触控序列回放，可覆盖密码锁屏）/ PIN */
        const val WAKE_TYPE_SWIPE = UnlockCredential.TYPE_SWIPE
        const val WAKE_TYPE_PIN = UnlockCredential.TYPE_PIN
        const val WAKE_TYPE_GESTURE = UnlockCredential.TYPE_GESTURE
        val WAKE_UNLOCK_TYPES = UnlockCredential.TYPES

        /** 纯数字 PIN 最大位数 */
        const val MAX_PIN_LENGTH = 16

        fun parsePackageList(raw: String): Set<String> =
            raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

        fun parseGamePackages(raw: String): Map<String, String> {
            if (raw.isBlank()) return emptyMap()
            val map = runCatching { JsonUtils.common.decodeFromString<Map<String, String>>(raw) }
                .getOrDefault(emptyMap())
            return map.filter { (type, pkg) -> Packages.isValidOverride(type, pkg) }
        }

        /** 首启引导版本，内容大改需全员重看时 +1 */
        const val ONBOARDING_VERSION = 1

        /** 页面缩放：0 = 自动；手动为 80–110 */
        const val FONT_SIZE_SCALE_MIN = 80
        const val FONT_SIZE_SCALE_MAX = 110
        const val FONT_SIZE_SCALE_AUTO = 0
        const val FONT_SIZE_SCALE_DEFAULT = FONT_SIZE_SCALE_AUTO

        /**
         * 解析存储值。
         * - `"auto"` / `"0"` → [FONT_SIZE_SCALE_AUTO]
         * - `80`–`110` → 对应整数
         * - 非法 → 默认自动
         */
        fun parseFontSizeScale(raw: String): Int {
            if (raw.equals("auto", ignoreCase = true) || raw == "0") {
                return FONT_SIZE_SCALE_AUTO
            }
            val n = raw.toIntOrNull() ?: return FONT_SIZE_SCALE_DEFAULT
            if (n == FONT_SIZE_SCALE_AUTO) return FONT_SIZE_SCALE_AUTO
            if (n in FONT_SIZE_SCALE_MIN..FONT_SIZE_SCALE_MAX) return n
            return FONT_SIZE_SCALE_DEFAULT
        }

        fun isFontSizeScaleAuto(scale: Int): Boolean = scale == FONT_SIZE_SCALE_AUTO

        /**
         * 得到实际生效的页面缩放百分比
         * 自动模式见 [com.aliothmoon.maameow.utils.UiScale.recommendedFontSizeScale]
         */
        fun resolveFontSizeScale(
            stored: Int,
            smallestWidthDp: Int,
            fontScale: Float,
        ): Int {
            if (!isFontSizeScaleAuto(stored)) {
                return stored.coerceIn(FONT_SIZE_SCALE_MIN, FONT_SIZE_SCALE_MAX)
            }
            return com.aliothmoon.maameow.utils.UiScale.recommendedFontSizeScale(
                smallestWidthDp = smallestWidthDp,
                fontScale = fontScale,
            )
        }
    }

    val settings: Flow<AppSettings> = with(AppSettingsSchema) { context.dataStore.flow }

    private val defaults = AppSettings()

    @Volatile
    private var initialSettings: AppSettings? = null
    private val loaded = CompletableDeferred<Unit>()
    private val settingUpdates = CopyOnWriteArrayList<(AppSettings) -> Unit>()

    /** 首次快照的所有字段发布后才放行业务初始化 */
    suspend fun awaitLoaded() = loaded.await()

    private fun <T> mutableSetting(read: (AppSettings) -> T): MutableStateFlow<T> {
        val state = MutableStateFlow(read(defaults))
        settingUpdates += { state.value = read(it) }
        // 晚于 init 块声明的设置项在此补发
        initialSettings?.let { state.value = read(it) }
        return state
    }

    private fun <T> setting(read: (AppSettings) -> T): StateFlow<T> = mutableSetting(read).asStateFlow()

    suspend fun setSettings(settings: AppSettings) {
        with(AppSettingsSchema) { context.dataStore.update(settings) }
    }

    // 悬浮窗模式
    val overlayControlMode: StateFlow<OverlayControlMode> = setting {
        runCatching { OverlayControlMode.valueOf(it.overlayMode) }
            .getOrDefault(OverlayControlMode.ACCESSIBILITY)
    }

    suspend fun setFloatWindowMode(mode: OverlayControlMode) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[overlayMode] = mode.name }
        }
    }

    // 运行模式
    val runMode: StateFlow<RunMode> = setting {
        runCatching { RunMode.valueOf(it.runMode) }
            .getOrDefault(RunMode.BACKGROUND)
    }

    suspend fun setRunMode(mode: RunMode) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[runMode] = mode.name }
        }
    }

    // 更新源
    val updateSource: StateFlow<UpdateSource> = setting { s ->
        runCatching {
            UpdateSource.entries
                .find { it.type == s.updateSource.toInt() }
                ?: UpdateSource.GITHUB
        }
            .getOrDefault(UpdateSource.GITHUB)
    }

    suspend fun setUpdateSource(source: UpdateSource) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[updateSource] = source.type.toString() }
        }
    }

    // Mirror酱 CDK
    val mirrorChyanCdk: StateFlow<String> = setting { it.mirrorChyanCdk }

    suspend fun setMirrorChyanCdk(cdk: String) {
        with(AppSettingsSchema) {
            context.dataStore.edit {
                // 换了 CDK，旧的到期时间作废
                if (it[mirrorChyanCdk] != cdk) it[mirrorChyanCdkExpiresAt] = "0"
                it[mirrorChyanCdk] = cdk
            }
        }
    }

    // GitHub 反代加速域名（gh-proxy 类）
    val githubProxy: StateFlow<String> = setting { it.githubProxy }

    suspend fun setGithubProxy(proxy: String) {
        // 合法则落规范化后的 https 地址（便于回填展示）；非法保留原文，由 UI 提示，下载时自然不生效
        val normalized = GitHubUrlProxy.normalize(proxy) ?: proxy.trim()
        with(AppSettingsSchema) {
            context.dataStore.edit { it[githubProxy] = normalized }
        }
    }

    val mirrorChyanCdkExpiresAt: StateFlow<Long> = setting {
        it.mirrorChyanCdkExpiresAt.toLongOrNull() ?: 0L
    }

    suspend fun setMirrorChyanCdkExpiresAt(seconds: Long) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[mirrorChyanCdkExpiresAt] = seconds.toString() }
        }
    }

    // 调试模式
    val debugMode: StateFlow<Boolean> = setting { it.debugMode.toBooleanStrictOrNull() ?: false }

    suspend fun setDebugMode(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[debugMode] = enabled.toString() }
        }
    }

    val pallasHangover: StateFlow<Boolean> =
        setting { it.pallasHangover.toBooleanStrictOrNull() ?: false }

    suspend fun setPallasHangover(pending: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[pallasHangover] = pending.toString() }
        }
    }

    // 启动时自动检查更新
    val autoCheckUpdate: StateFlow<Boolean> = setting { it.autoCheckUpdate.toBooleanStrictOrNull() ?: true }

    suspend fun setAutoCheckUpdate(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[autoCheckUpdate] = enabled.toString() }
        }
    }

    // 启动时自动下载更新策略
    val autoDownloadPolicy: StateFlow<AutoDownloadPolicy> =
        setting { AutoDownloadPolicy.fromStored(it.autoDownloadUpdate) }

    suspend fun setAutoDownloadPolicy(policy: AutoDownloadPolicy) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[autoDownloadUpdate] = policy.name }
        }
    }

    // IPC服务启动模式
    val startupBackend: StateFlow<RemoteBackend> = setting {
        runCatching { RemoteBackend.valueOf(it.startupBackend) }
            .getOrDefault(RemoteBackend.SHIZUKU)
    }

    suspend fun setStartupBackend(backend: RemoteBackend) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[startupBackend] = backend.name }
        }
    }

    // 跳过 Shizuku 检查
    val skipShizukuCheck: StateFlow<Boolean> = setting { it.skipShizukuCheck.toBooleanStrictOrNull() ?: false }

    suspend fun setSkipShizukuCheck(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[skipShizukuCheck] = enabled.toString() }
        }
    }

    // Shizuku 管理器快捷入口是否启用
    val shizukuShortcutEnabled: StateFlow<Boolean> =
        setting { it.shizukuShortcutEnabled.toBooleanStrictOrNull() ?: false }

    suspend fun setShizukuShortcutEnabled(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[shizukuShortcutEnabled] = enabled.toString() }
        }
    }

    // Shizuku 管理器入口包名，始终保持为非空包名。
    val shizukuLaunchPackage: StateFlow<String> = setting { it.shizukuLaunchPackage }

    suspend fun setShizukuLaunchPackage(packageName: String) {
        val trimmedPackageName = packageName.trim()
        require(trimmedPackageName.isNotEmpty()) { "shizukuLaunchPackage must not be blank" }
        with(AppSettingsSchema) {
            context.dataStore.edit {
                it[shizukuLaunchPackage] = trimmedPackageName
            }
        }
    }

    // 自定义游戏包名
    val gamePackages: StateFlow<Map<String, String>> = setting { parseGamePackages(it.gamePackages) }

    /** [packageName] 为 null 或等于默认即恢复默认 */
    suspend fun setGamePackage(clientType: String, packageName: String?) {
        with(AppSettingsSchema) {
            context.dataStore.edit {
                val current = parseGamePackages(it[gamePackages].orEmpty())
                val next = if (packageName != null && Packages.isValidOverride(clientType, packageName)) {
                    current + (clientType to packageName)
                } else {
                    current - clientType
                }
                it[gamePackages] = if (next.isEmpty()) "" else JsonUtils.common.encodeToString(next)
            }
        }
    }

    // 游戏启动时静音
    val muteOnGameLaunch: StateFlow<Boolean> = setting { it.muteOnGameLaunch.toBooleanStrictOrNull() ?: false }

    suspend fun setMuteOnGameLaunch(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[muteOnGameLaunch] = enabled.toString() }
        }
    }

    val initialMutedGamePackage: String
        get() = checkNotNull(initialSettings) { "Settings have not loaded" }.mutedGamePackage

    internal suspend fun setMutedGamePackage(packageName: String) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[mutedGamePackage] = packageName }
        }
    }

    val skipColorOsPermissionMonitorWarning: StateFlow<Boolean> =
        setting { it.skipColorOsPermissionMonitorWarning.toBooleanStrictOrNull() ?: false }

    suspend fun setSkipColorOsPermissionMonitorWarning(skip: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[skipColorOsPermissionMonitorWarning] = skip.toString() }
        }
    }

    // 任务结束时关闭应用
    val closeAppOnTaskEnd: StateFlow<Boolean> = setting { it.closeAppOnTaskEnd.toBooleanStrictOrNull() ?: false }

    suspend fun setCloseAppOnTaskEnd(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[closeAppOnTaskEnd] = enabled.toString() }
        }
    }

    val shutdownOnTaskEnd: StateFlow<ShutdownOnTaskEnd> = setting {
        runCatching { ShutdownOnTaskEnd.valueOf(it.shutdownOnTaskEnd) }
            .getOrDefault(ShutdownOnTaskEnd.OFF)
    }

    suspend fun setShutdownOnTaskEnd(mode: ShutdownOnTaskEnd) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[shutdownOnTaskEnd] = mode.name }
        }
    }

    val runDurationLimitEnabled: StateFlow<Boolean> =
        setting { it.runDurationLimitEnabled.toBooleanStrictOrNull() ?: false }

    suspend fun setRunDurationLimitEnabled(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[runDurationLimitEnabled] = enabled.toString() }
        }
    }

    val runDurationLimitMinutes: StateFlow<Int> = setting {
        it.runDurationLimitMinutes.toIntOrNull()
            ?.coerceIn(RunDurationLimit.MIN_MINUTES, RunDurationLimit.MAX_MINUTES)
            ?: RunDurationLimit.DEFAULT_MINUTES
    }

    suspend fun setRunDurationLimitMinutes(minutes: Int) {
        val clamped = minutes.coerceIn(RunDurationLimit.MIN_MINUTES, RunDurationLimit.MAX_MINUTES)
        with(AppSettingsSchema) {
            context.dataStore.edit { it[runDurationLimitMinutes] = clamped.toString() }
        }
    }

    val deployWithPause: StateFlow<Boolean> = setting { it.deployWithPause.toBooleanStrictOrNull() ?: false }

    suspend fun setDeployWithPause(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[deployWithPause] = enabled.toString() }
        }
    }

    val useHardwareScreenOff: StateFlow<Boolean> = setting { it.useHardwareScreenOff.toBooleanStrictOrNull() ?: false }

    suspend fun setUseHardwareScreenOff(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[useHardwareScreenOff] = enabled.toString() }
        }
    }

    // 触摸预览
    val showTouchPreview: StateFlow<Boolean> = setting { it.showTouchPreview.toBooleanStrictOrNull() ?: false }

    suspend fun setShowTouchPreview(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[showTouchPreview] = enabled.toString() }
        }
    }

    // 画中画
    val pipOnHome: StateFlow<Boolean> = setting { it.pipOnHome.toBooleanStrictOrNull() ?: true }

    suspend fun setPipOnHome(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[pipOnHome] = enabled.toString() }
        }
    }

    // 更新渠道
    val updateChannel: StateFlow<UpdateChannel> = setting {
        runCatching { UpdateChannel.valueOf(it.updateChannel) }
            .getOrDefault(UpdateChannel.STABLE)
    }

    suspend fun setUpdateChannel(channel: UpdateChannel) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[updateChannel] = channel.name }
        }
    }

    // 主题模式
    enum class ThemeMode {
        SYSTEM, WHITE, DARK, PURE_DARK
    }

    val themeMode: StateFlow<ThemeMode> = setting {
        runCatching {
            ThemeMode.valueOf(if (it.themeMode == "LIGHT") "WHITE" else it.themeMode)
        }.getOrDefault(ThemeMode.SYSTEM)
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[themeMode] = mode.name }
        }
    }

    // 内部通知级别
    enum class EventNotificationLevel(@param:StringRes val labelRes: Int) {
        OFF(R.string.notification_level_off),
        DEFAULT(R.string.notification_level_default),
        HIGH(R.string.notification_level_high),
    }

    val eventNotificationLevel: StateFlow<EventNotificationLevel> = setting {
        runCatching { EventNotificationLevel.valueOf(it.eventNotificationLevel) }
            .getOrDefault(EventNotificationLevel.DEFAULT)
    }

    suspend fun setEventNotificationLevel(level: EventNotificationLevel) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[eventNotificationLevel] = level.name }
        }
    }


    // Live Updates 通知自定义
    enum class LiveUpdateChipContent(@param:StringRes val labelRes: Int) {
        BOTH(R.string.live_update_chip_both),
        PROGRESS(R.string.live_update_chip_progress),
        TASK(R.string.live_update_chip_task),
        LOG(R.string.live_update_chip_log),
        NONE(R.string.live_update_chip_none),
    }

    // argb 为 null 的由 LiveUpdateStyle 另行解析
    enum class LiveUpdateColorScheme(@param:StringRes val labelRes: Int, val argb: Int?) {
        DEFAULT(R.string.live_update_color_default, null),
        BLUE(R.string.live_update_color_blue, LiveUpdateStyle.COLOR_ACTIVE),
        GREEN(R.string.live_update_color_green, LiveUpdateStyle.COLOR_COMPLETED),
        ORANGE(R.string.live_update_color_orange, 0xFFFF9800.toInt()),
        PURPLE(R.string.live_update_color_purple, 0xFF9C27B0.toInt()),
        PINK(R.string.live_update_color_pink, 0xFFE91E63.toInt()),
        TEAL(R.string.live_update_color_teal, 0xFF009688.toInt()),
        CUSTOM(R.string.live_update_color_custom, null),
    }

    enum class LiveUpdateTrackerIcon(
        @param:StringRes val labelRes: Int,
        @param:DrawableRes val iconRes: Int?,
    ) {
        DEFAULT(R.string.live_update_icon_default, R.drawable.ic_progress_tracker),
        LOGO(R.string.live_update_icon_logo, R.drawable.ic_maa_logo),
        DOT(R.string.live_update_icon_dot, R.drawable.ic_tracker_dot),
        CUSTOM(R.string.live_update_icon_custom, null),
    }

    // 实况展示方式；null 为自动，取可用的最高一档
    val liveBackendPreference: StateFlow<LiveBackend?> = setting {
        it.liveBackend.takeIf(String::isNotEmpty)
            ?.let { name -> runCatching { LiveBackend.valueOf(name) }.getOrNull() }
    }

    suspend fun setLiveBackendPreference(backend: LiveBackend?) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[liveBackend] = backend?.name.orEmpty() }
        }
    }

    // 旧版超级岛兼容模式，只读
    val liveIslandXmsfBypass: StateFlow<Boolean> =
        setting { it.liveIslandXmsfBypass.toBooleanStrictOrNull() ?: true }

    // 实况通知短文本内容
    val liveUpdateChipContent: StateFlow<LiveUpdateChipContent> = setting {
        runCatching { LiveUpdateChipContent.valueOf(it.liveUpdateChipContent) }
            .getOrDefault(LiveUpdateChipContent.BOTH)
    }

    suspend fun setLiveUpdateChipContent(content: LiveUpdateChipContent) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[liveUpdateChipContent] = content.name }
        }
    }

    // 实况通知进度条配色
    val liveUpdateColorScheme: StateFlow<LiveUpdateColorScheme> = setting {
        runCatching { LiveUpdateColorScheme.valueOf(it.liveUpdateColorScheme) }
            .getOrDefault(LiveUpdateColorScheme.DEFAULT)
    }

    suspend fun setLiveUpdateColorScheme(scheme: LiveUpdateColorScheme) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[liveUpdateColorScheme] = scheme.name }
        }
    }

    // 自定义主色 HEX，仅 CUSTOM 配色生效
    val liveUpdateCustomColor: StateFlow<String> = setting { it.liveUpdateCustomColor }

    suspend fun setLiveUpdateCustomColor(color: String) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[liveUpdateCustomColor] = color }
        }
    }

    // 实况通知图标
    val liveUpdateTrackerIcon: StateFlow<LiveUpdateTrackerIcon> = setting {
        runCatching { LiveUpdateTrackerIcon.valueOf(it.liveUpdateTrackerIcon) }
            .getOrDefault(LiveUpdateTrackerIcon.DEFAULT)
    }

    suspend fun setLiveUpdateTrackerIcon(icon: LiveUpdateTrackerIcon) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[liveUpdateTrackerIcon] = icon.name }
        }
    }

    // 自定义图标文件路径，仅 CUSTOM 图标生效
    val liveUpdateCustomTrackerPath: StateFlow<String> = setting { it.liveUpdateCustomTrackerPath }

    suspend fun setLiveUpdateCustomTrackerPath(path: String) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[liveUpdateCustomTrackerPath] = path }
        }
    }

    // 后台虚拟屏分辨率
    val backgroundResolution: StateFlow<DefaultDisplayConfig.ResolutionPreference> = setting {
        runCatching { DefaultDisplayConfig.ResolutionPreference.valueOf(it.backgroundResolution) }
            .getOrDefault(DefaultDisplayConfig.ResolutionPreference.P720)
    }

    suspend fun setBackgroundResolution(pref: DefaultDisplayConfig.ResolutionPreference) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[backgroundResolution] = pref.name }
        }
    }

    val virtualDisplayBackend: StateFlow<VirtualDisplayBackend> = setting {
        runCatching { VirtualDisplayBackend.valueOf(it.virtualDisplayBackend) }
            .getOrDefault(VirtualDisplayBackend.AUTO)
    }

    suspend fun setVirtualDisplayBackend(backend: VirtualDisplayBackend) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[virtualDisplayBackend] = backend.name }
        }
    }

    // 应用语言
    enum class AppLanguage(val tag: String) {
        // 仅用于兼容旧数据；启动时会被收敛成显式语言。
        SYSTEM(""),
        ZH("zh"),
        EN("en"),
        KO("ko"),
    }

    /** 资源与干员名用的语言码，system 收敛成显式语言 */
    val displayLanguage: String
        get() = displayLanguageOf(language.value)

    val displayLanguageFlow: Flow<String>
        get() = language.map(::displayLanguageOf).distinctUntilChanged()

    private fun displayLanguageOf(language: AppLanguage): String =
        ResourceDataManager.displayLanguageCode(LocaleBootstrap.resolveSelectedLanguage(language))

    val language: StateFlow<AppLanguage> = setting {
        runCatching { AppLanguage.valueOf(it.language) }
            .getOrDefault(AppLanguage.SYSTEM)
    }

    suspend fun setLanguage(lang: AppLanguage) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[language] = lang.name }
        }
        achievementRepository.report {
            event = AchievementEvents.LANGUAGE_CHANGED
        }
    }

    // 待展示的更新公告
    val pendingChangelogVersion: StateFlow<String> = setting { it.pendingChangelogVersion }

    val pendingChangelogContent: StateFlow<String> = setting { it.pendingChangelogContent }

    suspend fun savePendingChangelog(version: String, content: String) {
        with(AppSettingsSchema) {
            context.dataStore.edit {
                it[pendingChangelogVersion] = version.removePrefix("v")
                it[pendingChangelogContent] = content
            }
        }
    }

    val currentChangelogVersion: StateFlow<String> = setting { it.currentChangelogVersion }

    val currentChangelogContent: StateFlow<String> = setting { it.currentChangelogContent }

    /** 首启公告已弹；pending 留着给设置页看 */
    suspend fun promotePendingChangelog() {
        with(AppSettingsSchema) {
            context.dataStore.edit {
                val version = it[pendingChangelogVersion].orEmpty()
                val content = it[pendingChangelogContent].orEmpty()
                if (version.isNotEmpty() && content.isNotEmpty()) {
                    it[currentChangelogVersion] = version.removePrefix("v")
                    it[currentChangelogContent] = content
                }
            }
        }
    }

    // 虚拟屏启动游戏时强制全屏模式
    val forceFullscreenOnVirtualDisplay: StateFlow<Boolean> =
        setting { it.forceFullscreenOnVirtualDisplay.toBooleanStrictOrNull() ?: false }

    suspend fun setForceFullscreenOnVirtualDisplay(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[forceFullscreenOnVirtualDisplay] = enabled.toString() }
        }
    }

    // Android 任务配置覆盖开关
    val tasksOverrideEnabled: StateFlow<Boolean> = setting { it.tasksOverrideEnabled.toBooleanStrictOrNull() ?: false }

    suspend fun setTasksOverrideEnabled(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[tasksOverrideEnabled] = enabled.toString() }
        }
    }

    val announcementReadHash: StateFlow<String> = setting { it.announcementReadHash }

    suspend fun setAnnouncementReadHash(hash: String) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[announcementReadHash] = hash }
        }
    }

    private fun parseNeedsOnboarding(raw: String): Boolean =
        (raw.toIntOrNull() ?: 0) < ONBOARDING_VERSION

    val needsOnboarding: StateFlow<Boolean> = setting { parseNeedsOnboarding(it.onboardingSeenVersion) }

    /** 从没看完过引导，只有这时强制 */
    val onboardingNeverSeen: StateFlow<Boolean> =
        setting { (it.onboardingSeenVersion.toIntOrNull() ?: 0) == 0 }

    @Volatile
    private var onboardingAutoStartCount: Int? = null

    /** 记一次首启引导自动弹出，返回累计次数；同进程只记一次，Activity 重建不算 */
    suspend fun countOnboardingAutoStart(): Int {
        onboardingAutoStartCount?.let { return it }
        var count = 0
        with(AppSettingsSchema) {
            context.dataStore.edit {
                count = (it[onboardingAutoStarts]?.toIntOrNull() ?: 0) + 1
                it[onboardingAutoStarts] = count.toString()
            }
        }
        onboardingAutoStartCount = count
        return count
    }

    suspend fun markOnboardingSeen() {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[onboardingSeenVersion] = ONBOARDING_VERSION.toString() }
        }
    }

    enum class ThemeColorSource { BUILTIN, SYSTEM, CUSTOM }

    data class ThemeColor(
        val source: ThemeColorSource,
        val seed: Int = DEFAULT_SEED_COLOR,
    ) {
        companion object {
            const val DEFAULT_SEED_COLOR = 0xFF2B6BCA.toInt()
            val BUILTIN = ThemeColor(ThemeColorSource.BUILTIN)
            val SYSTEM = ThemeColor(ThemeColorSource.SYSTEM)

            fun parse(settings: AppSettings): ThemeColor {
                val source = runCatching { ThemeColorSource.valueOf(settings.themeColorSource) }
                    .getOrElse {
                        if (settings.useSystemMonetColor.toBooleanStrictOrNull() == true) {
                            ThemeColorSource.SYSTEM
                        } else {
                            ThemeColorSource.BUILTIN
                        }
                    }
                val seed = parseSeedColor(settings.themeSeedColor) ?: DEFAULT_SEED_COLOR
                return ThemeColor(source, seed)
            }

            fun parseSeedColor(raw: String): Int? {
                val hex = raw.trim().removePrefix("#")
                if (hex.length != 6) return null
                val rgb = hex.toIntOrNull(16) ?: return null
                return rgb or 0xFF000000.toInt()
            }

            fun formatSeedColor(seed: Int): String = "#%06X".format(seed and 0xFFFFFF)
        }
    }

    val themeColor: StateFlow<ThemeColor> = setting { ThemeColor.parse(it) }

    suspend fun setThemeColor(color: ThemeColor) {
        with(AppSettingsSchema) {
            context.dataStore.edit {
                it[themeColorSource] = color.source.name
                it[themeSeedColor] = ThemeColor.formatSeedColor(color.seed)
            }
        }
    }

    // 页面缩放（0=自动，或 80~110 手动）
    val fontSizeScale: StateFlow<Int> = setting { parseFontSizeScale(it.fontSizeScale) }

    suspend fun setFontSizeScale(scale: Int) {
        with(AppSettingsSchema) {
            context.dataStore.edit {
                it[fontSizeScale] = if (isFontSizeScaleAuto(scale)) {
                    "auto"
                } else {
                    scale.coerceIn(FONT_SIZE_SCALE_MIN, FONT_SIZE_SCALE_MAX).toString()
                }
            }
        }
    }

    // 是否显示成就解锁时的 Snackbar 提示
    val showAchievementSnackbar: StateFlow<Boolean> =
        setting { it.showAchievementSnackbar.toBooleanStrictOrNull() ?: true }

    suspend fun setShowAchievementSnackbar(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[showAchievementSnackbar] = enabled.toString() }
        }
    }

    // ============ 自定义图片背景（仅四个主 Tab 生效）============

    /** 将 0~100 的原始字符串解析为合法百分比 */
    private fun parsePercent(raw: String, default: Int): Int =
        raw.toIntOrNull()?.coerceIn(0, 100) ?: default

    val customBackgroundEnabled: StateFlow<Boolean> =
        setting { it.customBackgroundEnabled.toBooleanStrictOrNull() ?: false }

    suspend fun setCustomBackgroundEnabled(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[customBackgroundEnabled] = enabled.toString() }
        }
    }

    val customBackgroundToken: StateFlow<String> = setting { it.customBackgroundToken }

    /** 保存/清除背景时开关与令牌总是成对变更，合并为一次写入避免中间态。 */
    suspend fun setCustomBackgroundState(enabled: Boolean, token: String) {
        with(AppSettingsSchema) {
            context.dataStore.edit {
                it[customBackgroundEnabled] = enabled.toString()
                it[customBackgroundToken] = token
            }
        }
    }

    val customBackgroundImageAlpha: StateFlow<Int> = setting { parsePercent(it.customBackgroundImageAlpha, 80) }

    suspend fun setCustomBackgroundImageAlpha(value: Int) {
        with(AppSettingsSchema) {
            context.dataStore.edit {
                it[customBackgroundImageAlpha] = value.coerceIn(0, 100).toString()
            }
        }
    }

    val customBackgroundScrim: StateFlow<Int> = setting { parsePercent(it.customBackgroundScrim, 25) }

    suspend fun setCustomBackgroundScrim(value: Int) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[customBackgroundScrim] = value.coerceIn(0, 100).toString() }
        }
    }

    val customBackgroundBlur: StateFlow<Int> = setting { parsePercent(it.customBackgroundBlur, 0) }

    suspend fun setCustomBackgroundBlur(value: Int) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[customBackgroundBlur] = value.coerceIn(0, 100).toString() }
        }
    }

    val customBackgroundMonet: StateFlow<Boolean> =
        setting { it.customBackgroundMonet.toBooleanStrictOrNull() ?: false }

    suspend fun setCustomBackgroundMonet(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[customBackgroundMonet] = enabled.toString() }
        }
    }

    // ───────────────── 唤醒 + 解锁 ─────────────────

    val wakeUnlockType: StateFlow<String> = setting {
        val t = it.wakeUnlockType
        if (t in WAKE_UNLOCK_TYPES) t else "swipe"
    }

    suspend fun setWakeUnlockType(type: String) {
        if (type !in WAKE_UNLOCK_TYPES) return
        with(AppSettingsSchema) {
            context.dataStore.edit { it[wakeUnlockType] = type }
        }
    }

    val wakeCredential: StateFlow<String> = setting { it.wakeCredential }

    suspend fun setWakeCredential(credential: String) {
        // 注入走 KEYCODE_0..9，仅保留数字
        val digits = credential.filter { it.isDigit() }.take(MAX_PIN_LENGTH)
        with(AppSettingsSchema) {
            context.dataStore.edit { it[wakeCredential] = digits }
        }
    }

    val scheduleAppBlacklist: StateFlow<Set<String>> = setting { parsePackageList(it.scheduleAppBlacklist) }

    suspend fun setScheduleAppBlacklisted(packageName: String, blacklisted: Boolean) {
        if (packageName.isBlank()) return
        with(AppSettingsSchema) {
            // 读改写放在同一个 edit 里，连点不丢
            context.dataStore.edit { prefs ->
                val current = parsePackageList(prefs[scheduleAppBlacklist].orEmpty())
                val next = if (blacklisted) current + packageName else current - packageName
                prefs[scheduleAppBlacklist] = next.joinToString(",")
            }
        }
    }

    val reportToPenguin: StateFlow<Boolean> = setting { it.reportToPenguin.toBooleanStrictOrNull() ?: true }

    suspend fun setReportToPenguin(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[reportToPenguin] = enabled.toString() }
        }
    }

    val reportToYituliu: StateFlow<Boolean> = setting { it.reportToYituliu.toBooleanStrictOrNull() ?: true }

    suspend fun setReportToYituliu(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[reportToYituliu] = enabled.toString() }
        }
    }

    val penguinId: StateFlow<String> = setting { it.penguinId }

    suspend fun setPenguinId(id: String) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[penguinId] = id.trim() }
        }
    }

    val yituliuOpenApiToken: StateFlow<String> = setting { it.yituliuOpenApiToken }

    suspend fun setYituliuOpenApiToken(token: String) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[yituliuOpenApiToken] = token.trim() }
        }
    }

    val yituliuTokenPerProfile: StateFlow<Boolean> =
        setting { it.yituliuTokenPerProfile.toBooleanStrictOrNull() ?: false }

    suspend fun setYituliuTokenPerProfile(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[yituliuTokenPerProfile] = enabled.toString() }
        }
    }

    val operBoxUseYituliuApi: StateFlow<Boolean> =
        setting { it.operBoxUseYituliuApi.toBooleanStrictOrNull() ?: false }

    suspend fun setOperBoxUseYituliuApi(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[operBoxUseYituliuApi] = enabled.toString() }
        }
    }

    val operBoxAssistEnabled: StateFlow<Boolean> =
        setting { it.operBoxAssistEnabled.toBooleanStrictOrNull() ?: false }

    suspend fun setOperBoxAssistEnabled(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[operBoxAssistEnabled] = enabled.toString() }
        }
    }

    val copilotOperMatchEnabled: StateFlow<Boolean> =
        setting { it.copilotOperMatchEnabled.toBooleanStrictOrNull() ?: true }

    suspend fun setCopilotOperMatchEnabled(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[copilotOperMatchEnabled] = enabled.toString() }
        }
    }

    val copilotOperMatchModes: StateFlow<String> = setting { it.copilotOperMatchModes }

    suspend fun setCopilotOperMatchModes(modes: String) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[copilotOperMatchModes] = modes }
        }
    }

    val telemetryEnabled: StateFlow<Boolean> = setting { it.telemetryEnabled.toBooleanStrictOrNull() ?: true }

    suspend fun setTelemetryEnabled(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[telemetryEnabled] = enabled.toString() }
        }
    }

    val eventShopBlacklistPresets: StateFlow<Set<EventShopPreset>> =
        setting { EventShopBlacklist.parsePresets(it.eventShopBlacklistPresets) }

    /** 在事务内读改写，连续勾选不会互相覆盖 */
    suspend fun setEventShopBlacklistPreset(preset: EventShopPreset, enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit {
                val current = EventShopBlacklist.parsePresets(it[eventShopBlacklistPresets].orEmpty())
                it[eventShopBlacklistPresets] =
                    EventShopBlacklist.formatPresets(if (enabled) current + preset else current - preset)
            }
        }
    }

    val eventShopBlacklistCustom: StateFlow<String> = setting { it.eventShopBlacklistCustom }

    suspend fun setEventShopBlacklistCustom(custom: String) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[eventShopBlacklistCustom] = custom }
        }
    }

    private val _yellowTicketHeadhuntingPermit =
        mutableSetting { it.yellowTicketHeadhuntingPermit.toBooleanStrictOrNull() ?: true }
    val yellowTicketHeadhuntingPermit: StateFlow<Boolean> = _yellowTicketHeadhuntingPermit.asStateFlow()

    /** 落盘后立即同步内存态，同 [updateStrongholdProtocolConfig] */
    suspend fun setYellowTicketHeadhuntingPermit(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[yellowTicketHeadhuntingPermit] = enabled.toString() }
        }
        _yellowTicketHeadhuntingPermit.value = enabled
    }

    private val _yellowTicketModuleDataBlock =
        mutableSetting { it.yellowTicketModuleDataBlock.toBooleanStrictOrNull() ?: false }
    val yellowTicketModuleDataBlock: StateFlow<Boolean> = _yellowTicketModuleDataBlock.asStateFlow()

    /** 落盘后立即同步内存态，同 [updateStrongholdProtocolConfig] */
    suspend fun setYellowTicketModuleDataBlock(enabled: Boolean) {
        with(AppSettingsSchema) {
            context.dataStore.edit { it[yellowTicketModuleDataBlock] = enabled.toString() }
        }
        _yellowTicketModuleDataBlock.value = enabled
    }

    val reclamationConfig: StateFlow<ReclamationConfig> = setting { parseReclamationConfig(it.reclamationConfig) }

    /** 在事务内读改写，连续修改不会互相覆盖 */
    suspend fun updateReclamationConfig(transform: (ReclamationConfig) -> ReclamationConfig) {
        with(AppSettingsSchema) {
            context.dataStore.edit {
                val current = parseReclamationConfig(it[reclamationConfig].orEmpty())
                it[reclamationConfig] = JsonUtils.common.encodeToString(transform(current))
            }
        }
    }

    /** 旧任务链里的生息演算迁入工具箱；已保存过则不覆盖 */
    suspend fun adoptReclamationConfig(config: ReclamationConfig) {
        with(AppSettingsSchema) {
            context.dataStore.edit {
                if (it[reclamationConfig].isNullOrBlank()) {
                    it[reclamationConfig] = JsonUtils.common.encodeToString(config)
                }
            }
        }
    }

    private fun parseReclamationConfig(raw: String): ReclamationConfig {
        val config = raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonUtils.common.decodeFromString<ReclamationConfig>(it) }
                .onFailure { e -> Timber.w(e, "生息演算设置解析失败") }
                .getOrNull()
        } ?: ReclamationConfig()
        return config.copy(mode = config.sanitizedMode())
    }

    private val _strongholdProtocolConfig =
        mutableSetting { parseStrongholdProtocolConfig(it.strongholdProtocolConfig) }
    val strongholdProtocolConfig: StateFlow<StrongholdProtocolConfig> = _strongholdProtocolConfig.asStateFlow()

    /** 在事务内读改写，连续修改不会互相覆盖；落盘后立即同步内存态，避免调用方 join 后仍读到旧快照 */
    suspend fun updateStrongholdProtocolConfig(transform: (StrongholdProtocolConfig) -> StrongholdProtocolConfig) {
        with(AppSettingsSchema) {
            var updated: StrongholdProtocolConfig? = null
            context.dataStore.edit {
                val current = parseStrongholdProtocolConfig(it[strongholdProtocolConfig].orEmpty())
                val next = transform(current)
                it[strongholdProtocolConfig] = JsonUtils.common.encodeToString(next)
                updated = next
            }
            updated?.let { _strongholdProtocolConfig.value = it }
        }
    }

    private fun parseStrongholdProtocolConfig(raw: String): StrongholdProtocolConfig =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonUtils.common.decodeFromString<StrongholdProtocolConfig>(it) }
                .onFailure { e -> Timber.w(e, "卫戍协议设置解析失败") }
                .getOrNull()
        } ?: StrongholdProtocolConfig()

    // 放在类体末尾，启动收集器时 setting() 已全部注册
    init {
        // 单次收集统一更新，避免就绪标记早于各字段的 stateIn
        scope.launch {
            settings.collect { snapshot ->
                if (initialSettings == null) initialSettings = snapshot
                settingUpdates.forEach { it(snapshot) }
                loaded.complete(Unit)
            }
        }.invokeOnCompletion { cause ->
            if (cause != null) loaded.completeExceptionally(cause)
        }
    }

}
