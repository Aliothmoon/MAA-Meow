package com.aliothmoon.maameow.data.preferences

import com.aliothmoon.maameow.data.preferences.AppSettingsManager.ThemeColor
import com.aliothmoon.maameow.data.preferences.AppSettingsManager.ThemeColorSource
import com.aliothmoon.maameow.domain.models.AppSettings
import com.aliothmoon.maameow.theme.seedColorScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeColorTest {

    @Test
    fun emptySource_followsLegacyMonetSwitch() {
        assertEquals(
            ThemeColorSource.SYSTEM,
            ThemeColor.parse(AppSettings(useSystemMonetColor = "true")).source,
        )
        assertEquals(
            ThemeColorSource.BUILTIN,
            ThemeColor.parse(AppSettings(useSystemMonetColor = "false")).source,
        )
    }

    @Test
    fun explicitSource_ignoresLegacySwitch() {
        val parsed = ThemeColor.parse(
            AppSettings(
                useSystemMonetColor = "true",
                themeColorSource = "CUSTOM",
                themeSeedColor = "#14897d",
            )
        )
        assertEquals(ThemeColor(ThemeColorSource.CUSTOM, 0xFF14897D.toInt()), parsed)
    }

    @Test
    fun invalidValues_fallBackToDefaults() {
        val parsed = ThemeColor.parse(
            AppSettings(themeColorSource = "CUSTOM", themeSeedColor = "#12345")
        )
        assertEquals(ThemeColor.DEFAULT_SEED_COLOR, parsed.seed)
        assertNull(ThemeColor.parseSeedColor("GG0000"))
    }

    @Test
    fun seedColor_roundTrips() {
        val seed = 0xFFE07A1F.toInt()
        assertEquals("#E07A1F", ThemeColor.formatSeedColor(seed))
        assertEquals(seed, ThemeColor.parseSeedColor(ThemeColor.formatSeedColor(seed)))
    }

    @Test
    fun seedColorScheme_respectsSeedAndCardContrast() {
        val vividRed = seedColorScheme(0xFFD0453A.toInt(), dark = false)
        val mutedRed = seedColorScheme(0xFF9C7E7B.toInt(), dark = false)
        val darkRed = seedColorScheme(0xFFD0453A.toInt(), dark = true)

        assertNotEquals(vividRed.primary, mutedRed.primary)
        assertTrue(darkRed.surface.luminanceApprox() < vividRed.surface.luminanceApprox())
        assertNotEquals(vividRed.background, vividRed.surface)
        assertNotEquals(darkRed.background, darkRed.surface)
    }

    private fun androidx.compose.ui.graphics.Color.luminanceApprox() = red + green + blue
}
