package com.signalguard.s24.platform.probe

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.signalguard.s24.domain.model.ProbeOutcome
import com.signalguard.s24.domain.model.ProbeResult
import com.signalguard.s24.domain.radio.ProbeProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

internal const val PRIMARY_PROBE_ENDPOINT = "http://connectivitycheck.gstatic.com/generate_204"
internal const val FALLBACK_PROBE_ENDPOINT = "https://1.1.1.1/cdn-cgi/trace"

internal data class NetworkCandidate<T>(
    val handle: T,
    val isCellular: Boolean,
    val isVpn: Boolean,
    val hasInternet: Boolean,
    val isValidated: Boolean
)

/**
 * Selects a non-VPN cellular transport with [NetworkCapabilities.NET_CAPABILITY_INTERNET].
 * Explicitly rejects non-internet PDNs (IMS/VoLTE, MMS, XCAP, SUPL).
 */
internal fun <T> selectCellularInternetNetwork(candidates: List<NetworkCandidate<T>>): T? {
    var unvalidatedInternet: T? = null
    for (candidate in candidates) {
        if (!candidate.isCellular || candidate.isVpn || !candidate.hasInternet) continue
        if (candidate.isValidated) return candidate.handle
        if (unvalidatedInternet == null) unvalidatedInternet = candidate.handle
    }
    return unvalidatedInternet
}

private val CAPTIVE_PORTAL_HTTP_CODES = setOf(200, 301, 302, 303, 307, 308)

/**
 * Pure JVM-testable classification for cellular connectivity diagnostics.
 *
 * Distinguishes real tower/routing loss from isolated carrier DNS failures by comparing
 * a hostname-based HTTP probe (`gstatic`) with an IP-literal HTTPS fallback (`1.1.1.1`).
 */
fun classifyProbeResult(
    primaryCode: Int?,
    primaryError: Throwable?,
    fallbackCode: Int?,
    fallbackError: Throwable?,
    latencyMs: Long?,
    timestampMs: Long = System.currentTimeMillis()
): ProbeResult {
    if (primaryCode == HttpURLConnection.HTTP_NO_CONTENT) {
        return ProbeResult(
            outcome = ProbeOutcome.HEALTHY,
            latencyMs = latencyMs,
            httpCode = primaryCode,
            endpoint = PRIMARY_PROBE_ENDPOINT,
            detail = "Cellular internet healthy (HTTP 204)",
            timestampMs = timestampMs
        )
    }

    if (primaryCode != null && primaryCode in CAPTIVE_PORTAL_HTTP_CODES) {
        return ProbeResult(
            outcome = ProbeOutcome.CAPTIVE_PORTAL,
            latencyMs = latencyMs,
            httpCode = primaryCode,
            endpoint = PRIMARY_PROBE_ENDPOINT,
            detail = "Captive portal or redirect detected (HTTP $primaryCode)",
            timestampMs = timestampMs
        )
    }

    val primaryIsDnsFailure = hasCauseOfType<UnknownHostException>(primaryError)
    if (primaryIsDnsFailure && fallbackCode == HttpURLConnection.HTTP_OK) {
        return ProbeResult(
            outcome = ProbeOutcome.DNS_FAILED,
            latencyMs = latencyMs,
            httpCode = fallbackCode,
            endpoint = FALLBACK_PROBE_ENDPOINT,
            detail = "Carrier DNS failure (1.1.1.1 reachable)",
            timestampMs = timestampMs
        )
    }

    if (fallbackCode == HttpURLConnection.HTTP_OK) {
        return ProbeResult(
            outcome = ProbeOutcome.HEALTHY,
            latencyMs = latencyMs,
            httpCode = fallbackCode,
            endpoint = FALLBACK_PROBE_ENDPOINT,
            detail = "Fallback 1.1.1.1 reachable (gstatic unavailable)",
            timestampMs = timestampMs
        )
    }

    val primaryTimedOut = hasCauseOfType<SocketTimeoutException>(primaryError)
    val fallbackTimedOut = hasCauseOfType<SocketTimeoutException>(fallbackError)
    if (primaryTimedOut && fallbackTimedOut) {
        return ProbeResult(
            outcome = ProbeOutcome.TIMEOUT,
            latencyMs = latencyMs,
            httpCode = fallbackCode ?: primaryCode,
            endpoint = PRIMARY_PROBE_ENDPOINT,
            detail = "Timed out on gstatic and 1.1.1.1",
            timestampMs = timestampMs
        )
    }

    val detail = buildFailureDetail(
        primaryCode = primaryCode,
        primaryError = primaryError,
        fallbackCode = fallbackCode,
        fallbackError = fallbackError
    )
    return ProbeResult(
        outcome = ProbeOutcome.NO_ROUTE,
        latencyMs = latencyMs,
        httpCode = primaryCode ?: fallbackCode,
        endpoint = if (primaryCode != null || primaryError != null) {
            PRIMARY_PROBE_ENDPOINT
        } else {
            FALLBACK_PROBE_ENDPOINT
        },
        detail = detail,
        timestampMs = timestampMs
    )
}

private inline fun <reified T : Throwable> hasCauseOfType(error: Throwable?): Boolean {
    var cursor = error
    var depth = 0
    while (cursor != null && depth < 8) {
        if (cursor is T) return true
        cursor = cursor.cause
        depth++
    }
    return false
}

private fun buildFailureDetail(
    primaryCode: Int?,
    primaryError: Throwable?,
    fallbackCode: Int?,
    fallbackError: Throwable?
): String {
    val primaryDesc = when {
        primaryCode != null -> "HTTP $primaryCode"
        primaryError != null -> formatThrowable(primaryError)
        else -> "no response"
    }
    val fallbackDesc = when {
        fallbackCode != null -> "HTTP $fallbackCode"
        fallbackError != null -> formatThrowable(fallbackError)
        else -> "not executed"
    }
    return "No cellular route (gstatic: $primaryDesc; 1.1.1.1: $fallbackDesc)"
}

private fun formatThrowable(error: Throwable): String {
    val name = error::class.simpleName ?: "Error"
    val msg = error.message?.trim()?.takeIf { it.isNotEmpty() }
    return if (msg != null) "$name: $msg" else name
}

class CellularProbe(private val context: Context) : ProbeProvider {

    private val connectivityManager: ConnectivityManager? =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)

    override suspend fun probe(): ProbeResult = withContext(Dispatchers.IO) {
        val cm = connectivityManager
            ?: return@withContext ProbeResult(
                outcome = ProbeOutcome.NO_ROUTE,
                latencyMs = null,
                httpCode = null,
                endpoint = null,
                detail = "Connectivity service unavailable"
            )

        val cellularNetwork = findCellularNetwork(cm)
            ?: return@withContext ProbeResult(
                outcome = ProbeOutcome.NO_ROUTE,
                latencyMs = null,
                httpCode = null,
                endpoint = null,
                detail = "No active cellular network found"
            )

        val startNanos = System.nanoTime()
        var primaryCode: Int? = null
        var primaryError: Throwable? = null

        try {
            primaryCode = executeGet(cellularNetwork, PRIMARY_PROBE_ENDPOINT)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            primaryError = t
        }

        // Conclusive primary response (204 healthy or captive portal) skips fallback.
        if (primaryCode == HttpURLConnection.HTTP_NO_CONTENT ||
            (primaryCode != null && primaryCode in CAPTIVE_PORTAL_HTTP_CODES)
        ) {
            val latencyMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)
            return@withContext classifyProbeResult(
                primaryCode = primaryCode,
                primaryError = primaryError,
                fallbackCode = null,
                fallbackError = null,
                latencyMs = latencyMs
            )
        }

        currentCoroutineContext().ensureActive()

        var fallbackCode: Int? = null
        var fallbackError: Throwable? = null
        try {
            fallbackCode = executeGet(cellularNetwork, FALLBACK_PROBE_ENDPOINT)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            fallbackError = t
        }

        val latencyMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)
        classifyProbeResult(
            primaryCode = primaryCode,
            primaryError = primaryError,
            fallbackCode = fallbackCode,
            fallbackError = fallbackError,
            latencyMs = latencyMs
        )
    }

    private fun executeGet(network: Network, endpoint: String): Int {
        val connection = network.openConnection(URL(endpoint)) as HttpURLConnection
        return try {
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.requestMethod = "GET"
            connection.setRequestProperty("Connection", "close")
            connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 4000
        const val READ_TIMEOUT_MS = 4000

        /**
         * Finds the active cellular internet [Network], excluding VPN and non-internet PDNs
         * (IMS/VoLTE, MMS, XCAP, SUPL).
         */
        @Suppress("DEPRECATION")
        internal fun findCellularNetwork(cm: ConnectivityManager): Network? {
            val networks = try {
                cm.allNetworks
            } catch (_: RuntimeException) {
                return null
            }

            val candidates = networks.mapNotNull { network ->
                val caps = try {
                    cm.getNetworkCapabilities(network)
                } catch (_: RuntimeException) {
                    null
                } ?: return@mapNotNull null

                NetworkCandidate(
                    handle = network,
                    isCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                    isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                    hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                )
            }

            return selectCellularInternetNetwork(candidates)
        }
    }
}
