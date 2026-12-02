package com.aliothmoon.maameow.domain.service

import android.os.Build
import androidx.annotation.StringRes
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.utils.device.RomDetector
import java.util.Locale

/** AOSP 省电白名单之外，国产 ROM 各自的后台功耗与关联启动指引 */
enum class OemPowerHint(
    @param:StringRes val stringRes: Int,
    @param:StringRes val gameExitStringRes: Int,
) {
    MIUI(R.string.schedule_oem_hint_miui, R.string.game_exit_oem_hint_miui),
    HUAWEI(R.string.schedule_oem_hint_huawei, R.string.game_exit_oem_hint_huawei),
    HONOR(R.string.schedule_oem_hint_honor, R.string.game_exit_oem_hint_honor),
    OPPO(R.string.schedule_oem_hint_oppo, R.string.game_exit_oem_hint_oppo),
    VIVO(R.string.schedule_oem_hint_vivo, R.string.game_exit_oem_hint_vivo),
    SAMSUNG(R.string.schedule_oem_hint_samsung, R.string.game_exit_oem_hint_samsung),
    LENOVO(R.string.schedule_oem_hint_lenovo, R.string.game_exit_oem_hint_lenovo),
    ZTE(R.string.schedule_oem_hint_zte, R.string.game_exit_oem_hint_zte),
    MEIZU(R.string.schedule_oem_hint_meizu, R.string.game_exit_oem_hint_meizu),
}

object OemPowerHints {

    fun current(): OemPowerHint? =
        hintFor(manufacturer = Build.MANUFACTURER.orEmpty(), romName = RomDetector.current.name)

    @StringRes
    fun hintResOrGeneric(): Int = current()?.stringRes ?: R.string.schedule_oem_hint_generic

    fun hintFor(manufacturer: String, romName: String = ""): OemPowerHint? {
        val rom = romName.trim().lowercase(Locale.ROOT)
        when {
            rom == "hyperos" || rom == "miui" -> return OemPowerHint.MIUI
            rom == "harmonyos" || rom == "emui" -> return OemPowerHint.HUAWEI
            rom == "magicos" -> return OemPowerHint.HONOR
            rom == "coloros" -> return OemPowerHint.OPPO
            rom.startsWith("originos") || rom.startsWith("funtouch") -> return OemPowerHint.VIVO
            rom == "oneui" -> return OemPowerHint.SAMSUNG
            rom == "zui" || rom == "zuxos" -> return OemPowerHint.LENOVO
            rom == "myos" || rom == "redmagicos" -> return OemPowerHint.ZTE
            rom == "flyme" -> return OemPowerHint.MEIZU
        }
        return when (manufacturer.trim().lowercase(Locale.ROOT)) {
            "xiaomi", "redmi", "poco", "blackshark" -> OemPowerHint.MIUI
            "huawei" -> OemPowerHint.HUAWEI
            "honor" -> OemPowerHint.HONOR
            "oppo", "realme", "oneplus" -> OemPowerHint.OPPO
            "vivo", "iqoo" -> OemPowerHint.VIVO
            "samsung" -> OemPowerHint.SAMSUNG
            "lenovo" -> OemPowerHint.LENOVO
            "zte", "nubia" -> OemPowerHint.ZTE
            "meizu" -> OemPowerHint.MEIZU
            else -> null
        }
    }
}
