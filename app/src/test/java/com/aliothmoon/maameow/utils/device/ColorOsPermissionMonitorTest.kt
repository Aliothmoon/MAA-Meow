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

    @Test
    fun `优先读取 oplusrom display 判断 16_0_0 起才提示`() {
        val baseV16 = Rom("coloros", "V16.0.0")
        assertTrue(ColorOsPermissionMonitor.isToggleHidden(baseV16) { "16.0" })
        assertTrue(ColorOsPermissionMonitor.isToggleHidden(baseV16) { "16.0.0" })
        assertTrue(ColorOsPermissionMonitor.isToggleHidden(baseV16) { "16.0.3" })
        assertTrue(ColorOsPermissionMonitor.isToggleHidden(baseV16) { "16.0.5" })
        assertTrue(ColorOsPermissionMonitor.isToggleHidden(baseV16) { "16.0.7.700" })
        assertTrue(ColorOsPermissionMonitor.isToggleHidden(baseV16) { "16.0.7(CN01)" })
        assertTrue(ColorOsPermissionMonitor.isToggleHidden(baseV16) { "ColorOS 16.0.0" })
        assertTrue(ColorOsPermissionMonitor.isToggleHidden(baseV16) { "16.1" })
        assertFalse(ColorOsPermissionMonitor.isToggleHidden(Rom("coloros", "V15.0.0")) { "15.9.9" })
        assertFalse(ColorOsPermissionMonitor.isToggleHidden(Rom("coloros", "V15.0.0")) { "15.0" })
    }

    @Test
    fun `display 属性为空时回退 rom version 比较`() {
        assertTrue(ColorOsPermissionMonitor.isToggleHidden(Rom("coloros", "V16.0.0")) { "" })
        assertTrue(ColorOsPermissionMonitor.isToggleHidden(Rom("coloros", "V16")) { "" })
        assertTrue(ColorOsPermissionMonitor.isToggleHidden(Rom("coloros", "v16.1.0")) { "" })
        assertTrue(ColorOsPermissionMonitor.isToggleHidden(Rom("coloros", "V17.0.0")) { "" })
        assertTrue(ColorOsPermissionMonitor.isToggleHidden(Rom("coloros", "V17")) { "" })
        assertFalse(ColorOsPermissionMonitor.isToggleHidden(Rom("coloros", "V15.0.2")) { "" })
        assertFalse(ColorOsPermissionMonitor.isToggleHidden(Rom("coloros", "V15.0.0")) { "" })
        assertFalse(ColorOsPermissionMonitor.isToggleHidden(Rom("coloros", "V14.0.0")) { "" })
        assertFalse(ColorOsPermissionMonitor.isToggleHidden(otherRom) { "16.0.0" })
    }

    @Test
    fun `异常或不可解析版本号按不提示处理`() {
        val badVersions = listOf(
            "",
            "16",
            "17",
            "V17abc",
            "V1600",
            "16..7",
            "16.",
            "16.0.7000",
            "16.1000.0",
            "20260101.0",
            "99999999999.17.0",
        )
        for (bad in badVersions) {
            assertFalse("expected false for: $bad", ColorOsPermissionMonitor.isToggleHidden(Rom("coloros", bad)) { "" })
        }
    }

    @Test
    fun `detect 同步计算 shouldRemind 且不改变 isRestricted 语义`() {
        val oldVer = ColorOsPermissionMonitor.detect(
            rom = Rom("coloros", "V15.0.0"),
            prop = { key ->
                when (key) {
                    ColorOsPermissionMonitor.PROP_PERMISSION_ENABLE -> "true"
                    ColorOsPermissionMonitor.PROP_OPLUSROM_DISPLAY -> "15.0"
                    else -> ""
                }
            },
        )
        assertTrue(oldVer.isRestricted)
        assertFalse(oldVer.shouldRemind)

        val newVer = ColorOsPermissionMonitor.detect(
            rom = Rom("coloros", "V16.0.0"),
            prop = { key ->
                when (key) {
                    ColorOsPermissionMonitor.PROP_PERMISSION_ENABLE -> "true"
                    ColorOsPermissionMonitor.PROP_OPLUSROM_DISPLAY -> "16.0.0"
                    else -> ""
                }
            },
        )
        assertTrue(newVer.isRestricted)
        assertTrue(newVer.shouldRemind)

        val newVerAllowed = ColorOsPermissionMonitor.detect(
            rom = Rom("coloros", "V16.0.0"),
            prop = { key ->
                when (key) {
                    ColorOsPermissionMonitor.PROP_PERMISSION_ENABLE -> "false"
                    ColorOsPermissionMonitor.PROP_OPLUSROM_DISPLAY -> "16.0.0"
                    else -> ""
                }
            },
        )
        assertFalse(newVerAllowed.isRestricted)
        assertFalse(newVerAllowed.shouldRemind)
    }
}
