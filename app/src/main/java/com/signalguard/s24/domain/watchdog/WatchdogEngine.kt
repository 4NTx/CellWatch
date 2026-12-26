package com.signalguard.s24.domain.watchdog

import com.signalguard.s24.data.ConfigStore
import com.signalguard.s24.data.CrashRecoveryStore
import com.signalguard.s24.data.EventLogger
import com.signalguard.s24.domain.model.ActiveBackend
import com.signalguard.s24.domain.model.CellTowerInfo
import com.signalguard.s24.domain.model.DeviceSnapshot
import com.signalguard.s24.domain.model.NetworkModeTarget
import com.signalguard.s24.domain.model.PRIVATE_DNS_CLOUDFLARE
import com.signalguard.s24.domain.model.PRIVATE_DNS_GOOGLE
import com.signalguard.s24.domain.model.PendingRestore
import com.signalguard.s24.domain.model.ProbeOutcome
import com.signalguard.s24.domain.model.ProbeResult
import com.signalguard.s24.domain.model.RadioActionResult
import com.signalguard.s24.domain.model.WatchdogConfig
import com.signalguard.s24.domain.model.WatchdogPhase
import com.signalguard.s24.domain.model.WatchdogState
import com.signalguard.s24.domain.radio.PciHealthTracker
import com.signalguard.s24.domain.radio.ProbeProvider
import com.signalguard.s24.domain.radio.RadioExecutor
import com.signalguard.s24.domain.radio.TelemetryProvider
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

interface Clock {
    fun nowMs(): Long
}

interface Delayer {
    suspend fun delayMs(ms: Long)
}

class SystemClockImpl : Clock {
    override fun nowMs(): Long = System.currentTimeMillis()
}

class CoroutineDelayer : Delayer {
    override suspend fun delayMs(ms: Long) {
        delay(ms)
    }
}

private enum class WakeReason {
    UNLOCK_RETRY,
    UNLOCK_FRESH_PROBE,
    RESUME
}

/**
 * Coroutine-based cellular connectivity watchdog state machine for CellWatch.
 *
 * Escalation ladder:
 * - Level 0.5: Configured Private DNS (Cloudflare or Google) when DNS fails while IP probe succeeds.
 * - Level 1: Mobile data toggle with PDN IP and PCI renewal verification.
 * - Level 2: Network mode renegotiation (defaults to LTE Only; bounces via 5G+LTE when already on 4G).
 * - Level 2.5 (opt-in): Safe 3G fallback test (15s) with automatic rollback on failure.
 * - Level 3: Airplane mode cycle with synchronous crash-recovery persistence.
 */
class WatchdogEngine(
    private val probe: ProbeProvider,
    private val telemetry: TelemetryProvider,
    private val radio: RadioExecutor,
    private val configStore: ConfigStore,
    private val crashStore: CrashRecoveryStore,
    private val logger: EventLogger,
    private val clock: Clock = SystemClockImpl(),
    private val delayer: Delayer = CoroutineDelayer(),
    private val onAlert: (title: String, body: String) -> Unit = { _, _ -> },
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    val pciHealthTracker: PciHealthTracker = PciHealthTracker()
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lifecycleLock = Any()
    private val radioMutex = Mutex()
    private val wakeChannel = Channel<WakeReason>(Channel.CONFLATED)

    private var watchdogJob: Job? = null

    @Volatile
    private var lastProbeTimestampMs: Long = 0L

    @Volatile
    private var lastDnsAlertEpochMs: Long? = null

    @Volatile
    private var pendingUnlockRetry: Boolean = false

    private val _state = MutableStateFlow(
        WatchdogState(
            enabled = false,
            phase = WatchdogPhase.IDLE,
            activeBackend = radio.activeBackend(),
            lastProbe = null,
            lastSnapshot = null,
            consecutiveFailures = 0,
            maxConsecutiveFailures = configStore.current.maxConsecutiveFailures,
            nextActionEpochMs = null,
            statusMessage = "Watchdog idle",
            totalRecoveries = 0,
            successfulRecoveries = 0,
            activeIntervalMin = configStore.current.checkIntervalMin,
            strikeThreshold = WatchdogPolicy.NORMAL_STRIKE_THRESHOLD,
            topPciRecords = pciHealthTracker.snapshot()
        )
    )
    val state: StateFlow<WatchdogState> = _state.asStateFlow()

    /**
     * Starts the main watchdog loop (idempotent if already active).
     */
    fun start() {
        synchronized(lifecycleLock) {
            if (watchdogJob?.isActive == true) {
                return
            }
            val config = configStore.current
            pendingUnlockRetry = false
            while (wakeChannel.tryReceive().isSuccess) {
                // Discard stale wake signals queued before loop startup.
            }
            _state.update { current ->
                current.copy(
                    enabled = true,
                    phase = WatchdogPhase.MONITORING,
                    activeBackend = radio.activeBackend(),
                    maxConsecutiveFailures = config.maxConsecutiveFailures,
                    nextActionEpochMs = null,
                    statusMessage = "Monitoring started",
                    activeIntervalMin = config.checkIntervalMin
                )
            }
            logger.info(TAG, "Watchdog started (backend=${radio.activeBackend().label}).")
            watchdogJob = scope.launch {
                runWatchdogLoop()
            }
        }
    }

    /**
     * Stops the monitoring loop without interrupting in-flight NonCancellable radio restores.
     */
    fun stop() {
        synchronized(lifecycleLock) {
            val job = watchdogJob
            watchdogJob = null
            job?.cancel()
            pendingUnlockRetry = false
            _state.update { current ->
                current.copy(
                    enabled = false,
                    phase = WatchdogPhase.IDLE,
                    activeBackend = radio.activeBackend(),
                    nextActionEpochMs = null,
                    statusMessage = "Watchdog stopped"
                )
            }
            logger.info(TAG, "Watchdog stopped.")
        }
    }

    /**
     * Clears the safe-pause circuit breaker and schedules an immediate check.
     */
    fun resumeFromSafePause() {
        val current = _state.value
        val wasPaused = current.phase == WatchdogPhase.SAFE_PAUSED
        if (!wasPaused && current.consecutiveFailures == 0) {
            return
        }
        pendingUnlockRetry = false
        _state.update { st ->
            st.copy(
                phase = if (st.enabled) WatchdogPhase.MONITORING else WatchdogPhase.IDLE,
                activeBackend = radio.activeBackend(),
                consecutiveFailures = 0,
                nextActionEpochMs = null,
                statusMessage = if (st.enabled) {
                    "Resumed manually - checking connection"
                } else {
                    "Failure counter reset"
                }
            )
        }
        logger.info(TAG, "Safe pause cleared manually; resuming monitoring.")
        if (current.enabled) {
            wakeChannel.trySend(WakeReason.RESUME)
        }
    }

    /**
     * Invoked on ACTION_USER_PRESENT.
     * - If a retry is waiting on unlock while enabled, resumes recovery immediately.
     * - Otherwise, if enabled in MONITORING and the last probe was >= 30s ago, triggers a fresh probe.
     */
    fun onDeviceUnlocked() {
        val current = _state.value
        if (current.phase == WatchdogPhase.WAITING_UNLOCK || pendingUnlockRetry) {
            pendingUnlockRetry = false
            if (!current.enabled) {
                while (wakeChannel.tryReceive().isSuccess) {
                    // Prevent stale wake reasons while watchdog is disabled.
                }
                _state.update { st ->
                    if (st.phase == WatchdogPhase.WAITING_UNLOCK) {
                        st.copy(
                            phase = WatchdogPhase.IDLE,
                            activeBackend = radio.activeBackend(),
                            nextActionEpochMs = null,
                            statusMessage = "Watchdog stopped"
                        )
                    } else {
                        st
                    }
                }
                return
            }
            logger.info(TAG, "Device unlocked - resuming pending recovery.")
            wakeChannel.trySend(WakeReason.UNLOCK_RETRY)
            return
        }
        if (!current.enabled || current.phase != WatchdogPhase.MONITORING) {
            return
        }
        val elapsedMs = clock.nowMs() - lastProbeTimestampMs
        if (lastProbeTimestampMs == 0L || elapsedMs >= UNLOCK_MIN_PROBE_GAP_MS) {
            logger.info(TAG, "Device unlocked - triggering immediate probe.")
            wakeChannel.trySend(WakeReason.UNLOCK_FRESH_PROBE)
        }
    }

    /**
     * Restores radio state interrupted by a process kill or crash.
     * Clears [CrashRecoveryStore] only after restoration confirms success.
     */
    suspend fun recoverPendingRadioStateIfNeeded() {
        radioMutex.withLock {
            val pending = crashStore.readPending()
            if (pending.pending == PendingRestore.NONE) {
                return
            }

            try {
                when (pending.pending) {
                    PendingRestore.ENABLE_MOBILE_DATA -> {
                        logger.warn(
                            TAG,
                            "Pending crash recovery detected: re-enabling mobile data (${pending.reason})."
                        )
                        val result = radio.ensureDataEnabled()
                        if (result.success) {
                            crashStore.clear()
                            logger.recovery(TAG, "Mobile data restored after restart: ${result.detail}")
                        } else {
                            logger.warn(
                                TAG,
                                "Failed to restore mobile data (keeping pending flag): ${result.detail}"
                            )
                        }
                    }

                    PendingRestore.DISABLE_AIRPLANE_MODE -> {
                        logger.warn(
                            TAG,
                            "Pending crash recovery detected: disabling airplane mode (${pending.reason})."
                        )
                        val result = radio.ensureAirplaneDisabled()
                        if (result.success) {
                            crashStore.clear()
                            logger.recovery(TAG, "Airplane mode disabled after restart: ${result.detail}")
                        } else {
                            logger.warn(
                                TAG,
                                "Failed to disable airplane mode (keeping pending flag): ${result.detail}"
                            )
                        }
                    }

                    PendingRestore.RESTORE_NETWORK_MODE -> {
                        val target = NetworkModeTarget.entries
                            .firstOrNull { it.legacyMode == pending.originalNetworkMode }
                            ?: NetworkModeTarget.LTE_ONLY
                        logger.warn(
                            TAG,
                            "Pending crash recovery detected: restoring network mode to ${target.label} (${pending.reason})."
                        )
                        val result = radio.switchNetworkMode(target, pending.originalSubId)
                        if (result.success) {
                            crashStore.clear()
                            logger.recovery(TAG, "Network mode restored after restart: ${result.detail}")
                        } else {
                            logger.warn(
                                TAG,
                                "Failed to restore network mode (keeping pending flag): ${result.detail}"
                            )
                        }
                    }

                    PendingRestore.NONE -> Unit
                }
            } catch (ce: CancellationException) {
                throw ce
            }
        }
    }

    fun effectiveIntervalMin(snapshot: DeviceSnapshot, config: WatchdogConfig): Int =
        WatchdogPolicy.effectiveIntervalMin(snapshot, config)

    fun effectiveStrikeThreshold(snapshot: DeviceSnapshot, config: WatchdogConfig): Pair<Int, Long> =
        WatchdogPolicy.effectiveStrikeThreshold(snapshot, config)

    fun checkPreconditions(snapshot: DeviceSnapshot, config: WatchdogConfig): ProbeOutcome? =
        WatchdogPolicy.checkPreconditions(snapshot, config)

    suspend fun runManualProbe(): ProbeResult {
        val config = configStore.current
        val snapshot = telemetry.snapshot()
        val intervalMin = WatchdogPolicy.effectiveIntervalMin(snapshot, config)
        val (strikes, _) = WatchdogPolicy.effectiveStrikeThreshold(snapshot, config)
        val result = probe.probe()
        lastProbeTimestampMs = clock.nowMs()
        recordProbeForPci(snapshot, result)
        _state.update { st ->
            st.copy(
                activeBackend = radio.activeBackend(),
                lastProbe = result,
                lastSnapshot = snapshot,
                activeIntervalMin = intervalMin,
                strikeThreshold = strikes,
                statusMessage = "Manual probe: ${result.outcome.label}",
                topPciRecords = pciHealthTracker.snapshot()
            )
        }
        logger.info(TAG, "Manual probe completed: ${result.outcome.label} (${result.detail})")
        return result
    }

    suspend fun runManualLevel1(): RadioActionResult = radioMutex.withLock {
        val backend = radio.activeBackend()
        if (backend == ActiveBackend.ASSISTANT_ONLY) {
            val detail = "Permission required - enable Accessibility or start the ADB Daemon, or toggle mobile data manually."
            logger.warn(TAG, "[Manual L1] $detail")
            return@withLock RadioActionResult(
                success = false,
                backend = backend,
                detail = detail
            )
        }

        val previousPhase = _state.value.phase
        val beforeSnap = telemetry.snapshot()
        updatePhase(WatchdogPhase.RECOVERING_L1, "Manual L1: cycling mobile data...")
        val result = executeLevel1Toggle(reason = "Manual L1")
        if (result.success && !result.requiresUnlock) {
            delayer.delayMs(MANUAL_L1_SETTLE_DELAY_MS)
        }
        val afterSnap = telemetry.snapshot()
        logTowerAndIpDiff(
            stage = "Manual L1",
            beforeTower = beforeSnap.towerInfo,
            afterTower = afterSnap.towerInfo,
            beforeIp = beforeSnap.localCellularIp,
            afterIp = afterSnap.localCellularIp
        )
        if (result.requiresUnlock) {
            if (_state.value.enabled) {
                pendingUnlockRetry = true
                updatePhase(WatchdogPhase.WAITING_UNLOCK, "Awaiting unlock to cycle mobile data")
            } else {
                pendingUnlockRetry = false
                restorePhaseAfterManual(previousPhase, afterSnap, result.detail)
            }
        } else {
            restorePhaseAfterManual(previousPhase, afterSnap, result.detail)
        }
        result
    }

    suspend fun runManualLevel2(): RadioActionResult = radioMutex.withLock {
        val backend = radio.activeBackend()
        if (!backend.supportsNetworkModeSwitch) {
            val detail = "Network mode switching requires the ADB Daemon backend."
            logger.warn(TAG, "[Manual L2] $detail")
            return@withLock RadioActionResult(
                success = false,
                backend = backend,
                detail = detail
            )
        }

        val config = configStore.current
        val previousPhase = _state.value.phase
        val beforeSnap = telemetry.snapshot()
        updatePhase(
            WatchdogPhase.RECOVERING_L2,
            "Manual L2: applying ${config.level2Target.label}..."
        )
        val result = executeLevel2Switch(
            snapshot = beforeSnap,
            target = config.level2Target,
            stage = "Manual L2"
        )
        val afterSnap = telemetry.snapshot()
        logTowerAndIpDiff(
            stage = "Manual L2",
            beforeTower = beforeSnap.towerInfo,
            afterTower = afterSnap.towerInfo,
            beforeIp = beforeSnap.localCellularIp,
            afterIp = afterSnap.localCellularIp
        )
        restorePhaseAfterManual(previousPhase, afterSnap, result.detail)
        result
    }

    suspend fun runManualLevel3(): RadioActionResult = radioMutex.withLock {
        val backend = radio.activeBackend()
        if (backend == ActiveBackend.ASSISTANT_ONLY) {
            val detail = "Permission required - enable Accessibility or start the ADB Daemon, or toggle airplane mode manually."
            logger.warn(TAG, "[Manual L3] $detail")
            return@withLock RadioActionResult(
                success = false,
                backend = backend,
                detail = detail
            )
        }

        val config = configStore.current
        val previousPhase = _state.value.phase
        val beforeSnap = telemetry.snapshot()
        updatePhase(
            WatchdogPhase.RECOVERING_L3,
            "Manual L3: airplane mode cycle (${config.airplaneWaitSec}s)..."
        )
        val result = executeLevel3Cycle(waitSec = config.airplaneWaitSec, reason = "Manual L3")
        if (result.success && !result.requiresUnlock) {
            delayer.delayMs(MANUAL_L3_SETTLE_DELAY_MS)
        }
        val afterSnap = telemetry.snapshot()
        logTowerAndIpDiff(
            stage = "Manual L3",
            beforeTower = beforeSnap.towerInfo,
            afterTower = afterSnap.towerInfo,
            beforeIp = beforeSnap.localCellularIp,
            afterIp = afterSnap.localCellularIp
        )
        if (result.requiresUnlock) {
            if (_state.value.enabled) {
                pendingUnlockRetry = true
                updatePhase(WatchdogPhase.WAITING_UNLOCK, "Awaiting unlock for airplane mode cycle")
            } else {
                pendingUnlockRetry = false
                restorePhaseAfterManual(previousPhase, afterSnap, result.detail)
            }
        } else {
            restorePhaseAfterManual(previousPhase, afterSnap, result.detail)
        }
        result
    }

    suspend fun runSafe3gTest(): RadioActionResult = radioMutex.withLock {
        val backend = radio.activeBackend()
        if (!backend.supportsNetworkModeSwitch) {
            val detail = "Safe 3G test requires the ADB Daemon backend."
            logger.warn(TAG, "[Safe 3G] $detail")
            return@withLock RadioActionResult(
                success = false,
                backend = backend,
                detail = detail
            )
        }

        val beforeSnap = telemetry.snapshot()
        if (beforeSnap.callActive || beforeSnap.voipAudioActive) {
            val detail = "Safe 3G test aborted: active call or VoIP audio."
            logger.warn(TAG, "[Safe 3G] $detail")
            return@withLock RadioActionResult(
                success = false,
                backend = backend,
                detail = detail
            )
        }

        val config = configStore.current
        val previousPhase = _state.value.phase
        updatePhase(
            WatchdogPhase.RECOVERING_L2,
            "Safe 3G test: evaluating 3G for 15s (auto-rollback on failure)..."
        )
        val outcome = executeSafe3gTest(
            beforeSnap = beforeSnap,
            config = config,
            stage = "Safe 3G"
        )
        _state.update { st ->
            st.copy(
                lastProbe = outcome.probeResult ?: st.lastProbe,
                lastSnapshot = outcome.afterSnapshot,
                topPciRecords = pciHealthTracker.snapshot()
            )
        }
        restorePhaseAfterManual(previousPhase, outcome.afterSnapshot, outcome.actionResult.detail)
        outcome.actionResult
    }

    suspend fun launchBandMenu(): RadioActionResult {
        val result = radio.launchBandMenu()
        if (result.success) {
            logger.info(TAG, "[Radio Menu] ${result.detail}")
        } else {
            logger.warn(TAG, "[Radio Menu] ${result.detail}")
        }
        _state.update { st ->
            st.copy(
                activeBackend = radio.activeBackend(),
                statusMessage = result.detail
            )
        }
        return result
    }

    fun buildFieldDiagnosticReport(
        appVersionName: String,
        appVersionCode: Int,
        androidRelease: String,
        deviceModel: String
    ): String {
        val currentState = _state.value
        val snap = currentState.lastSnapshot
        val tower = snap?.towerInfo
        val lastProbe = currentState.lastProbe
        val pciRecords = pciHealthTracker.snapshot(limit = PciHealthTracker.MAX_ENTRIES)
        val recentLogs = logger.entries.value.takeLast(DIAGNOSTIC_LOG_LIMIT)
        val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

        val sb = StringBuilder(4096)
        sb.appendLine("=== CellWatch Diagnostic Report ===")
        sb.appendLine("Generated: ${formatter.format(Date(clock.nowMs()))}")
        sb.appendLine("Version: v$appVersionName ($appVersionCode)")
        sb.appendLine("Device: $deviceModel | Android $androidRelease")
        sb.appendLine("Backend: ${currentState.activeBackend.label}")
        sb.appendLine("Phase: ${currentState.phase.label} | Enabled: ${if (currentState.enabled) "YES" else "NO"}")
        sb.appendLine("Recoveries: ${currentState.successfulRecoveries} OK / ${currentState.totalRecoveries} total")
        sb.appendLine()
        sb.appendLine("--- Cellular Telemetry ---")
        if (snap != null) {
            val carrierLine = if (
                snap.carrierName.isNotBlank() &&
                snap.simSlotLabel.isNotBlank() &&
                !snap.simSlotLabel.contains(snap.carrierName, ignoreCase = true)
            ) {
                "${snap.carrierName} | ${snap.simSlotLabel}"
            } else {
                snap.simSlotLabel.ifBlank { snap.carrierName }
            }
            sb.appendLine("Carrier / SIM: $carrierLine (subId=${snap.activeDataSubId})")
            sb.appendLine("Network: ${snap.networkGenLabel} | PDN IP: ${snap.localCellularIp ?: "--"}")
            val bandDisplay = tower?.bandLabel ?: tower?.bandCode ?: "--"
            sb.appendLine("Band: $bandDisplay | EARFCN/NRARFCN: ${tower?.earfcn?.toString() ?: "--"} | Tech: ${tower?.cellTech ?: "--"}")
            sb.appendLine(
                "PCI: ${tower?.pci?.toString() ?: "--"} | " +
                    "RSRP: ${tower?.rsrpDbm?.let { "$it dBm" } ?: "--"} | " +
                    "SINR: ${tower?.sinrDb?.let { "$it dB" } ?: "--"}"
            )
            val congestionStatus = if (tower?.isLowBandCongested == true) {
                "YES (Low-band congestion: RSRP > -100 dBm and SINR <= 0 dB)"
            } else {
                "NO"
            }
            sb.appendLine("Low-Band Congestion: $congestionStatus")
        } else {
            sb.appendLine("No telemetry captured yet.")
        }
        sb.appendLine(
            "Last Probe: ${lastProbe?.outcome?.label ?: "--"} | " +
                "Latency: ${formatLatency(lastProbe?.latencyMs)} | " +
                "Detail: ${lastProbe?.detail ?: "--"}"
        )
        sb.appendLine()
        sb.appendLine("--- Band / PCI Health (${pciRecords.size}) ---")
        if (pciRecords.isEmpty()) {
            sb.appendLine("No PCI history yet.")
        } else {
            sb.appendLine("BAND | PCI | OK | FAIL | LATENCY | LAST SEEN")
            for (rec in pciRecords) {
                val lat = rec.lastLatencyMs?.let { "${it}ms" } ?: "--"
                val seen = formatter.format(Date(rec.lastSeenMs))
                sb.appendLine("${rec.bandCode} | ${rec.pci} | ${rec.okCount} | ${rec.failCount} | $lat | $seen")
            }
        }
        sb.appendLine()
        sb.appendLine("--- Recent Logs (${recentLogs.size}) ---")
        if (recentLogs.isEmpty()) {
            sb.appendLine("No log entries available.")
        } else {
            for (entry in recentLogs) {
                val ts = formatter.format(Date(entry.timestampMs))
                sb.append('[')
                    .append(ts)
                    .append("] [")
                    .append(entry.level.name)
                    .append("] [")
                    .append(entry.tag)
                    .append("] ")
                    .appendLine(entry.message)
            }
        }
        return sb.toString()
    }

    suspend fun applyPrivateDns(
        hostname: String = configStore.current.privateDnsHostname
    ): RadioActionResult = radioMutex.withLock {
        val targetHost = sanitizePrivateDnsHostname(hostname)
        val provider = privateDnsProviderName(targetHost)
        val result = radio.applyPrivateDns(PRIVATE_DNS_MODE_HOSTNAME, targetHost)
        if (result.success) {
            logger.recovery(TAG, "Private DNS ($provider) enabled: ${result.detail}")
        } else {
            logger.warn(TAG, "Failed to enable Private DNS ($provider): ${result.detail}")
        }
        _state.update { st ->
            st.copy(
                activeBackend = radio.activeBackend(),
                statusMessage = result.detail
            )
        }
        result
    }

    suspend fun restoreAutoPrivateDns(): RadioActionResult = radioMutex.withLock {
        val result = radio.applyPrivateDns(PRIVATE_DNS_MODE_OPPORTUNISTIC, "")
        if (result.success) {
            logger.info(TAG, "Private DNS restored to automatic: ${result.detail}")
        } else {
            logger.warn(TAG, "Failed to restore automatic Private DNS: ${result.detail}")
        }
        _state.update { st ->
            st.copy(
                activeBackend = radio.activeBackend(),
                statusMessage = result.detail
            )
        }
        result
    }

    private suspend fun runWatchdogLoop() {
        try {
            recoverPendingRadioStateIfNeeded()
            while (currentCoroutineContext().isActive) {
                val currentPhase = _state.value.phase
                if (currentPhase == WatchdogPhase.SAFE_PAUSED ||
                    currentPhase == WatchdogPhase.WAITING_UNLOCK
                ) {
                    val wake = wakeChannel.receive()
                    val shouldContinue = when (currentPhase) {
                        WatchdogPhase.WAITING_UNLOCK ->
                            wake == WakeReason.UNLOCK_RETRY || wake == WakeReason.RESUME
                        WatchdogPhase.SAFE_PAUSED ->
                            wake == WakeReason.RESUME
                        else -> false
                    }
                    if (shouldContinue) {
                        _state.update { st ->
                            st.copy(
                                phase = WatchdogPhase.MONITORING,
                                activeBackend = radio.activeBackend(),
                                nextActionEpochMs = null,
                                statusMessage = if (currentPhase == WatchdogPhase.WAITING_UNLOCK) {
                                    "Resuming check after unlock"
                                } else {
                                    "Monitoring resumed"
                                }
                            )
                        }
                    }
                    continue
                }

                val waitMs = runSingleCycle()
                val wakePhase = _state.value.phase
                if (wakePhase == WatchdogPhase.SAFE_PAUSED ||
                    wakePhase == WatchdogPhase.WAITING_UNLOCK
                ) {
                    continue
                }

                if (waitMs > 0L) {
                    _state.update { st ->
                        st.copy(nextActionEpochMs = clock.nowMs() + waitMs)
                    }
                    waitForNextTick(waitMs)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            logger.error(TAG, "Unexpected error in watchdog loop: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private suspend fun runSingleCycle(): Long {
        val config = configStore.current
        val initialSnapshot = telemetry.snapshot()
        val intervalMin = WatchdogPolicy.effectiveIntervalMin(initialSnapshot, config)
        val intervalMs = intervalMin * WatchdogPolicy.MS_PER_MINUTE
        val (strikes, gapMs) = WatchdogPolicy.effectiveStrikeThreshold(initialSnapshot, config)

        _state.update { st ->
            st.copy(
                activeBackend = radio.activeBackend(),
                maxConsecutiveFailures = config.maxConsecutiveFailures,
                activeIntervalMin = intervalMin,
                strikeThreshold = strikes,
                lastSnapshot = initialSnapshot
            )
        }

        val initialSkip = WatchdogPolicy.checkPreconditions(initialSnapshot, config)
        if (initialSkip != null) {
            recordSkip(initialSkip, initialSnapshot, intervalMin, strikes)
            return intervalMs
        }

        val firstProbe = probe.probe()
        lastProbeTimestampMs = clock.nowMs()
        recordProbeForPci(initialSnapshot, firstProbe)

        if (firstProbe.outcome.isHealthy) {
            recordHealthy(firstProbe, initialSnapshot, intervalMin, strikes)
            return intervalMs
        }

        if (firstProbe.outcome.isSkipped) {
            recordSkip(firstProbe.outcome, initialSnapshot, intervalMin, strikes, firstProbe)
            return intervalMs
        }

        var lastFailureProbe = firstProbe
        var lastFailureSnapshot = initialSnapshot
        val mobilityActive = config.mobilityProtection &&
            (initialSnapshot.isCarMode || initialSnapshot.isMovingPci)

        _state.update { st ->
            st.copy(
                phase = WatchdogPhase.CONFIRMING_FAILURE,
                lastProbe = firstProbe,
                lastSnapshot = initialSnapshot,
                nextActionEpochMs = null,
                statusMessage = if (mobilityActive) {
                    "Confirming failure (1/$strikes - mobility)"
                } else {
                    "Confirming failure (1/$strikes)"
                },
                topPciRecords = pciHealthTracker.snapshot()
            )
        }
        logger.warn(
            TAG,
            if (mobilityActive) {
                "Possible drop (1/$strikes, mobility protection, gap=${gapMs / 1000L}s): " +
                    "${firstProbe.outcome.label} (${firstProbe.detail})"
            } else {
                "Possible drop (1/$strikes, gap=${gapMs / 1000L}s): " +
                    "${firstProbe.outcome.label} (${firstProbe.detail})"
            }
        )

        for (attempt in 2..strikes) {
            delayer.delayMs(gapMs)

            val confirmSnapshot = telemetry.snapshot()
            val confirmSkip = WatchdogPolicy.checkPreconditions(confirmSnapshot, config)
            if (confirmSkip != null) {
                logger.info(
                    TAG,
                    "Escalation aborted on confirmation $attempt/$strikes: ${confirmSkip.label}."
                )
                recordSkip(confirmSkip, confirmSnapshot, intervalMin, strikes)
                return intervalMs
            }

            val confirmProbe = probe.probe()
            lastProbeTimestampMs = clock.nowMs()
            recordProbeForPci(confirmSnapshot, confirmProbe)

            if (confirmProbe.outcome.isHealthy) {
                logger.info(
                    TAG,
                    "Transient drop recovered on confirmation $attempt/$strikes " +
                        "(${formatLatency(confirmProbe.latencyMs)}). Escalation aborted."
                )
                recordHealthy(confirmProbe, confirmSnapshot, intervalMin, strikes)
                return intervalMs
            }

            if (confirmProbe.outcome.isSkipped) {
                logger.info(
                    TAG,
                    "Escalation aborted on confirmation $attempt/$strikes: ${confirmProbe.outcome.label}."
                )
                recordSkip(confirmProbe.outcome, confirmSnapshot, intervalMin, strikes, confirmProbe)
                return intervalMs
            }

            lastFailureProbe = confirmProbe
            lastFailureSnapshot = confirmSnapshot
            _state.update { st ->
                st.copy(
                    phase = WatchdogPhase.CONFIRMING_FAILURE,
                    lastProbe = confirmProbe,
                    lastSnapshot = confirmSnapshot,
                    statusMessage = if (mobilityActive) {
                        "Confirming failure ($attempt/$strikes - mobility)"
                    } else {
                        "Confirming failure ($attempt/$strikes)"
                    },
                    topPciRecords = pciHealthTracker.snapshot()
                )
            }
            logger.warn(
                TAG,
                "Failure confirmation $attempt/$strikes: " +
                    "${confirmProbe.outcome.label} (${confirmProbe.detail})"
            )
        }

        return runEscalationLadder(lastFailureProbe, lastFailureSnapshot, config)
    }

    private suspend fun runEscalationLadder(
        initialProbe: ProbeResult,
        initialSnapshot: DeviceSnapshot,
        config: WatchdogConfig
    ): Long = radioMutex.withLock {
        val normalIntervalMs = WatchdogPolicy.effectiveIntervalMin(initialSnapshot, config) *
            WatchdogPolicy.MS_PER_MINUTE
        val lastFailureOutcome = initialProbe.outcome
        var lastFailureDetail = initialProbe.detail
        var stageBeforeSnapshot = initialSnapshot
        var dnsStandaloneAlertHandled = false

        // Level 0.5: DNS vs routing check and Private DNS fallback
        if (lastFailureOutcome == ProbeOutcome.DNS_FAILED && config.autoFixPrivateDns) {
            val dnsHost = sanitizePrivateDnsHostname(config.privateDnsHostname)
            val dnsProvider = privateDnsProviderName(dnsHost)
            val dnsBackend = radio.activeBackend()
            updatePhase(
                WatchdogPhase.RECOVERING_DNS,
                "Carrier DNS failure - applying $dnsProvider Private DNS..."
            )
            if (dnsBackend.supportsPrivateDnsWrite) {
                logger.recovery(
                    TAG,
                    "[L0.5] Carrier DNS failure detected; applying $dnsProvider Private DNS ($dnsHost)."
                )
                val dnsResult = radio.applyPrivateDns(PRIVATE_DNS_MODE_HOSTNAME, dnsHost)
                if (dnsResult.success) {
                    delayer.delayMs(DNS_SETTLE_DELAY_MS)
                    val afterDnsSnap = telemetry.snapshot()
                    val afterDnsProbe = probe.probe()
                    lastProbeTimestampMs = clock.nowMs()
                    recordProbeForPci(afterDnsSnap, afterDnsProbe)
                    if (afterDnsProbe.outcome.isHealthy) {
                        recordRecoverySuccess(
                            stage = "L0.5",
                            probeResult = afterDnsProbe,
                            snapshot = afterDnsSnap,
                            config = config,
                            message = "Restored via $dnsProvider Private DNS (no modem reset)"
                        )
                        return@withLock WatchdogPolicy.effectiveIntervalMin(afterDnsSnap, config) *
                            WatchdogPolicy.MS_PER_MINUTE
                    }
                    lastFailureDetail = afterDnsProbe.detail
                    stageBeforeSnapshot = afterDnsSnap
                    _state.update { st ->
                        st.copy(
                            lastProbe = afterDnsProbe,
                            lastSnapshot = afterDnsSnap,
                            topPciRecords = pciHealthTracker.snapshot()
                        )
                    }
                    logger.warn(
                        TAG,
                        "[L0.5] Private DNS applied, but probe still failed (${afterDnsProbe.outcome.label})."
                    )
                } else {
                    logger.warn(TAG, "[L0.5] Failed to apply $dnsProvider Private DNS: ${dnsResult.detail}")
                }
            } else {
                logger.warn(
                    TAG,
                    "Carrier DNS failure detected while IP probe succeeded. Configure Private DNS ($dnsHost) in Permissions."
                )
                maybeEmitDnsAlert(dnsHost, dnsProvider)
                if (dnsBackend == ActiveBackend.ASSISTANT_ONLY) {
                    dnsStandaloneAlertHandled = true
                }
            }
        }

        // Re-validate preconditions before Level 1
        val preL1Snapshot = telemetry.snapshot()
        WatchdogPolicy.checkPreconditions(preL1Snapshot, config)?.let { skip ->
            logger.info(TAG, "[L1] Escalation aborted by precondition: ${skip.label}.")
            recordSkip(
                skip,
                preL1Snapshot,
                WatchdogPolicy.effectiveIntervalMin(preL1Snapshot, config),
                _state.value.strikeThreshold
            )
            return@withLock WatchdogPolicy.effectiveIntervalMin(preL1Snapshot, config) *
                WatchdogPolicy.MS_PER_MINUTE
        }
        stageBeforeSnapshot = preL1Snapshot

        val backendBeforeL1 = radio.activeBackend()
        if (backendBeforeL1 == ActiveBackend.ASSISTANT_ONLY) {
            val msg = "Permission required - enable Accessibility or start the ADB Daemon."
            logger.warn(TAG, msg)
            if (!dnsStandaloneAlertHandled) {
                onAlert(
                    "Connectivity drop detected",
                    "Permission required: toggle mobile data manually, or enable Accessibility or ADB Daemon."
                )
            }
            return@withLock handleFullLadderFailure(config, msg)
        }

        // Level 1: Mobile data cycle with PDN IP renewal check
        _state.update { st ->
            st.copy(
                phase = WatchdogPhase.RECOVERING_L1,
                activeBackend = backendBeforeL1,
                totalRecoveries = st.totalRecoveries + 1,
                nextActionEpochMs = null,
                statusMessage = "Level 1: cycling mobile data..."
            )
        }
        val l1Result = executeLevel1Toggle(reason = "L1")
        if (l1Result.requiresUnlock) {
            pendingUnlockRetry = true
            updatePhase(WatchdogPhase.WAITING_UNLOCK, "Awaiting unlock to cycle mobile data")
            logger.warn(TAG, "[L1] Screen locked - awaiting device unlock.")
            onAlert(
                "Unlock required",
                "Unlock your device so CellWatch can cycle mobile data."
            )
            return@withLock 0L
        }

        delayer.delayMs(L1_SETTLE_DELAY_MS)
        val afterL1Snap = telemetry.snapshot()
        logTowerAndIpDiff(
            stage = "L1",
            beforeTower = stageBeforeSnapshot.towerInfo,
            afterTower = afterL1Snap.towerInfo,
            beforeIp = stageBeforeSnapshot.localCellularIp,
            afterIp = afterL1Snap.localCellularIp
        )
        val afterL1Probe = probe.probe()
        lastProbeTimestampMs = clock.nowMs()
        recordProbeForPci(afterL1Snap, afterL1Probe)
        if (afterL1Probe.outcome.isHealthy) {
            recordRecoverySuccess(
                stage = "L1",
                probeResult = afterL1Probe,
                snapshot = afterL1Snap,
                config = config,
                message = "Restored after mobile data cycle (Level 1)",
                incrementTotal = false
            )
            return@withLock WatchdogPolicy.effectiveIntervalMin(afterL1Snap, config) *
                WatchdogPolicy.MS_PER_MINUTE
        }
        lastFailureDetail = afterL1Probe.detail
        stageBeforeSnapshot = afterL1Snap
        _state.update { st ->
            st.copy(
                lastProbe = afterL1Probe,
                lastSnapshot = afterL1Snap,
                topPciRecords = pciHealthTracker.snapshot()
            )
        }
        logger.warn(TAG, "[L1] No recovery (${afterL1Probe.outcome.label}).")

        // Level 2: Network mode switch / LTE bounce
        if (config.enableLevel2 && radio.activeBackend().supportsNetworkModeSwitch) {
            val preL2Snap = telemetry.snapshot()
            WatchdogPolicy.checkPreconditions(preL2Snap, config)?.let { skip ->
                logger.info(TAG, "[L2] Escalation aborted by precondition: ${skip.label}.")
                recordSkip(
                    skip,
                    preL2Snap,
                    WatchdogPolicy.effectiveIntervalMin(preL2Snap, config),
                    _state.value.strikeThreshold
                )
                return@withLock WatchdogPolicy.effectiveIntervalMin(preL2Snap, config) *
                    WatchdogPolicy.MS_PER_MINUTE
            }
            stageBeforeSnapshot = preL2Snap
            updatePhase(
                WatchdogPhase.RECOVERING_L2,
                "Level 2: switching network mode (${config.level2Target.label})..."
            )
            executeLevel2Switch(preL2Snap, config.level2Target, stage = "L2")
            delayer.delayMs(L2_SETTLE_DELAY_MS)
            val afterL2Snap = telemetry.snapshot()
            logTowerAndIpDiff(
                stage = "L2",
                beforeTower = stageBeforeSnapshot.towerInfo,
                afterTower = afterL2Snap.towerInfo,
                beforeIp = stageBeforeSnapshot.localCellularIp,
                afterIp = afterL2Snap.localCellularIp
            )
            val afterL2Probe = probe.probe()
            lastProbeTimestampMs = clock.nowMs()
            recordProbeForPci(afterL2Snap, afterL2Probe)
            if (afterL2Probe.outcome.isHealthy) {
                recordRecoverySuccess(
                    stage = "L2",
                    probeResult = afterL2Probe,
                    snapshot = afterL2Snap,
                    config = config,
                    message = "Restored via ${config.level2Target.label} (Level 2)",
                    incrementTotal = false
                )
                return@withLock WatchdogPolicy.effectiveIntervalMin(afterL2Snap, config) *
                    WatchdogPolicy.MS_PER_MINUTE
            }
            lastFailureDetail = afterL2Probe.detail
            stageBeforeSnapshot = afterL2Snap
            _state.update { st ->
                st.copy(
                    lastProbe = afterL2Probe,
                    lastSnapshot = afterL2Snap,
                    topPciRecords = pciHealthTracker.snapshot()
                )
            }
            logger.warn(TAG, "[L2] No recovery (${afterL2Probe.outcome.label}).")
        }

        // Level 2.5 (opt-in): Safe 3G fallback test before airplane cycle
        if (config.enableSafe3gFallback && radio.activeBackend().supportsNetworkModeSwitch) {
            val pre3gSnap = telemetry.snapshot()
            WatchdogPolicy.checkPreconditions(pre3gSnap, config)?.let { skip ->
                logger.info(TAG, "[L2.5-3G] Escalation aborted by precondition: ${skip.label}.")
                recordSkip(
                    skip,
                    pre3gSnap,
                    WatchdogPolicy.effectiveIntervalMin(pre3gSnap, config),
                    _state.value.strikeThreshold
                )
                return@withLock WatchdogPolicy.effectiveIntervalMin(pre3gSnap, config) *
                    WatchdogPolicy.MS_PER_MINUTE
            }
            stageBeforeSnapshot = pre3gSnap
            updatePhase(
                WatchdogPhase.RECOVERING_L2,
                "Safe 3G test: evaluating 3G fallback for 15s..."
            )
            val safe3gOutcome = executeSafe3gTest(
                beforeSnap = pre3gSnap,
                config = config,
                stage = "L2.5-3G"
            )
            val probe3g = safe3gOutcome.probeResult
            if (probe3g != null && probe3g.outcome.isHealthy) {
                recordRecoverySuccess(
                    stage = "L2.5-3G",
                    probeResult = probe3g,
                    snapshot = safe3gOutcome.afterSnapshot,
                    config = config,
                    message = "Restored via Safe 3G fallback test",
                    incrementTotal = false
                )
                return@withLock WatchdogPolicy.effectiveIntervalMin(safe3gOutcome.afterSnapshot, config) *
                    WatchdogPolicy.MS_PER_MINUTE
            }
            if (probe3g != null) {
                lastFailureDetail = probe3g.detail
            }
            stageBeforeSnapshot = safe3gOutcome.afterSnapshot
            _state.update { st ->
                st.copy(
                    lastProbe = probe3g ?: st.lastProbe,
                    lastSnapshot = safe3gOutcome.afterSnapshot,
                    topPciRecords = pciHealthTracker.snapshot()
                )
            }
            logger.warn(TAG, "[L2.5-3G] No recovery - proceeding to Level 3 (airplane cycle).")
        }

        // Level 3: Full airplane mode cycle
        val preL3Snap = telemetry.snapshot()
        WatchdogPolicy.checkPreconditions(preL3Snap, config)?.let { skip ->
            logger.info(TAG, "[L3] Escalation aborted by precondition: ${skip.label}.")
            recordSkip(
                skip,
                preL3Snap,
                WatchdogPolicy.effectiveIntervalMin(preL3Snap, config),
                _state.value.strikeThreshold
            )
            return@withLock WatchdogPolicy.effectiveIntervalMin(preL3Snap, config) *
                WatchdogPolicy.MS_PER_MINUTE
        }
        stageBeforeSnapshot = preL3Snap
        updatePhase(
            WatchdogPhase.RECOVERING_L3,
            "Level 3: airplane mode cycle (${config.airplaneWaitSec}s)..."
        )
        val l3Result = executeLevel3Cycle(waitSec = config.airplaneWaitSec, reason = "L3")
        if (l3Result.requiresUnlock) {
            pendingUnlockRetry = true
            updatePhase(WatchdogPhase.WAITING_UNLOCK, "Awaiting unlock for airplane mode cycle")
            logger.warn(TAG, "[L3] Screen locked - awaiting device unlock.")
            onAlert(
                "Unlock required",
                "Unlock your device so CellWatch can complete the airplane mode cycle."
            )
            return@withLock 0L
        }

        delayer.delayMs(L3_SETTLE_DELAY_MS)
        val afterL3Snap = telemetry.snapshot()
        logTowerAndIpDiff(
            stage = "L3",
            beforeTower = stageBeforeSnapshot.towerInfo,
            afterTower = afterL3Snap.towerInfo,
            beforeIp = stageBeforeSnapshot.localCellularIp,
            afterIp = afterL3Snap.localCellularIp
        )
        val afterL3Probe = probe.probe()
        lastProbeTimestampMs = clock.nowMs()
        recordProbeForPci(afterL3Snap, afterL3Probe)
        if (afterL3Probe.outcome.isHealthy) {
            recordRecoverySuccess(
                stage = "L3",
                probeResult = afterL3Probe,
                snapshot = afterL3Snap,
                config = config,
                message = "Restored after airplane mode cycle (Level 3)",
                incrementTotal = false
            )
            return@withLock WatchdogPolicy.effectiveIntervalMin(afterL3Snap, config) *
                WatchdogPolicy.MS_PER_MINUTE
        }
        lastFailureDetail = afterL3Probe.detail
        _state.update { st ->
            st.copy(
                lastProbe = afterL3Probe,
                lastSnapshot = afterL3Snap,
                topPciRecords = pciHealthTracker.snapshot()
            )
        }
        logger.error(TAG, "[L3] Recovery failed after full ladder (${afterL3Probe.outcome.label}).")
        val failureWait = handleFullLadderFailure(config, lastFailureDetail)
        if (failureWait > 0L) failureWait else normalIntervalMs
    }

    private suspend fun executeLevel1Toggle(reason: String): RadioActionResult {
        crashStore.savePending(PendingRestore.ENABLE_MOBILE_DATA, reason = reason)
        var completedCleanly = false
        var result: RadioActionResult? = null
        try {
            result = radio.toggleMobileData(disableSec = L1_DISABLE_SEC)
            completedCleanly = true
            if (result.requiresUnlock) {
                crashStore.clear()
            } else if (result.success) {
                logger.recovery(TAG, "[$reason] ${result.detail}")
            } else {
                logger.warn(TAG, "[$reason] Mobile data toggle failed: ${result.detail}")
            }
            return result
        } finally {
            val captured = result
            val needsRestore = !completedCleanly || (captured != null && !captured.success && !captured.requiresUnlock)
            if (needsRestore) {
                val restored = withContext(NonCancellable) {
                    runCatching { radio.ensureDataEnabled() }.getOrNull()
                }
                if (restored?.success == true) {
                    crashStore.clear()
                }
            } else if (completedCleanly && captured?.success == true) {
                crashStore.clear()
            }
        }
    }

    private suspend fun executeLevel2Switch(
        snapshot: DeviceSnapshot,
        target: NetworkModeTarget,
        stage: String
    ): RadioActionResult {
        val subId = snapshot.activeDataSubId
        val isOn5g = snapshot.networkGenLabel.startsWith("5G")
        val isAlready4g = snapshot.networkGenLabel.startsWith("4G")
        val shouldBounce = target == NetworkModeTarget.LTE_ONLY && isAlready4g && !isOn5g

        if (shouldBounce) {
            logger.recovery(
                TAG,
                "[$stage] Already on ${snapshot.networkGenLabel} - bouncing via 5G+LTE (2s) back to LTE Only."
            )
            crashStore.savePending(
                PendingRestore.RESTORE_NETWORK_MODE,
                originalSubId = subId,
                originalNetworkMode = NetworkModeTarget.LTE_ONLY.legacyMode,
                reason = stage
            )
            var completedCleanly = false
            var finalResult: RadioActionResult? = null
            try {
                radio.switchNetworkMode(NetworkModeTarget.NR_LTE_AUTO, subId)
                delayer.delayMs(L2_BOUNCE_DELAY_MS)
                finalResult = radio.switchNetworkMode(NetworkModeTarget.LTE_ONLY, subId)
                completedCleanly = true
                if (finalResult.success) {
                    logger.recovery(TAG, "[$stage] ${finalResult.detail}")
                } else {
                    logger.warn(TAG, "[$stage] Failed returning to LTE Only: ${finalResult.detail}")
                }
                return finalResult
            } finally {
                val captured = finalResult
                val needsRestore = !completedCleanly || (captured != null && !captured.success)
                if (needsRestore) {
                    val restored = withContext(NonCancellable) {
                        runCatching {
                            radio.switchNetworkMode(NetworkModeTarget.LTE_ONLY, subId)
                        }.getOrNull()
                    }
                    if (restored?.success == true) {
                        crashStore.clear()
                    }
                } else if (completedCleanly && captured?.success == true) {
                    crashStore.clear()
                }
            }
        }

        logger.recovery(
            TAG,
            "[$stage] Switching network mode to ${target.label} (current: ${snapshot.networkGenLabel})."
        )
        val result = radio.switchNetworkMode(target, subId)
        if (result.success) {
            logger.recovery(TAG, "[$stage] ${result.detail}")
        } else {
            logger.warn(TAG, "[$stage] Network mode switch failed: ${result.detail}")
        }
        return result
    }

    private suspend fun executeLevel3Cycle(waitSec: Int, reason: String): RadioActionResult {
        crashStore.savePending(PendingRestore.DISABLE_AIRPLANE_MODE, reason = reason)
        var completedCleanly = false
        var result: RadioActionResult? = null
        try {
            result = radio.cycleAirplaneMode(waitSec = waitSec)
            completedCleanly = true
            if (result.requiresUnlock) {
                crashStore.clear()
            } else if (result.success) {
                logger.recovery(TAG, "[$reason] ${result.detail}")
            } else {
                logger.warn(TAG, "[$reason] Airplane mode cycle failed: ${result.detail}")
            }
            return result
        } finally {
            val captured = result
            val needsRestore = !completedCleanly || (captured != null && !captured.success && !captured.requiresUnlock)
            if (needsRestore) {
                val restored = withContext(NonCancellable) {
                    runCatching { radio.ensureAirplaneDisabled() }.getOrNull()
                }
                if (restored?.success == true) {
                    crashStore.clear()
                }
            } else if (completedCleanly && captured?.success == true) {
                crashStore.clear()
            }
        }
    }

    private fun handleFullLadderFailure(config: WatchdogConfig, detail: String): Long {
        val nextCount = _state.value.consecutiveFailures + 1
        if (nextCount >= config.maxConsecutiveFailures) {
            val msg = "Safe pause after $nextCount consecutive failures. Check carrier coverage."
            logger.error(TAG, "$msg Detail: $detail")
            _state.update { st ->
                st.copy(
                    phase = WatchdogPhase.SAFE_PAUSED,
                    activeBackend = radio.activeBackend(),
                    consecutiveFailures = nextCount,
                    maxConsecutiveFailures = config.maxConsecutiveFailures,
                    nextActionEpochMs = null,
                    statusMessage = msg
                )
            }
            onAlert("CellWatch Safe Pause", msg)
            return 0L
        }

        val backoffMs = WatchdogPolicy.computeBackoffMs(nextCount, config.baseCooldownMin)
        val backoffMin = backoffMs / WatchdogPolicy.MS_PER_MINUTE
        val nextEpoch = clock.nowMs() + backoffMs
        val msg = "Incomplete recovery ($nextCount/${config.maxConsecutiveFailures}). Waiting ${backoffMin} min."
        logger.warn(TAG, "$msg Detail: $detail")
        _state.update { st ->
            st.copy(
                phase = WatchdogPhase.COOLDOWN,
                activeBackend = radio.activeBackend(),
                consecutiveFailures = nextCount,
                maxConsecutiveFailures = config.maxConsecutiveFailures,
                nextActionEpochMs = nextEpoch,
                statusMessage = msg
            )
        }
        return backoffMs
    }

    private fun logTowerAndIpDiff(
        stage: String,
        beforeTower: CellTowerInfo?,
        afterTower: CellTowerInfo?,
        beforeIp: String?,
        afterIp: String?
    ) {
        val beforePci = beforeTower?.pci
        val afterPci = afterTower?.pci
        if (beforePci != null || afterPci != null) {
            val rsrpDiff = formatMetricDiff(beforeTower?.rsrpDbm, afterTower?.rsrpDbm)
            val sinrDiff = formatMetricDiff(beforeTower?.sinrDb, afterTower?.sinrDb)
            when {
                beforePci != null && afterPci != null && beforePci != afterPci -> logger.recovery(
                    TAG,
                    "[$stage] Cell handoff confirmed: PCI $beforePci -> PCI $afterPci " +
                        "(RSRP $rsrpDiff dBm, SINR $sinrDiff dB)"
                )
                beforePci != null && afterPci != null -> logger.info(
                    TAG,
                    "[$stage] Same cell: PCI $afterPci " +
                        "(RSRP $rsrpDiff dBm, SINR $sinrDiff dB)"
                )
                beforePci == null && afterPci != null -> logger.info(
                    TAG,
                    "[$stage] Cell acquired: none -> PCI $afterPci " +
                        "(RSRP $rsrpDiff dBm, SINR $sinrDiff dB)"
                )
                else -> logger.warn(
                    TAG,
                    "[$stage] Cell lost: PCI $beforePci -> none " +
                        "(RSRP $rsrpDiff dBm, SINR $sinrDiff dB)"
                )
            }
        }

        when {
            beforeIp != null && afterIp != null && beforeIp != afterIp ->
                logger.recovery(TAG, "[$stage] PDN session renewed: IP $beforeIp -> IP $afterIp")
            beforeIp != null && afterIp != null ->
                logger.info(TAG, "[$stage] Same PDN IP: $afterIp")
            beforeIp == null && afterIp != null ->
                logger.recovery(TAG, "[$stage] PDN session established: none -> IP $afterIp")
            beforeIp != null && afterIp == null ->
                logger.warn(TAG, "[$stage] PDN session lost: IP $beforeIp -> none")
        }
    }

    private data class Safe3gExecutionOutcome(
        val actionResult: RadioActionResult,
        val probeResult: ProbeResult?,
        val afterSnapshot: DeviceSnapshot
    )

    private suspend fun executeSafe3gTest(
        beforeSnap: DeviceSnapshot,
        config: WatchdogConfig,
        stage: String
    ): Safe3gExecutionOutcome {
        val backend = radio.activeBackend()
        val subId = beforeSnap.activeDataSubId
        val rollbackTarget = if (config.level2Target == NetworkModeTarget.WCDMA_SAFE_TEST) {
            NetworkModeTarget.LTE_ONLY
        } else {
            config.level2Target
        }

        crashStore.savePending(
            PendingRestore.RESTORE_NETWORK_MODE,
            originalSubId = subId,
            originalNetworkMode = rollbackTarget.legacyMode,
            reason = stage
        )

        var switchedTo3g = false
        var keptOn3g = false
        var rolledBack = false
        var shouldClearCrashStore = false

        try {
            logger.recovery(
                TAG,
                "[$stage] Switching to ${NetworkModeTarget.WCDMA_SAFE_TEST.label} (rollback: ${rollbackTarget.label})."
            )
            val switchRes = radio.switchNetworkMode(NetworkModeTarget.WCDMA_SAFE_TEST, subId)
            if (!switchRes.success) {
                shouldClearCrashStore = true
                logger.warn(TAG, "[$stage] Failed switching to 3G: ${switchRes.detail}")
                return Safe3gExecutionOutcome(
                    actionResult = switchRes,
                    probeResult = null,
                    afterSnapshot = beforeSnap
                )
            }
            switchedTo3g = true

            delayer.delayMs(SAFE_3G_WAIT_MS)
            val after3gSnap = telemetry.snapshot()
            val probe3g = probe.probe()
            lastProbeTimestampMs = clock.nowMs()
            recordProbeForPci(after3gSnap, probe3g)

            if (probe3g.outcome.isHealthy) {
                keptOn3g = true
                shouldClearCrashStore = true
                logger.recovery(
                    TAG,
                    "[$stage] 3G healthy (${formatLatency(probe3g.latencyMs)}). Staying on 3G."
                )
                return Safe3gExecutionOutcome(
                    actionResult = RadioActionResult(
                        success = true,
                        backend = backend,
                        detail = "3G healthy (${formatLatency(probe3g.latencyMs)}). Staying on 3G."
                    ),
                    probeResult = probe3g,
                    afterSnapshot = after3gSnap
                )
            }

            logger.warn(
                TAG,
                "[$stage] 3G unhealthy (${probe3g.outcome.label}) - rolling back to ${rollbackTarget.label}."
            )
            val rollbackRes = withContext(NonCancellable) {
                runCatching { radio.switchNetworkMode(rollbackTarget, subId) }.getOrNull()
            }
            rolledBack = true
            shouldClearCrashStore = rollbackRes?.success == true
            delayer.delayMs(SAFE_3G_ROLLBACK_WAIT_MS)
            val afterRollbackSnap = telemetry.snapshot()
            val detail = if (rollbackRes?.success == true) {
                "3G failed (${probe3g.outcome.label}); rolled back automatically to ${rollbackTarget.label}."
            } else {
                "3G failed (${probe3g.outcome.label}); failed to roll back to ${rollbackTarget.label}."
            }
            logger.warn(TAG, "[$stage] $detail")
            return Safe3gExecutionOutcome(
                actionResult = RadioActionResult(
                    success = false,
                    backend = backend,
                    detail = detail
                ),
                probeResult = probe3g,
                afterSnapshot = afterRollbackSnap
            )
        } finally {
            if (switchedTo3g && !keptOn3g && !rolledBack) {
                val restored = withContext(NonCancellable) {
                    runCatching { radio.switchNetworkMode(rollbackTarget, subId) }.getOrNull()
                }
                shouldClearCrashStore = restored?.success == true
            }
            if (shouldClearCrashStore) {
                crashStore.clear()
            }
        }
    }

    private fun recordProbeForPci(snapshot: DeviceSnapshot, result: ProbeResult) {
        if (result.outcome.isSkipped) return
        val tower = snapshot.towerInfo ?: return
        pciHealthTracker.record(
            bandCode = tower.bandCode,
            pci = tower.pci,
            healthy = result.outcome.isHealthy,
            latencyMs = result.latencyMs,
            nowMs = clock.nowMs()
        )
    }

    private fun recordHealthy(
        probeResult: ProbeResult,
        snapshot: DeviceSnapshot,
        intervalMin: Int,
        strikes: Int
    ) {
        pendingUnlockRetry = false
        _state.update { st ->
            st.copy(
                phase = WatchdogPhase.MONITORING,
                activeBackend = radio.activeBackend(),
                lastProbe = probeResult,
                lastSnapshot = snapshot,
                consecutiveFailures = 0,
                nextActionEpochMs = null,
                statusMessage = "Cellular connection healthy (${formatLatency(probeResult.latencyMs)})",
                activeIntervalMin = intervalMin,
                strikeThreshold = strikes,
                topPciRecords = pciHealthTracker.snapshot()
            )
        }
    }

    private fun recordSkip(
        outcome: ProbeOutcome,
        snapshot: DeviceSnapshot,
        intervalMin: Int,
        strikes: Int,
        explicitProbe: ProbeResult? = null
    ) {
        val probeResult = explicitProbe ?: ProbeResult(
            outcome = outcome,
            latencyMs = null,
            httpCode = null,
            endpoint = null,
            detail = outcome.label,
            timestampMs = clock.nowMs()
        )
        _state.update { st ->
            st.copy(
                phase = WatchdogPhase.MONITORING,
                activeBackend = radio.activeBackend(),
                lastProbe = probeResult,
                lastSnapshot = snapshot,
                nextActionEpochMs = null,
                statusMessage = outcome.label,
                activeIntervalMin = intervalMin,
                strikeThreshold = strikes
            )
        }
    }

    private fun recordRecoverySuccess(
        stage: String,
        probeResult: ProbeResult,
        snapshot: DeviceSnapshot,
        config: WatchdogConfig,
        message: String,
        incrementTotal: Boolean = true
    ) {
        pendingUnlockRetry = false
        logger.recovery(TAG, "[$stage] $message (${formatLatency(probeResult.latencyMs)}).")
        _state.update { st ->
            st.copy(
                phase = WatchdogPhase.MONITORING,
                activeBackend = radio.activeBackend(),
                lastProbe = probeResult,
                lastSnapshot = snapshot,
                consecutiveFailures = 0,
                maxConsecutiveFailures = config.maxConsecutiveFailures,
                nextActionEpochMs = null,
                statusMessage = message,
                totalRecoveries = if (incrementTotal) st.totalRecoveries + 1 else st.totalRecoveries,
                successfulRecoveries = st.successfulRecoveries + 1,
                activeIntervalMin = WatchdogPolicy.effectiveIntervalMin(snapshot, config),
                strikeThreshold = WatchdogPolicy.effectiveStrikeThreshold(snapshot, config).first,
                topPciRecords = pciHealthTracker.snapshot()
            )
        }
    }

    private fun updatePhase(phase: WatchdogPhase, message: String) {
        _state.update { st ->
            st.copy(
                phase = phase,
                activeBackend = radio.activeBackend(),
                nextActionEpochMs = null,
                statusMessage = message
            )
        }
    }

    private fun restorePhaseAfterManual(
        previousPhase: WatchdogPhase,
        afterSnapshot: DeviceSnapshot,
        detail: String
    ) {
        _state.update { st ->
            val targetPhase = when {
                !st.enabled -> WatchdogPhase.IDLE
                previousPhase == WatchdogPhase.SAFE_PAUSED -> WatchdogPhase.SAFE_PAUSED
                else -> WatchdogPhase.MONITORING
            }
            st.copy(
                phase = targetPhase,
                activeBackend = radio.activeBackend(),
                lastSnapshot = afterSnapshot,
                statusMessage = detail
            )
        }
    }

    private fun maybeEmitDnsAlert(dnsHost: String, dnsProvider: String) {
        val now = clock.nowMs()
        val last = lastDnsAlertEpochMs
        if (last == null || (now - last) >= DNS_ALERT_COOLDOWN_MS) {
            lastDnsAlertEpochMs = now
            onAlert(
                "Carrier DNS failure",
                "IP probe succeeded but DNS failed. Enable $dnsProvider Private DNS: $dnsHost"
            )
        }
    }

    private suspend fun waitForNextTick(delayMs: Long): WakeReason? {
        wakeChannel.tryReceive().getOrNull()?.let { return it }
        if (delayMs <= 0L) return null
        return coroutineScope {
            val timerDeferred = async {
                delayer.delayMs(delayMs)
                null as WakeReason?
            }
            try {
                select<WakeReason?> {
                    wakeChannel.onReceive { reason -> reason }
                    timerDeferred.onAwait { it }
                }
            } finally {
                timerDeferred.cancel()
            }
        }
    }

    private fun sanitizePrivateDnsHostname(hostname: String): String =
        if (hostname == PRIVATE_DNS_GOOGLE) PRIVATE_DNS_GOOGLE else PRIVATE_DNS_CLOUDFLARE

    private fun privateDnsProviderName(hostname: String): String =
        if (hostname == PRIVATE_DNS_GOOGLE) "Google" else "Cloudflare"

    private fun formatMetricDiff(before: Int?, after: Int?): String =
        "${before?.toString() ?: "--"}->${after?.toString() ?: "--"}"

    private fun formatLatency(latencyMs: Long?): String =
        if (latencyMs != null) "${latencyMs}ms" else "n/a"

    companion object {
        private const val TAG = "WatchdogEngine"

        private const val PRIVATE_DNS_MODE_HOSTNAME = "hostname"
        private const val PRIVATE_DNS_MODE_OPPORTUNISTIC = "opportunistic"

        private const val UNLOCK_MIN_PROBE_GAP_MS = 30_000L
        private const val DNS_ALERT_COOLDOWN_MS = 30L * WatchdogPolicy.MS_PER_MINUTE

        private const val DNS_SETTLE_DELAY_MS = 3_000L
        private const val L1_DISABLE_SEC = 4
        private const val MANUAL_L1_SETTLE_DELAY_MS = 6_000L
        private const val L1_SETTLE_DELAY_MS = 10_000L
        private const val L2_BOUNCE_DELAY_MS = 2_000L
        private const val L2_SETTLE_DELAY_MS = 12_000L
        private const val SAFE_3G_WAIT_MS = 15_000L
        private const val SAFE_3G_ROLLBACK_WAIT_MS = 5_000L
        private const val MANUAL_L3_SETTLE_DELAY_MS = 10_000L
        private const val L3_SETTLE_DELAY_MS = 15_000L
        private const val DIAGNOSTIC_LOG_LIMIT = 50
    }
}
