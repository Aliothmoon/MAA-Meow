package com.aliothmoon.maameow.domain.service

import com.aliothmoon.maameow.domain.models.VirtualDisplayBackend
import org.junit.Assert.assertEquals
import org.junit.Test

class BackendForClientTest {

    @Test
    fun `overseas clients keep Legacy under AUTO`() {
        listOf("YoStarEN", "YoStarJP", "YoStarKR", "txwy").forEach {
            assertEquals(it, VirtualDisplayBackend.LEGACY, backendForClient(VirtualDisplayBackend.AUTO, it))
        }
    }

    @Test
    fun `domestic clients keep AUTO`() {
        listOf("Official", "Bilibili", "").forEach {
            assertEquals(it, VirtualDisplayBackend.AUTO, backendForClient(VirtualDisplayBackend.AUTO, it))
        }
    }

    @Test
    fun `explicit choices are untouched`() {
        assertEquals(VirtualDisplayBackend.VDM, backendForClient(VirtualDisplayBackend.VDM, "YoStarEN"))
        assertEquals(VirtualDisplayBackend.LEGACY, backendForClient(VirtualDisplayBackend.LEGACY, "Official"))
    }
}
