package com.signalguard.s24.platform.probe

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.UiModeManager
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.telephony.CellIdentityNr
import android.telephony.CellInfo
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.signalguard.s24.domain.model.CellTowerInfo
import com.signalguard.s24.domain.model.DeviceSnapshot
import com.signalguard.s24.domain.radio.BandDecoder
import com.signalguard.s24.domain.radio.TelemetryProvider
import java.net.Inet4Address
import java.net.InetAddress

internal const val PCI_MOVING_WINDOW_MS = 180_000L
internal const val PCI_MOVING_MIN_TRANSITIONS = 2
internal const val LTE_PCI_MAX = 503
internal const val NR_PCI_MAX = 1007
private const val NETWORK_TYPE_LTE_CA_HIDDEN = 19

internal data class ParsedCellCandidate(
    val isRegistered: Boolean,
    val isNr: Boolean,
    val isLte: Boolean,
    val info: CellTowerInfo?
)

internal fun buildCellTowerInfoOrNull(
    pci: Int?,
    rsrpDbm: Int?,
    sinrDb: Int?,
    earfcn: Int?,
    cellTech: String
): CellTowerInfo? {
    if (pci == null && rsrpDbm == null && sinrDb == null && earfcn == null) {
        return null
    }
    val decoded = BandDecoder.decode(earfcn, cellTech)
    val bandCode = decoded?.code
    return CellTowerInfo(
        pci = pci,
        rsrpDbm = rsrpDbm,
        sinrDb = sinrDb,
        earfcn = earfcn,
        cellTech = cellTech,
        bandCode = bandCode,
        bandLabel = decoded?.label,
        isLowBandCongested = BandDecoder.isLowBandCongested(bandCode, rsrpDbm, sinrDb)
    )
}

/**
 * Considers strictly registered cells (`isRegistered == true`) and drops entries with no valid
 * metrics, preventing phantom "5G NR" labels and [PciTransitionTracker] pollution.
 */
internal fun selectBestRegisteredTower(
    candidates: List<ParsedCellCandidate>,
    preferNr: Boolean
): CellTowerInfo? {
    val registered = candidates.filter { it.isRegistered && it.info != null }
    if (registered.isEmpty()) return null

    val ordered = if (preferNr) {
        registered.sortedBy { if (it.isNr) 0 else if (it.isLte) 1 else 2 }
    } else {
        registered.sortedBy { if (it.isLte) 0 else if (it.isNr) 1 else 2 }
    }
    return ordered.first().info
}

internal fun validIntOrNull(value: Int, min: Int, max: Int): Int? {
    if (value == CellInfo.UNAVAILABLE || value == Int.MAX_VALUE || value == Int.MIN_VALUE) {
        return null
    }
    return if (value in min..max) value else null
}

/**
 * Some Android devices report RSSNR in tenths of a dB (e.g., 125 = 12 dB).
 * Discards sentinel values prior to scaling and validates physical bounds [-30, 50] dB.
 */
internal fun normalizeSinrDb(raw: Int): Int? {
    if (raw == CellInfo.UNAVAILABLE || raw == Int.MAX_VALUE || raw == Int.MIN_VALUE) {
        return null
    }
    val normalized = if (raw > 50 || raw < -30) raw / 10 else raw
    return if (normalized in -30..50) normalized else null
}

internal fun selectPreferredCellularIp(addresses: List<InetAddress>): String? {
    var ipv6Fallback: String? = null
    for (address in addresses) {
        if (address.isLoopbackAddress) continue
        if (address is Inet4Address) {
            if (!address.isLinkLocalAddress) {
                return address.hostAddress?.takeIf { it.isNotBlank() }
            }
        } else if (ipv6Fallback == null && !address.isLinkLocalAddress) {
            ipv6Fallback = address.hostAddress?.substringBefore('%')?.takeIf { it.isNotBlank() }
        }
    }
    return ipv6Fallback
}

@Suppress("DEPRECATION")
internal fun mapNetworkGenLabel(
    networkType: Int,
    registeredNrCell: Boolean = false
): String {
    if (registeredNrCell || networkType == TelephonyManager.NETWORK_TYPE_NR) {
        return "5G NR"
    }
    return when (networkType) {
        NETWORK_TYPE_LTE_CA_HIDDEN -> "4G+ LTE-CA"
        TelephonyManager.NETWORK_TYPE_LTE -> "4G LTE"
        TelephonyManager.NETWORK_TYPE_UMTS,
        TelephonyManager.NETWORK_TYPE_EVDO_0,
        TelephonyManager.NETWORK_TYPE_EVDO_A,
        TelephonyManager.NETWORK_TYPE_HSDPA,
        TelephonyManager.NETWORK_TYPE_HSUPA,
        TelephonyManager.NETWORK_TYPE_HSPA,
        TelephonyManager.NETWORK_TYPE_EVDO_B,
        TelephonyManager.NETWORK_TYPE_EHRPD,
        TelephonyManager.NETWORK_TYPE_HSPAP,
        TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "3G"
        TelephonyManager.NETWORK_TYPE_GPRS,
        TelephonyManager.NETWORK_TYPE_EDGE,
        TelephonyManager.NETWORK_TYPE_CDMA,
        TelephonyManager.NETWORK_TYPE_1xRTT,
        TelephonyManager.NETWORK_TYPE_IDEN,
        TelephonyManager.NETWORK_TYPE_GSM -> "2G"
        else -> "No signal"
    }
}

/**
 * Thread-safe sliding-window tracker detecting distinct PCI handovers to identify mobility.
 */
internal class PciTransitionTracker(
    private val windowMs: Long = PCI_MOVING_WINDOW_MS,
    private val minTransitions: Int = PCI_MOVING_MIN_TRANSITIONS
) {
    private val transitionTimestamps = ArrayDeque<Long>()
    private var lastPci: Int? = null
    private var lastTimestampMs: Long = Long.MIN_VALUE

    @Synchronized
    fun record(pci: Int?, timestampMs: Long): Boolean {
        if (lastTimestampMs != Long.MIN_VALUE && timestampMs < lastTimestampMs) {
            transitionTimestamps.clear()
        }
        lastTimestampMs = timestampMs

        val cutoff = timestampMs - windowMs
        while (transitionTimestamps.isNotEmpty() && transitionTimestamps.first() < cutoff) {
            transitionTimestamps.removeFirst()
        }

        if (pci != null) {
            val previous = lastPci
            if (previous != null && previous != pci) {
                transitionTimestamps.addLast(timestampMs)
            }
            lastPci = pci
        }

        return transitionTimestamps.size >= minTransitions
    }
}

class DeviceTelemetry(private val context: Context) : TelemetryProvider {

    private val appContext = context.applicationContext
    private val connectivityManager = appContext.getSystemService(ConnectivityManager::class.java)
    private val telephonyManager = appContext.getSystemService(TelephonyManager::class.java)
    private val subscriptionManager = appContext.getSystemService(SubscriptionManager::class.java)
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val powerManager = appContext.getSystemService(PowerManager::class.java)
    private val keyguardManager = appContext.getSystemService(KeyguardManager::class.java)
    private val uiModeManager = appContext.getSystemService(UiModeManager::class.java)
    private val bluetoothManager = appContext.getSystemService(BluetoothManager::class.java)

    private val pciTracker = PciTransitionTracker()

    override fun snapshot(): DeviceSnapshot {
        val hasReadPhoneState = hasPermission(Manifest.permission.READ_PHONE_STATE)
        val hasLocationPermission = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)

        val networkFlags = readNetworkFlags()
        val cellularNetwork = connectivityManager?.let { CellularProbe.findCellularNetwork(it) }
        val localCellularIp = cellularNetwork?.let { readLocalCellularIp(it) }
        val airplaneModeOn = readAirplaneMode()

        val activeDataSubId = readDefaultDataSubId()
        val activeSubscriptions = if (hasReadPhoneState) readActiveSubscriptions() else emptyList()
        val activeSub = selectActiveSubscription(activeSubscriptions, activeDataSubId)
        val effectiveSubId = activeSub?.subscriptionId ?: activeDataSubId
        val activeTm = createSubscriptionTelephonyManager(effectiveSubId)

        val mobileDataEnabled = readMobileDataEnabled(
            tm = activeTm,
            subId = effectiveSubId,
            cellularAvailable = cellularNetwork != null,
            airplaneModeOn = airplaneModeOn
        )
        val callActive = readCallActive(hasReadPhoneState, activeSubscriptions)
        val voipAudioActive = readVoipAudioActive()

        val screenInteractive = powerManager?.isInteractive ?: true
        val deviceLocked = keyguardManager?.isKeyguardLocked ?: false

        val (carrierName, simSlotLabel) = readCarrierAndSlotLabels(activeSub, activeTm)
        val dataNetworkType = readDataNetworkType(activeTm, hasReadPhoneState)
        val towerInfo = if (hasLocationPermission) readCellTowerInfo(activeTm, dataNetworkType) else null
        val networkGenLabel = mapNetworkGenLabel(
            networkType = dataNetworkType,
            registeredNrCell = towerInfo?.cellTech == "5G NR"
        )

        val (signalDbm, signalLevel) = readSignalMetrics(activeTm, towerInfo)
        val isCarMode = readCarMode()
        val isMovingPci = pciTracker.record(towerInfo?.pci, SystemClock.elapsedRealtime())

        return DeviceSnapshot(
            wifiConnected = networkFlags.wifiConnected,
            wifiValidated = networkFlags.wifiValidated,
            cellularAvailable = cellularNetwork != null,
            mobileDataEnabled = mobileDataEnabled,
            airplaneModeOn = airplaneModeOn,
            vpnActive = networkFlags.vpnActive,
            callActive = callActive,
            voipAudioActive = voipAudioActive,
            screenInteractive = screenInteractive,
            deviceLocked = deviceLocked,
            carrierName = carrierName,
            simSlotLabel = simSlotLabel,
            activeDataSubId = effectiveSubId,
            networkGenLabel = networkGenLabel,
            signalDbm = signalDbm,
            signalLevel = signalLevel,
            hasReadPhoneState = hasReadPhoneState,
            hasLocationPermission = hasLocationPermission,
            localCellularIp = localCellularIp,
            towerInfo = towerInfo,
            isCarMode = isCarMode,
            isMovingPci = isMovingPci
        )
    }

    private data class NetworkFlags(
        val wifiConnected: Boolean,
        val wifiValidated: Boolean,
        val vpnActive: Boolean
    )

    @Suppress("DEPRECATION")
    private fun readNetworkFlags(): NetworkFlags {
        val cm = connectivityManager ?: return NetworkFlags(false, false, false)
        var wifiConnected = false
        var wifiValidated = false
        var vpnActive = false

        val networks = try {
            cm.allNetworks
        } catch (_: RuntimeException) {
            emptyArray()
        }

        for (network in networks) {
            val caps = try {
                cm.getNetworkCapabilities(network)
            } catch (_: RuntimeException) {
                null
            } ?: continue

            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                wifiConnected = true
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    wifiValidated = true
                }
            }
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                vpnActive = true
            }
        }

        if (!vpnActive) {
            val activeCaps = try {
                cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            } catch (_: RuntimeException) {
                null
            }
            if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                vpnActive = true
            }
        }

        return NetworkFlags(
            wifiConnected = wifiConnected,
            wifiValidated = wifiValidated,
            vpnActive = vpnActive
        )
    }

    private fun readLocalCellularIp(network: Network): String? {
        val cm = connectivityManager ?: return null
        val addresses = try {
            cm.getLinkProperties(network)?.linkAddresses?.mapNotNull { it.address }
        } catch (_: RuntimeException) {
            null
        } ?: return null
        return selectPreferredCellularIp(addresses)
    }

    private fun readAirplaneMode(): Boolean {
        return try {
            Settings.Global.getInt(
                appContext.contentResolver,
                Settings.Global.AIRPLANE_MODE_ON,
                0
            ) != 0
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun readDefaultDataSubId(): Int {
        return try {
            SubscriptionManager.getDefaultDataSubscriptionId()
        } catch (_: RuntimeException) {
            SubscriptionManager.INVALID_SUBSCRIPTION_ID
        }
    }

    @SuppressLint("MissingPermission")
    private fun readActiveSubscriptions(): List<SubscriptionInfo> {
        return try {
            subscriptionManager?.activeSubscriptionInfoList.orEmpty()
        } catch (_: SecurityException) {
            emptyList()
        } catch (_: RuntimeException) {
            emptyList()
        }
    }

    private fun selectActiveSubscription(
        subscriptions: List<SubscriptionInfo>,
        activeDataSubId: Int
    ): SubscriptionInfo? {
        if (subscriptions.isEmpty()) return null
        if (activeDataSubId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            subscriptions.firstOrNull { it.subscriptionId == activeDataSubId }?.let { return it }
        }
        return subscriptions.first()
    }

    private fun createSubscriptionTelephonyManager(subId: Int): TelephonyManager? {
        val base = telephonyManager ?: return null
        if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) return base
        return try {
            base.createForSubscriptionId(subId)
        } catch (_: RuntimeException) {
            base
        }
    }

    private fun readMobileDataEnabled(
        tm: TelephonyManager?,
        subId: Int,
        cellularAvailable: Boolean,
        airplaneModeOn: Boolean
    ): Boolean {
        if (tm != null) {
            try {
                return tm.isDataEnabled
            } catch (_: SecurityException) {
                // Fall back to Settings.Global.
            } catch (_: RuntimeException) {
                // Fall back to Settings.Global.
            }
        }

        val cr = appContext.contentResolver
        if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            val perSub = try {
                Settings.Global.getInt(cr, "mobile_data$subId", -1)
            } catch (_: RuntimeException) {
                -1
            }
            if (perSub != -1) return perSub != 0
        }

        val global = try {
            Settings.Global.getInt(cr, "mobile_data", -1)
        } catch (_: RuntimeException) {
            -1
        }
        if (global != -1) return global != 0

        return cellularAvailable && !airplaneModeOn
    }

    @Suppress("DEPRECATION")
    private fun readCallActive(
        hasReadPhoneState: Boolean,
        activeSubscriptions: List<SubscriptionInfo>
    ): Boolean {
        val base = telephonyManager ?: return false

        if (hasReadPhoneState && activeSubscriptions.isNotEmpty()) {
            for (sub in activeSubscriptions) {
                val subTm = createSubscriptionTelephonyManager(sub.subscriptionId) ?: continue
                val state = readCallStateForManager(subTm)
                if (state != null && state != TelephonyManager.CALL_STATE_IDLE) {
                    return true
                }
            }
        }

        val globalState = try {
            base.callState
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }
        return globalState != null && globalState != TelephonyManager.CALL_STATE_IDLE
    }

    @Suppress("DEPRECATION")
    private fun readCallStateForManager(tm: TelephonyManager): Int? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                tm.callStateForSubscription
            } else {
                tm.callState
            }
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun readVoipAudioActive(): Boolean {
        val mode = try {
            audioManager?.mode
        } catch (_: RuntimeException) {
            null
        }
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
    }

    private fun readCarrierAndSlotLabels(
        activeSub: SubscriptionInfo?,
        activeTm: TelephonyManager?
    ): Pair<String, String> {
        val fallbackCarrier = try {
            activeTm?.networkOperatorName?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: RuntimeException) {
            null
        } ?: "Unknown carrier"

        if (activeSub == null) {
            return fallbackCarrier to fallbackCarrier
        }

        val carrier = activeSub.carrierName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: activeSub.displayName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackCarrier

        val slotNumber = (activeSub.simSlotIndex + 1).coerceAtLeast(1)
        val slotType = if (activeSub.isEmbedded) "eSIM" else "SIM"
        return carrier to "$slotType $slotNumber | $carrier"
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun readDataNetworkType(
        activeTm: TelephonyManager?,
        hasReadPhoneState: Boolean
    ): Int {
        val tm = activeTm ?: return TelephonyManager.NETWORK_TYPE_UNKNOWN
        return try {
            if (hasReadPhoneState) {
                tm.dataNetworkType
            } else {
                tm.networkType
            }
        } catch (_: SecurityException) {
            TelephonyManager.NETWORK_TYPE_UNKNOWN
        } catch (_: RuntimeException) {
            TelephonyManager.NETWORK_TYPE_UNKNOWN
        }
    }

    private fun readSignalMetrics(
        activeTm: TelephonyManager?,
        towerInfo: CellTowerInfo?
    ): Pair<Int?, Int> {
        val strength = try {
            activeTm?.signalStrength
        } catch (_: RuntimeException) {
            null
        }

        if (strength != null) {
            val level = strength.level.coerceIn(0, 4)
            val strengths = strength.cellSignalStrengths
            val nrDbm = strengths
                .filterIsInstance<CellSignalStrengthNr>()
                .firstNotNullOfOrNull { validIntOrNull(it.ssRsrp, -156, -20) }
            val lteDbm = strengths
                .filterIsInstance<CellSignalStrengthLte>()
                .firstNotNullOfOrNull { validIntOrNull(it.rsrp, -156, -20) }
            val fallbackDbm = strengths
                .firstNotNullOfOrNull { validIntOrNull(it.dbm, -156, -20) }
            val bestDbm = nrDbm ?: lteDbm ?: fallbackDbm ?: towerInfo?.rsrpDbm
            return bestDbm to level
        }

        return towerInfo?.rsrpDbm to 0
    }

    @SuppressLint("MissingPermission")
    private fun readCellTowerInfo(
        activeTm: TelephonyManager?,
        dataNetworkType: Int
    ): CellTowerInfo? {
        val tm = activeTm ?: return null
        val cells = try {
            tm.allCellInfo
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        } ?: return null

        val preferNr = dataNetworkType == TelephonyManager.NETWORK_TYPE_NR
        val candidates = cells.mapNotNull { cell ->
            when (cell) {
                is CellInfoLte -> ParsedCellCandidate(
                    isRegistered = cell.isRegistered,
                    isNr = false,
                    isLte = true,
                    info = parseCellInfo(cell)
                )
                is CellInfoNr -> ParsedCellCandidate(
                    isRegistered = cell.isRegistered,
                    isNr = true,
                    isLte = false,
                    info = parseCellInfo(cell)
                )
                else -> null
            }
        }
        return selectBestRegisteredTower(candidates, preferNr = preferNr)
    }

    private fun parseCellInfo(cell: CellInfo): CellTowerInfo? {
        return when (cell) {
            is CellInfoLte -> {
                val id = cell.cellIdentity
                val ss = cell.cellSignalStrength
                buildCellTowerInfoOrNull(
                    pci = validIntOrNull(id.pci, 0, LTE_PCI_MAX),
                    rsrpDbm = validIntOrNull(ss.rsrp, -156, -20),
                    sinrDb = normalizeSinrDb(ss.rssnr),
                    earfcn = validIntOrNull(id.earfcn, 0, 262_143),
                    cellTech = "LTE"
                )
            }
            is CellInfoNr -> {
                val id = cell.cellIdentity as? CellIdentityNr
                val ss = cell.cellSignalStrength as? CellSignalStrengthNr
                buildCellTowerInfoOrNull(
                    pci = id?.let { validIntOrNull(it.pci, 0, NR_PCI_MAX) },
                    rsrpDbm = ss?.let { validIntOrNull(it.ssRsrp, -156, -20) },
                    sinrDb = ss?.let { normalizeSinrDb(it.ssSinr) },
                    earfcn = id?.let { validIntOrNull(it.nrarfcn, 0, 3_279_165) },
                    cellTech = "5G NR"
                )
            }
            else -> null
        }
    }

    private fun readCarMode(): Boolean {
        val inUiCarMode = try {
            uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_CAR
        } catch (_: RuntimeException) {
            false
        }
        if (inUiCarMode) return true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        ) {
            return isConnectedToCarBluetooth()
        }
        return false
    }

    @SuppressLint("MissingPermission")
    private fun isConnectedToCarBluetooth(): Boolean {
        return try {
            val activeBtNames = audioManager
                ?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .orEmpty()
                .filter {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                }
                .mapNotNull { it.productName?.toString()?.trim()?.lowercase()?.takeIf(String::isNotEmpty) }
                .toSet()

            if (activeBtNames.isEmpty()) return false

            val bonded = bluetoothManager?.adapter?.bondedDevices.orEmpty()
            bonded.any { device ->
                val deviceName = device.name?.trim()?.lowercase()
                val deviceClass = device.bluetoothClass?.deviceClass
                deviceName != null &&
                    deviceName in activeBtNames &&
                    deviceClass == BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO
            }
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(appContext, permission) ==
            PackageManager.PERMISSION_GRANTED
    }
}
