package com.aliothmoon.maameow.remote.internal

import com.aliothmoon.maameow.third.Ln
import io.mockk.clearStaticMockk
import io.mockk.every
import io.mockk.just
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class RemoteLabFlagsTest {

    @Before
    fun setUp() {
        clearStaticMockk(Ln::class)
        every { Ln.i(any()) } just runs
    }

    @After
    fun tearDown() {
        RemoteLabFlags.update(emptyList())
    }

    @Test
    fun updateTracksEnabledFlags() {
        assertFalse(RemoteLabFlags.isEnabled("magicos_skip_proximity_wnd"))

        RemoteLabFlags.update(listOf("magicos_skip_proximity_wnd"))
        assertTrue(RemoteLabFlags.isEnabled("magicos_skip_proximity_wnd"))

        RemoteLabFlags.update(emptyList())
        assertFalse(RemoteLabFlags.isEnabled("magicos_skip_proximity_wnd"))
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun mockLogs() = mockkStatic(Ln::class)

        @JvmStatic
        @AfterClass
        fun unmockLogs() = unmockkStatic(Ln::class)
    }
}
