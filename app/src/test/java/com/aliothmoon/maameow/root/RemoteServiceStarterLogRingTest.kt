package com.aliothmoon.maameow.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class RemoteServiceStarterLogRingTest {

    @Test
    fun resolveWritableLogRing_usesAppRing_whenActiveSlotWritable() {
        val appFds = arrayListOf("app0", "app1")
        val probed = mutableListOf<String>()
        val closed = mutableListOf<String>()
        var localOpened = false

        val chosen = RemoteServiceStarter.resolveWritableLogRing(
            appFds,
            false,
            { probed += it; true },
            { localOpened = true; arrayListOf("local0") },
            { closed += it },
        )

        assertSame(appFds, chosen)
        assertEquals(listOf("app1"), probed)
        assertEquals(emptyList<String>(), closed)
        assertEquals(false, localOpened)
    }

    @Test
    fun resolveWritableLogRing_fallsBackToLocal_whenRejected() {
        val localFds = arrayListOf("local0", "local1")
        var reason: String? = null

        val chosen = RemoteServiceStarter.resolveWritableLogRing(
            null,
            true,
            { true },
            { reason = it; localFds },
            {},
        )

        assertSame(localFds, chosen)
        assertEquals("rejected", reason)
    }

    @Test
    fun resolveWritableLogRing_fallsBackToLocal_whenAppFdsUnavailable() {
        val localFds = arrayListOf("local0")
        var reason: String? = null

        val chosen = RemoteServiceStarter.resolveWritableLogRing(
            arrayListOf(),
            false,
            { true },
            { reason = it; localFds },
            {},
        )

        assertSame(localFds, chosen)
        assertEquals("unavailable", reason)
    }

    @Test
    fun resolveWritableLogRing_closesAppFdsAndFallsBack_whenAppActiveSlotUnwritable() {
        val appFds = arrayListOf("app0", "app1")
        val localFds = arrayListOf("local0", "local1")
        val closed = mutableListOf<String>()
        var reason: String? = null

        val chosen = RemoteServiceStarter.resolveWritableLogRing(
            appFds,
            false,
            { it.startsWith("local") },
            { reason = it; localFds },
            { closed += it },
        )

        assertSame(localFds, chosen)
        assertEquals("unwritable", reason)
        assertEquals(listOf("app0", "app1"), closed)
    }

    @Test
    fun resolveWritableLogRing_returnsNullAndClosesAll_whenLocalProbeAlsoFails() {
        val appFds = arrayListOf("app0")
        val localFds = arrayListOf("local0")
        val closed = mutableListOf<String>()

        val chosen = RemoteServiceStarter.resolveWritableLogRing(
            appFds,
            false,
            { false },
            { localFds },
            { closed += it },
        )

        assertNull(chosen)
        assertEquals(listOf("app0", "local0"), closed)
    }
}
