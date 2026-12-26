package com.signalguard.s24.platform.daemon

import android.annotation.SuppressLint
import android.os.Build
import android.os.IBinder
import android.os.Process
import androidx.annotation.Keep
import com.signalguard.s24.daemon.IRadioControlService
import com.signalguard.s24.platform.oem.OemDeviceHelper
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Internal shell command execution result with exit code and timeout indicator.
 */
internal data class ShellExecResult(
    val exitCode: Int,
    val output: String,
    val timedOut: Boolean = false
)

/**
 * OEM-specific shell command pair for opening the hidden radio / band selection menu.
 */
internal data class HiddenRadioMenuCommands(
    val primaryCmd: String,
    val fallbackCmd: String,
    val displayLabel: String
)

/**
 * Implementation of [IRadioControlService] hosted inside the CellWatch local shell daemon.
 */
@Keep
class RadioControlImpl(
    private val allowExitOnDestroy: Boolean = false
) : IRadioControlService.Stub() {

    init {
        ensureHiddenApiExempted()
    }

    override fun getUid(): Int = Process.myUid()

    override fun execShell(cmd: String?, timeoutMs: Int): String {
        val command = cmd?.trim().orEmpty()
        if (command.isEmpty()) return ""
        val result = execShellInternal(command, timeoutMs)
        return when {
            result.timedOut -> {
                if (result.output.isEmpty()) {
                    "TIMEOUT"
                } else {
                    "TIMEOUT\n${result.output}"
                }
            }
            else -> result.output
        }
    }

    override fun setMobileDataEnabled(enabled: Boolean): Boolean {
        val verb = if (enabled) "enable" else "disable"

        // 1) Standard AOSP / OEM command via svc.
        if (execShellInternal("svc data $verb", SHELL_CMD_TIMEOUT_MS).exitCode == 0) {
            return true
        }

        // 2) Fallback via cmd phone.
        if (execShellInternal("cmd phone data $verb", SHELL_CMD_TIMEOUT_MS).exitCode == 0) {
            return true
        }

        // 3) Reflection fallback on ITelephony across dual-SIM API signatures.
        return setMobileDataViaReflection(enabled)
    }

    override fun setAirplaneModeEnabled(enabled: Boolean): Boolean {
        val verb = if (enabled) "enable" else "disable"

        // 1) Canonical UID 2000 path: triggers ConnectivityService and protected broadcast.
        if (execShellInternal("cmd connectivity airplane-mode $verb", SHELL_CMD_TIMEOUT_MS).exitCode == 0) {
            return true
        }

        // 2) Reflection fallback on IConnectivityManager.setAirplaneMode(boolean).
        if (setAirplaneModeViaReflection(enabled)) {
            return true
        }

        // 3) Last-resort fallback via global setting + protected broadcast (UID 0/2000).
        val value = if (enabled) "1" else "0"
        val stateBool = if (enabled) "true" else "false"
        val settingsOk = execShellInternal(
            "settings put global airplane_mode_on $value",
            SHELL_CMD_TIMEOUT_MS
        ).exitCode == 0
        if (settingsOk) {
            execShellInternal(
                "am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $stateBool",
                SHELL_CMD_TIMEOUT_MS
            )
        }
        return settingsOk
    }

    override fun getAirplaneModeState(): String {
        val cmdResult = execShellInternal("cmd connectivity airplane-mode", STATE_CMD_TIMEOUT_MS)
        if (cmdResult.exitCode == 0) {
            when (cmdResult.output.trim().lowercase()) {
                STATE_ENABLED -> return STATE_ENABLED
                STATE_DISABLED -> return STATE_DISABLED
            }
        }

        val settingsResult = execShellInternal(
            "settings get global airplane_mode_on",
            STATE_CMD_TIMEOUT_MS
        )
        if (settingsResult.exitCode == 0) {
            when (settingsResult.output.trim()) {
                "1" -> return STATE_ENABLED
                "0" -> return STATE_DISABLED
            }
        }
        return STATE_UNKNOWN
    }

    override fun setAllowedNetworkMode(subId: Int, bitmask: Long, legacyMode: Int): Boolean {
        if (bitmask <= 0L && legacyMode < 0) return false
        val targetSubId = if (subId > 0) subId else getDefaultDataSubId()

        // 1) Modern API: ITelephony.setAllowedNetworkTypesForReason(subId, REASON_USER=0, bitmask).
        if (bitmask > 0L && targetSubId > 0) {
            if (setAllowedNetworkTypesViaReflection(targetSubId, bitmask)) {
                return true
            }
        }

        // 2) Settings.Global fallback (multi-SIM keys indexed by subId).
        if (legacyMode >= 0) {
            val subOk = if (targetSubId > 0) {
                execShellInternal(
                    "settings put global preferred_network_mode$targetSubId $legacyMode",
                    SHELL_CMD_TIMEOUT_MS
                ).exitCode == 0
            } else {
                false
            }
            val globalOk = execShellInternal(
                "settings put global preferred_network_mode $legacyMode",
                SHELL_CMD_TIMEOUT_MS
            ).exitCode == 0
            if (subOk || globalOk) {
                return true
            }
        }

        return false
    }

    override fun setPrivateDns(mode: String?, specifier: String?): Boolean {
        val cleanMode = sanitizePrivateDnsMode(mode) ?: return false

        return when (cleanMode) {
            PRIVATE_DNS_MODE_HOSTNAME -> {
                val cleanHost = sanitizePrivateDnsSpecifier(specifier) ?: return false
                // Write specifier FIRST: ConnectivityService reacts immediately when mode flips to 'hostname'.
                val hostRes = execShellInternal(
                    "settings put global private_dns_specifier $cleanHost",
                    SHELL_CMD_TIMEOUT_MS
                )
                if (hostRes.exitCode != 0) return false
                val modeRes = execShellInternal(
                    "settings put global private_dns_mode $cleanMode",
                    SHELL_CMD_TIMEOUT_MS
                )
                modeRes.exitCode == 0
            }
            else -> {
                execShellInternal(
                    "settings put global private_dns_mode $cleanMode",
                    SHELL_CMD_TIMEOUT_MS
                ).exitCode == 0
            }
        }
    }

    override fun getDefaultDataSubId(): Int {
        // 1) SubscriptionManager public/reflective API.
        val fromManager = runCatching {
            val cls = Class.forName("android.telephony.SubscriptionManager")
            val method = cls.getMethod("getDefaultDataSubscriptionId")
            (method.invoke(null) as? Int) ?: INVALID_SUB_ID
        }.getOrDefault(INVALID_SUB_ID)
        if (fromManager > 0) return fromManager

        // 2) Direct reflection on isub service.
        val fromISub = runCatching {
            val binder = getSystemServiceBinder("isub") ?: return@runCatching INVALID_SUB_ID
            val stub = Class.forName("com.android.internal.telephony.ISub\$Stub")
            val service = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                ?: return@runCatching INVALID_SUB_ID
            (service.javaClass.getMethod("getDefaultDataSubId").invoke(service) as? Int)
                ?: INVALID_SUB_ID
        }.getOrDefault(INVALID_SUB_ID)
        if (fromISub > 0) return fromISub

        // 3) Settings.Global fallback.
        val settingsRes = execShellInternal(
            "settings get global multi_sim_data_call",
            STATE_CMD_TIMEOUT_MS
        )
        if (settingsRes.exitCode == 0) {
            val parsed = settingsRes.output.trim().toIntOrNull()
            if (parsed != null && parsed > 0) return parsed
        }
        return INVALID_SUB_ID
    }

    override fun destroy() {
        if (!allowExitOnDestroy) return
        Thread(
            {
                runCatching { Thread.sleep(150L) }
                exitProcess(0)
            },
            "CellWatch-DaemonExit"
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun execShellInternal(command: String, timeoutMs: Int): ShellExecResult {
        val clampedTimeoutMs = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS).toLong()
        var process: java.lang.Process? = null
        val outputBuffer = ByteArrayOutputStream()
        var drainThread: Thread? = null

        return try {
            val started = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            process = started

            drainThread = Thread(
                { drainStream(started.inputStream, outputBuffer) },
                "CellWatch-ShellDrain"
            ).apply {
                isDaemon = true
                start()
            }

            val finished = started.waitFor(clampedTimeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                started.destroyForcibly()
                runCatching { drainThread.join(DRAIN_JOIN_MS) }
                return ShellExecResult(
                    exitCode = EXIT_TIMEOUT,
                    output = outputBuffer.toString(StandardCharsets.UTF_8.name()).trim(),
                    timedOut = true
                )
            }

            runCatching { drainThread.join(DRAIN_JOIN_MS) }
            ShellExecResult(
                exitCode = started.exitValue(),
                output = outputBuffer.toString(StandardCharsets.UTF_8.name()).trim(),
                timedOut = false
            )
        } catch (t: Throwable) {
            process?.destroyForcibly()
            runCatching { drainThread?.join(DRAIN_JOIN_MS) }
            ShellExecResult(
                exitCode = EXIT_ERROR,
                output = "ERROR: ${t.message ?: t.javaClass.simpleName}",
                timedOut = false
            )
        } finally {
            process?.let { proc ->
                runCatching { proc.inputStream.close() }
                runCatching { proc.outputStream.close() }
                runCatching { proc.errorStream.close() }
                if (proc.isAlive) {
                    runCatching { proc.destroyForcibly() }
                }
            }
        }
    }

    private fun drainStream(input: InputStream, target: ByteArrayOutputStream) {
        val buffer = ByteArray(4096)
        try {
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                val remaining = MAX_OUTPUT_BYTES - target.size()
                if (remaining > 0) {
                    target.write(buffer, 0, minOf(read, remaining))
                }
            }
        } catch (_: Throwable) {
            // Stream closed when the child process exited or was killed.
        }
    }

    private fun setMobileDataViaReflection(enabled: Boolean): Boolean {
        val telephony = getITelephonyService() ?: return false
        val subId = getDefaultDataSubId()
        val clazz = telephony.javaClass

        val attempts = listOf<() -> Boolean>(
            {
                if (subId <= 0) return@listOf false
                val method = clazz.getMethod(
                    "setDataEnabledForReason",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    String::class.java
                )
                method.invoke(telephony, subId, DATA_ENABLE_REASON_USER, enabled, SHELL_PACKAGE)
                true
            },
            {
                if (subId <= 0) return@listOf false
                val method = clazz.getMethod(
                    "setUserDataEnabled",
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType
                )
                method.invoke(telephony, subId, enabled)
                true
            },
            {
                if (subId <= 0) return@listOf false
                val method = clazz.getMethod(
                    "setDataEnabled",
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType
                )
                method.invoke(telephony, subId, enabled)
                true
            },
            {
                val method = clazz.getMethod("setDataEnabled", Boolean::class.javaPrimitiveType)
                method.invoke(telephony, enabled)
                true
            }
        )

        for (attempt in attempts) {
            val ok = runCatching(attempt).getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    private fun setAirplaneModeViaReflection(enabled: Boolean): Boolean {
        return runCatching {
            val binder = getSystemServiceBinder("connectivity") ?: return@runCatching false
            val stub = Class.forName("android.net.IConnectivityManager\$Stub")
            val cm = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                ?: return@runCatching false
            val method = cm.javaClass.getMethod("setAirplaneMode", Boolean::class.javaPrimitiveType)
            method.invoke(cm, enabled)
            true
        }.getOrDefault(false)
    }

    private fun setAllowedNetworkTypesViaReflection(subId: Int, bitmask: Long): Boolean {
        val telephony = getITelephonyService() ?: return false
        return runCatching {
            val method = telephony.javaClass.getMethod(
                "setAllowedNetworkTypesForReason",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Long::class.javaPrimitiveType
            )
            val result = method.invoke(telephony, subId, ALLOWED_NETWORK_TYPES_REASON_USER, bitmask)
            (result as? Boolean) ?: true
        }.getOrDefault(false)
    }

    private fun getITelephonyService(): Any? {
        return runCatching {
            val binder = getSystemServiceBinder("phone") ?: return@runCatching null
            val stub = Class.forName("com.android.internal.telephony.ITelephony\$Stub")
            stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        }.getOrNull()
    }

    @SuppressLint("PrivateApi")
    private fun getSystemServiceBinder(name: String): IBinder? {
        return runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val getService = sm.getMethod("getService", String::class.java)
            getService.invoke(null, name) as? IBinder
        }.getOrNull()
    }

    companion object {
        const val SHELL_PACKAGE = "com.android.shell"
        const val PRIVATE_DNS_MODE_OFF = "off"
        const val PRIVATE_DNS_MODE_OPPORTUNISTIC = "opportunistic"
        const val PRIVATE_DNS_MODE_HOSTNAME = "hostname"
        const val CLOUDFLARE_PRIVATE_DNS_HOST = "1dot1dot1dot1.cloudflare-dns.com"
        const val GOOGLE_PRIVATE_DNS_HOST = "dns.google"

        const val STATE_ENABLED = "enabled"
        const val STATE_DISABLED = "disabled"
        const val STATE_UNKNOWN = "unknown"

        const val SAMSUNG_BAND_MENU_START_CMD =
            "am start -n com.samsung.android.app.telephonyui/.hiddennetworksetting.MainActivity"
        const val SAMSUNG_BAND_SECRET_CODE_CMD =
            "am broadcast -a com.samsung.android.action.SECRET_CODE -d android_secret_code://2263"
        const val AOSP_RADIO_INFO_START_CMD =
            "am start -n com.android.phone/.settings.RadioInfo"
        const val AOSP_SETTINGS_RADIO_INFO_START_CMD =
            "am start -n com.android.settings/.RadioInfo"
        const val XIAOMI_TESTING_SETTINGS_CMD =
            "am start -n com.android.settings/.TestingSettings"

        private const val INVALID_SUB_ID = -1
        private const val ALLOWED_NETWORK_TYPES_REASON_USER = 0
        private const val DATA_ENABLE_REASON_USER = 0

        private const val MIN_TIMEOUT_MS = 500
        private const val MAX_TIMEOUT_MS = 60_000
        private const val SHELL_CMD_TIMEOUT_MS = 8_000
        private const val STATE_CMD_TIMEOUT_MS = 4_000
        private const val DRAIN_JOIN_MS = 500L
        private const val MAX_OUTPUT_BYTES = 64 * 1024
        private const val EXIT_TIMEOUT = -124
        private const val EXIT_ERROR = -1

        private val hiddenApiExempted = AtomicBoolean(false)
        private val HOSTNAME_REGEX = Regex("^[a-zA-Z0-9.-]+$")
        private val ALLOWED_DNS_MODES = setOf(
            PRIVATE_DNS_MODE_OFF,
            PRIVATE_DNS_MODE_OPPORTUNISTIC,
            PRIVATE_DNS_MODE_HOSTNAME
        )

        internal fun ensureHiddenApiExempted() {
            if (hiddenApiExempted.compareAndSet(false, true)) {
                runCatching {
                    HiddenApiBypass.addHiddenApiExemptions("L")
                }
            }
        }

        internal fun resolveHiddenRadioMenuCommands(
            manufacturer: String? = Build.MANUFACTURER,
            brand: String? = Build.BRAND
        ): HiddenRadioMenuCommands {
            return when {
                OemDeviceHelper.isSamsung(manufacturer) -> HiddenRadioMenuCommands(
                    primaryCmd = SAMSUNG_BAND_MENU_START_CMD,
                    fallbackCmd = SAMSUNG_BAND_SECRET_CODE_CMD,
                    displayLabel = "Band Selection (*#2263#)"
                )
                OemDeviceHelper.isXiaomiFamily(manufacturer, brand) -> HiddenRadioMenuCommands(
                    primaryCmd = AOSP_RADIO_INFO_START_CMD,
                    fallbackCmd = XIAOMI_TESTING_SETTINGS_CMD,
                    displayLabel = "Testing Menu (*#*#4636#*#*)"
                )
                else -> HiddenRadioMenuCommands(
                    primaryCmd = AOSP_RADIO_INFO_START_CMD,
                    fallbackCmd = AOSP_SETTINGS_RADIO_INFO_START_CMD,
                    displayLabel = "RadioInfo menu"
                )
            }
        }

        internal fun sanitizePrivateDnsMode(mode: String?): String? {
            val normalized = mode?.trim()?.lowercase() ?: return null
            return normalized.takeIf { it in ALLOWED_DNS_MODES }
        }

        internal fun sanitizePrivateDnsSpecifier(specifier: String?): String? {
            val normalized = specifier?.trim() ?: return null
            if (normalized.isEmpty() || normalized.length > 253) return null
            if (!HOSTNAME_REGEX.matches(normalized)) return null
            if (normalized.startsWith('.') || normalized.endsWith('.')) return null
            if (normalized.startsWith('-') || normalized.endsWith('-')) return null
            if (normalized.contains("..")) return null
            val labels = normalized.split('.')
            if (labels.any { it.isEmpty() || it.length > 63 || it.startsWith('-') || it.endsWith('-') }) {
                return null
            }
            return normalized
        }
    }
}
