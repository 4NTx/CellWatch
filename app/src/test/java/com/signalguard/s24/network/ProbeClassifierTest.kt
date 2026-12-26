package com.signalguard.s24.network

import com.signalguard.s24.domain.model.ProbeOutcome
import com.signalguard.s24.platform.probe.FALLBACK_PROBE_ENDPOINT
import com.signalguard.s24.platform.probe.PRIMARY_PROBE_ENDPOINT
import com.signalguard.s24.platform.probe.classifyProbeResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class ProbeClassifierTest {

    @Test
    fun http204ReturnsHealthy() {
        val result = classifyProbeResult(
            primaryCode = 204,
            primaryError = null,
            fallbackCode = null,
            fallbackError = null,
            latencyMs = 45L,
            timestampMs = 1_000L
        )
        assertEquals(ProbeOutcome.HEALTHY, result.outcome)
        assertEquals(204, result.httpCode)
        assertEquals(45L, result.latencyMs)
        assertEquals(PRIMARY_PROBE_ENDPOINT, result.endpoint)
    }

    @Test
    fun http200And302ReturnCaptivePortal() {
        val r200 = classifyProbeResult(
            primaryCode = 200,
            primaryError = null,
            fallbackCode = null,
            fallbackError = null,
            latencyMs = 70L,
            timestampMs = 1_000L
        )
        assertEquals(ProbeOutcome.CAPTIVE_PORTAL, r200.outcome)
        assertEquals(200, r200.httpCode)

        val r302 = classifyProbeResult(
            primaryCode = 302,
            primaryError = null,
            fallbackCode = null,
            fallbackError = null,
            latencyMs = 80L,
            timestampMs = 1_000L
        )
        assertEquals(ProbeOutcome.CAPTIVE_PORTAL, r302.outcome)
        assertEquals(302, r302.httpCode)
    }

    @Test
    fun unknownHostWithFallback200ReturnsDnsFailed() {
        val result = classifyProbeResult(
            primaryCode = null,
            primaryError = UnknownHostException("Unable to resolve host connectivitycheck.gstatic.com"),
            fallbackCode = 200,
            fallbackError = null,
            latencyMs = 140L,
            timestampMs = 2_000L
        )
        assertEquals(ProbeOutcome.DNS_FAILED, result.outcome)
        assertEquals(200, result.httpCode)
        assertEquals(FALLBACK_PROBE_ENDPOINT, result.endpoint)
    }

    @Test
    fun socketTimeoutOnBothReturnsTimeout() {
        val result = classifyProbeResult(
            primaryCode = null,
            primaryError = SocketTimeoutException("connect timed out"),
            fallbackCode = null,
            fallbackError = SocketTimeoutException("read timed out"),
            latencyMs = 8_000L,
            timestampMs = 3_000L
        )
        assertEquals(ProbeOutcome.TIMEOUT, result.outcome)
        assertNull(result.httpCode)
    }

    @Test
    fun ioExceptionOnBothReturnsNoRoute() {
        val result = classifyProbeResult(
            primaryCode = null,
            primaryError = IOException("Network is unreachable"),
            fallbackCode = null,
            fallbackError = IOException("ENETUNREACH"),
            latencyMs = 250L,
            timestampMs = 4_000L
        )
        assertEquals(ProbeOutcome.NO_ROUTE, result.outcome)
        assertNull(result.httpCode)
    }

    @Test
    fun timeoutOnPrimaryWithIoExceptionOnFallbackReturnsNoRoute() {
        val result = classifyProbeResult(
            primaryCode = null,
            primaryError = SocketTimeoutException("timeout"),
            fallbackCode = null,
            fallbackError = IOException("no route"),
            latencyMs = 4_100L,
            timestampMs = 5_000L
        )
        assertEquals(ProbeOutcome.NO_ROUTE, result.outcome)
    }
}
