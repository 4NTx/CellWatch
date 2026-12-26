package com.signalguard.s24.domain.model

import androidx.annotation.Keep

const val PRIVATE_DNS_CLOUDFLARE = "1dot1dot1dot1.cloudflare-dns.com"
const val PRIVATE_DNS_GOOGLE = "dns.google"

/**
 * Top-level helper avoiding initialization order issues between enum entries and companion object.
 * Matches TelephonyManager.NETWORK_TYPE_BITMASK_* (1L shl (type - 1)).
 */
private fun networkTypeBit(type: Int): Long = 1L shl (type - 1)

@Keep
enum class BackendMode(val label: String) {
    AUTO("Automatic (Recommended)"),
    SELF_DAEMON("ADB Daemon (Local)"),
    ACCESSIBILITY("Accessibility Service"),
    ASSISTANT_ONLY("Manual")
}

@Keep
enum class ActiveBackend(
    val label: String,
    val supportsNetworkModeSwitch: Boolean,
    val supportsScreenOffReset: Boolean,
    val supportsPrivateDnsWrite: Boolean,
    val supportsBandMenu: Boolean = false
) {
    SELF_DAEMON(
        label = "ADB Daemon",
        supportsNetworkModeSwitch = true,
        supportsScreenOffReset = true,
        supportsPrivateDnsWrite = true,
        supportsBandMenu = true
    ),
    ACCESSIBILITY(
        label = "Accessibility",
        supportsNetworkModeSwitch = false,
        supportsScreenOffReset = false,
        supportsPrivateDnsWrite = false,
        supportsBandMenu = false
    ),
    ASSISTANT_ONLY(
        label = "Manual",
        supportsNetworkModeSwitch = false,
        supportsScreenOffReset = false,
        supportsPrivateDnsWrite = false,
        supportsBandMenu = false
    )
}

/**
 * Preferred network mode targets for cellular renegotiation.
 * Network type bits: UMTS=3, HSDPA=8, HSUPA=9, HSPA=10, LTE=13, HSPAP=15, LTE_CA=19, NR=20.
 */
@Keep
enum class NetworkModeTarget(
    val label: String,
    val bitmask: Long,
    val legacyMode: Int
) {
    LTE_ONLY(
        label = "LTE Only (4G)",
        bitmask = networkTypeBit(13) or networkTypeBit(19),
        legacyMode = 11
    ),
    NR_LTE_AUTO(
        label = "5G + LTE (No 3G)",
        bitmask = networkTypeBit(20) or networkTypeBit(13) or networkTypeBit(19),
        legacyMode = 24
    ),
    NR_LTE_3G(
        label = "5G / 4G / 3G Auto",
        bitmask = networkTypeBit(20) or
            networkTypeBit(13) or
            networkTypeBit(19) or
            networkTypeBit(3) or
            networkTypeBit(8) or
            networkTypeBit(9) or
            networkTypeBit(10) or
            networkTypeBit(15),
        legacyMode = 26
    ),
    WCDMA_SAFE_TEST(
        label = "3G Fallback Test (15s)",
        bitmask = networkTypeBit(3) or
            networkTypeBit(8) or
            networkTypeBit(9) or
            networkTypeBit(10) or
            networkTypeBit(15),
        legacyMode = 2
    );

    companion object {
        val DEFAULT: NetworkModeTarget = LTE_ONLY
    }
}

@Keep
enum class ProbeOutcome(val label: String) {
    HEALTHY("Healthy"),
    CAPTIVE_PORTAL("Captive portal"),
    DNS_FAILED("DNS failure"),
    NO_ROUTE("No route"),
    TIMEOUT("Timeout"),
    SKIPPED_WIFI("Skipped (Wi-Fi active)"),
    SKIPPED_AIRPLANE("Skipped (Airplane mode)"),
    SKIPPED_DATA_OFF("Skipped (Mobile data off)"),
    SKIPPED_CALL("Skipped (Call active)"),
    SKIPPED_VPN("Skipped (VPN active)");

    val isHealthy: Boolean
        get() = this == HEALTHY

    val isFailure: Boolean
        get() = this == CAPTIVE_PORTAL ||
            this == DNS_FAILED ||
            this == NO_ROUTE ||
            this == TIMEOUT

    val isSkipped: Boolean
        get() = this == SKIPPED_WIFI ||
            this == SKIPPED_AIRPLANE ||
            this == SKIPPED_DATA_OFF ||
            this == SKIPPED_CALL ||
            this == SKIPPED_VPN
}

@Keep
data class ProbeResult(
    val outcome: ProbeOutcome,
    val latencyMs: Long?,
    val httpCode: Int?,
    val endpoint: String?,
    val detail: String,
    val timestampMs: Long = System.currentTimeMillis()
)

@Keep
data class CellTowerInfo(
    val pci: Int?,
    val rsrpDbm: Int?,
    val sinrDb: Int?,
    val earfcn: Int?,
    val cellTech: String,
    val bandCode: String? = null,
    val bandLabel: String? = null,
    val isLowBandCongested: Boolean = false
)

@Keep
data class PciHealthRecord(
    val bandCode: String,
    val pci: Int,
    val okCount: Int,
    val failCount: Int,
    val lastLatencyMs: Long?,
    val lastSeenMs: Long
)

@Keep
data class DeviceSnapshot(
    val wifiConnected: Boolean,
    val wifiValidated: Boolean,
    val cellularAvailable: Boolean,
    val mobileDataEnabled: Boolean,
    val airplaneModeOn: Boolean,
    val vpnActive: Boolean,
    val callActive: Boolean,
    val voipAudioActive: Boolean,
    val screenInteractive: Boolean,
    val deviceLocked: Boolean,
    val carrierName: String,
    val simSlotLabel: String,
    val activeDataSubId: Int,
    val networkGenLabel: String,
    val signalDbm: Int?,
    val signalLevel: Int,
    val hasReadPhoneState: Boolean,
    val hasLocationPermission: Boolean,
    val localCellularIp: String?,
    val towerInfo: CellTowerInfo?,
    val isCarMode: Boolean,
    val isMovingPci: Boolean
)

@Keep
enum class WatchdogPhase(val label: String) {
    IDLE("Idle"),
    MONITORING("Monitoring"),
    CONFIRMING_FAILURE("Confirming"),
    RECOVERING_DNS("DNS fallback"),
    RECOVERING_L1("Resetting data"),
    RECOVERING_L2("Switching mode"),
    RECOVERING_L3("Airplane cycle"),
    COOLDOWN("Cooldown"),
    SAFE_PAUSED("Paused"),
    WAITING_UNLOCK("Awaiting unlock")
}

@Keep
data class WatchdogState(
    val enabled: Boolean,
    val phase: WatchdogPhase,
    val activeBackend: ActiveBackend,
    val lastProbe: ProbeResult?,
    val lastSnapshot: DeviceSnapshot?,
    val consecutiveFailures: Int,
    val maxConsecutiveFailures: Int,
    val nextActionEpochMs: Long?,
    val statusMessage: String,
    val totalRecoveries: Int,
    val successfulRecoveries: Int,
    val activeIntervalMin: Int,
    val strikeThreshold: Int,
    val topPciRecords: List<PciHealthRecord> = emptyList()
)

@Keep
data class WatchdogConfig(
    val watchdogEnabled: Boolean = false,
    val checkIntervalMin: Int = 2,
    val airplaneWaitSec: Int = 8,
    val enableLevel2: Boolean = true,
    val level2Target: NetworkModeTarget = NetworkModeTarget.LTE_ONLY,
    val baseCooldownMin: Int = 3,
    val maxConsecutiveFailures: Int = 3,
    val skipWhenVpnActive: Boolean = false,
    val backendMode: BackendMode = BackendMode.AUTO,
    val autoStartOnBoot: Boolean = true,
    val autoFixPrivateDns: Boolean = true,
    val privateDnsHostname: String = PRIVATE_DNS_CLOUDFLARE,
    val pocketPowerSave: Boolean = true,
    val mobilityProtection: Boolean = true,
    val enableSafe3gFallback: Boolean = false
)

@Keep
enum class LogLevel(val label: String) {
    DEBUG("DEBUG"),
    INFO("INFO"),
    WARN("WARN"),
    ERROR("ERROR"),
    RECOVERY("RECOVERY")
}

@Keep
data class LogEntry(
    val id: Long,
    val timestampMs: Long,
    val level: LogLevel,
    val tag: String,
    val message: String
)

@Keep
data class RadioActionResult(
    val success: Boolean,
    val backend: ActiveBackend,
    val requiresUnlock: Boolean = false,
    val detail: String
)

@Keep
enum class PendingRestore {
    NONE,
    ENABLE_MOBILE_DATA,
    DISABLE_AIRPLANE_MODE,
    RESTORE_NETWORK_MODE
}

@Keep
data class CrashRecoveryState(
    val pending: PendingRestore,
    val originalSubId: Int,
    val originalNetworkMode: Int,
    val savedAtMs: Long,
    val reason: String
)
