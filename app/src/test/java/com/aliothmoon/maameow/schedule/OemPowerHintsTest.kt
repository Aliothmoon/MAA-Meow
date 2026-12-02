package com.aliothmoon.maameow.schedule

import com.aliothmoon.maameow.domain.service.OemPowerHint
import com.aliothmoon.maameow.domain.service.OemPowerHints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OemPowerHintsTest {

    @Test
    fun `known manufacturers map to their hint`() {
        assertEquals(OemPowerHint.MIUI, OemPowerHints.hintFor("Xiaomi"))
        assertEquals(OemPowerHint.MIUI, OemPowerHints.hintFor("redmi"))
        assertEquals(OemPowerHint.MIUI, OemPowerHints.hintFor("POCO"))
        assertEquals(OemPowerHint.MIUI, OemPowerHints.hintFor("blackshark"))
        assertEquals(OemPowerHint.HUAWEI, OemPowerHints.hintFor("HUAWEI"))
        assertEquals(OemPowerHint.HONOR, OemPowerHints.hintFor("honor"))
        assertEquals(OemPowerHint.OPPO, OemPowerHints.hintFor("oppo"))
        assertEquals(OemPowerHint.OPPO, OemPowerHints.hintFor("realme"))
        assertEquals(OemPowerHint.OPPO, OemPowerHints.hintFor("OnePlus"))
        assertEquals(OemPowerHint.VIVO, OemPowerHints.hintFor("vivo"))
        assertEquals(OemPowerHint.VIVO, OemPowerHints.hintFor("iQOO"))
        assertEquals(OemPowerHint.SAMSUNG, OemPowerHints.hintFor("samsung"))
        assertEquals(OemPowerHint.LENOVO, OemPowerHints.hintFor("Lenovo"))
        assertEquals(OemPowerHint.ZTE, OemPowerHints.hintFor("ZTE"))
        assertEquals(OemPowerHint.ZTE, OemPowerHints.hintFor("nubia"))
        assertEquals(OemPowerHint.MEIZU, OemPowerHints.hintFor("Meizu"))
    }

    @Test
    fun `rom detection takes priority over manufacturer`() {
        assertEquals(OemPowerHint.LENOVO, OemPowerHints.hintFor("motorola", romName = "zui"))
        assertEquals(OemPowerHint.HONOR, OemPowerHints.hintFor("huawei", romName = "magicos"))
        assertEquals(OemPowerHint.VIVO, OemPowerHints.hintFor("unknown", romName = "originosocean"))
    }

    @Test
    fun `unknown manufacturers get no hint or generic fallback`() {
        assertNull(OemPowerHints.hintFor("Google"))
        assertNull(OemPowerHints.hintFor("motorola"))
        assertNull(OemPowerHints.hintFor(""))
    }
}
