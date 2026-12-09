package com.aliothmoon.maameow.remote.internal

import android.os.Build
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.aliothmoon.maameow.domain.models.LabFeatures
import com.aliothmoon.maameow.constant.AndroidVersions
import com.aliothmoon.maameow.constant.DefaultDisplayConfig
import com.aliothmoon.maameow.remote.recovery.RecoveryJournalStore
import com.aliothmoon.maameow.third.Ln
import com.aliothmoon.maameow.third.wrappers.DisplayControl
import com.aliothmoon.maameow.third.wrappers.ServiceManager
import com.aliothmoon.maameow.third.wrappers.SurfaceControl
import com.aliothmoon.maameow.utils.device.Manufacturer
import com.aliothmoon.maameow.utils.device.RomDetector
import java.util.concurrent.atomic.AtomicBoolean

object PowerController {
    private const val TAG = "PowerController"
    private const val USER_ACTIVITY_INTERVAL_MS = 4_000L
    private const val AWAKE_CHECK_INTERVAL_TICKS = 3
    // HyperOS 持主屏常亮约 180 秒后自动降级进 POLICY_DIM 并屏蔽触控，每 32 秒刷新主屏活动时间
    private const val PRIMARY_ANTI_DIM_INTERVAL_TICKS = 8

    // 崩溃由 RecoveryJournalStore 恢复，跨重启或休眠交由系统
    private val poweredOff = AtomicBoolean(false)

    private val keepAliveLock = Any()
    private var keepAliveDisplayId = DefaultDisplayConfig.DISPLAY_NONE
    private var keepAliveThread: Thread? = null

    @Volatile
    private var primaryScreenKeepOn = false

    internal interface DisplayPowerOps {
        fun displayGroupId(displayId: Int): Int
        fun isDisplayInteractiveOrNull(displayId: Int): Boolean?
        fun wakeDisplay(displayId: Int): Boolean
        fun userActivity(displayId: Int)
    }

    private object SystemDisplayPowerOps : DisplayPowerOps {
        override fun displayGroupId(displayId: Int): Int =
            ServiceManager.getDisplayManager().getDisplayGroupId(displayId)

        override fun isDisplayInteractiveOrNull(displayId: Int): Boolean? =
            ServiceManager.getPowerManager().isScreenOnOrNull(displayId)

        override fun wakeDisplay(displayId: Int): Boolean =
            ServiceManager.getPowerManager().wakeUp(displayId)

        override fun userActivity(displayId: Int) {
            ServiceManager.getPowerManager().userActivity(displayId)
        }
    }

    @VisibleForTesting
    internal var ops: DisplayPowerOps = SystemDisplayPowerOps

    @VisibleForTesting
    internal var sleepMs: (Long) -> Unit = SystemClock::sleep

    @VisibleForTesting
    internal var sdkInt: () -> Int = { Build.VERSION.SDK_INT }

    // 判不出按醒着处理，宁可点亮
    @VisibleForTesting
    internal var systemAwake: () -> Boolean = {
        runCatching { ServiceManager.getPowerManager().isScreenOnOrNull(0) }.getOrNull() ?: true
    }

    fun hasOwnPowerGroup(displayId: Int): Boolean = ops.displayGroupId(displayId) > 0

    // 同主屏电源组时预览不续命，避免主屏无法自然息屏
    internal fun targetKeepAliveDisplay(
        displayId: Int?,
        taskKeepAlive: Boolean,
        previewKeepAlive: Boolean,
    ): Int? = displayId?.takeIf { taskKeepAlive || (previewKeepAlive && hasOwnPowerGroup(it)) }

    fun setDisplayPower(on: Boolean): Boolean {
        if (!on) {
            poweredOff.set(true)
            // 多屏部分失败仍保留标记，落盘失败仅告警不阻断
            if (!RecoveryJournalStore.setPanelOff(true)) {
                Ln.w("$TAG: failed to persist panelOff=true to recovery journal")
            }
            return setDisplayPowerInternal(false)
        }
        val ok = setDisplayPowerInternal(true)
        poweredOff.set(false)
        if (ok && !RecoveryJournalStore.setPanelOff(false)) {
            Ln.w("$TAG: failed to clear panelOff in recovery journal")
        }
        return ok
    }

    private fun setDisplayPowerInternal(on: Boolean): Boolean {
        var applyToMultiPhysicalDisplays =
            Build.VERSION.SDK_INT >= AndroidVersions.API_29_ANDROID_10

        if (applyToMultiPhysicalDisplays
            && Build.VERSION.SDK_INT >= AndroidVersions.API_34_ANDROID_14 && Manufacturer.isHonorBrand()
            && SurfaceControl.hasGetBuildInDisplayMethod()
        ) {
            applyToMultiPhysicalDisplays = false
        }

        val mode: Int =
            if (on) SurfaceControl.POWER_MODE_NORMAL else SurfaceControl.POWER_MODE_OFF
        if (applyToMultiPhysicalDisplays) {
            val useDisplayControl =
                Build.VERSION.SDK_INT >= AndroidVersions.API_34_ANDROID_14 && !SurfaceControl.hasGetPhysicalDisplayIdsMethod()

            val physicalDisplayIds =
                if (useDisplayControl) DisplayControl.getPhysicalDisplayIds() else SurfaceControl.getPhysicalDisplayIds()
            if (physicalDisplayIds == null) {
                Ln.e("Could not get physical display ids")
                return false
            }

            var allOk = true
            for (physicalDisplayId in physicalDisplayIds) {
                val binder = if (useDisplayControl) DisplayControl.getPhysicalDisplayToken(
                    physicalDisplayId
                ) else SurfaceControl.getPhysicalDisplayToken(physicalDisplayId)
                allOk = allOk and SurfaceControl.setDisplayPowerMode(binder, mode)
            }
            return allOk
        }

        val d = SurfaceControl.getBuiltInDisplay()
        if (d == null) {
            Ln.e("Could not get built-in display")
            return false
        }
        return SurfaceControl.setDisplayPowerMode(d, mode)
    }

    fun startUserActivityKeepAlive(displayId: Int) {
        synchronized(keepAliveLock) {
            val prev = keepAliveDisplayId
            keepAliveDisplayId = displayId
            if (keepAliveThread != null) {
                if (prev != displayId && prev != DefaultDisplayConfig.DISPLAY_NONE) {
                    Ln.i("$TAG: userActivity keep-alive switched displayId=$prev -> $displayId")
                }
                return
            }
            Ln.i("$TAG: userActivity keep-alive started, displayId=$displayId")
            keepAliveThread = Thread(::runKeepAlive).apply {
                name = "power-user-activity-keepalive"
                isDaemon = true
                start()
            }
        }
    }

    fun stopUserActivityKeepAlive() {
        synchronized(keepAliveLock) { keepAliveDisplayId = DefaultDisplayConfig.DISPLAY_NONE }
    }

    fun setPrimaryScreenKeepOn(enabled: Boolean) {
        val changed = synchronized(keepAliveLock) {
            if (primaryScreenKeepOn == enabled) {
                false
            } else {
                primaryScreenKeepOn = enabled
                true
            }
        }
        if (changed) {
            Ln.i("$TAG: primary screen keep-on -> $enabled")
        }
    }

    // 退出与清零 keepAliveThread 同锁，防停后立刻重启撞上线程收尾
    private fun nextKeepAliveDisplay(): Int = synchronized(keepAliveLock) {
        keepAliveDisplayId.also { if (it == DefaultDisplayConfig.DISPLAY_NONE) keepAliveThread = null }
    }

    private fun runKeepAlive() {
        var lastDisplayId = DefaultDisplayConfig.DISPLAY_NONE
        var tick = 0
        var asleepReported = false
        var primaryAntiDimActive = false
        var primaryAntiDimTick = 0
        while (true) {
            val id = nextKeepAliveDisplay()
            if (id == DefaultDisplayConfig.DISPLAY_NONE) break
            if (id != lastDisplayId) {
                lastDisplayId = id
                tick = 0
                asleepReported = false
                primaryAntiDimActive = false
                primaryAntiDimTick = 0
            }
            runCatching { ops.userActivity(id) }
                .onFailure { Ln.e("$TAG: userActivity failed", it) }
            if (tick > 0 && tick % AWAKE_CHECK_INTERVAL_TICKS == 0) {
                asleepReported = !ensureKeepAliveDisplayAwake(id, asleepReported)
            }
            if (shouldPreventPrimaryDim(id)) {
                if (!primaryAntiDimActive) {
                    primaryAntiDimActive = true
                    primaryAntiDimTick = 0
                    Ln.i("$TAG: primary anti-dim active for displayId=$id")
                }
                if (primaryAntiDimTick % PRIMARY_ANTI_DIM_INTERVAL_TICKS == 0) {
                    pokePrimaryIfAwake()
                }
                primaryAntiDimTick++
            } else if (primaryAntiDimActive) {
                primaryAntiDimActive = false
                primaryAntiDimTick = 0
                Ln.i("$TAG: primary anti-dim paused for displayId=$id")
            }
            tick++
            sleepMs(USER_ACTIVITY_INTERVAL_MS)
        }
        Ln.i("$TAG: userActivity keep-alive stopped")
    }

    /** 独立电源组续命不经过 group 0，小米机型持主屏常亮时需定期刷新主屏防掉入 POLICY_DIM */
    private fun shouldPreventPrimaryDim(displayId: Int): Boolean {
        if (!primaryScreenKeepOn || !RomDetector.current.isXiaomi) return false
        if (!RemoteLabFlags.isEnabled(LabFeatures.HYPEROS_DIM_KEEP_ALIVE)) return false
        if (displayId == PrimaryDisplayManager.DISPLAY_ID) return false
        return runCatching { hasOwnPowerGroup(displayId) }.getOrDefault(false)
    }

    private fun pokePrimaryIfAwake() {
        val primaryAwake = runCatching {
            ops.isDisplayInteractiveOrNull(PrimaryDisplayManager.DISPLAY_ID)
        }.getOrNull()
        if (primaryAwake != true) return
        runCatching { ops.userActivity(PrimaryDisplayManager.DISPLAY_ID) }
            .onFailure { Ln.e("$TAG: primary userActivity failed", it) }
    }

    /** 仅巡检独立电源组；单次熄屏周期内失败后不重复唤醒 */
    private fun ensureKeepAliveDisplayAwake(displayId: Int, alreadyReportedAsleep: Boolean): Boolean {
        val sdk = sdkInt()
        if (sdk < AndroidVersions.API_34_ANDROID_14) return true
        val ownGroup = runCatching { hasOwnPowerGroup(displayId) }.getOrDefault(false)
        if (!ownGroup) return true
        val interactive = runCatching { ops.isDisplayInteractiveOrNull(displayId) }.getOrNull()
        if (interactive != false) return true
        if (alreadyReportedAsleep) return false
        if (sdk >= AndroidVersions.API_36_ANDROID_16) {
            val woke = runCatching { tryWakeDisplay(displayId) }.getOrDefault(false)
            if (woke) {
                Ln.w("$TAG: display $displayId fell asleep during keep-alive, woke ok")
                return true
            }
            Ln.w("$TAG: display $displayId fell asleep during keep-alive, wake failed")
            return false
        }
        Ln.w("$TAG: display $displayId asleep during keep-alive (sdk=$sdk cannot per-display wake)")
        return false
    }

    private fun tryWakeDisplay(displayId: Int): Boolean =
        ops.wakeDisplay(displayId) && ops.isDisplayInteractiveOrNull(displayId) == true

    // 仅管独立电源组（同主屏组唤醒会点亮主屏）；14+ 可按屏查交互态，16+ 可按屏唤醒
    fun ensureDisplayAwake(displayId: Int): Boolean =
        ensureDisplayAwake(displayId, sdkInt())

    @VisibleForTesting
    internal fun ensureDisplayAwake(displayId: Int, sdkInt: Int): Boolean {
        if (sdkInt < AndroidVersions.API_34_ANDROID_14 || !hasOwnPowerGroup(displayId)) return true
        if (ops.isDisplayInteractiveOrNull(displayId) != false) return true
        val woke = sdkInt >= AndroidVersions.API_36_ANDROID_16 && tryWakeDisplay(displayId)
        Ln.i("$TAG: display $displayId asleep, wake ${if (woke) "ok" else "failed"}")
        return woke
    }

    fun restorePanelIfAwake(): Boolean {
        if (!systemAwake()) {
            Ln.i("$TAG: System asleep, leave display power to the system")
            poweredOff.set(false)
            if (!RecoveryJournalStore.setPanelOff(false)) {
                Ln.w("$TAG: failed to clear panelOff in recovery journal")
            }
            return true
        }
        Ln.i("$TAG: Emergency recovering screen power...")
        return setDisplayPower(true)
    }

    fun destroy() {
        stopUserActivityKeepAlive()
        setPrimaryScreenKeepOn(false)
        if (poweredOff.get() || RecoveryJournalStore.snapshot()?.panelOff == true) {
            runCatching {
                restorePanelIfAwake()
            }.onFailure {
                Ln.e("$TAG: Failed to recover screen power: ${it.message}")
            }
        }
    }
}
