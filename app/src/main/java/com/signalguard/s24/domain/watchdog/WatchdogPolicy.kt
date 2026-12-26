package com.signalguard.s24.domain.watchdog

import com.signalguard.s24.domain.model.DeviceSnapshot
import com.signalguard.s24.domain.model.ProbeOutcome
import com.signalguard.s24.domain.model.WatchdogConfig

/**
 * Pure, side-effect-free watchdog policy calculations.
 * Zero Android framework dependencies.
 */
object WatchdogPolicy {

    const val MS_PER_MINUTE = 60_000L

    const val POCKET_INTERVAL_MULTIPLIER = 3
    const val POCKET_MIN_INTERVAL_MIN = 10
    const val POCKET_MAX_INTERVAL_MIN = 15

    const val NORMAL_STRIKE_THRESHOLD = 2
    const val NORMAL_STRIKE_GAP_MS = 5_000L
    const val DRIVING_STRIKE_THRESHOLD = 4
    const val DRIVING_STRIKE_GAP_MS = 8_000L

    const val MAX_BACKOFF_EXPONENT = 10

    /**
     * Evaluates safety preconditions that prevent probing or radio intervention.
     */
    fun checkPreconditions(snapshot: DeviceSnapshot, config: WatchdogConfig): ProbeOutcome? {
        return when {
            snapshot.wifiConnected && snapshot.wifiValidated -> ProbeOutcome.SKIPPED_WIFI
            snapshot.airplaneModeOn -> ProbeOutcome.SKIPPED_AIRPLANE
            !snapshot.mobileDataEnabled -> ProbeOutcome.SKIPPED_DATA_OFF
            snapshot.callActive || snapshot.voipAudioActive -> ProbeOutcome.SKIPPED_CALL
            config.skipWhenVpnActive && snapshot.vpnActive -> ProbeOutcome.SKIPPED_VPN
            else -> null
        }
    }

    /**
     * Computes the effective check interval in minutes, accounting for pocket power saving.
     */
    fun effectiveIntervalMin(snapshot: DeviceSnapshot, config: WatchdogConfig): Int {
        return if (!snapshot.screenInteractive && config.pocketPowerSave) {
            (config.checkIntervalMin * POCKET_INTERVAL_MULTIPLIER)
                .coerceIn(POCKET_MIN_INTERVAL_MIN, POCKET_MAX_INTERVAL_MIN)
        } else {
            config.checkIntervalMin
        }
    }

    /**
     * Computes the required confirmation strike count and inter-probe gap in milliseconds,
     * relaxing sensitivity when driving or rapidly switching cell PCIs.
     */
    fun effectiveStrikeThreshold(snapshot: DeviceSnapshot, config: WatchdogConfig): Pair<Int, Long> {
        return if (config.mobilityProtection && (snapshot.isCarMode || snapshot.isMovingPci)) {
            DRIVING_STRIKE_THRESHOLD to DRIVING_STRIKE_GAP_MS
        } else {
            NORMAL_STRIKE_THRESHOLD to NORMAL_STRIKE_GAP_MS
        }
    }

    /**
     * Computes exponential backoff cooldown in milliseconds after a full escalation failure.
     */
    fun computeBackoffMs(consecutiveFailures: Int, baseCooldownMin: Int): Long {
        val exponent = (consecutiveFailures - 1).coerceIn(0, MAX_BACKOFF_EXPONENT)
        return baseCooldownMin * MS_PER_MINUTE * (1L shl exponent)
    }
}
