package com.aliothmoon.maameow.telemetry

import android.content.Context
import android.os.PowerManager
import com.aliothmoon.maameow.constant.Packages
import com.aliothmoon.maameow.constant.VirtualDisplayUpgradeOutcome
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.LabSettingsManager
import com.aliothmoon.maameow.domain.models.LabFeature
import com.aliothmoon.maameow.data.resource.MaaFileSystem
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.service.GameExitCause
import com.aliothmoon.maameow.domain.service.RunTriggerSource
import com.aliothmoon.maameow.domain.service.ScreenPowerController
import com.aliothmoon.maameow.manager.RemoteAccessCoordinator
import com.aliothmoon.maameow.manager.ShizukuManager
import rikka.shizuku.Shizuku

/**
 * 会随用户设置或设备状态变的运行环境，每轮开跑时重读
 *
 * 读资源版本与查 Shizuku 要碰盘和 binder，别在主线程调
 */
internal object TelemetryRunTags {

    private const val UNKNOWN = "unknown"

    fun collect(
        context: Context,
        settings: AppSettingsManager,
        labSettings: LabSettingsManager,
        taskChainState: TaskChainState,
        fileSystem: MaaFileSystem,
        screenPowerOff: ScreenPowerController.Origin?,
    ): Map<String, String> = buildMap {
        val clientType = taskChainState.clientType
        put("client_type", clientType)
        put("run_mode", settings.runMode.value.name.lowercase())
        put("backend", RemoteAccessCoordinator.configuredBackend().name.lowercase())
        fileSystem.version()?.let { put("resource.version", it) }
        put("background_resolution", settings.backgroundResolution.value.name.lowercase())
        put("game.version", gameVersion(context, clientType))
        put("shizuku.identity", shizukuIdentity())
        put("battery_optimization", batteryOptimization(context))
        // 会改变运行行为的设置；开了任务覆盖的识别失败多半是用户自己改的 tasks.json 所致
        put("tasks_override", settings.tasksOverrideEnabled.value.toString())
        put("force_fullscreen", settings.forceFullscreenOnVirtualDisplay.value.toString())
        put("deploy_with_pause", settings.deployWithPause.value.toString())
        put("hardware_screen_off", settings.useHardwareScreenOff.value.toString())
        // 定时策略的硬件熄屏不看全局开关，另记开跑时屏是否被关着
        put("screen_power_off", screenPowerOff?.name?.lowercase() ?: "none")
        putAll(labTags(labSettings.states()))
    }

    internal fun labTags(states: Map<LabFeature, Boolean>): Map<String, String> = buildMap {
        for ((feature, enabled) in states) {
            if (!feature.telemetryEnabled) continue
            put(feature.telemetryTagKey, enabled.toString())
        }
    }

    internal fun triggerTags(source: RunTriggerSource?, delayMs: Long?): Map<String, String> =
        if (source == null) emptyMap() else mapOf(
            "trigger.source" to source.value,
            "trigger.delay" to triggerDelayBucket(delayMs ?: -1L),
        )

    /** 定时触发点到开跑的偏移，分桶压低基数 */
    internal fun triggerDelayBucket(delayMs: Long): String = when {
        delayMs < 0L -> UNKNOWN
        delayMs < 10_000L -> "under_10s"
        delayMs < 60_000L -> "10s_1m"
        delayMs < 5 * 60_000L -> "1m_5m"
        delayMs < 30 * 60_000L -> "5m_30m"
        else -> "30m_plus"
    }

    private fun gameVersion(context: Context, clientType: String): String {
        val packageName = Packages[clientType] ?: return UNKNOWN
        return runCatching { context.packageManager.getPackageInfo(packageName, 0).versionName }
            .getOrElse { return "not_installed" } ?: UNKNOWN
    }

    private fun shizukuIdentity(): String = runCatching {
        val available = ShizukuManager.isShizukuAvailable()
        shizukuIdentity(
            available = available,
            granted = available && ShizukuManager.isGranted(),
            uid = if (available) runCatching { Shizuku.getUid() }.getOrNull() else null,
        )
    }.getOrDefault(UNKNOWN)

    /** 同是 Shizuku，以 root 起的和以 adb 起的能做的事不一样，连接与虚拟显示器的问题常要靠它分 */
    internal fun shizukuIdentity(available: Boolean, granted: Boolean, uid: Int?): String = when {
        !available -> "unavailable"
        !granted -> "not_granted"
        uid == null -> UNKNOWN
        uid == 0 -> "root"
        else -> "adb"
    }

    private fun batteryOptimization(context: Context): String = runCatching {
        val powerManager = context.getSystemService(PowerManager::class.java)
        if (powerManager.isIgnoringBatteryOptimizations(context.packageName)) "exempt" else "restricted"
    }.getOrDefault(UNKNOWN)

    fun vdGroup(displayGroupId: Int): String = when {
        displayGroupId > 0 -> "own"
        displayGroupId == 0 -> "main"
        else -> UNKNOWN
    }

    fun vdUpgrade(upgradeOutcome: Int): String = when (upgradeOutcome) {
        VirtualDisplayUpgradeOutcome.UPGRADED -> "upgraded"
        VirtualDisplayUpgradeOutcome.FALLBACK -> "fallback"
        VirtualDisplayUpgradeOutcome.UNSUPPORTED -> "unsupported"
        else -> "none"
    }

    fun gameExitKind(kind: GameExitCause.Kind?): String =
        kind?.name?.lowercase() ?: UNKNOWN
}
