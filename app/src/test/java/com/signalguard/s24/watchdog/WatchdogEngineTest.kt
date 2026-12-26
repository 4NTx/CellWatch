package com.signalguard.s24.watchdog

import android.content.SharedPreferences
import com.signalguard.s24.data.ConfigStore
import com.signalguard.s24.data.CrashRecoveryBacking
import com.signalguard.s24.data.CrashRecoveryStore
import com.signalguard.s24.data.EventLogger
import com.signalguard.s24.data.LogLineCodec
import com.signalguard.s24.domain.model.ActiveBackend
import com.signalguard.s24.domain.model.CellTowerInfo
import com.signalguard.s24.domain.model.CrashRecoveryState
import com.signalguard.s24.domain.model.DeviceSnapshot
import com.signalguard.s24.domain.model.LogEntry
import com.signalguard.s24.domain.model.LogLevel
import com.signalguard.s24.domain.model.NetworkModeTarget
import com.signalguard.s24.domain.model.PRIVATE_DNS_CLOUDFLARE
import com.signalguard.s24.domain.model.PendingRestore
import com.signalguard.s24.domain.model.ProbeOutcome
import com.signalguard.s24.domain.model.ProbeResult
import com.signalguard.s24.domain.model.RadioActionResult
import com.signalguard.s24.domain.model.WatchdogConfig
import com.signalguard.s24.domain.model.WatchdogPhase
import com.signalguard.s24.domain.radio.ProbeProvider
import com.signalguard.s24.domain.radio.RadioExecutor
import com.signalguard.s24.domain.radio.TelemetryProvider
import com.signalguard.s24.domain.watchdog.Clock
import com.signalguard.s24.domain.watchdog.Delayer
import com.signalguard.s24.domain.watchdog.WatchdogEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class WatchdogEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun pocketPowerSaveAndMobilityHelpersComputeExpectedValues() = runTest {
        val h = createHarness(this)
        try {
            val baseConfig = WatchdogConfig(
                checkIntervalMin = 2,
                pocketPowerSave = true,
                mobilityProtection = true
            )

            assertEquals(2, h.engine.effectiveIntervalMin(snapshot(screenInteractive = true), baseConfig))
            assertEquals(10, h.engine.effectiveIntervalMin(snapshot(screenInteractive = false), baseConfig))
            assertEquals(
                12,
                h.engine.effectiveIntervalMin(
                    snapshot(screenInteractive = false),
                    baseConfig.copy(checkIntervalMin = 4)
                )
            )
            assertEquals(
                15,
                h.engine.effectiveIntervalMin(
                    snapshot(screenInteractive = false),
                    baseConfig.copy(checkIntervalMin = 8)
                )
            )
            assertEquals(
                2,
                h.engine.effectiveIntervalMin(
                    snapshot(screenInteractive = false),
                    baseConfig.copy(pocketPowerSave = false)
                )
            )

            assertEquals(
                2 to 5_000L,
                h.engine.effectiveStrikeThreshold(snapshot(isCarMode = false, isMovingPci = false), baseConfig)
            )
            assertEquals(
                4 to 8_000L,
                h.engine.effectiveStrikeThreshold(snapshot(isCarMode = true), baseConfig)
            )
            assertEquals(
                4 to 8_000L,
                h.engine.effectiveStrikeThreshold(snapshot(isMovingPci = true), baseConfig)
            )
            assertEquals(
                2 to 5_000L,
                h.engine.effectiveStrikeThreshold(
                    snapshot(isCarMode = true, isMovingPci = true),
                    baseConfig.copy(mobilityProtection = false)
                )
            )
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun preconditionGateSkipsEverySafetyCondition() = runTest {
        val h = createHarness(this)
        try {
            val cfg = WatchdogConfig(skipWhenVpnActive = true)
            assertNull(h.engine.checkPreconditions(snapshot(), cfg))
            assertEquals(
                ProbeOutcome.SKIPPED_WIFI,
                h.engine.checkPreconditions(snapshot(wifiConnected = true, wifiValidated = true), cfg)
            )
            assertNull(
                h.engine.checkPreconditions(snapshot(wifiConnected = true, wifiValidated = false), cfg)
            )
            assertEquals(
                ProbeOutcome.SKIPPED_AIRPLANE,
                h.engine.checkPreconditions(snapshot(airplaneModeOn = true), cfg)
            )
            assertEquals(
                ProbeOutcome.SKIPPED_DATA_OFF,
                h.engine.checkPreconditions(snapshot(mobileDataEnabled = false), cfg)
            )
            assertEquals(
                ProbeOutcome.SKIPPED_CALL,
                h.engine.checkPreconditions(snapshot(callActive = true), cfg)
            )
            assertEquals(
                ProbeOutcome.SKIPPED_CALL,
                h.engine.checkPreconditions(snapshot(voipAudioActive = true), cfg)
            )
            assertEquals(
                ProbeOutcome.SKIPPED_VPN,
                h.engine.checkPreconditions(snapshot(vpnActive = true), cfg)
            )
            assertNull(
                h.engine.checkPreconditions(snapshot(vpnActive = true), cfg.copy(skipWhenVpnActive = false))
            )
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun crashRecoveryClearsOnlyWhenRestoreSucceeds() = runTest {
        val h = createHarness(this)
        try {
            h.crashStore.savePending(PendingRestore.ENABLE_MOBILE_DATA, reason = "L1 crash")
            h.radio.ensureDataSuccess = false
            h.engine.recoverPendingRadioStateIfNeeded()
            assertEquals(PendingRestore.ENABLE_MOBILE_DATA, h.crashStore.readPending().pending)

            h.radio.ensureDataSuccess = true
            h.engine.recoverPendingRadioStateIfNeeded()
            assertEquals(PendingRestore.NONE, h.crashStore.readPending().pending)

            h.crashStore.savePending(PendingRestore.DISABLE_AIRPLANE_MODE, reason = "L3 crash")
            h.radio.ensureAirplaneSuccess = false
            h.engine.recoverPendingRadioStateIfNeeded()
            assertEquals(PendingRestore.DISABLE_AIRPLANE_MODE, h.crashStore.readPending().pending)

            h.radio.ensureAirplaneSuccess = true
            h.engine.recoverPendingRadioStateIfNeeded()
            assertEquals(PendingRestore.NONE, h.crashStore.readPending().pending)

            h.crashStore.savePending(
                PendingRestore.RESTORE_NETWORK_MODE,
                originalSubId = 3,
                originalNetworkMode = NetworkModeTarget.LTE_ONLY.legacyMode,
                reason = "L2 crash"
            )
            h.engine.recoverPendingRadioStateIfNeeded()
            assertEquals(PendingRestore.NONE, h.crashStore.readPending().pending)
            assertEquals(listOf(NetworkModeTarget.LTE_ONLY to 3), h.radio.networkModeCalls)
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun dnsFailureAutoAppliesCloudflareWithoutResettingModem() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.SELF_DAEMON
            h.probe.queue(
                probeResult(ProbeOutcome.DNS_FAILED),
                probeResult(ProbeOutcome.DNS_FAILED),
                probeResult(ProbeOutcome.HEALTHY, latencyMs = 42L)
            )
            h.delayer.onDelay = { ms ->
                if (ms >= 60_000L) {
                    h.engine.stop()
                }
            }

            h.engine.start()
            advanceUntilIdle()
            h.logger.awaitIdle()

            assertEquals(
                listOf("hostname" to PRIVATE_DNS_CLOUDFLARE),
                h.radio.privateDnsCalls
            )
            assertEquals(0, h.radio.dataToggleCount)
            assertEquals(0, h.radio.networkModeCalls.size)
            assertEquals(0, h.radio.airplaneCycleCount)
            assertEquals(1, h.engine.state.value.totalRecoveries)
            assertEquals(1, h.engine.state.value.successfulRecoveries)
            assertEquals(0, h.engine.state.value.consecutiveFailures)
            assertTrue(h.delayer.recordedDelays.contains(5_000L))
            assertTrue(h.delayer.recordedDelays.contains(3_000L))
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun standaloneDnsFailureThrottlesAlertAndProceedsToL1WithDiffLogging() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.ACCESSIBILITY
            h.telemetry.queue(
                snapshot(
                    ip = "10.10.10.1",
                    tower = CellTowerInfo(pci = 101, rsrpDbm = -105, sinrDb = 2, earfcn = 1300, cellTech = "LTE")
                ),
                snapshot(
                    ip = "10.10.10.1",
                    tower = CellTowerInfo(pci = 101, rsrpDbm = -105, sinrDb = 2, earfcn = 1300, cellTech = "LTE")
                ),
                snapshot(
                    ip = "10.10.10.1",
                    tower = CellTowerInfo(pci = 101, rsrpDbm = -105, sinrDb = 2, earfcn = 1300, cellTech = "LTE")
                ),
                snapshot(
                    ip = "10.20.30.40",
                    tower = CellTowerInfo(pci = 202, rsrpDbm = -91, sinrDb = 14, earfcn = 1300, cellTech = "LTE")
                )
            )
            h.probe.queue(
                probeResult(ProbeOutcome.DNS_FAILED),
                probeResult(ProbeOutcome.DNS_FAILED),
                probeResult(ProbeOutcome.HEALTHY, latencyMs = 60L)
            )
            h.delayer.onDelay = { ms ->
                if (ms >= 60_000L) {
                    h.engine.stop()
                }
            }

            h.engine.start()
            advanceUntilIdle()
            h.logger.awaitIdle()

            assertEquals(1, h.alerts.size)
            assertEquals("Carrier DNS failure", h.alerts.first().first)
            assertEquals(1, h.radio.dataToggleCount)
            assertEquals(0, h.radio.privateDnsCalls.size)
            assertEquals(1, h.engine.state.value.totalRecoveries)
            assertEquals(1, h.engine.state.value.successfulRecoveries)
            val messages = h.logger.entries.value.map { it.message }
            assertTrue(messages.any { it.contains("[L1] Cell handoff confirmed: PCI 101 -> PCI 202") })
            assertTrue(messages.any { it.contains("[L1] PDN session renewed: IP 10.10.10.1 -> IP 10.20.30.40") })
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun mobilityProtectionUsesFourStrikesAndAbortsOnRecovery() = runTest {
        val h = createHarness(this)
        try {
            h.telemetry.defaultSnapshot = snapshot(isCarMode = true)
            h.probe.queue(
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.HEALTHY, latencyMs = 80L)
            )
            h.delayer.onDelay = { ms ->
                if (ms >= 60_000L) {
                    h.engine.stop()
                }
            }

            h.engine.start()
            advanceUntilIdle()

            assertEquals(0, h.radio.dataToggleCount)
            assertEquals(0, h.radio.airplaneCycleCount)
            assertEquals(4, h.engine.state.value.strikeThreshold)
            assertEquals(3, h.delayer.recordedDelays.count { it == 8_000L })
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun fullLadderBouncingL2HitsCircuitBreakerAfterExponentialBackoff() = runTest {
        val h = createHarness(this)
        try {
            h.configStore.update {
                it.copy(
                    baseCooldownMin = 2,
                    maxConsecutiveFailures = 3,
                    airplaneWaitSec = 7
                )
            }
            h.radio.backend = ActiveBackend.SELF_DAEMON
            h.telemetry.defaultSnapshot = snapshot(networkGenLabel = "4G LTE", activeDataSubId = 2)
            h.probe.defaultResult = probeResult(ProbeOutcome.NO_ROUTE)

            h.engine.start()
            advanceUntilIdle()
            h.logger.awaitIdle()

            assertEquals(WatchdogPhase.SAFE_PAUSED, h.engine.state.value.phase)
            assertEquals(3, h.engine.state.value.consecutiveFailures)
            assertEquals(3, h.radio.dataToggleCount)
            assertEquals(3, h.radio.airplaneCycleCount)
            // Cada L2 em 4G LTE faz bounce: NR_LTE_AUTO -> 2s -> LTE_ONLY
            assertEquals(
                listOf(
                    NetworkModeTarget.NR_LTE_AUTO to 2,
                    NetworkModeTarget.LTE_ONLY to 2,
                    NetworkModeTarget.NR_LTE_AUTO to 2,
                    NetworkModeTarget.LTE_ONLY to 2,
                    NetworkModeTarget.NR_LTE_AUTO to 2,
                    NetworkModeTarget.LTE_ONLY to 2
                ),
                h.radio.networkModeCalls
            )
            // Exponential backoffs: 2min (120s), then 4min (240s), then SAFE_PAUSED
            assertTrue(h.delayer.recordedDelays.contains(120_000L))
            assertTrue(h.delayer.recordedDelays.contains(240_000L))
            assertTrue(h.delayer.recordedDelays.contains(2_000L))
            assertTrue(h.alerts.any { it.first == "CellWatch Safe Pause" })

            // Manual resume must reset counter and return to monitoring
            h.probe.defaultResult = probeResult(ProbeOutcome.HEALTHY, latencyMs = 35L)
            h.delayer.blockLongDelays = true
            h.engine.resumeFromSafePause()
            runCurrent()
            assertEquals(0, h.engine.state.value.consecutiveFailures)
            assertEquals(WatchdogPhase.MONITORING, h.engine.state.value.phase)
            h.engine.stop()
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun waitingUnlockResumesOnDeviceUnlockAndImmediateProbeRespects30sRule() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.ACCESSIBILITY
            h.radio.toggleRequiresUnlockFirst = true
            h.probe.queue(
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.HEALTHY, latencyMs = 55L),
                probeResult(ProbeOutcome.HEALTHY, latencyMs = 45L)
            )

            h.engine.start()
            runCurrent()
            assertEquals(WatchdogPhase.WAITING_UNLOCK, h.engine.state.value.phase)
            assertEquals(PendingRestore.NONE, h.crashStore.readPending().pending)

            // Unlock should immediately resume the pending L1 retry
            h.delayer.blockLongDelays = true
            h.engine.onDeviceUnlocked()
            runCurrent()

            assertEquals(2, h.radio.dataToggleCount)
            assertEquals(1, h.engine.state.value.successfulRecoveries)
            assertEquals(WatchdogPhase.MONITORING, h.engine.state.value.phase)

            // Before 30s since the last probe, unlock does not trigger a new probe
            h.clock.now += 15_000L
            val probesBefore = h.probe.callCount
            h.engine.onDeviceUnlocked()
            runCurrent()
            assertEquals(probesBefore, h.probe.callCount)

            // After exactly 30s, unlock triggers an immediate probe
            h.clock.now += 15_000L
            h.engine.onDeviceUnlocked()
            runCurrent()
            assertTrue(h.probe.callCount > probesBefore)
            h.engine.stop()
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun onDeviceUnlockedDoesNotBypassCooldownBackoff() = runTest {
        val h = createHarness(this)
        try {
            h.configStore.update {
                it.copy(
                    baseCooldownMin = 3,
                    maxConsecutiveFailures = 3,
                    enableLevel2 = false
                )
            }
            h.radio.backend = ActiveBackend.ACCESSIBILITY
            h.probe.defaultResult = probeResult(ProbeOutcome.TIMEOUT)
            // Block the 3 min (180_000L) cooldown wait to verify unlock does not cancel it
            h.delayer.blockLongDelays = true

            h.engine.start()
            runCurrent()

            assertEquals(WatchdogPhase.COOLDOWN, h.engine.state.value.phase)
            assertEquals(1, h.engine.state.value.consecutiveFailures)
            val probesBeforeUnlock = h.probe.callCount
            val togglesBeforeUnlock = h.radio.dataToggleCount

            // Even after >30s, unlock during COOLDOWN must not trigger a probe or reset
            h.clock.now += 60_000L
            h.engine.onDeviceUnlocked()
            runCurrent()

            assertEquals(WatchdogPhase.COOLDOWN, h.engine.state.value.phase)
            assertEquals(probesBeforeUnlock, h.probe.callCount)
            assertEquals(togglesBeforeUnlock, h.radio.dataToggleCount)
            h.engine.stop()
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun manualRequiresUnlockWhileDisabledStaysIdleWithoutLeakingWakeSignal() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.ACCESSIBILITY
            h.radio.toggleRequiresUnlockFirst = true

            val l1Result = h.engine.runManualLevel1()
            assertTrue(l1Result.requiresUnlock)
            assertEquals(WatchdogPhase.IDLE, h.engine.state.value.phase)
            assertFalse(h.engine.state.value.enabled)

            // Unlock while watchdog is disabled must not leak wake signal or enter WAITING_UNLOCK
            h.engine.onDeviceUnlocked()
            assertEquals(WatchdogPhase.IDLE, h.engine.state.value.phase)

            // Also validate manual L3 returning requiresUnlock while watchdog is disabled
            h.radio.cycleRequiresUnlockFirst = true
            val l3Result = h.engine.runManualLevel3()
            assertTrue(l3Result.requiresUnlock)
            assertEquals(WatchdogPhase.IDLE, h.engine.state.value.phase)
            h.engine.onDeviceUnlocked()

            // Starting later must run exactly 1 initial cycle (no extra cycle from stale wake)
            h.probe.defaultResult = probeResult(ProbeOutcome.HEALTHY, latencyMs = 30L)
            h.delayer.blockLongDelays = true
            h.engine.start()
            runCurrent()

            assertEquals(1, h.probe.callCount)
            assertEquals(WatchdogPhase.MONITORING, h.engine.state.value.phase)
            h.engine.stop()
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun logTowerAndIpDiffRecordsOneSidedNullTransitions() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.ACCESSIBILITY
            // null -> IP/PCI transition
            h.telemetry.queue(
                snapshot(ip = null, tower = null),
                snapshot(
                    ip = "10.99.0.1",
                    tower = CellTowerInfo(pci = 310, rsrpDbm = -92, sinrDb = 11, earfcn = 1300, cellTech = "LTE")
                ),
                // IP/PCI -> null transition
                snapshot(
                    ip = "10.99.0.1",
                    tower = CellTowerInfo(pci = 310, rsrpDbm = -92, sinrDb = 11, earfcn = 1300, cellTech = "LTE")
                ),
                snapshot(ip = null, tower = null)
            )

            h.engine.runManualLevel1()
            h.engine.runManualLevel1()
            h.logger.awaitIdle()

            val messages = h.logger.entries.value.map { it.message }
            assertTrue(messages.any { it.contains("[Manual L1] Cell acquired: none -> PCI 310") })
            assertTrue(messages.any { it.contains("[Manual L1] PDN session established: none -> IP 10.99.0.1") })
            assertTrue(messages.any { it.contains("[Manual L1] Cell lost: PCI 310 -> none") })
            assertTrue(messages.any { it.contains("[Manual L1] PDN session lost: IP 10.99.0.1 -> none") })
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun dnsFailedWithAssistantOnlyDoesNotEmitDuplicateAlertInSameCycle() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.ASSISTANT_ONLY
            h.configStore.update {
                it.copy(autoFixPrivateDns = true, maxConsecutiveFailures = 3)
            }
            h.probe.defaultResult = probeResult(ProbeOutcome.DNS_FAILED)
            h.delayer.blockLongDelays = true

            h.engine.start()
            runCurrent()

            assertEquals(1, h.alerts.size)
            assertEquals("Carrier DNS failure", h.alerts.first().first)
            assertEquals(0, h.engine.state.value.totalRecoveries)
            h.engine.stop()
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun l1CancellationRestoresDataAndLeavesPendingIfRestoreFails() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.SELF_DAEMON
            h.radio.throwCancellationInToggle = true
            h.radio.ensureDataSuccess = false

            var cancelled = false
            try {
                h.engine.runManualLevel1()
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
            assertEquals(1, h.radio.ensureDataCalls)
            assertEquals(PendingRestore.ENABLE_MOBILE_DATA, h.crashStore.readPending().pending)

            h.radio.ensureDataSuccess = true
            cancelled = false
            try {
                h.engine.runManualLevel1()
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
            assertEquals(2, h.radio.ensureDataCalls)
            assertEquals(PendingRestore.NONE, h.crashStore.readPending().pending)
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun assistantOnlyDoesNotPretendToResetOrIncrementRecoveries() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.ASSISTANT_ONLY
            h.probe.defaultResult = probeResult(ProbeOutcome.TIMEOUT)

            h.engine.start()
            advanceUntilIdle()

            assertEquals(0, h.engine.state.value.totalRecoveries)
            assertEquals(0, h.radio.dataToggleCount)
            assertFalse(h.alerts.isEmpty())
            assertEquals(WatchdogPhase.SAFE_PAUSED, h.engine.state.value.phase)
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun twoStrikeRuleSingleFailureDoesNotEscalate() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.SELF_DAEMON
            h.probe.queue(
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.HEALTHY, latencyMs = 45L)
            )
            h.delayer.onDelay = { ms ->
                if (ms >= 60_000L) {
                    h.engine.stop()
                }
            }

            h.engine.start()
            advanceUntilIdle()

            assertEquals(0, h.radio.dataToggleCount)
            assertEquals(0, h.radio.networkModeCalls.size)
            assertEquals(0, h.radio.airplaneCycleCount)
            assertEquals(0, h.engine.state.value.totalRecoveries)
            assertEquals(0, h.engine.state.value.consecutiveFailures)
            assertEquals(2, h.engine.state.value.strikeThreshold)
            assertEquals(1, h.delayer.recordedDelays.count { it == 5_000L })
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun l1OnlyRecoveryResetsStreakAndLogsPdnIpRenewal() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.SELF_DAEMON
            h.telemetry.queue(
                snapshot(ip = "10.10.0.1"),
                snapshot(ip = "10.10.0.1"),
                snapshot(ip = "10.10.0.1"),
                snapshot(ip = "10.20.0.2")
            )
            h.probe.queue(
                probeResult(ProbeOutcome.NO_ROUTE),
                probeResult(ProbeOutcome.NO_ROUTE),
                probeResult(ProbeOutcome.HEALTHY, latencyMs = 38L)
            )
            h.delayer.onDelay = { ms ->
                if (ms >= 60_000L) {
                    h.engine.stop()
                }
            }

            h.engine.start()
            advanceUntilIdle()
            h.logger.awaitIdle()

            assertEquals(1, h.radio.dataToggleCount)
            assertEquals(0, h.radio.networkModeCalls.size)
            assertEquals(0, h.radio.airplaneCycleCount)
            assertEquals(1, h.engine.state.value.totalRecoveries)
            assertEquals(1, h.engine.state.value.successfulRecoveries)
            assertEquals(0, h.engine.state.value.consecutiveFailures)
            val messages = h.logger.entries.value.map { it.message }
            assertTrue(messages.any { it.contains("[L1] PDN session renewed: IP 10.10.0.1 -> IP 10.20.0.2") })
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun fullEscalationSucceedsOnL3AndLogsPciChange() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.SELF_DAEMON
            h.telemetry.queue(
                snapshot(tower = CellTowerInfo(pci = 110, rsrpDbm = -108, sinrDb = 1, earfcn = 1300, cellTech = "LTE")),
                snapshot(tower = CellTowerInfo(pci = 110, rsrpDbm = -108, sinrDb = 1, earfcn = 1300, cellTech = "LTE")),
                snapshot(tower = CellTowerInfo(pci = 110, rsrpDbm = -108, sinrDb = 1, earfcn = 1300, cellTech = "LTE")),
                snapshot(tower = CellTowerInfo(pci = 110, rsrpDbm = -108, sinrDb = 1, earfcn = 1300, cellTech = "LTE")),
                snapshot(tower = CellTowerInfo(pci = 110, rsrpDbm = -108, sinrDb = 1, earfcn = 1300, cellTech = "LTE")),
                snapshot(tower = CellTowerInfo(pci = 110, rsrpDbm = -108, sinrDb = 1, earfcn = 1300, cellTech = "LTE")),
                snapshot(tower = CellTowerInfo(pci = 110, rsrpDbm = -108, sinrDb = 1, earfcn = 1300, cellTech = "LTE")),
                snapshot(tower = CellTowerInfo(pci = 440, rsrpDbm = -88, sinrDb = 16, earfcn = 1300, cellTech = "LTE"))
            )
            h.probe.queue(
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.TIMEOUT), // after L1
                probeResult(ProbeOutcome.TIMEOUT), // after L2
                probeResult(ProbeOutcome.HEALTHY, latencyMs = 52L) // after L3
            )
            h.delayer.onDelay = { ms ->
                if (ms >= 60_000L) {
                    h.engine.stop()
                }
            }

            h.engine.start()
            advanceUntilIdle()
            h.logger.awaitIdle()

            assertEquals(1, h.radio.dataToggleCount)
            assertEquals(1, h.radio.networkModeCalls.size)
            assertEquals(1, h.radio.airplaneCycleCount)
            assertEquals(1, h.engine.state.value.totalRecoveries)
            assertEquals(1, h.engine.state.value.successfulRecoveries)
            assertEquals(0, h.engine.state.value.consecutiveFailures)
            val messages = h.logger.entries.value.map { it.message }
            assertTrue(messages.any { it.contains("[L3] Cell handoff confirmed: PCI 110 -> PCI 440") })
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun skipsLevel2WhenBackendLacksNetworkModeSwitching() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.ACCESSIBILITY
            h.configStore.update { it.copy(enableLevel2 = true) }
            h.probe.queue(
                probeResult(ProbeOutcome.NO_ROUTE),
                probeResult(ProbeOutcome.NO_ROUTE),
                probeResult(ProbeOutcome.NO_ROUTE), // after L1
                probeResult(ProbeOutcome.HEALTHY, latencyMs = 49L) // after L3
            )
            h.delayer.onDelay = { ms ->
                if (ms >= 60_000L) {
                    h.engine.stop()
                }
            }

            h.engine.start()
            advanceUntilIdle()

            assertEquals(1, h.radio.dataToggleCount)
            assertEquals(0, h.radio.networkModeCalls.size)
            assertEquals(1, h.radio.airplaneCycleCount)
            assertEquals(1, h.engine.state.value.successfulRecoveries)
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun abortsMidEscalationWhenCallStartsOrWifiConnects() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.SELF_DAEMON
            // Case 1: call starts before L2
            h.telemetry.queue(
                snapshot(callActive = false),
                snapshot(callActive = false),
                snapshot(callActive = false),
                snapshot(callActive = false),
                snapshot(callActive = true) // pre-L2
            )
            h.probe.queue(
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.TIMEOUT) // after L1
            )
            h.delayer.onDelay = { ms ->
                if (ms >= 60_000L) {
                    h.engine.stop()
                }
            }

            h.engine.start()
            advanceUntilIdle()

            assertEquals(1, h.radio.dataToggleCount)
            assertEquals(0, h.radio.networkModeCalls.size)
            assertEquals(0, h.radio.airplaneCycleCount)
            assertEquals(ProbeOutcome.SKIPPED_CALL, h.engine.state.value.lastProbe?.outcome)

            // Case 2: Wi-Fi connects before L3
            h.radio.dataToggleCount = 0
            h.radio.networkModeCalls.clear()
            h.radio.airplaneCycleCount = 0
            h.telemetry.queue(
                snapshot(wifiConnected = false, wifiValidated = false),
                snapshot(wifiConnected = false, wifiValidated = false),
                snapshot(wifiConnected = false, wifiValidated = false),
                snapshot(wifiConnected = false, wifiValidated = false),
                snapshot(wifiConnected = false, wifiValidated = false),
                snapshot(wifiConnected = false, wifiValidated = false),
                snapshot(wifiConnected = true, wifiValidated = true) // pre-L3
            )
            h.probe.queue(
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.TIMEOUT), // after L1
                probeResult(ProbeOutcome.TIMEOUT)  // after L2
            )

            h.engine.start()
            advanceUntilIdle()

            assertEquals(1, h.radio.dataToggleCount)
            assertEquals(1, h.radio.networkModeCalls.size)
            assertEquals(0, h.radio.airplaneCycleCount)
            assertEquals(ProbeOutcome.SKIPPED_WIFI, h.engine.state.value.lastProbe?.outcome)
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun mobilityProtectionTwoStrikesDoNotEscalateAndFourStrikesDoEscalate() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.SELF_DAEMON
            h.telemetry.defaultSnapshot = snapshot(isMovingPci = true)
            h.probe.queue(
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.HEALTHY, latencyMs = 60L),
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.TIMEOUT),
                probeResult(ProbeOutcome.HEALTHY, latencyMs = 45L)
            )
            var cycleTicks = 0
            h.delayer.onDelay = { ms ->
                if (ms >= 60_000L) {
                    cycleTicks++
                    if (cycleTicks >= 2) {
                        h.engine.stop()
                    }
                }
            }

            h.engine.start()
            advanceUntilIdle()

            // First cycle had only 2 failures + 1 OK -> did not escalate.
            // Second cycle had 4 failures -> escalated to L1 and recovered.
            assertEquals(1, h.radio.dataToggleCount)
            assertEquals(1, h.engine.state.value.successfulRecoveries)
            assertEquals(4, h.engine.state.value.strikeThreshold)
            assertEquals(5, h.delayer.recordedDelays.count { it == 8_000L })
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun pocketPowerSaveStretchesIntervalWhenScreenOffAndUnlocksProbesImmediately() = runTest {
        val h = createHarness(this)
        try {
            h.configStore.update { it.copy(checkIntervalMin = 2, pocketPowerSave = true) }
            h.telemetry.defaultSnapshot = snapshot(screenInteractive = false)
            h.probe.defaultResult = probeResult(ProbeOutcome.HEALTHY, latencyMs = 30L)
            h.delayer.blockLongDelays = true

            h.engine.start()
            runCurrent()

            // Extended interval: (2 * 3).coerceIn(10, 15) = 10 min
            assertEquals(10, h.engine.state.value.activeIntervalMin)
            assertTrue(h.delayer.recordedDelays.contains(10 * 60_000L))
            val probesAfterFirst = h.probe.callCount

            // Screen on + unlock before 30s -> does not trigger extra probe
            h.telemetry.defaultSnapshot = snapshot(screenInteractive = true)
            h.clock.now += 15_000L
            h.engine.onDeviceUnlocked()
            runCurrent()
            assertEquals(probesAfterFirst, h.probe.callCount)

            // Unlock after >= 30s -> triggers immediate probe and restores normal interval (2 min)
            h.clock.now += 15_000L
            h.engine.onDeviceUnlocked()
            runCurrent()
            assertEquals(probesAfterFirst + 1, h.probe.callCount)
            assertEquals(2, h.engine.state.value.activeIntervalMin)
            assertTrue(h.delayer.recordedDelays.contains(2 * 60_000L))

            h.engine.stop()
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun runManualLevel1WaitsSettleDelayBeforeSamplingFreshPdnIp() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.ACCESSIBILITY
            val before = snapshot(ip = "100.66.139.141")
            val after = snapshot(ip = "100.68.201.15")
            h.telemetry.queue(before, after)

            val result = h.engine.runManualLevel1()
            assertTrue(result.success)
            assertTrue(h.delayer.recordedDelays.contains(6_000L))
            val logs = h.logger.entries.value.joinToString("\n") { it.message }
            assertTrue(logs.contains("IP 100.66.139.141 -> IP 100.68.201.15"))
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun buildFieldDiagnosticReportDeduplicatesCarrierWhenIncludedInSimLabel() = runTest {
        val h = createHarness(this)
        try {
            val dupSnap = snapshot(ip = "100.66.139.141").copy(
                carrierName = "CarrierA",
                simSlotLabel = "eSIM 2 | CarrierA",
                activeDataSubId = 2
            )
            h.telemetry.defaultSnapshot = dupSnap
            h.engine.runManualProbe()

            val report = h.engine.buildFieldDiagnosticReport(
                appVersionName = "2.0.0",
                appVersionCode = 20000,
                androidRelease = "15",
                deviceModel = "SM-S928B"
            )
            assertTrue(report.contains("Carrier / SIM: eSIM 2 | CarrierA (subId=2)"))
            assertFalse(report.contains("CarrierA | eSIM 2 | CarrierA"))
        } finally {
            h.shutdown()
        }
    }

    private fun createHarness(scope: TestScope): TestHarness {
        val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val configStore = ConfigStore(InMemorySharedPreferences())
        val crashStore = CrashRecoveryStore(InMemoryCrashRecoveryBacking())
        val logger = EventLogger(
            logsDir = tempFolder.newFolder(),
            codec = NoOpCodec(),
            startAsyncLoad = false
        )
        val clock = FakeClock()
        val delayer = FakeDelayer(clock)
        val probe = FakeProbeProvider()
        val telemetry = FakeTelemetryProvider()
        val radio = FakeRadioExecutor()
        val alerts = mutableListOf<Pair<String, String>>()

        val engine = WatchdogEngine(
            probe = probe,
            telemetry = telemetry,
            radio = radio,
            configStore = configStore,
            crashStore = crashStore,
            logger = logger,
            clock = clock,
            delayer = delayer,
            onAlert = { title, body -> alerts.add(title to body) },
            dispatcher = dispatcher
        )
        return TestHarness(engine, configStore, crashStore, logger, clock, delayer, probe, telemetry, radio, alerts)
    }

    private data class TestHarness(
        val engine: WatchdogEngine,
        val configStore: ConfigStore,
        val crashStore: CrashRecoveryStore,
        val logger: EventLogger,
        val clock: FakeClock,
        val delayer: FakeDelayer,
        val probe: FakeProbeProvider,
        val telemetry: FakeTelemetryProvider,
        val radio: FakeRadioExecutor,
        val alerts: MutableList<Pair<String, String>>
    ) {
        fun shutdown() {
            engine.stop()
            logger.shutdown()
        }
    }

    private fun snapshot(
        wifiConnected: Boolean = false,
        wifiValidated: Boolean = false,
        mobileDataEnabled: Boolean = true,
        airplaneModeOn: Boolean = false,
        vpnActive: Boolean = false,
        callActive: Boolean = false,
        voipAudioActive: Boolean = false,
        screenInteractive: Boolean = true,
        networkGenLabel: String = "5G NR",
        activeDataSubId: Int = 1,
        ip: String? = "10.0.0.1",
        tower: CellTowerInfo? = CellTowerInfo(pci = 100, rsrpDbm = -95, sinrDb = 10, earfcn = 1300, cellTech = "LTE"),
        isCarMode: Boolean = false,
        isMovingPci: Boolean = false
    ) = DeviceSnapshot(
        wifiConnected = wifiConnected,
        wifiValidated = wifiValidated,
        cellularAvailable = true,
        mobileDataEnabled = mobileDataEnabled,
        airplaneModeOn = airplaneModeOn,
        vpnActive = vpnActive,
        callActive = callActive,
        voipAudioActive = voipAudioActive,
        screenInteractive = screenInteractive,
        deviceLocked = false,
        carrierName = "Carrier",
        simSlotLabel = "SIM 1 - Carrier",
        activeDataSubId = activeDataSubId,
        networkGenLabel = networkGenLabel,
        signalDbm = tower?.rsrpDbm,
        signalLevel = 3,
        hasReadPhoneState = true,
        hasLocationPermission = true,
        localCellularIp = ip,
        towerInfo = tower,
        isCarMode = isCarMode,
        isMovingPci = isMovingPci
    )

    private fun probeResult(
        outcome: ProbeOutcome,
        latencyMs: Long? = 120L,
        detail: String = outcome.label
    ) = ProbeResult(
        outcome = outcome,
        latencyMs = latencyMs,
        httpCode = if (outcome == ProbeOutcome.HEALTHY) 204 else null,
        endpoint = "http://connectivitycheck.gstatic.com/generate_204",
        detail = detail
    )

    private class FakeClock : Clock {
        var now: Long = 1_700_000_000_000L
        override fun nowMs(): Long = now
    }

    private class FakeDelayer(private val clock: FakeClock) : Delayer {
        val recordedDelays = mutableListOf<Long>()
        var onDelay: ((Long) -> Unit)? = null
        var blockLongDelays: Boolean = false

        override suspend fun delayMs(ms: Long) {
            recordedDelays.add(ms)
            if (blockLongDelays && ms >= 60_000L) {
                kotlinx.coroutines.awaitCancellation()
            }
            clock.now += ms
            onDelay?.invoke(ms)
        }
    }

    private class FakeProbeProvider : ProbeProvider {
        private val queue = ArrayDeque<ProbeResult>()
        var defaultResult: ProbeResult = ProbeResult(
            outcome = ProbeOutcome.HEALTHY,
            latencyMs = 40L,
            httpCode = 204,
            endpoint = null,
            detail = "OK"
        )
        var callCount: Int = 0

        fun queue(vararg results: ProbeResult) {
            results.forEach(queue::addLast)
        }

        override suspend fun probe(): ProbeResult {
            callCount++
            return if (queue.isNotEmpty()) queue.removeFirst() else defaultResult
        }
    }

    private class FakeTelemetryProvider : TelemetryProvider {
        private val queue = ArrayDeque<DeviceSnapshot>()
        var defaultSnapshot: DeviceSnapshot = DeviceSnapshot(
            wifiConnected = false,
            wifiValidated = false,
            cellularAvailable = true,
            mobileDataEnabled = true,
            airplaneModeOn = false,
            vpnActive = false,
            callActive = false,
            voipAudioActive = false,
            screenInteractive = true,
            deviceLocked = false,
            carrierName = "Carrier",
            simSlotLabel = "SIM 1",
            activeDataSubId = 1,
            networkGenLabel = "5G NR",
            signalDbm = -95,
            signalLevel = 3,
            hasReadPhoneState = true,
            hasLocationPermission = true,
            localCellularIp = "10.0.0.1",
            towerInfo = null,
            isCarMode = false,
            isMovingPci = false
        )

        fun queue(vararg snapshots: DeviceSnapshot) {
            snapshots.forEach(queue::addLast)
        }

        override fun snapshot(): DeviceSnapshot {
            return if (queue.isNotEmpty()) queue.removeFirst() else defaultSnapshot
        }
    }

    private class FakeRadioExecutor : RadioExecutor {
        var backend: ActiveBackend = ActiveBackend.SELF_DAEMON
        var ensureDataSuccess: Boolean = true
        var ensureAirplaneSuccess: Boolean = true
        var toggleRequiresUnlockFirst: Boolean = false
        var cycleRequiresUnlockFirst: Boolean = false
        var throwCancellationInToggle: Boolean = false

        var dataToggleCount: Int = 0
        var airplaneCycleCount: Int = 0
        var ensureDataCalls: Int = 0
        var ensureAirplaneCalls: Int = 0
        val networkModeCalls = mutableListOf<Pair<NetworkModeTarget, Int>>()
        val privateDnsCalls = mutableListOf<Pair<String, String>>()

        override fun activeBackend(): ActiveBackend = backend
        override fun isAvailable(): Boolean = backend != ActiveBackend.ASSISTANT_ONLY

        override suspend fun toggleMobileData(disableSec: Int): RadioActionResult {
            dataToggleCount++
            if (throwCancellationInToggle) {
                throw CancellationException("simulated cancellation")
            }
            if (toggleRequiresUnlockFirst) {
                toggleRequiresUnlockFirst = false
                return RadioActionResult(
                    success = false,
                    backend = backend,
                    requiresUnlock = true,
                    detail = "Screen locked"
                )
            }
            return RadioActionResult(true, backend, detail = "Data cycled (${disableSec}s)")
        }

        override suspend fun switchNetworkMode(target: NetworkModeTarget, subId: Int): RadioActionResult {
            networkModeCalls.add(target to subId)
            return RadioActionResult(true, backend, detail = "Mode ${target.name} applied")
        }

        override suspend fun cycleAirplaneMode(waitSec: Int): RadioActionResult {
            airplaneCycleCount++
            if (cycleRequiresUnlockFirst) {
                cycleRequiresUnlockFirst = false
                return RadioActionResult(
                    success = false,
                    backend = backend,
                    requiresUnlock = true,
                    detail = "Screen locked"
                )
            }
            return RadioActionResult(true, backend, detail = "Airplane cycle (${waitSec}s)")
        }

        override suspend fun applyPrivateDns(mode: String, specifier: String): RadioActionResult {
            privateDnsCalls.add(mode to specifier)
            return RadioActionResult(true, backend, detail = "DNS applied: $mode $specifier")
        }

        override suspend fun ensureDataEnabled(): RadioActionResult {
            ensureDataCalls++
            return RadioActionResult(ensureDataSuccess, backend, detail = "ensureData=$ensureDataSuccess")
        }

        override suspend fun ensureAirplaneDisabled(): RadioActionResult {
            ensureAirplaneCalls++
            return RadioActionResult(ensureAirplaneSuccess, backend, detail = "ensureAirplane=$ensureAirplaneSuccess")
        }
    }

    private class NoOpCodec : LogLineCodec {
        override fun encode(entry: LogEntry): String = entry.message
        override fun decode(line: String): LogEntry? = null
    }

    private class InMemoryCrashRecoveryBacking : CrashRecoveryBacking {
        private var current = CrashRecoveryStore.EMPTY_STATE
        override fun writeSync(state: CrashRecoveryState): Boolean {
            current = state
            return true
        }
        override fun read(): CrashRecoveryState = current
        override fun clearSync(): Boolean {
            current = CrashRecoveryStore.EMPTY_STATE
            return true
        }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                return true
            }
            override fun apply() {
                commit()
            }
        }
    }
}
