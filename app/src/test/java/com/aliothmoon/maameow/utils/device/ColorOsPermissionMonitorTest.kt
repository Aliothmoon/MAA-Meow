package com.aliothmoon.maameow.utils.device

import com.aliothmoon.maameow.utils.device.ColorOsPermissionMonitor.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorOsPermissionMonitorTest {

    private val colorOs = Rom("coloros", "V16.0.0")
    private val otherRom = Rom("hyperos", "2.0")

    @Test
    fun `非 ColorOS 直接不拦截且不触发探测`() {
        var probed = false
        val result = ColorOsPermissionMonitor.detect(
            rom = otherRom,
            prop = {
                probed = true
                "true"
            },
            shizukuGrantDenied = {
                probed = true
                true
            },
        )
        assertFalse(result.isRestricted)
        assertEquals(Source.NON_COLOROS, result.source)
        assertFalse(probed)
    }

    @Test
    fun `属性为 true 时判定受限且无需再调 Shizuku`() {
        var shizukuCalled = false
        val result = ColorOsPermissionMonitor.detect(
            rom = colorOs,
            prop = { "true" },
            shizukuGrantDenied = {
                shizukuCalled = true
                false
            },
        )
        assertTrue(result.isRestricted)
        assertEquals(Source.PROP, result.source)
        assertFalse(shizukuCalled)
    }

    @Test
    fun `属性为 false 时明确放行且不被 Shizuku 误杀`() {
        var shizukuCalled = false
        val result = ColorOsPermissionMonitor.detect(
            rom = colorOs,
            prop = { "FALSE" },
            shizukuGrantDenied = {
                shizukuCalled = true
                true
            },
        )
        assertFalse(result.isRestricted)
        assertEquals(Source.PROP, result.source)
        assertFalse(shizukuCalled)
    }

    @Test
    fun `属性为空时走 Shizuku 能力探测兜底`() {
        val denied = ColorOsPermissionMonitor.detect(
            rom = colorOs,
            prop = { "" },
            shizukuGrantDenied = { true },
        )
        assertTrue(denied.isRestricted)
        assertEquals(Source.SHIZUKU_GRANT_DENIED, denied.source)

        val allowed = ColorOsPermissionMonitor.detect(
            rom = colorOs,
            prop = { "" },
            shizukuGrantDenied = { false },
        )
        assertFalse(allowed.isRestricted)
        assertEquals(Source.PROP_EMPTY, allowed.source)
    }

    @Test
    fun `属性为非空未知值时不触发 Shizuku 兜底也不误报`() {
        var shizukuCalled = false
        val result = ColorOsPermissionMonitor.detect(
            rom = colorOs,
            prop = { "unexpected" },
            shizukuGrantDenied = {
                shizukuCalled = true
                true
            },
        )
        assertFalse(result.isRestricted)
        assertEquals(Source.PROP_UNKNOWN, result.source)
        assertFalse(shizukuCalled)
    }
}
