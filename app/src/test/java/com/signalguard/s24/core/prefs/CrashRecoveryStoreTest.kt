package com.signalguard.s24.core.prefs

import android.content.SharedPreferences
import com.signalguard.s24.data.ConfigStore
import com.signalguard.s24.data.CrashRecoveryBacking
import com.signalguard.s24.data.CrashRecoveryStore
import com.signalguard.s24.data.EventLogger
import com.signalguard.s24.data.LogLineCodec
import com.signalguard.s24.domain.model.ActiveBackend
import com.signalguard.s24.domain.model.CrashRecoveryState
import com.signalguard.s24.domain.model.DeviceSnapshot
import com.signalguard.s24.domain.model.LogEntry
import com.signalguard.s24.domain.model.NetworkModeTarget
import com.signalguard.s24.domain.model.PendingRestore
import com.signalguard.s24.domain.model.ProbeOutcome
import com.signalguard.s24.domain.model.ProbeResult
import com.signalguard.s24.domain.model.RadioActionResult
import com.signalguard.s24.domain.radio.ProbeProvider
import com.signalguard.s24.domain.radio.RadioExecutor
import com.signalguard.s24.domain.radio.TelemetryProvider
import com.signalguard.s24.domain.watchdog.Clock
import com.signalguard.s24.domain.watchdog.Delayer
import com.signalguard.s24.domain.watchdog.WatchdogEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class CrashRecoveryStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun savePendingPersistsSynchronouslyBeforeToggleAndClearsOnNoneOrClear() {
        val backing = InMemoryBacking()
        val store = CrashRecoveryStore(backing)

        assertEquals(PendingRestore.NONE, store.readPending().pending)

        assertTrue(store.savePending(PendingRestore.ENABLE_MOBILE_DATA, savedAtMs = 1_000L, reason = "L1 toggle"))
        assertEquals(1, backing.writeCount)
        assertEquals(PendingRestore.ENABLE_MOBILE_DATA, store.readPending().pending)
        assertEquals("L1 toggle", store.readPending().reason)

        assertTrue(store.savePending(PendingRestore.NONE))
        assertEquals(1, backing.clearCount)
        assertEquals(PendingRestore.NONE, store.readPending().pending)

        assertTrue(
            store.savePending(
                CrashRecoveryState(
                    pending = PendingRestore.DISABLE_AIRPLANE_MODE,
                    originalSubId = 2,
                    originalNetworkMode = NetworkModeTarget.LTE_ONLY.legacyMode,
                    savedAtMs = 2_000L,
                    reason = "L3 airplane"
                )
            )
        )
        assertEquals(2, backing.writeCount)
        assertEquals(PendingRestore.DISABLE_AIRPLANE_MODE, store.readPending().pending)

        assertTrue(store.clear())
        assertEquals(2, backing.clearCount)
        assertEquals(CrashRecoveryStore.EMPTY_STATE, store.readPending())
    }

    @Test
    fun recoverPendingRadioStateRestoresMobileDataAndKeepsPendingOnFailure() = runTest {
        val backing = InMemoryBacking()
        val crashStore = CrashRecoveryStore(backing)
        val radio = FakeRadio()
        val engine = createEngine(crashStore, radio, StandardTestDispatcher(testScheduler))

        crashStore.savePending(PendingRestore.ENABLE_MOBILE_DATA, reason = "crash mid-L1")

        radio.ensureDataSuccess = false
        engine.recoverPendingRadioStateIfNeeded()
        assertEquals(1, radio.ensureDataCalls)
        assertEquals(PendingRestore.ENABLE_MOBILE_DATA, crashStore.readPending().pending)

        radio.ensureDataSuccess = true
        engine.recoverPendingRadioStateIfNeeded()
        assertEquals(2, radio.ensureDataCalls)
        assertEquals(PendingRestore.NONE, crashStore.readPending().pending)
    }

    @Test
    fun recoverPendingRadioStateRestoresAirplaneModeAndKeepsPendingOnFailure() = runTest {
        val backing = InMemoryBacking()
        val crashStore = CrashRecoveryStore(backing)
        val radio = FakeRadio()
        val engine = createEngine(crashStore, radio, StandardTestDispatcher(testScheduler))

        crashStore.savePending(PendingRestore.DISABLE_AIRPLANE_MODE, reason = "crash mid-L3")

        radio.ensureAirplaneSuccess = false
        engine.recoverPendingRadioStateIfNeeded()
        assertEquals(1, radio.ensureAirplaneCalls)
        assertEquals(PendingRestore.DISABLE_AIRPLANE_MODE, crashStore.readPending().pending)

        radio.ensureAirplaneSuccess = true
        engine.recoverPendingRadioStateIfNeeded()
        assertEquals(2, radio.ensureAirplaneCalls)
        assertEquals(PendingRestore.NONE, crashStore.readPending().pending)
    }

    @Test
    fun recoverPendingRadioStateRestoresNetworkModeAndKeepsPendingOnFailure() = runTest {
        val backing = InMemoryBacking()
        val crashStore = CrashRecoveryStore(backing)
        val radio = FakeRadio()
        val engine = createEngine(crashStore, radio, StandardTestDispatcher(testScheduler))

        crashStore.savePending(
            pending = PendingRestore.RESTORE_NETWORK_MODE,
            originalSubId = 4,
            originalNetworkMode = NetworkModeTarget.NR_LTE_AUTO.legacyMode,
            reason = "crash mid-L2"
        )

        radio.switchModeSuccess = false
        engine.recoverPendingRadioStateIfNeeded()
        assertEquals(PendingRestore.RESTORE_NETWORK_MODE, crashStore.readPending().pending)

        radio.switchModeSuccess = true
        engine.recoverPendingRadioStateIfNeeded()
        assertEquals(PendingRestore.NONE, crashStore.readPending().pending)
        assertEquals(NetworkModeTarget.NR_LTE_AUTO to 4, radio.networkModeCalls.last())
    }

    private fun createEngine(
        crashStore: CrashRecoveryStore,
        radio: FakeRadio,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher
    ): WatchdogEngine {
        return WatchdogEngine(
            probe = object : ProbeProvider {
                override suspend fun probe() = ProbeResult(ProbeOutcome.HEALTHY, 20L, 204, null, "OK")
            },
            telemetry = object : TelemetryProvider {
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
                    hasLocationPermission = false,
                    localCellularIp = "10.0.0.1",
                    towerInfo = null,
                    isCarMode = false,
                    isMovingPci = false
                )
            },
            radio = radio,
            configStore = ConfigStore(InMemoryPrefs()),
            crashStore = crashStore,
            logger = EventLogger(tempFolder.newFolder(), NoOpCodec(), startAsyncLoad = false),
            clock = object : Clock {
                override fun nowMs() = 1_700_000_000_000L
            },
            delayer = object : Delayer {
                override suspend fun delayMs(ms: Long) = Unit
            },
            dispatcher = dispatcher
        )
    }

    private class FakeRadio : RadioExecutor {
        var ensureDataSuccess = true
        var ensureAirplaneSuccess = true
        var switchModeSuccess = true
        var ensureDataCalls = 0
        var ensureAirplaneCalls = 0
        val networkModeCalls = mutableListOf<Pair<NetworkModeTarget, Int>>()

        override fun activeBackend() = ActiveBackend.SELF_DAEMON
        override fun isAvailable() = true
        override suspend fun toggleMobileData(disableSec: Int) = RadioActionResult(true, ActiveBackend.SELF_DAEMON, detail = "ok")
        override suspend fun switchNetworkMode(target: NetworkModeTarget, subId: Int): RadioActionResult {
            networkModeCalls.add(target to subId)
            return RadioActionResult(switchModeSuccess, ActiveBackend.SELF_DAEMON, detail = "mode=$switchModeSuccess")
        }
        override suspend fun cycleAirplaneMode(waitSec: Int) = RadioActionResult(true, ActiveBackend.SELF_DAEMON, detail = "ok")
        override suspend fun applyPrivateDns(mode: String, specifier: String) = RadioActionResult(true, ActiveBackend.SELF_DAEMON, detail = "ok")
        override suspend fun ensureDataEnabled(): RadioActionResult {
            ensureDataCalls++
            return RadioActionResult(ensureDataSuccess, ActiveBackend.SELF_DAEMON, detail = "data=$ensureDataSuccess")
        }
        override suspend fun ensureAirplaneDisabled(): RadioActionResult {
            ensureAirplaneCalls++
            return RadioActionResult(ensureAirplaneSuccess, ActiveBackend.SELF_DAEMON, detail = "airplane=$ensureAirplaneSuccess")
        }
    }

    private class InMemoryBacking : CrashRecoveryBacking {
        private var current = CrashRecoveryStore.EMPTY_STATE
        var writeCount = 0
        var clearCount = 0

        override fun writeSync(state: CrashRecoveryState): Boolean {
            writeCount++
            current = state
            return true
        }
        override fun read() = current
        override fun clearSync(): Boolean {
            clearCount++
            current = CrashRecoveryStore.EMPTY_STATE
            return true
        }
    }

    private class NoOpCodec : LogLineCodec {
        override fun encode(entry: LogEntry) = entry.message
        override fun decode(line: String): LogEntry? = null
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
