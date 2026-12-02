package com.aliothmoon.maameow.domain.service

import android.os.Build
import androidx.annotation.StringRes
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.utils.device.RomDetector

internal object GameExitOemHints {

    @StringRes
    fun hintResOrGeneric(
        romName: String = RomDetector.current.name,
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
    ): Int = hintResFor(romName, manufacturer) ?: R.string.game_exit_oem_hint_generic

    @StringRes
    fun hintResFor(romName: String, manufacturer: String): Int? =
        OemPowerHints.hintFor(manufacturer = manufacturer, romName = romName)?.gameExitStringRes

    fun shouldShowKeepAliveHint(cause: GameExitCause?): Boolean = when (cause?.kind) {
        null, GameExitCause.Kind.BACKGROUND_KILL -> true
        GameExitCause.Kind.FORCE_STOPPED -> !isManualSwipeClear(cause.tag)
        else -> false
    }

    @StringRes
    fun notificationResFor(cause: GameExitCause?): Int = when (cause?.kind) {
        GameExitCause.Kind.BACKGROUND_KILL -> R.string.notification_game_gone_background_kill
        GameExitCause.Kind.FORCE_STOPPED -> if (isManualSwipeClear(cause.tag)) {
            R.string.notification_game_gone_aborted
        } else {
            R.string.notification_game_gone_background_kill
        }
        GameExitCause.Kind.LOW_MEMORY -> R.string.notification_game_gone_low_memory
        GameExitCause.Kind.CRASH -> R.string.notification_game_gone_crash
        else -> R.string.notification_game_gone_aborted
    }

    private fun isManualSwipeClear(tag: String): Boolean =
        tag.contains("single-cleaner", ignoreCase = true)
}
