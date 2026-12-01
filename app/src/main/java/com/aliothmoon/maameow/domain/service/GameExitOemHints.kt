package com.aliothmoon.maameow.domain.service

import android.os.Build
import androidx.annotation.StringRes
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.utils.device.RomDetector
import java.util.Locale

internal object GameExitOemHints {

    @StringRes
    fun hintResOrGeneric(
        romName: String = RomDetector.current.name,
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
    ): Int = hintResFor(romName, manufacturer) ?: R.string.game_exit_oem_hint_generic

    @StringRes
    fun hintResFor(romName: String, manufacturer: String): Int? {
        val rom = romName.trim().lowercase(Locale.ROOT)
        when {
            rom == "hyperos" || rom == "miui" -> return R.string.game_exit_oem_hint_miui
            rom.startsWith("originos") || rom.startsWith("funtouch") -> return R.string.game_exit_oem_hint_vivo
            rom == "coloros" -> return R.string.game_exit_oem_hint_oppo
            rom == "magicos" -> return R.string.game_exit_oem_hint_honor
            rom == "harmonyos" || rom == "emui" -> return R.string.game_exit_oem_hint_huawei
            rom == "oneui" -> return R.string.game_exit_oem_hint_samsung
        }
        return when (manufacturer.trim().lowercase(Locale.ROOT)) {
            "xiaomi", "redmi", "poco", "blackshark" -> R.string.game_exit_oem_hint_miui
            "vivo", "iqoo" -> R.string.game_exit_oem_hint_vivo
            "oppo", "realme", "oneplus" -> R.string.game_exit_oem_hint_oppo
            "honor" -> R.string.game_exit_oem_hint_honor
            "huawei" -> R.string.game_exit_oem_hint_huawei
            "samsung" -> R.string.game_exit_oem_hint_samsung
            "lenovo" -> R.string.game_exit_oem_hint_lenovo
            "meizu" -> R.string.game_exit_oem_hint_meizu
            else -> null
        }
    }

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
