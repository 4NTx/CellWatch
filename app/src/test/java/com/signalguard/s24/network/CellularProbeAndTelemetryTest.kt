package com.signalguard.s24.network

import com.signalguard.s24.domain.model.CellTowerInfo
import com.signalguard.s24.domain.model.ProbeOutcome
import com.signalguard.s24.platform.probe.FALLBACK_PROBE_ENDPOINT
import com.signalguard.s24.platform.probe.LTE_PCI_MAX
import com.signalguard.s24.platform.probe.NR_PCI_MAX
import com.signalguard.s24.platform.probe.NetworkCandidate
import com.signalguard.s24.platform.probe.PRIMARY_PROBE_ENDPOINT
import com.signalguard.s24.platform.probe.ParsedCellCandidate
import com.signalguard.s24.platform.probe.PciTransitionTracker
import com.signalguard.s24.platform.probe.buildCellTowerInfoOrNull
import com.signalguard.s24.platform.probe.classifyProbeResult
import com.signalguard.s24.platform.probe.mapNetworkGenLabel
import com.signalguard.s24.platform.probe.normalizeSinrDb
import com.signalguard.s24.platform.probe.selectBestRegisteredTower
import com.signalguard.s24.platform.probe.selectCellularInternetNetwork
import com.signalguard.s24.platform.probe.selectPreferredCellularIp
import com.signalguard.s24.platform.probe.validIntOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class CellularProbeAndTelemetryTest {

    @Test
    fun classifyProbeResultHandlesHealthy204() {
        val result = classifyProbeResult(
            primaryCode = 204,
            primaryError = null,
            fallbackCode = null,
            fallbackError = null,
            latencyMs = 42L,
            timestampMs = 1_000L
        )
        assertEquals(ProbeOutcome.HEALTHY, result.outcome)
        assertEquals(204, result.httpCode)
        assertEquals(42L, result.latencyMs)
        assertEquals(1_000L, result.timestampMs)
        assertEquals(PRIMARY_PROBE_ENDPOINT, result.endpoint)
    }

    @Test
    fun classifyProbeResultDetectsCaptivePortalCodes() {
        for (code in listOf(200, 301, 302, 303, 307, 308)) {
            val result = classifyProbeResult(
                primaryCode = code,
                primaryError = null,
                fallbackCode = null,
                fallbackError = null,
                latencyMs = 80L,
                timestampMs = 2_000L
            )
            assertEquals("Expected CAPTIVE_PORTAL for HTTP $code", ProbeOutcome.CAPTIVE_PORTAL, result.outcome)
            assertEquals(code, result.httpCode)
        }
    }

    @Test
    fun classifyProbeResultDetectsOperatorDnsFailureWhenIpResponds() {
        val result = classifyProbeResult(
            primaryCode = null,
            primaryError = UnknownHostException("Unable to resolve host connectivitycheck.gstatic.com"),
            fallbackCode = 200,
            fallbackError = null,
            latencyMs = 150L,
            timestampMs = 3_000L
        )
        assertEquals(ProbeOutcome.DNS_FAILED, result.outcome)
        assertEquals(200, result.httpCode)
        assertEquals(FALLBACK_PROBE_ENDPOINT, result.endpoint)
        assertEquals("Carrier DNS failure (1.1.1.1 reachable)", result.detail)
    }

    @Test
    fun classifyProbeResultTreatsFallback200AsHealthyWhenPrimaryHasNonDnsFailure() {
        val result = classifyProbeResult(
            primaryCode = 503,
            primaryError = null,
            fallbackCode = 200,
            fallbackError = null,
            latencyMs = 210L,
            timestampMs = 4_000L
        )
        assertEquals(ProbeOutcome.HEALTHY, result.outcome)
        assertEquals(200, result.httpCode)
        assertEquals("Fallback 1.1.1.1 reachable (gstatic unavailable)", result.detail)

        val ioResult = classifyProbeResult(
            primaryCode = null,
            primaryError = IOException("Connection reset"),
            fallbackCode = 200,
            fallbackError = null,
            latencyMs = 190L,
            timestampMs = 4_500L
        )
        assertEquals(ProbeOutcome.HEALTHY, ioResult.outcome)
        assertEquals("Fallback 1.1.1.1 reachable (gstatic unavailable)", ioResult.detail)
    }

    @Test
    fun classifyProbeResultReturnsTimeoutOnlyWhenBothTimeOut() {
        val bothTimeout = classifyProbeResult(
            primaryCode = null,
            primaryError = SocketTimeoutException("connect timed out"),
            fallbackCode = null,
            fallbackError = SocketTimeoutException("read timed out"),
            latencyMs = 8_000L,
            timestampMs = 5_000L
        )
        assertEquals(ProbeOutcome.TIMEOUT, bothTimeout.outcome)

        val singleTimeout = classifyProbeResult(
            primaryCode = null,
            primaryError = SocketTimeoutException("connect timed out"),
            fallbackCode = null,
            fallbackError = IOException("Network is unreachable"),
            latencyMs = 4_100L,
            timestampMs = 5_500L
        )
        assertEquals(ProbeOutcome.NO_ROUTE, singleTimeout.outcome)
    }

    @Test
    fun classifyProbeResultReturnsNoRouteWhenDnsAndIpBothFail() {
        val result = classifyProbeResult(
            primaryCode = null,
            primaryError = UnknownHostException("no dns"),
            fallbackCode = null,
            fallbackError = IOException("ENETUNREACH"),
            latencyMs = 300L,
            timestampMs = 6_000L
        )
        assertEquals(ProbeOutcome.NO_ROUTE, result.outcome)
        assertNull(result.httpCode)
    }

    @Test
    fun validIntOrNullFiltersUnavailableAndOutOfRangeValues() {
        assertNull(validIntOrNull(Int.MAX_VALUE, 0, 1007))
        assertNull(validIntOrNull(Int.MIN_VALUE, -156, -20))
        assertNull(validIntOrNull(-1, 0, 1007))
        assertNull(validIntOrNull(1008, 0, 1007))
        assertEquals(0, validIntOrNull(0, 0, 1007))
        assertEquals(1007, validIntOrNull(1007, 0, 1007))
        assertEquals(-95, validIntOrNull(-95, -156, -20))
        assertNull(validIntOrNull(-19, -156, -20))
    }

    @Test
    fun normalizeSinrDbHandlesTenthsOfDbAndSentinels() {
        assertNull(normalizeSinrDb(Int.MAX_VALUE))
        assertNull(normalizeSinrDb(Int.MIN_VALUE))
        assertEquals(12, normalizeSinrDb(12))
        assertEquals(-10, normalizeSinrDb(-10))
        assertEquals(15, normalizeSinrDb(150))
        assertEquals(-8, normalizeSinrDb(-85))
        assertNull(normalizeSinrDb(900))
    }

    @Test
    fun selectPreferredCellularIpPrefersIpv4OverIpv6AndSkipsLoopbackAndLinkLocal() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val linkLocalV4 = InetAddress.getByName("169.254.1.2")
        val linkLocalV6 = InetAddress.getByName("fe80::1")
        val globalV6 = InetAddress.getByName("2804:14c:1234::10")
        val cgnatV4 = InetAddress.getByName("10.120.45.67")

        assertEquals(
            "10.120.45.67",
            selectPreferredCellularIp(listOf(loopback, linkLocalV4, globalV6, cgnatV4))
        )
        assertEquals(
            "2804:14c:1234:0:0:0:0:10",
            selectPreferredCellularIp(listOf(loopback, linkLocalV6, globalV6))
        )
        assertNull(selectPreferredCellularIp(listOf(loopback, linkLocalV4, linkLocalV6)))
    }

    @Test
    fun mapNetworkGenLabelMapsAllGenerationsProperly() {
        assertEquals("5G NR", mapNetworkGenLabel(20))
        assertEquals("5G NR", mapNetworkGenLabel(13, registeredNrCell = true))
        assertEquals("4G+ LTE-CA", mapNetworkGenLabel(19))
        assertEquals("4G LTE", mapNetworkGenLabel(13))
        assertEquals("3G", mapNetworkGenLabel(15))
        assertEquals("2G", mapNetworkGenLabel(2))
        assertEquals("No signal", mapNetworkGenLabel(0))
    }

    @Test
    fun pciTransitionTrackerDetectsMovingWithin180sWindow() {
        val tracker = PciTransitionTracker(windowMs = 180_000L, minTransitions = 2)
        assertFalse(tracker.record(100, 0L))
        assertFalse(tracker.record(100, 30_000L))
        assertFalse(tracker.record(null, 45_000L))
        assertFalse(tracker.record(200, 60_000L))
        assertTrue(tracker.record(300, 120_000L))
        // At 241s, the 60s transition has aged out of the 180s window (241 - 180 = 61)
        assertFalse(tracker.record(300, 241_000L))
    }

    @Test
    fun selectCellularInternetNetworkSkipsVpnAndNonInternetPdNs() {
        val imsPdn = NetworkCandidate("ims", isCellular = true, isVpn = false, hasInternet = false, isValidated = true)
        val mmsPdn = NetworkCandidate("mms", isCellular = true, isVpn = false, hasInternet = false, isValidated = false)
        val vpnCellular = NetworkCandidate("vpn", isCellular = true, isVpn = true, hasInternet = true, isValidated = true)
        val wifi = NetworkCandidate("wifi", isCellular = false, isVpn = false, hasInternet = true, isValidated = true)
        val unvalidatedData = NetworkCandidate("data-unval", isCellular = true, isVpn = false, hasInternet = true, isValidated = false)
        val validatedData = NetworkCandidate("data-val", isCellular = true, isVpn = false, hasInternet = true, isValidated = true)

        // Only IMS/MMS/VPN/Wi-Fi -> null (avoid picking an IMS PDN on dual-SIM VoLTE)
        assertNull(selectCellularInternetNetwork(listOf(imsPdn, mmsPdn, vpnCellular, wifi)))

        // Prefer cellular internet data even when unvalidated over returning null
        assertEquals(
            "data-unval",
            selectCellularInternetNetwork(listOf(imsPdn, vpnCellular, unvalidatedData))
        )

        // Prefer validated over unvalidated
        assertEquals(
            "data-val",
            selectCellularInternetNetwork(listOf(imsPdn, unvalidatedData, vpnCellular, validatedData))
        )
    }

    @Test
    fun buildCellTowerInfoOrNullReturnsNullWhenAllMetricsAreNull() {
        assertNull(buildCellTowerInfoOrNull(null, null, null, null, "LTE"))
        val partial = buildCellTowerInfoOrNull(123, null, null, null, "LTE")
        assertEquals(CellTowerInfo(123, null, null, null, "LTE"), partial)
    }

    @Test
    fun selectBestRegisteredTowerIgnoresUnregisteredNeighborsAndEmptyRegisteredEntries() {
        val unregisteredNr = ParsedCellCandidate(
            isRegistered = false,
            isNr = true,
            isLte = false,
            info = CellTowerInfo(pci = 900, rsrpDbm = -92, sinrDb = 15, earfcn = 630000, cellTech = "5G NR")
        )
        val emptyRegisteredLte = ParsedCellCandidate(
            isRegistered = true,
            isNr = false,
            isLte = true,
            info = buildCellTowerInfoOrNull(null, null, null, null, "LTE")
        )
        val validRegisteredLte = ParsedCellCandidate(
            isRegistered = true,
            isNr = false,
            isLte = true,
            info = CellTowerInfo(pci = 250, rsrpDbm = -98, sinrDb = 10, earfcn = 1300, cellTech = "LTE")
        )
        val validRegisteredNr = ParsedCellCandidate(
            isRegistered = true,
            isNr = true,
            isLte = false,
            info = CellTowerInfo(pci = 750, rsrpDbm = -90, sinrDb = 14, earfcn = 640000, cellTech = "5G NR")
        )

        // Only unregistered NR neighbor -> null (no false "5G NR" label)
        assertNull(selectBestRegisteredTower(listOf(unregisteredNr, emptyRegisteredLte), preferNr = true))

        // Skip empty registered cell and return the next valid entry
        assertEquals(
            validRegisteredLte.info,
            selectBestRegisteredTower(listOf(unregisteredNr, emptyRegisteredLte, validRegisteredLte), preferNr = false)
        )

        // Respect preferNr priority among valid registered cells
        assertEquals(
            validRegisteredNr.info,
            selectBestRegisteredTower(listOf(validRegisteredLte, validRegisteredNr), preferNr = true)
        )
        assertEquals(
            validRegisteredLte.info,
            selectBestRegisteredTower(listOf(validRegisteredNr, validRegisteredLte), preferNr = false)
        )
    }

    @Test
    fun lteAndNrPciRangesMatch3gppSpecs() {
        assertEquals(0, validIntOrNull(0, 0, LTE_PCI_MAX))
        assertEquals(503, validIntOrNull(503, 0, LTE_PCI_MAX))
        assertNull(validIntOrNull(504, 0, LTE_PCI_MAX))

        assertEquals(0, validIntOrNull(0, 0, NR_PCI_MAX))
        assertEquals(1007, validIntOrNull(1007, 0, NR_PCI_MAX))
        assertNull(validIntOrNull(1008, 0, NR_PCI_MAX))
    }
}
