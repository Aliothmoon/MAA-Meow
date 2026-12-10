package com.aliothmoon.maameow.domain.service

import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class CopilotFailureTest {

    @Test
    fun unreachableIsOffline() {
        assertEquals(CopilotFailure.Offline, CopilotFailure.of(UnknownHostException("prts.maa.plus")))
        assertEquals(CopilotFailure.Offline, CopilotFailure.of(ConnectException()))
        assertEquals(CopilotFailure.Offline, CopilotFailure.of(SSLHandshakeException("x")))
    }

    @Test
    fun timeoutBeatsGenericIo() {
        assertEquals(CopilotFailure.Timeout, CopilotFailure.of(SocketTimeoutException("timeout")))
        assertEquals(CopilotFailure.Network, CopilotFailure.of(EOFException()))
    }

    @Test
    fun statusKeepsCode() {
        assertEquals(CopilotFailure.Server(502), CopilotFailure.of(CopilotStatusException(502)))
        assertEquals(CopilotFailure.Server(null), CopilotFailure.of(SerializationException("bad")))
    }

    @Test
    fun wrappedCauseIsUnwrapped() {
        val e = CopilotRequestException.Network(isSet = true, detail = "timeout", cause = SocketTimeoutException())
        assertEquals(CopilotFailure.Timeout, CopilotFailure.of(e))
        assertEquals(CopilotFailure.Unknown, CopilotFailure.of(IllegalStateException()))
    }

    @Test
    fun genericIoDoesNotHideSpecificCause() {
        assertEquals(CopilotFailure.Offline, CopilotFailure.of(IOException("wrap", UnknownHostException())))
        assertEquals(CopilotFailure.Timeout, CopilotFailure.of(IOException("wrap", SocketTimeoutException())))
    }
}
