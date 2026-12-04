package com.aliothmoon.maameow.manager

import com.aliothmoon.maameow.domain.models.RemoteBackend
import com.aliothmoon.maameow.utils.device.ColorOsPermissionMonitor
import com.aliothmoon.maameow.utils.device.ColorOsPermissionMonitor.Source
import com.aliothmoon.maameow.utils.device.Rom
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorOsPermissionMonitorProbeTest {

    private val colorOs = Rom("coloros", "V16.0.0")

    @Test
    fun `Root 后端属性为空时不调用 Shizuku 探测`() = runBlocking {
        var shizukuCalled = false
        val result = ColorOsPermissionMonitorProbe.detect(
            rom = colorOs,
            prop = { "" },
            backend = RemoteBackend.ROOT,
            shizukuGrantDenied = {
                shizukuCalled = true
                true
            },
        )
        assertFalse(result.isRestricted)
        assertEquals(Source.PROP_EMPTY, result.source)
        assertFalse(shizukuCalled)
    }

    @Test
    fun `Shizuku 后端属性为空时触发 Shizuku 探测兜底`() = runBlocking {
        val result = ColorOsPermissionMonitorProbe.detect(
            rom = colorOs,
            prop = { "" },
            backend = RemoteBackend.SHIZUKU,
            shizukuGrantDenied = { true },
        )
        assertTrue(result.isRestricted)
        assertEquals(Source.SHIZUKU_GRANT_DENIED, result.source)
    }

    @Test
    fun `Root 后端属性为 true 时仍正常判定受限`() = runBlocking {
        val result = ColorOsPermissionMonitorProbe.detect(
            rom = colorOs,
            prop = { "true" },
            backend = RemoteBackend.ROOT,
            shizukuGrantDenied = { false },
        )
        assertTrue(result.isRestricted)
        assertEquals(Source.PROP, result.source)
    }

    @After
    fun tearDown() {
        unmockkObject(ColorOsPermissionMonitor)
        unmockkObject(ColorOsPermissionMonitorProbe)
    }

    @Test
    fun `16_0_0 及以上受限时 shouldRemind 为 true，低版本为 false`() = runBlocking {
        val oldVer = ColorOsPermissionMonitorProbe.detect(
            rom = Rom("coloros", "V15.0.0"),
            prop = { key ->
                when (key) {
                    ColorOsPermissionMonitor.PROP_OPLUSROM_DISPLAY -> "15.0"
                    else -> ""
                }
            },
            backend = RemoteBackend.SHIZUKU,
            shizukuGrantDenied = { true },
        )
        assertTrue(oldVer.isRestricted)
        assertFalse(oldVer.shouldRemind)

        val newVer = ColorOsPermissionMonitorProbe.detect(
            rom = colorOs,
            prop = { key ->
                when (key) {
                    ColorOsPermissionMonitor.PROP_OPLUSROM_DISPLAY -> "16.0.0"
                    else -> ""
                }
            },
            backend = RemoteBackend.SHIZUKU,
            shizukuGrantDenied = { true },
        )
        assertTrue(newVer.isRestricted)
        assertTrue(newVer.shouldRemind)
    }

    @Test
    fun `低版本下 shouldRemindUser 短路返回 false 且不触发 detect`() = runBlocking {
        mockkObject(ColorOsPermissionMonitor, ColorOsPermissionMonitorProbe)
        every { ColorOsPermissionMonitor.isToggleHidden() } returns false

        assertFalse(ColorOsPermissionMonitorProbe.shouldRemindUser())
        coVerify(exactly = 0) { ColorOsPermissionMonitorProbe.detect(any(), any(), any(), any()) }
    }
}
