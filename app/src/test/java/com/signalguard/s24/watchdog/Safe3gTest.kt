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
import com.signalguard.s24.domain.model.PendingRestore
import com.signalguard.s24.domain.model.ProbeOutcome
import com.signalguard.s24.domain.model.ProbeResult
import com.signalguard.s24.domain.model.RadioActionResult
import com.signalguard.s24.domain.model.WatchdogConfig
import com.signalguard.s24.domain.radio.PciHealthTracker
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
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class Safe3gTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun runSafe3gTestStaysOn3gWhenHealthyAndClearsCrashStore() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.SELF_DAEMON
            h.probe.queue(probeResult(ProbeOutcome.HEALTHY, latencyMs = 78L))

            val result = h.engine.runSafe3gTest()

            assertTrue(result.success)
            assertEquals(listOf(NetworkModeTarget.WCDMA_SAFE_TEST to 2), h.radio.networkModeCalls)
            assertEquals(listOf(15_000L), h.delayer.recordedDelays)
            assertEquals(PendingRestore.NONE, h.crashStore.readPending().pending)
            assertEquals(1, h.engine.state.value.topPciRecords.size)
            assertEquals(1, h.engine.state.value.topPciRecords.first().okCount)
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun runSafe3gTestRollsBackAutomaticallyToLteOnlyWhen3gFails() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.SELF_DAEMON
            h.probe.queue(probeResult(ProbeOutcome.NO_ROUTE, latencyMs = null))

            val result = h.engine.runSafe3gTest()

            assertFalse(result.success)
            assertTrue(result.detail.contains("rolled back automatically"))
            assertEquals(
                listOf(
                    NetworkModeTarget.WCDMA_SAFE_TEST to 2,
                    NetworkModeTarget.LTE_ONLY to 2
                ),
                h.radio.networkModeCalls
            )
            assertEquals(listOf(15_000L, 5_000L), h.delayer.recordedDelays)
            assertEquals(PendingRestore.NONE, h.crashStore.readPending().pending)
            assertEquals(1, h.engine.state.value.topPciRecords.size)
            assertEquals(1, h.engine.state.value.topPciRecords.first().failCount)
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun runSafe3gTestAbortsDuringActiveCallOrVoip() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.SELF_DAEMON
            h.telemetry.defaultSnapshot = snapshot(callActive = true)

            val callResult = h.engine.runSafe3gTest()
            assertFalse(callResult.success)
            assertTrue(callResult.detail.contains("active call"))
            assertTrue(h.radio.networkModeCalls.isEmpty())

            h.telemetry.defaultSnapshot = snapshot(voipAudioActive = true)
            val voipResult = h.engine.runSafe3gTest()
            assertFalse(voipResult.success)
            assertTrue(h.radio.networkModeCalls.isEmpty())
            assertEquals(PendingRestore.NONE, h.crashStore.readPending().pending)
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun escalationTriesSafe3gBeforeL3WhenOptInEnabledAndRollsBackIf3gFails() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.SELF_DAEMON
            h.configStore.update { it.copy(enableSafe3gFallback = true, enableLevel2 = true) }
            h.probe.queue(
                probeResult(ProbeOutcome.TIMEOUT), // strike 1
                probeResult(ProbeOutcome.TIMEOUT), // strike 2
                probeResult(ProbeOutcome.TIMEOUT), // after L1
                probeResult(ProbeOutcome.TIMEOUT), // after L2
                probeResult(ProbeOutcome.NO_ROUTE), // after 3G test -> triggers rollback
                probeResult(ProbeOutcome.HEALTHY, latencyMs = 45L) // after L3
            )
            h.delayer.onDelay = { ms ->
                if (ms >= 60_000L) {
                    h.engine.stop()
                }
            }

            h.engine.start()
            advanceUntilIdle()

            assertEquals(1, h.radio.dataToggleCount)
            assertEquals(
                listOf(
                    NetworkModeTarget.NR_LTE_AUTO to 2,
                    NetworkModeTarget.LTE_ONLY to 2,
                    NetworkModeTarget.WCDMA_SAFE_TEST to 2,
                    NetworkModeTarget.LTE_ONLY to 2
                ),
                h.radio.networkModeCalls
            )
            assertEquals(1, h.radio.airplaneCycleCount)
            assertEquals(1, h.engine.state.value.successfulRecoveries)
            assertEquals(PendingRestore.NONE, h.crashStore.readPending().pending)
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun runSafe3gTestKeepsCrashStorePendingWhenRollbackFailsOrFailsOnCancellation() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.SELF_DAEMON
            h.radio.failOnTarget = NetworkModeTarget.LTE_ONLY
            h.probe.queue(probeResult(ProbeOutcome.NO_ROUTE, latencyMs = null))

            val failedRollback = h.engine.runSafe3gTest()
            assertFalse(failedRollback.success)
            assertTrue(failedRollback.detail.contains("failed to roll back"))
            assertEquals(PendingRestore.RESTORE_NETWORK_MODE, h.crashStore.readPending().pending)
            assertEquals(NetworkModeTarget.LTE_ONLY.legacyMode, h.crashStore.readPending().originalNetworkMode)

            // Cancellation mid-15s wait with rollback failure must also keep pending flag
            h.crashStore.clear()
            h.delayer.onDelay = { ms ->
                if (ms == 15_000L) throw CancellationException("cancelled mid-test")
            }
            var cancelled = false
            try {
                h.engine.runSafe3gTest()
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
            assertEquals(PendingRestore.RESTORE_NETWORK_MODE, h.crashStore.readPending().pending)

            // Cancellation with successful rollback must clear pending flag
            h.radio.failOnTarget = null
            cancelled = false
            try {
                h.engine.runSafe3gTest()
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
            assertEquals(PendingRestore.NONE, h.crashStore.readPending().pending)
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun configStorePersistsSafe3gFlagAndRejectsWcdmaSafeTestAsDefaultLevel2() {
        val prefs = InMemoryPrefs()
        val store = ConfigStore(prefs)
        assertFalse(store.current.enableSafe3gFallback)

        store.update { it.copy(enableSafe3gFallback = true) }
        val reloaded = ConfigStore(prefs)
        assertTrue(reloaded.current.enableSafe3gFallback)

        // Must also reject WCDMA_SAFE_TEST at runtime via normalize() / update()
        val normalized = ConfigStore.normalize(
            WatchdogConfig(level2Target = NetworkModeTarget.WCDMA_SAFE_TEST)
        )
        assertEquals(NetworkModeTarget.LTE_ONLY, normalized.level2Target)
        store.update { it.copy(level2Target = NetworkModeTarget.WCDMA_SAFE_TEST) }
        assertEquals(NetworkModeTarget.LTE_ONLY, store.current.level2Target)

        prefs.edit().putString(ConfigStore.KEY_LEVEL2_TARGET, NetworkModeTarget.WCDMA_SAFE_TEST.name).apply()
        val sanitized = ConfigStore(prefs).current
        assertEquals(NetworkModeTarget.LTE_ONLY, sanitized.level2Target)
    }

    @Test
    fun buildFieldDiagnosticReportIncludesBandPciIpSaturationAndRecentLogs() = runTest {
        val h = createHarness(this)
        try {
            h.radio.backend = ActiveBackend.SELF_DAEMON
            h.telemetry.defaultSnapshot = snapshot(
                ip = "10.123.45.67",
                tower = CellTowerInfo(
                    pci = 321,
                    rsrpDbm = -88,
                    sinrDb = -4,
                    earfcn = 9410,
                    cellTech = "LTE",
                    bandCode = "B28",
                    bandLabel = "B28 (700 MHz)",
                    isLowBandCongested = true
                )
            )
            h.probe.queue(probeResult(ProbeOutcome.HEALTHY, latencyMs = 52L))
            h.engine.runManualProbe()
            h.logger.info("Field", "Field record 1")
            assertTrue(h.logger.awaitIdle())

            val report = h.engine.buildFieldDiagnosticReport(
                appVersionName = "2.0.0",
                appVersionCode = 20000,
                androidRelease = "15",
                deviceModel = "SM-S928B"
            )

            assertTrue(report.contains("=== CellWatch Diagnostic Report ==="))
            assertTrue(report.contains("v2.0.0 (20000)"))
            assertTrue(report.contains("SM-S928B"))
            assertTrue(report.contains("Android 15"))
            assertTrue(report.contains("B28 (700 MHz)"))
            assertTrue(report.contains("9410"))
            assertTrue(report.contains("321"))
            assertTrue(report.contains("10.123.45.67"))
            assertTrue(report.contains("Low-Band Congestion: YES"))
            assertTrue(report.contains("B28 | 321 | 1 | 0 | 52ms"))
            assertTrue(report.contains("Field record 1"))
        } finally {
            h.shutdown()
        }
    }

    private fun createHarness(testScope: TestScope): Harness {
        val dispatcher = StandardTestDispatcher(testScope.testScheduler)
        val prefs = InMemoryPrefs()
        val configStore = ConfigStore(prefs)
        val crashStore = CrashRecoveryStore(InMemoryCrashBacking())
        val logsDir = tempFolder.newFolder("safe3g-logs-${System.nanoTime()}")
        val logger = EventLogger(logsDir = logsDir, codec = PipeCodec(), startAsyncLoad = false)
        val clock = FakeClock()
        val delayer = FakeDelayer(clock)
        val probe = FakeProbe()
        val telemetry = FakeTelemetry(snapshot())
        val radio = FakeRadio()
        val tracker = PciHealthTracker()
        val engine = WatchdogEngine(
            probe = probe,
            telemetry = telemetry,
            radio = radio,
            configStore = configStore,
            crashStore = crashStore,
            logger = logger,
            clock = clock,
            delayer = delayer,
            dispatcher = dispatcher,
            pciHealthTracker = tracker
        )
        return Harness(engine, configStore, crashStore, logger, clock, delayer, probe, telemetry, radio)
    }

    private data class Harness(
        val engine: WatchdogEngine,
        val configStore: ConfigStore,
        val crashStore: CrashRecoveryStore,
        val logger: EventLogger,
        val clock: FakeClock,
        val delayer: FakeDelayer,
        val probe: FakeProbe,
        val telemetry: FakeTelemetry,
        val radio: FakeRadio
    ) {
        fun shutdown() {
            engine.stop()
            logger.shutdown()
        }
    }

    private fun snapshot(
        callActive: Boolean = false,
        voipAudioActive: Boolean = false,
        ip: String? = "10.0.0.10",
        tower: CellTowerInfo? = CellTowerInfo(
            pci = 150,
            rsrpDbm = -95,
            sinrDb = 8,
            earfcn = 1300,
            cellTech = "LTE",
            bandCode = "B3",
            bandLabel = "B3 (1800 MHz)",
            isLowBandCongested = false
        )
    ): DeviceSnapshot = DeviceSnapshot(
        wifiConnected = false,
        wifiValidated = false,
        cellularAvailable = true,
        mobileDataEnabled = true,
        airplaneModeOn = false,
        vpnActive = false,
        callActive = callActive,
        voipAudioActive = voipAudioActive,
        screenInteractive = true,
        deviceLocked = false,
        carrierName = "Carrier",
        simSlotLabel = "eSIM 1",
        activeDataSubId = 2,
        networkGenLabel = "4G LTE",
        signalDbm = tower?.rsrpDbm ?: -95,
        signalLevel = 3,
        hasReadPhoneState = true,
        hasLocationPermission = true,
        localCellularIp = ip,
        towerInfo = tower,
        isCarMode = false,
        isMovingPci = false
    )

    private fun probeResult(outcome: ProbeOutcome, latencyMs: Long? = 40L): ProbeResult = ProbeResult(
        outcome = outcome,
        latencyMs = latencyMs,
        httpCode = if (outcome.isHealthy) 204 else null,
        endpoint = "https://connectivitycheck.gstatic.com/generate_204",
        detail = outcome.label,
        timestampMs = 1_700_000_000_000L
    )

    private class FakeClock : Clock {
        var now: Long = 1_700_000_000_000L
        override fun nowMs(): Long = now
    }

    private class FakeDelayer(private val clock: FakeClock) : Delayer {
        val recordedDelays = mutableListOf<Long>()
        var onDelay: (Long) -> Unit = {}
        override suspend fun delayMs(ms: Long) {
            recordedDelays.add(ms)
            clock.now += ms
            onDelay(ms)
        }
    }

    private class FakeProbe : ProbeProvider {
        private val queue = ArrayDeque<ProbeResult>()
        var defaultResult = ProbeResult(
            ProbeOutcome.HEALTHY,
            40L,
            204,
            "https://connectivitycheck.gstatic.com/generate_204",
            "OK"
        )
        fun queue(vararg results: ProbeResult) {
            results.forEach(queue::addLast)
        }
        override suspend fun probe(): ProbeResult =
            if (queue.isNotEmpty()) queue.removeFirst() else defaultResult
    }

    private class FakeTelemetry(var defaultSnapshot: DeviceSnapshot) : TelemetryProvider {
        override fun snapshot(): DeviceSnapshot = defaultSnapshot
    }

    private class FakeRadio : RadioExecutor {
        var backend: ActiveBackend = ActiveBackend.SELF_DAEMON
        var dataToggleCount = 0
        var airplaneCycleCount = 0
        var failOnTarget: NetworkModeTarget? = null
        val networkModeCalls = mutableListOf<Pair<NetworkModeTarget, Int>>()

        override fun activeBackend(): ActiveBackend = backend
        override fun isAvailable(): Boolean = backend != ActiveBackend.ASSISTANT_ONLY

        override suspend fun toggleMobileData(disableSec: Int): RadioActionResult {
            dataToggleCount++
            return RadioActionResult(true, backend, detail = "L1 OK")
        }

        override suspend fun switchNetworkMode(target: NetworkModeTarget, subId: Int): RadioActionResult {
            networkModeCalls.add(target to subId)
            val ok = target != failOnTarget
            return RadioActionResult(ok, backend, detail = if (ok) "L2 OK (${target.label})" else "L2 FAIL")
        }

        override suspend fun cycleAirplaneMode(waitSec: Int): RadioActionResult {
            airplaneCycleCount++
            return RadioActionResult(true, backend, detail = "L3 OK")
        }

        override suspend fun applyPrivateDns(mode: String, specifier: String): RadioActionResult =
            RadioActionResult(true, backend, detail = "DNS OK")

        override suspend fun ensureDataEnabled(): RadioActionResult =
            RadioActionResult(true, backend, detail = "Data OK")

        override suspend fun ensureAirplaneDisabled(): RadioActionResult =
            RadioActionResult(true, backend, detail = "Airplane off")
    }

    private class PipeCodec : LogLineCodec {
        override fun encode(entry: LogEntry): String =
            "${entry.id}|${entry.timestampMs}|${entry.level.name}|${entry.tag}|${entry.message}"
        override fun decode(line: String): LogEntry? {
            val parts = line.split('|', limit = 5)
            if (parts.size != 5) return null
            return LogEntry(
                parts[0].toLong(),
                parts[1].toLong(),
                LogLevel.valueOf(parts[2]),
                parts[3],
                parts[4]
            )
        }
    }

    private class InMemoryCrashBacking : CrashRecoveryBacking {
        private var current: CrashRecoveryState = CrashRecoveryStore.EMPTY_STATE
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

    private class InMemoryPrefs : SharedPreferences {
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
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false
            override fun putString(k: String?, v: String?) = apply { if (k != null) pending[k] = v }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = apply { if (k != null) pending[k] = v?.toSet() }
            override fun putInt(k: String?, v: Int) = apply { if (k != null) pending[k] = v }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) pending[k] = v }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) pending[k] = v }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) pending[k] = v }
            override fun remove(k: String?) = apply { if (k != null) removals.add(k) }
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
