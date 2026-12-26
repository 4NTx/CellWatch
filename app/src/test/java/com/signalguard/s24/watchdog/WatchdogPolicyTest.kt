package com.signalguard.s24.watchdog

import com.signalguard.s24.domain.model.DeviceSnapshot
import com.signalguard.s24.domain.model.ProbeOutcome
import com.signalguard.s24.domain.model.WatchdogConfig
import com.signalguard.s24.domain.watchdog.WatchdogPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WatchdogPolicyTest {

    @Test
    fun checkPreconditionsEvaluatesSafetyOrder() {
        val base = snapshot()
        val config = WatchdogConfig(skipWhenVpnActive = false)

        assertNull(WatchdogPolicy.checkPreconditions(base, config))
        assertEquals(
            ProbeOutcome.SKIPPED_WIFI,
            WatchdogPolicy.checkPreconditions(base.copy(wifiConnected = true, wifiValidated = true), config)
        )
        assertNull(
            WatchdogPolicy.checkPreconditions(base.copy(wifiConnected = true, wifiValidated = false), config)
        )
        assertEquals(
            ProbeOutcome.SKIPPED_AIRPLANE,
            WatchdogPolicy.checkPreconditions(base.copy(airplaneModeOn = true), config)
        )
        assertEquals(
            ProbeOutcome.SKIPPED_DATA_OFF,
            WatchdogPolicy.checkPreconditions(base.copy(mobileDataEnabled = false), config)
        )
        assertEquals(
            ProbeOutcome.SKIPPED_CALL,
            WatchdogPolicy.checkPreconditions(base.copy(callActive = true), config)
        )
        assertEquals(
            ProbeOutcome.SKIPPED_CALL,
            WatchdogPolicy.checkPreconditions(base.copy(voipAudioActive = true), config)
        )
        assertNull(WatchdogPolicy.checkPreconditions(base.copy(vpnActive = true), config))
        assertEquals(
            ProbeOutcome.SKIPPED_VPN,
            WatchdogPolicy.checkPreconditions(base.copy(vpnActive = true), config.copy(skipWhenVpnActive = true))
        )
    }

    @Test
    fun effectiveIntervalMinRespectsPocketPowerSaveBounds() {
        val config = WatchdogConfig(checkIntervalMin = 2, pocketPowerSave = true)

        assertEquals(2, WatchdogPolicy.effectiveIntervalMin(snapshot(screenInteractive = true), config))
        assertEquals(10, WatchdogPolicy.effectiveIntervalMin(snapshot(screenInteractive = false), config))
        assertEquals(
            12,
            WatchdogPolicy.effectiveIntervalMin(snapshot(screenInteractive = false), config.copy(checkIntervalMin = 4))
        )
        assertEquals(
            15,
            WatchdogPolicy.effectiveIntervalMin(snapshot(screenInteractive = false), config.copy(checkIntervalMin = 8))
        )
        assertEquals(
            2,
            WatchdogPolicy.effectiveIntervalMin(snapshot(screenInteractive = false), config.copy(pocketPowerSave = false))
        )
    }

    @Test
    fun effectiveStrikeThresholdRelaxesDuringMobility() {
        val config = WatchdogConfig(mobilityProtection = true)

        assertEquals(
            WatchdogPolicy.NORMAL_STRIKE_THRESHOLD to WatchdogPolicy.NORMAL_STRIKE_GAP_MS,
            WatchdogPolicy.effectiveStrikeThreshold(snapshot(isCarMode = false, isMovingPci = false), config)
        )
        assertEquals(
            WatchdogPolicy.DRIVING_STRIKE_THRESHOLD to WatchdogPolicy.DRIVING_STRIKE_GAP_MS,
            WatchdogPolicy.effectiveStrikeThreshold(snapshot(isCarMode = true), config)
        )
        assertEquals(
            WatchdogPolicy.DRIVING_STRIKE_THRESHOLD to WatchdogPolicy.DRIVING_STRIKE_GAP_MS,
            WatchdogPolicy.effectiveStrikeThreshold(snapshot(isMovingPci = true), config)
        )
        assertEquals(
            WatchdogPolicy.NORMAL_STRIKE_THRESHOLD to WatchdogPolicy.NORMAL_STRIKE_GAP_MS,
            WatchdogPolicy.effectiveStrikeThreshold(
                snapshot(isCarMode = true, isMovingPci = true),
                config.copy(mobilityProtection = false)
            )
        )
    }

    @Test
    fun computeBackoffMsDoublesAndCapsExponent() {
        assertEquals(3L * 60_000L, WatchdogPolicy.computeBackoffMs(consecutiveFailures = 0, baseCooldownMin = 3))
        assertEquals(3L * 60_000L, WatchdogPolicy.computeBackoffMs(consecutiveFailures = 1, baseCooldownMin = 3))
        assertEquals(6L * 60_000L, WatchdogPolicy.computeBackoffMs(consecutiveFailures = 2, baseCooldownMin = 3))
        assertEquals(12L * 60_000L, WatchdogPolicy.computeBackoffMs(consecutiveFailures = 3, baseCooldownMin = 3))
        assertEquals(
            1L * 60_000L * (1L shl WatchdogPolicy.MAX_BACKOFF_EXPONENT),
            WatchdogPolicy.computeBackoffMs(consecutiveFailures = 99, baseCooldownMin = 1)
        )
    }

    private fun snapshot(
        screenInteractive: Boolean = true,
        isCarMode: Boolean = false,
        isMovingPci: Boolean = false
    ) = DeviceSnapshot(
        wifiConnected = false,
        wifiValidated = false,
        cellularAvailable = true,
        mobileDataEnabled = true,
        airplaneModeOn = false,
        vpnActive = false,
        callActive = false,
        voipAudioActive = false,
        screenInteractive = screenInteractive,
        deviceLocked = false,
        carrierName = "Carrier",
        simSlotLabel = "SIM 1",
        activeDataSubId = 1,
        networkGenLabel = "4G LTE",
        signalDbm = -95,
        signalLevel = 3,
        hasReadPhoneState = true,
        hasLocationPermission = true,
        localCellularIp = "10.0.0.1",
        towerInfo = null,
        isCarMode = isCarMode,
        isMovingPci = isMovingPci
    )
}
