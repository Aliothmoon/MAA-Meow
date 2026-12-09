package com.aliothmoon.maameow.remote.internal

import android.provider.Settings
import com.aliothmoon.maameow.domain.models.LabFeatures
import com.aliothmoon.maameow.remote.recovery.RecoveryJournalStore
import com.aliothmoon.maameow.third.Command
import com.aliothmoon.maameow.third.FakeContext
import com.aliothmoon.maameow.third.Ln
import com.aliothmoon.maameow.utils.device.Rom
import com.aliothmoon.maameow.utils.device.RomDetector
import java.util.concurrent.atomic.AtomicBoolean

internal sealed interface TouchDisableRead {
    data class Value(val raw: String) : TouchDisableRead
    data object Absent : TouchDisableRead
    data object Unavailable : TouchDisableRead
}

internal enum class TouchDisableBackend(val label: String) {
    BINDER("binder"),
    CMD("cmd"),
}

internal interface TouchDisableModePort {
    fun read(backend: TouchDisableBackend): TouchDisableRead
    fun write(backend: TouchDisableBackend, value: String): Boolean
}

internal object SystemTouchDisableModePort : TouchDisableModePort {
    override fun read(backend: TouchDisableBackend): TouchDisableRead = when (backend) {
        TouchDisableBackend.BINDER -> runCatching {
            val raw = Settings.System.getString(
                FakeContext.get().contentResolver,
                TouchDisableModeGuard.KEY_TOUCH_DISABLE_MODE,
            )
            if (raw.isNullOrBlank()) TouchDisableRead.Absent else TouchDisableRead.Value(raw.trim())
        }.getOrElse { TouchDisableRead.Unavailable }

        TouchDisableBackend.CMD -> runCatching {
            val line = Command.execReadLine(
                "settings",
                "get",
                "system",
                TouchDisableModeGuard.KEY_TOUCH_DISABLE_MODE,
            )?.trim()
            if (line.isNullOrEmpty() || line.equals("null", ignoreCase = true)) {
                TouchDisableRead.Absent
            } else {
                TouchDisableRead.Value(line)
            }
        }.getOrElse { TouchDisableRead.Unavailable }
    }

    override fun write(backend: TouchDisableBackend, value: String): Boolean = when (backend) {
        TouchDisableBackend.BINDER -> runCatching {
            Settings.System.putString(
                FakeContext.get().contentResolver,
                TouchDisableModeGuard.KEY_TOUCH_DISABLE_MODE,
                value,
            )
        }.getOrDefault(false)

        TouchDisableBackend.CMD -> runCatching {
            Command.exec(
                "settings",
                "put",
                "system",
                TouchDisableModeGuard.KEY_TOUCH_DISABLE_MODE,
                value,
            )
            true
        }.getOrDefault(false)
    }
}

/**
 * 荣耀 MagicOS / 华为 EMUI / HarmonyOS 冷唤醒期间临时压制防误触遮罩（Magic:ProximityWnd / Emui:ProximityWnd）。
 *
 * HwPhoneWindowManager.isAcquireProximityLock() 在每次亮屏回调（screenTurnedOn / finishedWakingUpGlobal /
 * onShowingChanged）实时读 Settings.System."touch_disable_mode"（默认 1）；没有类似小米的 wakeUp details 白名单。
 * 写 0 可阻止 acquireLock()，恢复原值时监听只同步 TP 固件开关，不会补弹遮罩。
 *
 * SettingsProvider 的 PUT_system 在拒写时会静默返回 null 而不抛异常，所以每次写完必须读回校验；
 * 两级后端（ContentResolver binder → settings 命令）兜底，并在改写前落盘 RecoveryJournal，
 * 确保进程崩溃或跨重启都能恢复原值。
 */
internal object TouchDisableModeGuard {
    private const val TAG = "TouchDisableModeGuard"
    const val KEY_TOUCH_DISABLE_MODE = "touch_disable_mode"
    private const val DEFAULT_ENABLED_VALUE = "1"
    private const val SUPPRESSED_VALUE = "0"

    internal var port: TouchDisableModePort = SystemTouchDisableModePort

    private var activeCount = 0
    private var pendingRestoreValue: String? = null
    private var preferredBackend: TouchDisableBackend? = null

    class SuppressToken private constructor(internal val active: Boolean) {
        private val released = AtomicBoolean(!active)

        internal fun tryClaimRelease(): Boolean = released.compareAndSet(false, true)

        companion object {
            val NOOP = SuppressToken(active = false)
            internal fun active(): SuppressToken = SuppressToken(active = true)
        }
    }

    @Synchronized
    fun suppress(
        rom: Rom = RomDetector.current,
        onInfo: (String) -> Unit = { Ln.i("$TAG: $it") },
        onWarn: (String) -> Unit = { Ln.w("$TAG: $it") },
    ): SuppressToken {
        if (!rom.isMagicOrEmui || !RemoteLabFlags.isEnabled(LabFeatures.MAGICOS_SKIP_PROXIMITY_WND)) {
            return SuppressToken.NOOP
        }

        if (activeCount > 0) {
            activeCount++
            return SuppressToken.active()
        }

        // 上次 release 恢复失败时系统值可能仍停在 0，复用到本轮 finally 再尝试恢复
        val stalePending = pendingRestoreValue
        if (stalePending != null) {
            val current = readWithFallback(preferredBackend ?: TouchDisableBackend.BINDER)
            if (current is TouchDisableRead.Value && current.raw == SUPPRESSED_VALUE) {
                activeCount = 1
                onInfo("touch_disable_mode still suppressed (pending=$stalePending), reusing guard")
                return SuppressToken.active()
            }
            pendingRestoreValue = null
            preferredBackend = null
            if (!RecoveryJournalStore.setTouchDisableModeRestoreValue(null)) {
                Ln.w("$TAG: failed to clear stale touchDisableModeRestoreValue in recovery journal")
            }
        }

        // 未接入恢复日志时不改持久化系统设置，防止提权进程中途死亡把用户防误触永久关掉
        if (!RecoveryJournalStore.isActive()) {
            onWarn("touch_disable_mode skip: recovery journal inactive")
            return SuppressToken.NOOP
        }

        val initial = readWithFallback(TouchDisableBackend.BINDER)
        val restoreValue = when (initial) {
            TouchDisableRead.Unavailable -> {
                onWarn("touch_disable_mode unreadable, skip suppress")
                return SuppressToken.NOOP
            }

            TouchDisableRead.Absent -> DEFAULT_ENABLED_VALUE
            is TouchDisableRead.Value -> {
                val parsed = initial.raw.toIntOrNull()
                if (parsed == null) {
                    onWarn("touch_disable_mode unexpected value=${initial.raw}, skip suppress")
                    return SuppressToken.NOOP
                }
                if (parsed <= 0) {
                    // 用户本来就关了防误触，不动设置也不记日志
                    return SuppressToken.NOOP
                }
                initial.raw
            }
        }

        if (!RecoveryJournalStore.setTouchDisableModeRestoreValue(restoreValue)) {
            onWarn("touch_disable_mode skip: failed to persist recovery journal")
            return SuppressToken.NOOP
        }

        val (usedBackend, anyWriteClaimedOk) = writeAndVerify(SUPPRESSED_VALUE, preferred = TouchDisableBackend.BINDER)
        if (usedBackend != null) {
            activeCount = 1
            pendingRestoreValue = restoreValue
            preferredBackend = usedBackend
            val sourceLabel = if (initial is TouchDisableRead.Absent) "absent->$restoreValue" else restoreValue
            onInfo("touch_disable_mode suppressed ($sourceLabel->$SUPPRESSED_VALUE via ${usedBackend.label})")
            return SuppressToken.active()
        }

        val after = readWithFallback(TouchDisableBackend.BINDER)
        if (after is TouchDisableRead.Value && after.raw == SUPPRESSED_VALUE) {
            // 校验瞬时抖动但值已变成 0：仍交给本轮 finally 负责恢复
            activeCount = 1
            pendingRestoreValue = restoreValue
            preferredBackend = TouchDisableBackend.BINDER
            onInfo("touch_disable_mode suppressed ($restoreValue->$SUPPRESSED_VALUE via deferred verify)")
            return SuppressToken.active()
        }

        val confirmedUnchanged = after !is TouchDisableRead.Unavailable
        if (confirmedUnchanged || !anyWriteClaimedOk) {
            if (!RecoveryJournalStore.setTouchDisableModeRestoreValue(null)) {
                Ln.w("$TAG: failed to clear touchDisableModeRestoreValue after failed suppress")
            }
        } else {
            // 写调用返回成功但无法读回确认，保留 pending 与日志交给收尾/崩溃恢复兜底
            pendingRestoreValue = restoreValue
        }
        onWarn("touch_disable_mode suppress failed (readback=$after)")
        return SuppressToken.NOOP
    }

    @Synchronized
    fun release(
        token: SuppressToken,
        onInfo: (String) -> Unit = { Ln.i("$TAG: $it") },
        onWarn: (String) -> Unit = { Ln.w("$TAG: $it") },
    ) {
        if (!token.tryClaimRelease()) return
        if (activeCount <= 0) return
        activeCount--
        if (activeCount > 0) return

        val restoreValue = pendingRestoreValue ?: return
        val (usedBackend, _) = writeAndVerify(restoreValue, preferred = preferredBackend ?: TouchDisableBackend.BINDER)
        if (usedBackend != null) {
            pendingRestoreValue = null
            preferredBackend = null
            if (!RecoveryJournalStore.setTouchDisableModeRestoreValue(null)) {
                Ln.w("$TAG: failed to clear touchDisableModeRestoreValue in recovery journal")
            }
            onInfo("touch_disable_mode restored ($restoreValue via ${usedBackend.label})")
        } else {
            // 恢复失败保留 pending 与日志，由紧急清理 / 下次会话 / RecoveryRunner 重试
            onWarn("touch_disable_mode restore failed (target=$restoreValue)")
        }
    }

    /** 提权进程退出或紧急清理入口 */
    @Synchronized
    fun restoreIfNeeded(): Boolean {
        val value = pendingRestoreValue ?: RecoveryJournalStore.snapshot()?.touchDisableModeRestoreValue
            ?: return true
        val restored = restoreStandalone(value, preferredBackend ?: TouchDisableBackend.BINDER)
        if (restored) {
            activeCount = 0
            pendingRestoreValue = null
            preferredBackend = null
            if (!RecoveryJournalStore.setTouchDisableModeRestoreValue(null)) {
                Ln.w("$TAG: failed to clear touchDisableModeRestoreValue in recovery journal")
            }
        }
        return restored
    }

    /** 无内存态恢复入口：供 RecoveryRunner / 新会话接管日志调用 */
    @Synchronized
    fun restoreStandalone(
        value: String,
        preferred: TouchDisableBackend = TouchDisableBackend.BINDER,
    ): Boolean {
        if (value.isBlank()) return true
        val current = readWithFallback(preferred)
        if (current is TouchDisableRead.Value && current.raw == value) {
            Ln.i("$TAG: touch_disable_mode already $value, nothing to restore")
            return true
        }
        val (usedBackend, _) = writeAndVerify(value, preferred)
        if (usedBackend != null) {
            Ln.i("$TAG: standalone restored touch_disable_mode=$value via ${usedBackend.label}")
            return true
        }
        Ln.w("$TAG: standalone restore touch_disable_mode=$value failed")
        return false
    }

    private fun writeAndVerify(
        targetValue: String,
        preferred: TouchDisableBackend,
    ): Pair<TouchDisableBackend?, Boolean> {
        val order = if (preferred == TouchDisableBackend.CMD) {
            listOf(TouchDisableBackend.CMD, TouchDisableBackend.BINDER)
        } else {
            listOf(TouchDisableBackend.BINDER, TouchDisableBackend.CMD)
        }
        var anyWriteOk = false
        for (backend in order) {
            val wrote = port.write(backend, targetValue)
            if (!wrote) continue
            anyWriteOk = true
            val verified = readWithFallback(backend)
            if (verified is TouchDisableRead.Value && verified.raw == targetValue) {
                return backend to true
            }
        }
        return null to anyWriteOk
    }

    private fun readWithFallback(preferred: TouchDisableBackend): TouchDisableRead {
        val first = port.read(preferred)
        if (first !is TouchDisableRead.Unavailable) return first
        val fallback = if (preferred == TouchDisableBackend.BINDER) {
            TouchDisableBackend.CMD
        } else {
            TouchDisableBackend.BINDER
        }
        return port.read(fallback)
    }

    @Synchronized
    internal fun resetForTest() {
        port = SystemTouchDisableModePort
        activeCount = 0
        pendingRestoreValue = null
        preferredBackend = null
    }
}
