package com.aliothmoon.maameow.domain.service

import com.aliothmoon.maameow.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GameExitOemHintsTest {

    @Test
    fun romNameTakesPriorityOverManufacturer() {
        assertEquals(R.string.game_exit_oem_hint_miui, GameExitOemHints.hintResFor("hyperos", "unknown"))
        assertEquals(R.string.game_exit_oem_hint_miui, GameExitOemHints.hintResFor("miui", "unknown"))
        assertEquals(R.string.game_exit_oem_hint_vivo, GameExitOemHints.hintResFor("originos", "unknown"))
        assertEquals(R.string.game_exit_oem_hint_vivo, GameExitOemHints.hintResFor("funtouch", "unknown"))
        assertEquals(R.string.game_exit_oem_hint_oppo, GameExitOemHints.hintResFor("coloros", "unknown"))
        assertEquals(R.string.game_exit_oem_hint_honor, GameExitOemHints.hintResFor("magicos", "unknown"))
        assertEquals(R.string.game_exit_oem_hint_huawei, GameExitOemHints.hintResFor("harmonyos", "unknown"))
        assertEquals(R.string.game_exit_oem_hint_huawei, GameExitOemHints.hintResFor("emui", "unknown"))
        assertEquals(R.string.game_exit_oem_hint_samsung, GameExitOemHints.hintResFor("oneui", "unknown"))
        assertEquals(R.string.game_exit_oem_hint_lenovo, GameExitOemHints.hintResFor("zui", "motorola"))
        assertEquals(R.string.game_exit_oem_hint_lenovo, GameExitOemHints.hintResFor("zuxos", "unknown"))
        assertEquals(R.string.game_exit_oem_hint_zte, GameExitOemHints.hintResFor("myos", "unknown"))
        assertEquals(R.string.game_exit_oem_hint_zte, GameExitOemHints.hintResFor("redmagicos", "unknown"))
        assertEquals(R.string.game_exit_oem_hint_meizu, GameExitOemHints.hintResFor("flyme", "unknown"))
    }

    @Test
    fun manufacturerFallbackCoversKnownBrands() {
        assertEquals(R.string.game_exit_oem_hint_miui, GameExitOemHints.hintResFor("other", "Xiaomi"))
        assertEquals(R.string.game_exit_oem_hint_miui, GameExitOemHints.hintResFor("other", "Redmi"))
        assertEquals(R.string.game_exit_oem_hint_miui, GameExitOemHints.hintResFor("other", "POCO"))
        assertEquals(R.string.game_exit_oem_hint_vivo, GameExitOemHints.hintResFor("other", "vivo"))
        assertEquals(R.string.game_exit_oem_hint_vivo, GameExitOemHints.hintResFor("other", "iQOO"))
        assertEquals(R.string.game_exit_oem_hint_oppo, GameExitOemHints.hintResFor("other", "OPPO"))
        assertEquals(R.string.game_exit_oem_hint_oppo, GameExitOemHints.hintResFor("other", "OnePlus"))
        assertEquals(R.string.game_exit_oem_hint_oppo, GameExitOemHints.hintResFor("other", "realme"))
        assertEquals(R.string.game_exit_oem_hint_honor, GameExitOemHints.hintResFor("other", "HONOR"))
        assertEquals(R.string.game_exit_oem_hint_huawei, GameExitOemHints.hintResFor("other", "HUAWEI"))
        assertEquals(R.string.game_exit_oem_hint_samsung, GameExitOemHints.hintResFor("other", "samsung"))
        assertEquals(R.string.game_exit_oem_hint_lenovo, GameExitOemHints.hintResFor("other", "Lenovo"))
        assertEquals(R.string.game_exit_oem_hint_zte, GameExitOemHints.hintResFor("other", "ZTE"))
        assertEquals(R.string.game_exit_oem_hint_zte, GameExitOemHints.hintResFor("other", "nubia"))
        assertEquals(R.string.game_exit_oem_hint_meizu, GameExitOemHints.hintResFor("other", "Meizu"))
    }

    @Test
    fun unknownRomAndManufacturerFallbackToGenericHint() {
        assertNull(GameExitOemHints.hintResFor("other", "Google"))
        assertNull(GameExitOemHints.hintResFor("other", "motorola"))
        assertNull(GameExitOemHints.hintResFor("", ""))
        assertEquals(R.string.game_exit_oem_hint_generic, GameExitOemHints.hintResOrGeneric("other", "Google"))
    }

    @Test
    fun keepAliveHintShownForBackgroundKillNonManualForceStopAndUnknown() {
        val bg = GameExitCause(GameExitCause.Kind.BACKGROUND_KILL, 0L, "USER REQUESTED, com.vivo.abe")
        val lockClean = GameExitCause(GameExitCause.Kind.FORCE_STOPPED, 0L, "USER REQUESTED, AutoLockOffClean")
        val swipeClear = GameExitCause(GameExitCause.Kind.FORCE_STOPPED, 0L, "USER REQUESTED, FORCE STOP, single-cleaner")
        val lowMem = GameExitCause(GameExitCause.Kind.LOW_MEMORY, 0L, "LOW_MEMORY")
        val crash = GameExitCause(GameExitCause.Kind.CRASH, 0L, "CRASH_NATIVE")

        assertEquals(true, GameExitOemHints.shouldShowKeepAliveHint(null))
        assertEquals(true, GameExitOemHints.shouldShowKeepAliveHint(bg))
        assertEquals(true, GameExitOemHints.shouldShowKeepAliveHint(lockClean))
        assertEquals(false, GameExitOemHints.shouldShowKeepAliveHint(swipeClear))
        assertEquals(false, GameExitOemHints.shouldShowKeepAliveHint(lowMem))
        assertEquals(false, GameExitOemHints.shouldShowKeepAliveHint(crash))
    }

    @Test
    fun notificationMatchesExitCause() {
        val bg = GameExitCause(GameExitCause.Kind.BACKGROUND_KILL, 0L, "SIGNALED 9")
        val lockClean = GameExitCause(GameExitCause.Kind.FORCE_STOPPED, 0L, "USER REQUESTED, AutoLockOffClean")
        val swipeClear = GameExitCause(GameExitCause.Kind.FORCE_STOPPED, 0L, "USER REQUESTED, FORCE STOP, single-cleaner")
        val lowMem = GameExitCause(GameExitCause.Kind.LOW_MEMORY, 0L, "LOW_MEMORY")
        val crash = GameExitCause(GameExitCause.Kind.CRASH, 0L, "CRASH")

        assertEquals(R.string.notification_game_gone_background_kill, GameExitOemHints.notificationResFor(bg))
        assertEquals(R.string.notification_game_gone_background_kill, GameExitOemHints.notificationResFor(lockClean))
        assertEquals(R.string.notification_game_gone_aborted, GameExitOemHints.notificationResFor(swipeClear))
        assertEquals(R.string.notification_game_gone_low_memory, GameExitOemHints.notificationResFor(lowMem))
        assertEquals(R.string.notification_game_gone_crash, GameExitOemHints.notificationResFor(crash))
        assertEquals(R.string.notification_game_gone_aborted, GameExitOemHints.notificationResFor(null))
    }
}
