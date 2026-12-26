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
import com.signalguard.s24.domain.model.NetworkModeTarget
import com.signalguard.s24.domain.model.ProbeOutcome
import com.signalguard.s24.domain.model.ProbeResult
import com.signalguard.s24.domain.model.RadioActionResult
import com.signalguard.s24.domain.model.WatchdogPhase
import com.signalguard.s24.domain.radio.ProbeProvider
import com.signalguard.s24.domain.radio.RadioExecutor
import com.signalguard.s24.domain.radio.TelemetryProvider
import com.signalguard.s24.domain.watchdog.Clock
import com.signalguard.s24.domain.watchdog.Delayer
import com.signalguard.s24.domain.watchdog.WatchdogEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class BackoffAndCircuitBreakerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun exponentialBackoffProgresses3m6m12mBeforeSafePaused() = runTest {
        val h = createHarness(this)
        try {
            h.configStore.update {
                it.copy(
                    baseCooldownMin = 3,
                    maxConsecutiveFailures = 4,
                    enableLevel2 = false
                )
            }
            h.probe.defaultResult = ProbeResult(
                outcome = ProbeOutcome.TIMEOUT,
                latencyMs = null,
                httpCode = null,
                endpoint = null,
                detail = "Timeout persistente"
            )

            h.engine.start()
            advanceUntilIdle()

            assertEquals(WatchdogPhase.SAFE_PAUSED, h.engine.state.value.phase)
            assertEquals(4, h.engine.state.value.consecutiveFailures)
            val cooldowns = h.delayer.recordedDelays.filter { it >= 60_000L }
            assertEquals(
                listOf(
                    3L * 60_000L,
                    6L * 60_000L,
                    12L * 60_000L
                ),
                cooldowns
            )
            assertEquals(1, h.alerts.size)
            assertEquals("CellWatch Safe Pause", h.alerts.first().first)
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun safePausedAtMax3FiresAlertAndResumeResetsState() = runTest {
        val h = createHarness(this)
        try {
            h.configStore.update {
                it.copy(
                    baseCooldownMin = 3,
                    maxConsecutiveFailures = 3,
                    enableLevel2 = false
                )
            }
            h.probe.defaultResult = ProbeResult(
                outcome = ProbeOutcome.NO_ROUTE,
                latencyMs = null,
                httpCode = null,
                endpoint = null,
                detail = "Sem rota"
            )

            h.engine.start()
            advanceUntilIdle()

            assertEquals(WatchdogPhase.SAFE_PAUSED, h.engine.state.value.phase)
            assertEquals(3, h.engine.state.value.consecutiveFailures)
            assertEquals(1, h.alerts.size)
            assertTrue(h.alerts.first().second.contains("3 consecutive failures"))

            h.probe.defaultResult = ProbeResult(
                outcome = ProbeOutcome.HEALTHY,
                latencyMs = 40L,
                httpCode = 204,
                endpoint = null,
                detail = "OK"
            )
            h.delayer.blockLongDelays = true
            h.engine.resumeFromSafePause()
            runCurrent()

            assertEquals(WatchdogPhase.MONITORING, h.engine.state.value.phase)
            assertEquals(0, h.engine.state.value.consecutiveFailures)
            h.engine.stop()
        } finally {
            h.shutdown()
        }
    }

    @Test
    fun healthyProbeResetsFailureStreakAfterCooldown() = runTest {
        val h = createHarness(this)
        try {
            h.configStore.update {
                it.copy(
                    baseCooldownMin = 3,
                    maxConsecutiveFailures = 3,
                    enableLevel2 = false
                )
            }
            h.probe.queue(
                // Cycle 1: failure -> confirm -> L1 fail -> L3 fail -> 3m cooldown (streak=1)
                ProbeResult(ProbeOutcome.TIMEOUT, null, null, null, "t1"),
                ProbeResult(ProbeOutcome.TIMEOUT, null, null, null, "t2"),
                ProbeResult(ProbeOutcome.TIMEOUT, null, null, null, "t3"),
                ProbeResult(ProbeOutcome.TIMEOUT, null, null, null, "t4"),
                // Cycle 2 after cooldown: healthy -> resets streak
                ProbeResult(ProbeOutcome.HEALTHY, 35L, 204, null, "ok")
            )
            var cooldownSeen = false
            h.delayer.onDelay = { ms ->
                if (ms == 3L * 60_000L) {
                    cooldownSeen = true
                }
                if (ms == 2L * 60_000L && cooldownSeen) {
                    h.engine.stop()
                }
            }

            h.engine.start()
            advanceUntilIdle()

            assertTrue(cooldownSeen)
            assertEquals(0, h.engine.state.value.consecutiveFailures)
            assertTrue(h.alerts.isEmpty())
        } finally {
            h.shutdown()
        }
    }

    private fun createHarness(scope: TestScope): Harness {
        val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val configStore = ConfigStore(InMemoryPrefs())
        val crashStore = CrashRecoveryStore(InMemoryCrashBacking())
        val logger = EventLogger(tempFolder.newFolder(), NoOpCodec(), startAsyncLoad = false)
        val clock = FakeClock()
        val delayer = FakeDelayer(clock)
        val probe = FakeProbe()
        val telemetry = FakeTelemetry()
        val radio = FakeRadio()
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
        return Harness(engine, configStore, logger, delayer, probe, alerts)
    }

    private data class Harness(
        val engine: WatchdogEngine,
        val configStore: ConfigStore,
        val logger: EventLogger,
        val delayer: FakeDelayer,
        val probe: FakeProbe,
        val alerts: MutableList<Pair<String, String>>
    ) {
        fun shutdown() {
            engine.stop()
            logger.shutdown()
        }
    }

    private class FakeClock : Clock {
        var now = 1_700_000_000_000L
        override fun nowMs(): Long = now
    }

    private class FakeDelayer(private val clock: FakeClock) : Delayer {
        val recordedDelays = mutableListOf<Long>()
        var onDelay: ((Long) -> Unit)? = null
        var blockLongDelays = false

        override suspend fun delayMs(ms: Long) {
            recordedDelays.add(ms)
            if (blockLongDelays && ms >= 60_000L) {
                kotlinx.coroutines.awaitCancellation()
            }
            clock.now += ms
            onDelay?.invoke(ms)
        }
    }

    private class FakeProbe : ProbeProvider {
        private val queue = ArrayDeque<ProbeResult>()
        var defaultResult = ProbeResult(ProbeOutcome.HEALTHY, 30L, 204, null, "OK")
        fun queue(vararg items: ProbeResult) = items.forEach(queue::addLast)
        override suspend fun probe(): ProbeResult = if (queue.isNotEmpty()) queue.removeFirst() else defaultResult
    }

    private class FakeTelemetry : TelemetryProvider {
        override fun snapshot() = DeviceSnapshot(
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
            networkGenLabel = "4G LTE",
            signalDbm = -95,
            signalLevel = 3,
            hasReadPhoneState = true,
            hasLocationPermission = true,
            localCellularIp = "10.0.0.1",
            towerInfo = CellTowerInfo(100, -95, 10, 1300, "LTE"),
            isCarMode = false,
            isMovingPci = false
        )
    }

    private class FakeRadio : RadioExecutor {
        override fun activeBackend() = ActiveBackend.SELF_DAEMON
        override fun isAvailable() = true
        override suspend fun toggleMobileData(disableSec: Int) = RadioActionResult(true, ActiveBackend.SELF_DAEMON, detail = "ok")
        override suspend fun switchNetworkMode(target: NetworkModeTarget, subId: Int) = RadioActionResult(true, ActiveBackend.SELF_DAEMON, detail = "ok")
        override suspend fun cycleAirplaneMode(waitSec: Int) = RadioActionResult(true, ActiveBackend.SELF_DAEMON, detail = "ok")
        override suspend fun applyPrivateDns(mode: String, specifier: String) = RadioActionResult(true, ActiveBackend.SELF_DAEMON, detail = "ok")
        override suspend fun ensureDataEnabled() = RadioActionResult(true, ActiveBackend.SELF_DAEMON, detail = "ok")
        override suspend fun ensureAirplaneDisabled() = RadioActionResult(true, ActiveBackend.SELF_DAEMON, detail = "ok")
    }

    private class NoOpCodec : LogLineCodec {
        override fun encode(entry: LogEntry) = entry.message
        override fun decode(line: String): LogEntry? = null
    }

    private class InMemoryCrashBacking : CrashRecoveryBacking {
        private var current = CrashRecoveryStore.EMPTY_STATE
        override fun writeSync(state: CrashRecoveryState): Boolean {
            current = state
            return true
        }
        override fun read() = current
        override fun clearSync(): Boolean {
            current = CrashRecoveryStore.EMPTY_STATE
            return true
        }
    }

    private class InMemoryPrefs : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?) = (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int) = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long) = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float) = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean) = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?) = data.containsKey(key)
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
