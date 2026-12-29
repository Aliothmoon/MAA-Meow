package com.aliothmoon.maameow.presentation.viewmodel

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aliothmoon.maameow.data.notification.NotificationSettings
import com.aliothmoon.maameow.data.notification.NotificationSettingsManager
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.domain.notification.LiveBackend
import com.aliothmoon.maameow.domain.notification.LiveCapability
import com.aliothmoon.maameow.domain.notification.LiveSessionCoordinator
import com.aliothmoon.maameow.domain.notification.LiveUpdatePublisher
import com.aliothmoon.maameow.domain.service.AchievementReporter
import com.aliothmoon.maameow.domain.service.ExternalNotificationService
import com.aliothmoon.maameow.manager.PermissionManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class NotificationSettingsViewModel(
    private val settingsManager: NotificationSettingsManager,
    private val notificationService: ExternalNotificationService,
    private val achievementReporter: AchievementReporter,
    private val livePublisher: LiveUpdatePublisher,
    private val liveCoordinator: LiveSessionCoordinator,
    private val permissionManager: PermissionManager,
    private val appSettingsManager: AppSettingsManager,
) : ViewModel() {

    companion object {
        val ALL_PROVIDER_IDS = setOf(
            "ServerChan",
            "WxPusher",
            "Telegram",
            "Discord",
            "DingTalk",
            "KOOK",
            "Discord Webhook",
            "SMTP",
            "Bark",
            "Qmsg",
            "QmsgV3",
            "Gotify",
            "CustomWebhook",
        )
    }

    val settings: StateFlow<NotificationSettings> = settingsManager.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), NotificationSettings())

    val enabledProviders: StateFlow<Set<String>> = settingsManager.enabledProviderIds
        .map { it.toSet() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    val sendOnComplete: StateFlow<Boolean> = settingsManager.sendOnComplete
    val sendOnError: StateFlow<Boolean> = settingsManager.sendOnError
    val sendOnServiceDied: StateFlow<Boolean> = settingsManager.sendOnServiceDied
    val includeLogDetails: StateFlow<Boolean> = settingsManager.includeLogDetails
    val attachScreenshot: StateFlow<Boolean> = settingsManager.attachScreenshot

    val imageChannelEnabled: StateFlow<Boolean> = notificationService.imageChannelEnabled

    private val _liveCapability = MutableStateFlow(livePublisher.capability)
    val liveCapability: StateFlow<LiveCapability> = _liveCapability.asStateFlow()

    val liveBackendPreference: StateFlow<LiveBackend?> = appSettingsManager.liveBackendPreference

    init {
        // 展示方式得跟着落盘值走，不能等下次 onResume
        viewModelScope.launch {
            appSettingsManager.liveBackendPreference.drop(1).collect {
                _liveCapability.value = livePublisher.capability
            }
        }
    }

    fun refreshLiveCapability() {
        permissionManager.refresh()
        _liveCapability.value = livePublisher.refreshCapability()
    }

    fun setLiveBackendPreference(backend: LiveBackend) {
        viewModelScope.launch { appSettingsManager.setLiveBackendPreference(backend) }
    }

    fun requestPostNotifications(context: Context) {
        viewModelScope.launch {
            permissionManager.requestNotification(context)
            refreshLiveCapability()
        }
    }

    fun openAppNotificationSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openPromotedSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= 36) {
            val promoted = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val launched = runCatching { context.startActivity(promoted) }.isSuccess
            if (launched) return
        }
        openAppNotificationSettings(context)
    }

    fun sendLiveTest(title: String, content: String) {
        liveCoordinator.publishTest(title, content)
    }

    // 令牌输入和渠道开关可能连续提交。串行读取最新值再写回，避免用 UI 的旧快照覆盖前一次修改。
    private val settingsWriteMutex = Mutex()

    private suspend fun editSettings(transform: NotificationSettings.() -> NotificationSettings) =
        settingsWriteMutex.withLock {
            val updated = settingsManager.settings.first().transform()
            settingsManager.updateSettings(updated)
            updated
        }

    fun updateSettings(transform: NotificationSettings.() -> NotificationSettings) {
        viewModelScope.launch { editSettings(transform) }
    }

    fun toggleProvider(id: String, enabled: Boolean) {
        viewModelScope.launch {
            val updated = editSettings {
                val providers = enabledProviders.split(",").filter { it.isNotBlank() }.toMutableSet()
                if (enabled) providers.add(id) else providers.remove(id)
                copy(enabledProviders = providers.joinToString(","))
            }
            val providers = updated.enabledProviders.split(",").filter { it.isNotBlank() }.toSet()
            achievementReporter.reportNotificationProviders(providers, ALL_PROVIDER_IDS)
        }
    }

    fun sendTest(title: String, content: String) {
        notificationService.sendTest(title, content)
    }
}
