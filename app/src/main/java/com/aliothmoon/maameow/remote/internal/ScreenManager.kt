package com.aliothmoon.maameow.remote.internal

import android.view.Display
import androidx.annotation.VisibleForTesting
import com.aliothmoon.maameow.BuildConfig
import com.aliothmoon.maameow.remote.recovery.RecoveryJournalStore
import com.aliothmoon.maameow.remote.recovery.RecoveryPaths
import com.aliothmoon.maameow.third.Ln
import com.aliothmoon.maameow.third.wrappers.ServiceManager
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

object ScreenManager {
    private const val TAG = "ScreenManager"
    private val forced = AtomicBoolean(false)

    internal interface DisplaySizeOps {
        fun setForcedDisplaySize(width: Int, height: Int): Boolean
        fun clearForcedDisplaySize(): Boolean
    }

    private object SystemDisplaySizeOps : DisplaySizeOps {
        override fun setForcedDisplaySize(width: Int, height: Int): Boolean =
            ServiceManager.getWindowManager()
                .setForcedDisplaySize(Display.DEFAULT_DISPLAY, width, height)

        override fun clearForcedDisplaySize(): Boolean =
            ServiceManager.getWindowManager().clearForcedDisplaySize(Display.DEFAULT_DISPLAY)
    }

    @VisibleForTesting
    internal var ops: DisplaySizeOps = SystemDisplaySizeOps

    fun setForcedDisplaySize(width: Int, height: Int): Boolean {
        val wasForced = forced.get()
        forced.set(true)
        if (!RecoveryJournalStore.setDisplaySizeForced(true)) {
            Ln.w("$TAG: failed to persist displaySizeForced=true to recovery journal")
        }
        val ok = ops.setForcedDisplaySize(width, height)
        // 二次设置失败不冲掉已有标记
        if (!ok && !wasForced) {
            forced.set(false)
            if (!RecoveryJournalStore.setDisplaySizeForced(false)) {
                Ln.w("$TAG: failed to rollback displaySizeForced in recovery journal")
            }
        }
        return ok
    }

    fun clearForcedDisplaySize(): Boolean {
        val ok = ops.clearForcedDisplaySize()
        if (ok) {
            forced.set(false)
            if (!RecoveryJournalStore.setDisplaySizeForced(false)) {
                Ln.w("$TAG: failed to clear displaySizeForced in recovery journal")
            }
            clearLegacyFlagFile()
        }
        return ok
    }

    fun destroy() {
        if (forced.get() || RecoveryJournalStore.snapshot()?.displaySizeForced == true) {
            Ln.i("$TAG: Emergency recovering display size...")
            runCatching {
                clearForcedDisplaySize()
            }.onFailure {
                Ln.e("$TAG: Failed to clear forced display size: ${it.message}")
            }
        }
    }

    fun recoverLegacyFlagIfPresent(applicationId: String = BuildConfig.APPLICATION_ID) {
        if (!RecoveryPaths.hasLegacyScreenFlag(applicationId)) return
        val legacy = File(RecoveryPaths.LEGACY_SCREEN_FLAG_PATH)
        if (!legacy.exists()) return
        Ln.i("$TAG: Legacy screen flag found, clearing forced display size")
        runCatching {
            if (ops.clearForcedDisplaySize()) {
                legacy.delete()
            }
        }.onFailure {
            Ln.e("$TAG: Failed to recover legacy screen flag: ${it.message}")
        }
    }

    private fun clearLegacyFlagFile() {
        if (!RecoveryPaths.hasLegacyScreenFlag()) return
        runCatching {
            val legacy = File(RecoveryPaths.LEGACY_SCREEN_FLAG_PATH)
            if (legacy.exists()) legacy.delete()
        }
    }
}
