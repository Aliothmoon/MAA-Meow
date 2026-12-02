package com.aliothmoon.maameow.manager

import com.aliothmoon.maameow.domain.models.RemoteBackend
import com.aliothmoon.maameow.utils.device.ColorOsPermissionMonitor
import com.aliothmoon.maameow.utils.device.Rom
import com.aliothmoon.maameow.utils.device.RomDetector
import com.aliothmoon.maameow.utils.device.SystemProps
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** App 侧共享的 ColorOS 权限监控探针：仅 Shizuku 后端在属性不可读时走 Shizuku 能力兜底 */
internal object ColorOsPermissionMonitorProbe {

    suspend fun detect(
        rom: Rom = RomDetector.current,
        prop: (String) -> String = SystemProps::get,
        backend: RemoteBackend = RemoteAccessCoordinator.configuredBackend(),
        shizukuGrantDenied: () -> Boolean = ShizukuManager::isGrantRuntimePermissionsDenied,
    ): ColorOsPermissionMonitor.DetectionResult = withContext(Dispatchers.IO) {
        ColorOsPermissionMonitor.detect(
            rom = rom,
            prop = prop,
            shizukuGrantDenied = { backend == RemoteBackend.SHIZUKU && shizukuGrantDenied() },
        )
    }

    suspend fun isRestricted(): Boolean = detect().isRestricted

    suspend fun shouldRemindUser(): Boolean =
        ColorOsPermissionMonitor.isToggleHidden() && detect().shouldRemind
}
