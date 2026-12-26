package com.signalguard.s24.core

import android.content.SharedPreferences
import com.signalguard.s24.data.ConfigStore
import com.signalguard.s24.data.CrashRecoveryBacking
import com.signalguard.s24.data.CrashRecoveryStore
import com.signalguard.s24.data.EventLogger
import com.signalguard.s24.data.LogLineCodec
import com.signalguard.s24.domain.model.ActiveBackend
import com.signalguard.s24.domain.model.BackendMode
import com.signalguard.s24.domain.model.CellTowerInfo
import com.signalguard.s24.domain.model.CrashRecoveryState
import com.signalguard.s24.domain.model.LogEntry
import com.signalguard.s24.domain.model.LogLevel
import com.signalguard.s24.domain.model.NetworkModeTarget
import com.signalguard.s24.domain.model.PRIVATE_DNS_CLOUDFLARE
import com.signalguard.s24.domain.model.PRIVATE_DNS_GOOGLE
import com.signalguard.s24.domain.model.PendingRestore
import com.signalguard.s24.domain.model.ProbeOutcome
import com.signalguard.s24.domain.model.WatchdogConfig
import com.signalguard.s24.domain.model.WatchdogPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CoreModelsAndStoresTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun activeBackendCapabilitiesMatchContract() {
        assertTrue(ActiveBackend.SELF_DAEMON.supportsNetworkModeSwitch)
        assertTrue(ActiveBackend.SELF_DAEMON.supportsScreenOffReset)
        assertTrue(ActiveBackend.SELF_DAEMON.supportsPrivateDnsWrite)
        assertTrue(ActiveBackend.SELF_DAEMON.supportsBandMenu)

        assertFalse(ActiveBackend.ACCESSIBILITY.supportsNetworkModeSwitch)
        assertFalse(ActiveBackend.ACCESSIBILITY.supportsScreenOffReset)
        assertFalse(ActiveBackend.ACCESSIBILITY.supportsPrivateDnsWrite)
        assertFalse(ActiveBackend.ACCESSIBILITY.supportsBandMenu)

        assertFalse(ActiveBackend.ASSISTANT_ONLY.supportsNetworkModeSwitch)
        assertFalse(ActiveBackend.ASSISTANT_ONLY.supportsScreenOffReset)
        assertFalse(ActiveBackend.ASSISTANT_ONLY.supportsPrivateDnsWrite)
        assertFalse(ActiveBackend.ASSISTANT_ONLY.supportsBandMenu)

        assertEquals(
            listOf(ActiveBackend.SELF_DAEMON, ActiveBackend.ACCESSIBILITY, ActiveBackend.ASSISTANT_ONLY),
            ActiveBackend.entries
        )
    }

    @Test
    fun networkModeTargetsHaveCorrectBitmasksAndNoWcdmaFallbackByDefault() {
        assertEquals(NetworkModeTarget.LTE_ONLY, NetworkModeTarget.DEFAULT)
        assertEquals(11, NetworkModeTarget.LTE_ONLY.legacyMode)
        assertEquals(24, NetworkModeTarget.NR_LTE_AUTO.legacyMode)
        assertEquals(26, NetworkModeTarget.NR_LTE_3G.legacyMode)

        val lte = 1L shl (13 - 1)
        val lteCa = 1L shl (19 - 1)
        val nr = 1L shl (20 - 1)
        val umts = 1L shl (3 - 1)
        val hsdpa = 1L shl (8 - 1)
        val hsupa = 1L shl (9 - 1)
        val hspa = 1L shl (10 - 1)
        val hspap = 1L shl (15 - 1)

        assertEquals(lte or lteCa, NetworkModeTarget.LTE_ONLY.bitmask)
        assertEquals(nr or lte or lteCa, NetworkModeTarget.NR_LTE_AUTO.bitmask)
        assertEquals(
            nr or lte or lteCa or umts or hsdpa or hsupa or hspa or hspap,
            NetworkModeTarget.NR_LTE_3G.bitmask
        )

        assertEquals(0L, NetworkModeTarget.LTE_ONLY.bitmask and umts)
        assertEquals(0L, NetworkModeTarget.NR_LTE_AUTO.bitmask and umts)
        assertFalse(NetworkModeTarget.entries.any { it.name == "WCDMA_ONLY" })
    }

    @Test
    fun probeOutcomeClassificationIsAccurate() {
        assertTrue(ProbeOutcome.HEALTHY.isHealthy)
        assertFalse(ProbeOutcome.HEALTHY.isFailure)
        assertFalse(ProbeOutcome.HEALTHY.isSkipped)

        val failures = listOf(
            ProbeOutcome.CAPTIVE_PORTAL,
            ProbeOutcome.DNS_FAILED,
            ProbeOutcome.NO_ROUTE,
            ProbeOutcome.TIMEOUT
        )
        failures.forEach {
            assertFalse(it.isHealthy)
            assertTrue(it.isFailure)
            assertFalse(it.isSkipped)
        }

        val skipped = listOf(
            ProbeOutcome.SKIPPED_WIFI,
            ProbeOutcome.SKIPPED_AIRPLANE,
            ProbeOutcome.SKIPPED_DATA_OFF,
            ProbeOutcome.SKIPPED_CALL,
            ProbeOutcome.SKIPPED_VPN
        )
        skipped.forEach {
            assertFalse(it.isHealthy)
            assertFalse(it.isFailure)
            assertTrue(it.isSkipped)
        }

        assertEquals("DNS fallback", WatchdogPhase.RECOVERING_DNS.label)
    }

    @Test
    fun configDefaultsAndNormalizationClampCorrectly() {
        val defaults = WatchdogConfig()
        assertFalse(defaults.watchdogEnabled)
        assertEquals(2, defaults.checkIntervalMin)
        assertEquals(8, defaults.airplaneWaitSec)
        assertTrue(defaults.enableLevel2)
        assertEquals(NetworkModeTarget.LTE_ONLY, defaults.level2Target)
        assertEquals(3, defaults.baseCooldownMin)
        assertEquals(3, defaults.maxConsecutiveFailures)
        assertFalse(defaults.skipWhenVpnActive)
        assertEquals(BackendMode.AUTO, defaults.backendMode)
        assertTrue(defaults.autoStartOnBoot)
        assertTrue(defaults.autoFixPrivateDns)
        assertEquals(PRIVATE_DNS_CLOUDFLARE, defaults.privateDnsHostname)
        assertTrue(defaults.pocketPowerSave)
        assertTrue(defaults.mobilityProtection)

        val tooLow = ConfigStore.normalize(
            defaults.copy(
                checkIntervalMin = 0,
                airplaneWaitSec = 1,
                baseCooldownMin = -2,
                maxConsecutiveFailures = 0,
                privateDnsHostname = "invalid.example"
            )
        )
        assertEquals(1, tooLow.checkIntervalMin)
        assertEquals(5, tooLow.airplaneWaitSec)
        assertEquals(1, tooLow.baseCooldownMin)
        assertEquals(1, tooLow.maxConsecutiveFailures)
        assertEquals(PRIVATE_DNS_CLOUDFLARE, tooLow.privateDnsHostname)

        val tooHigh = ConfigStore.normalize(
            defaults.copy(
                checkIntervalMin = 60,
                airplaneWaitSec = 99,
                baseCooldownMin = 30,
                maxConsecutiveFailures = 20,
                privateDnsHostname = PRIVATE_DNS_GOOGLE
            )
        )
        assertEquals(10, tooHigh.checkIntervalMin)
        assertEquals(15, tooHigh.airplaneWaitSec)
        assertEquals(10, tooHigh.baseCooldownMin)
        assertEquals(5, tooHigh.maxConsecutiveFailures)
        assertEquals(PRIVATE_DNS_GOOGLE, tooHigh.privateDnsHostname)
    }

    @Test
    fun configStoreRoundTripsAllFieldsMigratesLegacyBackendsAndPersistsDnsHost() {
        val prefs = InMemorySharedPreferences()
        val store = ConfigStore(prefs)

        assertEquals("signalguard_config", ConfigStore.PREFS_NAME)
        assertEquals(WatchdogConfig(), store.current)

        val expected = WatchdogConfig(
            watchdogEnabled = true,
            checkIntervalMin = 7,
            airplaneWaitSec = 12,
            enableLevel2 = false,
            level2Target = NetworkModeTarget.NR_LTE_AUTO,
            baseCooldownMin = 6,
            maxConsecutiveFailures = 4,
            skipWhenVpnActive = true,
            backendMode = BackendMode.SELF_DAEMON,
            autoStartOnBoot = false,
            autoFixPrivateDns = false,
            privateDnsHostname = PRIVATE_DNS_GOOGLE,
            pocketPowerSave = false,
            mobilityProtection = false,
            enableSafe3gFallback = true
        )

        store.update { expected }
        assertEquals(expected, store.current)
        assertEquals(expected, store.configFlow.value)

        val reloaded = ConfigStore(prefs)
        assertEquals(expected, reloaded.current)
        assertEquals(PRIVATE_DNS_GOOGLE, reloaded.current.privateDnsHostname)

        // Invalid values clamp and unknown enums fall back to defaults
        prefs.edit()
            .putString(ConfigStore.KEY_LEVEL2_TARGET, "WCDMA_ONLY")
            .putString(ConfigStore.KEY_BACKEND_MODE, "LEGACY_MODE")
            .putString(ConfigStore.KEY_PRIVATE_DNS_HOSTNAME, "evil.example; reboot")
            .putInt(ConfigStore.KEY_CHECK_INTERVAL_MIN, 999)
            .putInt(ConfigStore.KEY_AIRPLANE_WAIT_SEC, 1)
            .apply()

        val sanitized = ConfigStore(prefs).current
        assertEquals(NetworkModeTarget.LTE_ONLY, sanitized.level2Target)
        assertEquals(BackendMode.AUTO, sanitized.backendMode)
        assertEquals(PRIVATE_DNS_CLOUDFLARE, sanitized.privateDnsHostname)
        assertEquals(ConfigStore.MAX_CHECK_INTERVAL_MIN, sanitized.checkIntervalMin)
        assertEquals(ConfigStore.MIN_AIRPLANE_WAIT_SEC, sanitized.airplaneWaitSec)

        // Legacy backend migration: ROOT_SU / SHIZUKU -> AUTO
        prefs.edit().putString(ConfigStore.KEY_BACKEND_MODE, "ROOT_SU").apply()
        assertEquals(BackendMode.AUTO, ConfigStore(prefs).current.backendMode)

        prefs.edit().putString(ConfigStore.KEY_BACKEND_MODE, "SHIZUKU").apply()
        assertEquals(BackendMode.AUTO, ConfigStore(prefs).current.backendMode)
    }

    @Test
    fun crashRecoveryStorePersistsAndClearsSynchronously() {
        val fakeBacking = InMemoryCrashRecoveryBacking()
        val store = CrashRecoveryStore(fakeBacking)

        assertEquals(PendingRestore.NONE, store.readPending().pending)

        val saved = store.savePending(
            pending = PendingRestore.DISABLE_AIRPLANE_MODE,
            originalSubId = 2,
            originalNetworkMode = 26,
            savedAtMs = 1_700_000_000_000L,
            reason = "L3 airplane cycle"
        )
        assertTrue(saved)
        assertEquals(1, fakeBacking.writeCount)

        val read = store.readPending()
        assertEquals(PendingRestore.DISABLE_AIRPLANE_MODE, read.pending)
        assertEquals(2, read.originalSubId)
        assertEquals(26, read.originalNetworkMode)
        assertEquals(1_700_000_000_000L, read.savedAtMs)
        assertEquals("L3 airplane cycle", read.reason)

        assertTrue(store.savePending(PendingRestore.NONE))
        assertEquals(1, fakeBacking.clearCount)
        assertEquals(PendingRestore.NONE, store.readPending().pending)

        val state = CrashRecoveryState(
            pending = PendingRestore.RESTORE_NETWORK_MODE,
            originalSubId = 1,
            originalNetworkMode = 11,
            savedAtMs = 1_700_000_001_000L,
            reason = "L2 switch"
        )
        assertTrue(store.savePending(state))
        assertEquals(state, store.readPending())

        assertTrue(store.clear())
        assertEquals(2, fakeBacking.clearCount)
        assertEquals(CrashRecoveryStore.EMPTY_STATE, store.readPending())
    }

    @Test
    fun eventLoggerEnforcesRingBufferCapAndExportsText() {
        val logsDir = tempFolder.newFolder("logs-cap")
        val codec = SimplePipeCodec()
        val logger = EventLogger(logsDir = logsDir, codec = codec, startAsyncLoad = false)
        try {
            assertTrue(logger.exportAsText().contains("No log entries"))

            for (i in 1..550) {
                logger.info("Test", "msg-$i")
            }
            assertTrue(logger.awaitIdle())

            val inMemory = logger.entries.value
            assertEquals(EventLogger.MAX_MEMORY_ENTRIES, inMemory.size)
            assertEquals(51L, inMemory.first().id)
            assertEquals(550L, inMemory.last().id)
            assertEquals("msg-51", inMemory.first().message)
            assertEquals("msg-550", inMemory.last().message)

            val exported = logger.exportAsText()
            assertTrue(exported.contains("500 entries"))
            assertTrue(exported.contains("[INFO] [Test] msg-550"))
            assertFalse(exported.contains("[INFO] [Test] msg-50\n"))
        } finally {
            logger.shutdown()
        }
    }

    @Test
    fun eventLoggerStartupLoadKeepsIdsUniqueAndMonotonicInMemoryAndOnDisk() {
        val logsDir = tempFolder.newFolder("logs-startup")
        val logFile = File(logsDir, EventLogger.LOG_FILE_NAME)
        val baseCodec = SimplePipeCodec()

        val initialLines = (1..100).joinToString("\n", postfix = "\n") { id ->
            baseCodec.encode(LogEntry(id.toLong(), 1_700_000_000_000L + id, LogLevel.INFO, "Boot", "persisted-$id"))
        }
        logFile.writeText(initialLines)

        val decodeStarted = CountDownLatch(1)
        val releaseDecode = CountDownLatch(1)
        val blockingCodec = object : LogLineCodec {
            override fun encode(entry: LogEntry): String = baseCodec.encode(entry)
            override fun decode(line: String): LogEntry? {
                decodeStarted.countDown()
                assertTrue(releaseDecode.await(5, TimeUnit.SECONDS))
                return baseCodec.decode(line)
            }
        }

        val logger = EventLogger(logsDir = logsDir, codec = blockingCodec, startAsyncLoad = true)
        try {
            assertTrue(decodeStarted.await(5, TimeUnit.SECONDS))

            logger.warn("Watchdog", "during-load-1")
            logger.recovery("Radio", "during-load-2")

            releaseDecode.countDown()
            assertTrue(logger.awaitIdle())

            logger.info("Watchdog", "after-load-3")
            assertTrue(logger.awaitIdle())

            val memEntries = logger.entries.value
            val diskEntries = logFile.readLines()
                .filter { it.isNotBlank() }
                .mapNotNull { baseCodec.decode(it) }

            assertEquals((1L..103L).toList(), memEntries.map { it.id })
            assertEquals((1L..103L).toList(), diskEntries.map { it.id })
            assertEquals(memEntries.map { it.message }, diskEntries.map { it.message })
        } finally {
            releaseDecode.countDown()
            logger.shutdown()
        }
    }

    @Test
    fun eventLoggerClearDuringStartupPreventsResurrectionAndResetsIds() {
        val logsDir = tempFolder.newFolder("logs-clear")
        val logFile = File(logsDir, EventLogger.LOG_FILE_NAME)
        val baseCodec = SimplePipeCodec()

        val initialLines = (1..20).joinToString("\n", postfix = "\n") { id ->
            baseCodec.encode(LogEntry(id.toLong(), 1_700_000_000_000L + id, LogLevel.INFO, "Old", "old-$id"))
        }
        logFile.writeText(initialLines)

        val decodeStarted = CountDownLatch(1)
        val releaseDecode = CountDownLatch(1)
        val blockingCodec = object : LogLineCodec {
            override fun encode(entry: LogEntry): String = baseCodec.encode(entry)
            override fun decode(line: String): LogEntry? {
                decodeStarted.countDown()
                assertTrue(releaseDecode.await(5, TimeUnit.SECONDS))
                return baseCodec.decode(line)
            }
        }

        val logger = EventLogger(logsDir = logsDir, codec = blockingCodec, startAsyncLoad = true)
        try {
            assertTrue(decodeStarted.await(5, TimeUnit.SECONDS))
            logger.warn("Pre", "pre-clear")

            logger.clear()
            logger.info("Post", "post-clear")

            releaseDecode.countDown()
            assertTrue(logger.awaitIdle())

            val memEntries = logger.entries.value
            assertEquals(1, memEntries.size)
            assertEquals(1L, memEntries.first().id)
            assertEquals("post-clear", memEntries.first().message)

            val diskEntries = logFile.readLines()
                .filter { it.isNotBlank() }
                .mapNotNull { baseCodec.decode(it) }
            assertEquals(1, diskEntries.size)
            assertEquals(1L, diskEntries.first().id)
            assertEquals("post-clear", diskEntries.first().message)
        } finally {
            releaseDecode.countDown()
            logger.shutdown()
        }
    }

    @Test
    fun cellTowerInfoDataClassHoldsValues() {
        val info = CellTowerInfo(pci = 123, rsrpDbm = -95, sinrDb = 12, earfcn = 1300, cellTech = "LTE")
        assertEquals(123, info.pci)
        assertEquals(-95, info.rsrpDbm)
        assertEquals(12, info.sinrDb)
        assertEquals(1300, info.earfcn)
        assertEquals("LTE", info.cellTech)
    }

    private class SimplePipeCodec : LogLineCodec {
        override fun encode(entry: LogEntry): String {
            return "${entry.id}|${entry.timestampMs}|${entry.level.name}|${entry.tag}|${entry.message}"
        }

        override fun decode(line: String): LogEntry? {
            val parts = line.split('|', limit = 5)
            if (parts.size != 5) return null
            val id = parts[0].toLongOrNull() ?: return null
            val ts = parts[1].toLongOrNull() ?: return null
            val level = LogLevel.entries.firstOrNull { it.name == parts[2] } ?: return null
            return LogEntry(id = id, timestampMs = ts, level = level, tag = parts[3], message = parts[4])
        }
    }

    private class InMemoryCrashRecoveryBacking : CrashRecoveryBacking {
        private var current: CrashRecoveryState = CrashRecoveryStore.EMPTY_STATE
        var writeCount: Int = 0
        var clearCount: Int = 0

        override fun writeSync(state: CrashRecoveryState): Boolean {
            writeCount++
            current = state
            return true
        }

        override fun read(): CrashRecoveryState = current

        override fun clearSync(): Boolean {
            clearCount++
            current = CrashRecoveryStore.EMPTY_STATE
            return true
        }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int =
            (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long =
            (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float =
            (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (data[key] as? Boolean) ?: defValue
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
                pending.forEach { (k, v) ->
                    if (v == null) data.remove(k) else data[k] = v
                }
                return true
            }

            override fun apply() {
                commit()
            }
        }
    }
}
