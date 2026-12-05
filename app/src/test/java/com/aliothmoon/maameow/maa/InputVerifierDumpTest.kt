package com.aliothmoon.maameow.maa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InputVerifierDumpTest {

    @Test
    fun parsesLiveSectionAndIgnoresStaleAnrSectionAndPii() {
        val dump = """
            INPUT MANAGER (dumpsys input)
            Event Hub State:
              BuiltInKeyboardId: -2
            Input Dispatcher State:
              DispatchEnabled: true
              DispatchFrozen: false
              InputFilterEnabled: false
              FocusedDisplayId: 0
              FocusedApplications:
                displayId=0, name='com.secret.bank/com.secret.PinActivity', dispatchingTimeout=5000ms
              Windows:
                0: name='SecretPrivateChatTitle', displayId=0
              Verifier on 0 : {DeviceId(-1): {0}}
              Verifier on 5 : {DeviceId(-1): {2, 1}}
              RecentQueue: length=1
                MotionEvent(action=DOWN, x=540.0, y=1800.0)

            Input Dispatcher State at time of last ANR:
              DispatchEnabled: false
              DispatchFrozen: true
              FocusedDisplayId: 99
              Verifier on 0 : {DeviceId(-1): {9}}
        """.trimIndent()

        val display0 = InputVerifierDump.parseDump(dump, displayId = 0)
        assertEquals(true, display0.dispatchEnabled)
        assertEquals(false, display0.dispatchFrozen)
        assertEquals(false, display0.inputFilterEnabled)
        assertEquals(0, display0.focusedDisplayId)
        assertTrue(display0.verifierFound)
        assertEquals("dev(-1):[0]", display0.verifierSummary)
        assertEquals(listOf(0), display0.stuckPointerIds)

        val log = display0.toCompactLog()!!
        assertEquals(
            "dispatchEnabled=true, frozen=false, filter=false, focusedDisplay=0, verifier=dev(-1):[0]",
            log,
        )
        assertFalse(log.contains("secret"))
        assertFalse(log.contains("SecretPrivateChatTitle"))
        assertFalse(log.contains("540"))

        val display5 = InputVerifierDump.parseDump(dump, displayId = 5)
        assertTrue(display5.verifierFound)
        assertEquals("dev(-1):[1,2]", display5.verifierSummary)
        assertEquals(listOf(1, 2), display5.stuckPointerIds)
    }

    @Test
    fun extractsOnlyInjectedDeviceMinusOnePointersFromMultiDeviceVerifier() {
        val dump = """
            Input Dispatcher State:
              DispatchEnabled: true
              Verifier on 0 : {DeviceId(7): {0, 3}, DeviceId(-1): {4, 1, 1, -2, 99}}
              RecentQueue: <empty>
        """.trimIndent()

        val snap = InputVerifierDump.parseDump(dump, displayId = 0)
        assertTrue(snap.verifierFound)
        assertEquals(listOf(1, 4), snap.stuckPointerIds)
        assertEquals("dev(-1):[-2,1,4,99];dev(7):[0,3]", snap.verifierSummary)
    }

    @Test
    fun handlesEmptyAbsentLegacyAndUnparsedVerifierFormats() {
        val empty = InputVerifierDump.parseDump(
            "DispatchEnabled: true\nVerifier on 0 : {}\nRecentQueue: <empty>",
            displayId = 0,
        )
        assertTrue(empty.verifierFound)
        assertEquals("empty", empty.verifierSummary)
        assertTrue(empty.stuckPointerIds.isEmpty())

        val absent = InputVerifierDump.parseDump(
            "Input Dispatcher State:\n  DispatchEnabled: true\n  FocusedDisplayId: 0\n  RecentQueue: <empty>",
            displayId = 0,
        )
        assertFalse(absent.verifierFound)
        assertEquals("dispatchEnabled=true, focusedDisplay=0, verifier=absent", absent.toCompactLog())

        val legacy = InputVerifierDump.parseDump("Verifier on 0 : {-1: {2}}", displayId = 0)
        assertTrue(legacy.verifierFound)
        assertEquals(listOf(2), legacy.stuckPointerIds)
        assertEquals("dev(-1):[2]", legacy.verifierSummary)

        val unknown = InputVerifierDump.parseDump("Verifier on 0 : <future-oem-text>", displayId = 0)
        assertTrue(unknown.verifierFound)
        assertEquals("unparsed", unknown.verifierSummary)
        assertTrue(unknown.stuckPointerIds.isEmpty())
        assertFalse(unknown.toCompactLog()!!.contains("future-oem-text"))

        assertNull(InputVerifierDump.parseDump("unrelated output", displayId = 0).toCompactLog())
    }
}
