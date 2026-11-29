package com.aliothmoon.maameow.manager

import com.aliothmoon.maameow.domain.models.RemoteBackend
import com.aliothmoon.maameow.utils.device.ColorOsPermissionMonitor.Source
import com.aliothmoon.maameow.utils.device.Rom
import kotlinx.coroutines.runBlocking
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
}
