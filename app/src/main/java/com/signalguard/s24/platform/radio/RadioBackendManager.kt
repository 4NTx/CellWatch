package com.signalguard.s24.platform.radio

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.signalguard.s24.daemon.IRadioControlService
import com.signalguard.s24.data.ConfigStore
import com.signalguard.s24.data.EventLogger
import com.signalguard.s24.domain.model.ActiveBackend
import com.signalguard.s24.domain.model.BackendMode
import com.signalguard.s24.domain.model.NetworkModeTarget
import com.signalguard.s24.domain.model.RadioActionResult
import com.signalguard.s24.domain.radio.RadioExecutor
import com.signalguard.s24.platform.accessibility.QuickSettingsAccessibilityService
import com.signalguard.s24.platform.daemon.DaemonBinderProvider
import com.signalguard.s24.platform.daemon.RadioControlImpl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal data class BackendAvailability(
    val selfDaemonAlive: Boolean,
    val accessibilityEnabled: Boolean
)

internal object BackendSelector {
    const val PRIVATE_DNS_REQUIRES_PRIVILEGED_MSG =
        "Automatic Private DNS requires the ADB Daemon backend."

    fun resolve(mode: BackendMode, availability: BackendAvailability): ActiveBackend {
        return when (mode) {
            BackendMode.AUTO -> when {
                availability.selfDaemonAlive -> ActiveBackend.SELF_DAEMON
                availability.accessibilityEnabled -> ActiveBackend.ACCESSIBILITY
                else -> ActiveBackend.ASSISTANT_ONLY
            }
            BackendMode.SELF_DAEMON ->
                if (availability.selfDaemonAlive) ActiveBackend.SELF_DAEMON
                else ActiveBackend.ASSISTANT_ONLY
            BackendMode.ACCESSIBILITY ->
                if (availability.accessibilityEnabled) ActiveBackend.ACCESSIBILITY
                else ActiveBackend.ASSISTANT_ONLY
            BackendMode.ASSISTANT_ONLY -> ActiveBackend.ASSISTANT_ONLY
        }
    }

    fun formatStatusSummary(backend: ActiveBackend): String {
        return when (backend) {
            ActiveBackend.SELF_DAEMON ->
                "Active: ADB Daemon - L0.5 Private DNS, L1, L2, L3, and hidden radio menu (screen-off capable)"
            ActiveBackend.ACCESSIBILITY ->
                "Active: Accessibility - automated L1 mobile data and L3 airplane mode cycles (no PC required)"
            ActiveBackend.ASSISTANT_ONLY ->
                "Manual mode: enable Accessibility in Permissions or start the local ADB Daemon"
        }
    }
}

/**
 * 3-tier radio execution coordinator (no root, no third-party dependencies):
 * AUTO: SELF_DAEMON -> ACCESSIBILITY -> ASSISTANT_ONLY.
 */
class RadioBackendManager(
    private val context: Context,
    private val configStore: ConfigStore,
    private val logger: EventLogger
) : RadioExecutor {

    private val appContext = context.applicationContext

    override fun activeBackend(): ActiveBackend = resolveBackend()

    /**
     * Strictly non-blocking backend lookup suitable for main thread and Quick Settings tile updates.
     */
    fun activeBackendCached(): ActiveBackend = resolveBackend()

    private fun resolveBackend(): ActiveBackend {
        val mode = configStore.current.backendMode
        val availability = BackendAvailability(
            selfDaemonAlive = DaemonBinderProvider.isAlive(),
            accessibilityEnabled = QuickSettingsAccessibilityService.isServiceEnabled(appContext)
        )
        return BackendSelector.resolve(mode, availability)
    }

    override fun isAvailable(): Boolean = activeBackend() != ActiveBackend.ASSISTANT_ONLY

    fun backendStatusSummary(): String = BackendSelector.formatStatusSummary(activeBackend())

    override suspend fun toggleMobileData(disableSec: Int): RadioActionResult {
        val backend = activeBackend()
        val safeSec = disableSec.coerceIn(MIN_DATA_DISABLE_SEC, MAX_DATA_DISABLE_SEC)
        return when (backend) {
            ActiveBackend.SELF_DAEMON -> executeDaemonDataToggle(safeSec)
            ActiveBackend.ACCESSIBILITY -> {
                val service = QuickSettingsAccessibilityService.instance
                    ?: return RadioActionResult(
                        success = false,
                        backend = ActiveBackend.ACCESSIBILITY,
                        detail = "Accessibility service is enabled but not yet connected."
                    )
                service.toggleMobileData(safeSec)
            }
            ActiveBackend.ASSISTANT_ONLY -> RadioActionResult(
                success = false,
                backend = ActiveBackend.ASSISTANT_ONLY,
                detail = "Enable Accessibility in Permissions or start the ADB Daemon to toggle mobile data automatically."
            )
        }
    }

    override suspend fun switchNetworkMode(target: NetworkModeTarget, subId: Int): RadioActionResult {
        val backend = activeBackend()
        return when (backend) {
            ActiveBackend.SELF_DAEMON -> executeDaemonNetworkModeSwitch(target, subId)
            ActiveBackend.ACCESSIBILITY, ActiveBackend.ASSISTANT_ONLY -> RadioActionResult(
                success = false,
                backend = backend,
                detail = "Network mode switching requires the ADB Daemon backend."
            )
        }
    }

    override suspend fun cycleAirplaneMode(waitSec: Int): RadioActionResult {
        val backend = activeBackend()
        val safeSec = waitSec.coerceIn(MIN_AIRPLANE_WAIT_SEC, MAX_AIRPLANE_WAIT_SEC)
        return when (backend) {
            ActiveBackend.SELF_DAEMON -> executeDaemonAirplaneCycle(safeSec)
            ActiveBackend.ACCESSIBILITY -> {
                val service = QuickSettingsAccessibilityService.instance
                    ?: return RadioActionResult(
                        success = false,
                        backend = ActiveBackend.ACCESSIBILITY,
                        detail = "Accessibility service is enabled but not yet connected."
                    )
                service.cycleAirplaneMode(safeSec)
            }
            ActiveBackend.ASSISTANT_ONLY -> RadioActionResult(
                success = false,
                backend = ActiveBackend.ASSISTANT_ONLY,
                detail = "Enable Accessibility in Permissions or start the ADB Daemon to cycle airplane mode automatically."
            )
        }
    }

    override suspend fun applyPrivateDns(mode: String, specifier: String): RadioActionResult {
        val backend = activeBackend()
        if (backend != ActiveBackend.SELF_DAEMON) {
            return RadioActionResult(
                success = false,
                backend = backend,
                detail = BackendSelector.PRIVATE_DNS_REQUIRES_PRIVILEGED_MSG
            )
        }

        val cleanMode = RadioControlImpl.sanitizePrivateDnsMode(mode)
            ?: return RadioActionResult(
                success = false,
                backend = backend,
                detail = "Invalid Private DNS mode: $mode"
            )
        val cleanSpecifier = if (cleanMode == RadioControlImpl.PRIVATE_DNS_MODE_HOSTNAME) {
            RadioControlImpl.sanitizePrivateDnsSpecifier(specifier)
                ?: return RadioActionResult(
                    success = false,
                    backend = backend,
                    detail = "Invalid Private DNS hostname: $specifier"
                )
        } else {
            ""
        }

        val service = resolveDaemonService()
            ?: return RadioActionResult(
                success = false,
                backend = backend,
                detail = "ADB Daemon backend is unavailable."
            )

        val desc = if (cleanSpecifier.isNotEmpty()) "$cleanMode ($cleanSpecifier)" else cleanMode
        return withContext(Dispatchers.IO) {
            try {
                val ok = service.setPrivateDns(cleanMode, cleanSpecifier)
                if (ok) {
                    logger.info(TAG, "Private DNS applied via ${backend.label}: $desc")
                    RadioActionResult(
                        success = true,
                        backend = backend,
                        detail = "Private DNS configured to $desc."
                    )
                } else {
                    RadioActionResult(
                        success = false,
                        backend = backend,
                        detail = "Failed to apply Private DNS via ${backend.label}."
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.warn(TAG, "Private DNS IPC error: ${t.message}")
                RadioActionResult(
                    success = false,
                    backend = backend,
                    detail = "IPC error applying Private DNS: ${t.message ?: t.javaClass.simpleName}"
                )
            }
        }
    }

    override suspend fun ensureDataEnabled(): RadioActionResult {
        val backend = activeBackend()
        return when (backend) {
            ActiveBackend.SELF_DAEMON -> {
                val service = resolveDaemonService()
                    ?: return RadioActionResult(
                        success = false,
                        backend = backend,
                        detail = "ADB Daemon backend is unavailable to restore mobile data."
                    )
                withContext(Dispatchers.IO) {
                    try {
                        val ok = service.setMobileDataEnabled(true)
                        RadioActionResult(
                            success = ok,
                            backend = backend,
                            detail = if (ok) {
                                "Mobile data confirmed enabled via ${backend.label}."
                            } else {
                                "Failed to re-enable mobile data via ${backend.label}."
                            }
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        RadioActionResult(
                            success = false,
                            backend = backend,
                            detail = "Error re-enabling mobile data: ${t.message ?: t.javaClass.simpleName}"
                        )
                    }
                }
            }
            ActiveBackend.ACCESSIBILITY -> {
                val service = QuickSettingsAccessibilityService.instance
                    ?: return RadioActionResult(
                        success = false,
                        backend = ActiveBackend.ACCESSIBILITY,
                        detail = "Accessibility service is not connected to restore mobile data."
                    )
                service.ensureDataEnabledOnly()
            }
            ActiveBackend.ASSISTANT_ONLY -> RadioActionResult(
                success = false,
                backend = ActiveBackend.ASSISTANT_ONLY,
                detail = "Re-enable mobile data manually in system settings."
            )
        }
    }

    override suspend fun ensureAirplaneDisabled(): RadioActionResult {
        val backend = activeBackend()
        return when (backend) {
            ActiveBackend.SELF_DAEMON -> {
                val service = resolveDaemonService()
                    ?: return RadioActionResult(
                        success = false,
                        backend = backend,
                        detail = "ADB Daemon backend is unavailable to disable airplane mode."
                    )
                withContext(Dispatchers.IO) {
                    try {
                        val state = runCatching { service.airplaneModeState }.getOrDefault(
                            RadioControlImpl.STATE_UNKNOWN
                        )
                        if (state == RadioControlImpl.STATE_DISABLED) {
                            return@withContext RadioActionResult(
                                success = true,
                                backend = backend,
                                detail = "Airplane mode is already disabled."
                            )
                        }
                        val ok = service.setAirplaneModeEnabled(false)
                        RadioActionResult(
                            success = ok,
                            backend = backend,
                            detail = if (ok) {
                                "Airplane mode disabled via ${backend.label}."
                            } else {
                                "Failed to disable airplane mode via ${backend.label}."
                            }
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        RadioActionResult(
                            success = false,
                            backend = backend,
                            detail = "Error disabling airplane mode: ${t.message ?: t.javaClass.simpleName}"
                        )
                    }
                }
            }
            ActiveBackend.ACCESSIBILITY -> {
                val service = QuickSettingsAccessibilityService.instance
                if (service != null) {
                    service.ensureAirplaneDisabledOnly()
                } else {
                    val alreadyOff = runCatching {
                        Settings.Global.getInt(
                            appContext.contentResolver,
                            Settings.Global.AIRPLANE_MODE_ON,
                            0
                        ) == 0
                    }.getOrDefault(false)
                    if (alreadyOff) {
                        RadioActionResult(
                            success = true,
                            backend = ActiveBackend.ACCESSIBILITY,
                            detail = "Airplane mode is already disabled."
                        )
                    } else {
                        RadioActionResult(
                            success = false,
                            backend = ActiveBackend.ACCESSIBILITY,
                            detail = "Accessibility service is not connected to disable airplane mode."
                        )
                    }
                }
            }
            ActiveBackend.ASSISTANT_ONLY -> RadioActionResult(
                success = false,
                backend = ActiveBackend.ASSISTANT_ONLY,
                detail = "Disable airplane mode manually in system settings."
            )
        }
    }

    override suspend fun launchBandMenu(): RadioActionResult = launchRadioInfoMenu()

    suspend fun launchRadioInfoMenu(): RadioActionResult {
        val backend = activeBackend()
        if (backend != ActiveBackend.SELF_DAEMON) {
            return RadioActionResult(
                success = false,
                backend = backend,
                detail = "Hidden radio menu requires the ADB Daemon backend."
            )
        }
        return withContext(Dispatchers.IO) {
            val service = resolveDaemonService()
                ?: return@withContext RadioActionResult(
                    success = false,
                    backend = backend,
                    detail = "ADB Daemon backend is unavailable."
                )
            val menuCommands = RadioControlImpl.resolveHiddenRadioMenuCommands(
                Build.MANUFACTURER,
                Build.BRAND
            )
            try {
                val primaryOut = service.execShell(menuCommands.primaryCmd, RADIO_MENU_TIMEOUT_MS).orEmpty()
                if (isShellStartSuccessful(primaryOut)) {
                    logger.info(TAG, "${menuCommands.displayLabel} opened via ${backend.label}.")
                    return@withContext RadioActionResult(
                        success = true,
                        backend = backend,
                        detail = "${menuCommands.displayLabel} opened via ${backend.label}."
                    )
                }

                val fallbackOut = service.execShell(menuCommands.fallbackCmd, RADIO_MENU_TIMEOUT_MS).orEmpty()
                if (isShellStartSuccessful(fallbackOut)) {
                    logger.info(TAG, "${menuCommands.displayLabel} triggered via fallback (${backend.label}).")
                    RadioActionResult(
                        success = true,
                        backend = backend,
                        detail = "${menuCommands.displayLabel} triggered via fallback (${backend.label})."
                    )
                } else {
                    RadioActionResult(
                        success = false,
                        backend = backend,
                        detail = "System rejected opening ${menuCommands.displayLabel} via ${backend.label}."
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                RadioActionResult(
                    success = false,
                    backend = backend,
                    detail = "Error opening ${menuCommands.displayLabel}: ${t.message ?: t.javaClass.simpleName}"
                )
            }
        }
    }

    private suspend fun executeDaemonDataToggle(disableSec: Int): RadioActionResult {
        val service = resolveDaemonService()
            ?: return RadioActionResult(
                success = false,
                backend = ActiveBackend.SELF_DAEMON,
                detail = "ADB Daemon backend is unavailable."
            )

        var disabled = false
        return withContext(Dispatchers.IO) {
            try {
                disabled = service.setMobileDataEnabled(false)
                if (!disabled) {
                    return@withContext RadioActionResult(
                        success = false,
                        backend = ActiveBackend.SELF_DAEMON,
                        detail = "Failed to disable mobile data via ADB Daemon."
                    )
                }

                delay(disableSec * 1000L)

                val enabledBack = service.setMobileDataEnabled(true)
                if (enabledBack) {
                    disabled = false
                    RadioActionResult(
                        success = true,
                        backend = ActiveBackend.SELF_DAEMON,
                        detail = "Mobile data cycled via ADB Daemon (${disableSec}s)."
                    )
                } else {
                    RadioActionResult(
                        success = false,
                        backend = ActiveBackend.SELF_DAEMON,
                        detail = "Mobile data was disabled, but failed to re-enable via ADB Daemon."
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.warn(TAG, "L1 error via ADB Daemon: ${t.message}")
                RadioActionResult(
                    success = false,
                    backend = ActiveBackend.SELF_DAEMON,
                    detail = "L1 IPC error (ADB Daemon): ${t.message ?: t.javaClass.simpleName}"
                )
            } finally {
                if (disabled) {
                    withContext(NonCancellable) {
                        runCatching { service.setMobileDataEnabled(true) }
                    }
                }
            }
        }
    }

    private suspend fun executeDaemonNetworkModeSwitch(
        target: NetworkModeTarget,
        subId: Int
    ): RadioActionResult {
        val service = resolveDaemonService()
            ?: return RadioActionResult(
                success = false,
                backend = ActiveBackend.SELF_DAEMON,
                detail = "ADB Daemon backend is unavailable."
            )

        return withContext(Dispatchers.IO) {
            try {
                val resolvedSubId = if (subId > 0) subId else service.defaultDataSubId
                val ok = service.setAllowedNetworkMode(
                    resolvedSubId,
                    target.bitmask,
                    target.legacyMode
                )
                if (ok) {
                    logger.info(
                        TAG,
                        "Network mode applied (${target.label}, subId=$resolvedSubId) via ADB Daemon."
                    )
                    RadioActionResult(
                        success = true,
                        backend = ActiveBackend.SELF_DAEMON,
                        detail = "Network mode set to ${target.label} (subId=$resolvedSubId)."
                    )
                } else {
                    RadioActionResult(
                        success = false,
                        backend = ActiveBackend.SELF_DAEMON,
                        detail = "Device rejected switching to ${target.label} via ADB Daemon."
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.warn(TAG, "L2 error via ADB Daemon: ${t.message}")
                RadioActionResult(
                    success = false,
                    backend = ActiveBackend.SELF_DAEMON,
                    detail = "L2 IPC error (ADB Daemon): ${t.message ?: t.javaClass.simpleName}"
                )
            }
        }
    }

    private suspend fun executeDaemonAirplaneCycle(waitSec: Int): RadioActionResult {
        val service = resolveDaemonService()
            ?: return RadioActionResult(
                success = false,
                backend = ActiveBackend.SELF_DAEMON,
                detail = "ADB Daemon backend is unavailable."
            )

        var turnedOn = false
        return withContext(Dispatchers.IO) {
            try {
                turnedOn = service.setAirplaneModeEnabled(true)
                if (!turnedOn) {
                    return@withContext RadioActionResult(
                        success = false,
                        backend = ActiveBackend.SELF_DAEMON,
                        detail = "Failed to enable airplane mode via ADB Daemon."
                    )
                }

                delay(waitSec * 1000L)

                val turnedOff = service.setAirplaneModeEnabled(false)
                if (turnedOff) {
                    turnedOn = false
                    RadioActionResult(
                        success = true,
                        backend = ActiveBackend.SELF_DAEMON,
                        detail = "Airplane mode cycle completed via ADB Daemon (${waitSec}s)."
                    )
                } else {
                    RadioActionResult(
                        success = false,
                        backend = ActiveBackend.SELF_DAEMON,
                        detail = "Airplane mode was enabled, but failed to disable via ADB Daemon."
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.warn(TAG, "L3 error via ADB Daemon: ${t.message}")
                RadioActionResult(
                    success = false,
                    backend = ActiveBackend.SELF_DAEMON,
                    detail = "L3 IPC error (ADB Daemon): ${t.message ?: t.javaClass.simpleName}"
                )
            } finally {
                if (turnedOn) {
                    withContext(NonCancellable) {
                        runCatching { service.setAirplaneModeEnabled(false) }
                    }
                }
            }
        }
    }

    private fun resolveDaemonService(): IRadioControlService? = DaemonBinderProvider.getBinder()

    internal fun isShellStartSuccessful(output: String): Boolean {
        return !output.contains("TIMEOUT", ignoreCase = true) &&
            !output.contains("Error", ignoreCase = true) &&
            !output.contains("Exception", ignoreCase = true) &&
            !output.contains("does not exist", ignoreCase = true) &&
            !output.contains("Permission Denial", ignoreCase = true) &&
            !output.contains("unable to resolve", ignoreCase = true)
    }

    companion object {
        private const val TAG = "RadioBackend"
        private const val RADIO_MENU_TIMEOUT_MS = 6_000
        private const val MIN_DATA_DISABLE_SEC = 2
        private const val MAX_DATA_DISABLE_SEC = 20
        private const val MIN_AIRPLANE_WAIT_SEC = 5
        private const val MAX_AIRPLANE_WAIT_SEC = 20
    }
}
