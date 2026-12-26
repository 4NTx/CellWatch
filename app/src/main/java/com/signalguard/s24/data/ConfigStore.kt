package com.signalguard.s24.data

import android.content.Context
import android.content.SharedPreferences
import com.signalguard.s24.domain.model.BackendMode
import com.signalguard.s24.domain.model.NetworkModeTarget
import com.signalguard.s24.domain.model.PRIVATE_DNS_CLOUDFLARE
import com.signalguard.s24.domain.model.PRIVATE_DNS_GOOGLE
import com.signalguard.s24.domain.model.WatchdogConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persistent SharedPreferences repository for CellWatch configuration.
 * Keeps all fields normalized/clamped and publishes reactive updates via StateFlow.
 *
 * Uses the fixed [PREFS_NAME] for seamless in-place upgrades over existing installs.
 */
class ConfigStore(private val prefs: SharedPreferences) {

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    private val lock = Any()
    private val _configFlow = MutableStateFlow(readFromPrefs())

    val configFlow: StateFlow<WatchdogConfig> = _configFlow.asStateFlow()

    val current: WatchdogConfig
        get() = _configFlow.value

    fun update(transform: (WatchdogConfig) -> WatchdogConfig) {
        synchronized(lock) {
            val updated = normalize(transform(_configFlow.value))
            writeToPrefs(updated)
            _configFlow.value = updated
        }
    }

    private fun readFromPrefs(): WatchdogConfig {
        val raw = WatchdogConfig(
            watchdogEnabled = prefs.getBoolean(KEY_WATCHDOG_ENABLED, DEFAULT_WATCHDOG_ENABLED),
            checkIntervalMin = prefs.getInt(KEY_CHECK_INTERVAL_MIN, DEFAULT_CHECK_INTERVAL_MIN),
            airplaneWaitSec = prefs.getInt(KEY_AIRPLANE_WAIT_SEC, DEFAULT_AIRPLANE_WAIT_SEC),
            enableLevel2 = prefs.getBoolean(KEY_ENABLE_LEVEL2, DEFAULT_ENABLE_LEVEL2),
            level2Target = parseNetworkModeTarget(prefs.getString(KEY_LEVEL2_TARGET, null)),
            baseCooldownMin = prefs.getInt(KEY_BASE_COOLDOWN_MIN, DEFAULT_BASE_COOLDOWN_MIN),
            maxConsecutiveFailures = prefs.getInt(
                KEY_MAX_CONSECUTIVE_FAILURES,
                DEFAULT_MAX_CONSECUTIVE_FAILURES
            ),
            skipWhenVpnActive = prefs.getBoolean(KEY_SKIP_WHEN_VPN_ACTIVE, DEFAULT_SKIP_WHEN_VPN_ACTIVE),
            backendMode = parseBackendMode(prefs.getString(KEY_BACKEND_MODE, null)),
            autoStartOnBoot = prefs.getBoolean(KEY_AUTO_START_ON_BOOT, DEFAULT_AUTO_START_ON_BOOT),
            autoFixPrivateDns = prefs.getBoolean(KEY_AUTO_FIX_PRIVATE_DNS, DEFAULT_AUTO_FIX_PRIVATE_DNS),
            privateDnsHostname = parsePrivateDnsHostname(prefs.getString(KEY_PRIVATE_DNS_HOSTNAME, null)),
            pocketPowerSave = prefs.getBoolean(KEY_POCKET_POWER_SAVE, DEFAULT_POCKET_POWER_SAVE),
            mobilityProtection = prefs.getBoolean(KEY_MOBILITY_PROTECTION, DEFAULT_MOBILITY_PROTECTION),
            enableSafe3gFallback = prefs.getBoolean(
                KEY_ENABLE_SAFE_3G_FALLBACK,
                DEFAULT_ENABLE_SAFE_3G_FALLBACK
            )
        )
        return normalize(raw)
    }

    private fun writeToPrefs(config: WatchdogConfig) {
        prefs.edit()
            .putBoolean(KEY_WATCHDOG_ENABLED, config.watchdogEnabled)
            .putInt(KEY_CHECK_INTERVAL_MIN, config.checkIntervalMin)
            .putInt(KEY_AIRPLANE_WAIT_SEC, config.airplaneWaitSec)
            .putBoolean(KEY_ENABLE_LEVEL2, config.enableLevel2)
            .putString(KEY_LEVEL2_TARGET, config.level2Target.name)
            .putInt(KEY_BASE_COOLDOWN_MIN, config.baseCooldownMin)
            .putInt(KEY_MAX_CONSECUTIVE_FAILURES, config.maxConsecutiveFailures)
            .putBoolean(KEY_SKIP_WHEN_VPN_ACTIVE, config.skipWhenVpnActive)
            .putString(KEY_BACKEND_MODE, config.backendMode.name)
            .putBoolean(KEY_AUTO_START_ON_BOOT, config.autoStartOnBoot)
            .putBoolean(KEY_AUTO_FIX_PRIVATE_DNS, config.autoFixPrivateDns)
            .putString(KEY_PRIVATE_DNS_HOSTNAME, config.privateDnsHostname)
            .putBoolean(KEY_POCKET_POWER_SAVE, config.pocketPowerSave)
            .putBoolean(KEY_MOBILITY_PROTECTION, config.mobilityProtection)
            .putBoolean(KEY_ENABLE_SAFE_3G_FALLBACK, config.enableSafe3gFallback)
            .apply()
    }

    private fun parseNetworkModeTarget(raw: String?): NetworkModeTarget {
        if (raw.isNullOrBlank()) return DEFAULT_LEVEL2_TARGET
        val parsed = NetworkModeTarget.entries.firstOrNull { it.name == raw } ?: DEFAULT_LEVEL2_TARGET
        return if (parsed == NetworkModeTarget.WCDMA_SAFE_TEST) DEFAULT_LEVEL2_TARGET else parsed
    }

    private fun parseBackendMode(raw: String?): BackendMode {
        if (raw.isNullOrBlank()) return DEFAULT_BACKEND_MODE
        if (raw == "ROOT_SU" || raw == "SHIZUKU") return DEFAULT_BACKEND_MODE
        return BackendMode.entries.firstOrNull { it.name == raw } ?: DEFAULT_BACKEND_MODE
    }

    private fun parsePrivateDnsHostname(raw: String?): String = sanitizePrivateDnsHostname(raw)

    companion object {
        // Fixed legacy SharedPreferences name for seamless in-place upgrades.
        const val PREFS_NAME = "signalguard_config"

        const val KEY_WATCHDOG_ENABLED = "watchdog_enabled"
        const val KEY_CHECK_INTERVAL_MIN = "check_interval_min"
        const val KEY_AIRPLANE_WAIT_SEC = "airplane_wait_sec"
        const val KEY_ENABLE_LEVEL2 = "enable_level2"
        const val KEY_LEVEL2_TARGET = "level2_target"
        const val KEY_BASE_COOLDOWN_MIN = "base_cooldown_min"
        const val KEY_MAX_CONSECUTIVE_FAILURES = "max_consecutive_failures"
        const val KEY_SKIP_WHEN_VPN_ACTIVE = "skip_when_vpn_active"
        const val KEY_BACKEND_MODE = "backend_mode"
        const val KEY_AUTO_START_ON_BOOT = "auto_start_on_boot"
        const val KEY_AUTO_FIX_PRIVATE_DNS = "auto_fix_private_dns"
        const val KEY_PRIVATE_DNS_HOSTNAME = "private_dns_hostname"
        const val KEY_POCKET_POWER_SAVE = "pocket_power_save"
        const val KEY_MOBILITY_PROTECTION = "mobility_protection"
        const val KEY_ENABLE_SAFE_3G_FALLBACK = "enable_safe_3g_fallback"

        const val MIN_CHECK_INTERVAL_MIN = 1
        const val MAX_CHECK_INTERVAL_MIN = 10
        const val MIN_AIRPLANE_WAIT_SEC = 5
        const val MAX_AIRPLANE_WAIT_SEC = 15
        const val MIN_BASE_COOLDOWN_MIN = 1
        const val MAX_BASE_COOLDOWN_MIN = 10
        const val MIN_CONSECUTIVE_FAILURES = 1
        const val MAX_CONSECUTIVE_FAILURES = 5

        const val DEFAULT_WATCHDOG_ENABLED = false
        const val DEFAULT_CHECK_INTERVAL_MIN = 2
        const val DEFAULT_AIRPLANE_WAIT_SEC = 8
        const val DEFAULT_ENABLE_LEVEL2 = true
        val DEFAULT_LEVEL2_TARGET: NetworkModeTarget = NetworkModeTarget.LTE_ONLY
        const val DEFAULT_BASE_COOLDOWN_MIN = 3
        const val DEFAULT_MAX_CONSECUTIVE_FAILURES = 3
        const val DEFAULT_SKIP_WHEN_VPN_ACTIVE = false
        val DEFAULT_BACKEND_MODE: BackendMode = BackendMode.AUTO
        const val DEFAULT_AUTO_START_ON_BOOT = true
        const val DEFAULT_AUTO_FIX_PRIVATE_DNS = true
        const val DEFAULT_PRIVATE_DNS_HOSTNAME = PRIVATE_DNS_CLOUDFLARE
        const val DEFAULT_POCKET_POWER_SAVE = true
        const val DEFAULT_MOBILITY_PROTECTION = true
        const val DEFAULT_ENABLE_SAFE_3G_FALLBACK = false

        fun sanitizePrivateDnsHostname(raw: String?): String =
            if (raw == PRIVATE_DNS_GOOGLE) PRIVATE_DNS_GOOGLE else PRIVATE_DNS_CLOUDFLARE

        fun normalize(config: WatchdogConfig): WatchdogConfig = config.copy(
            checkIntervalMin = config.checkIntervalMin.coerceIn(
                MIN_CHECK_INTERVAL_MIN,
                MAX_CHECK_INTERVAL_MIN
            ),
            airplaneWaitSec = config.airplaneWaitSec.coerceIn(
                MIN_AIRPLANE_WAIT_SEC,
                MAX_AIRPLANE_WAIT_SEC
            ),
            level2Target = if (config.level2Target == NetworkModeTarget.WCDMA_SAFE_TEST) {
                DEFAULT_LEVEL2_TARGET
            } else {
                config.level2Target
            },
            baseCooldownMin = config.baseCooldownMin.coerceIn(
                MIN_BASE_COOLDOWN_MIN,
                MAX_BASE_COOLDOWN_MIN
            ),
            maxConsecutiveFailures = config.maxConsecutiveFailures.coerceIn(
                MIN_CONSECUTIVE_FAILURES,
                MAX_CONSECUTIVE_FAILURES
            ),
            privateDnsHostname = sanitizePrivateDnsHostname(config.privateDnsHostname)
        )
    }
}
