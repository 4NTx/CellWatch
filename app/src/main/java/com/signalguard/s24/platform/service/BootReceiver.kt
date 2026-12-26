package com.signalguard.s24.platform.service

import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import com.signalguard.s24.SignalGuardApp
import com.signalguard.s24.domain.model.ActiveBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Restores pending radio states after reboot or in-place APK upgrade (`MY_PACKAGE_REPLACED`)
 * and restarts [WatchdogService] safely under Android 14/15/16 background restrictions.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val appContext = context.applicationContext
        val app = appContext as? SignalGuardApp ?: return
        val isUpgrade = action == Intent.ACTION_MY_PACKAGE_REPLACED
        val actionLabel = if (isUpgrade) "in-place upgrade" else "system boot"
        val pendingResult = goAsync()

        receiverScope.launch {
            try {
                withTimeoutOrNull(RECOVERY_TIMEOUT_MS) {
                    app.container.watchdogEngine.recoverPendingRadioStateIfNeeded()
                } ?: app.container.logger.warn(
                    TAG,
                    "Timed out restoring pending radio state during $actionLabel."
                )

                val config = app.container.configStore.current
                if (isUpgrade && app.container.radioBackend.activeBackendCached() == ActiveBackend.ASSISTANT_ONLY) {
                    app.container.logger.warn(
                        TAG,
                        "No automated backend active after in-place upgrade (Android may have disabled Accessibility). Re-enable in Permissions."
                    )
                    postUpgradeAccessibilityNotice(app)
                }

                val shouldStart = if (isUpgrade) {
                    config.watchdogEnabled
                } else {
                    config.autoStartOnBoot && config.watchdogEnabled
                }

                if (!shouldStart) {
                    app.container.logger.info(
                        TAG,
                        "Automatic restart skipped after $actionLabel " +
                            "(watchdogEnabled=${config.watchdogEnabled}, autoStartOnBoot=${config.autoStartOnBoot})."
                    )
                    return@launch
                }

                try {
                    ContextCompat.startForegroundService(
                        appContext,
                        WatchdogService.startIntent(appContext)
                    )
                    app.container.logger.info(TAG, "WatchdogService started automatically after $actionLabel.")
                } catch (e: IllegalStateException) {
                    // Handles ForegroundServiceStartNotAllowedException (API 31+) without VerifyError on API 29/30.
                    val blockedBySystem = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        e is ForegroundServiceStartNotAllowedException
                    val reason = if (blockedBySystem) {
                        "Android blocked automatic foreground service start after $actionLabel."
                    } else {
                        "Failed to start WatchdogService after $actionLabel: ${e.message ?: e.javaClass.simpleName}"
                    }
                    app.container.logger.warn(TAG, reason)
                    postResumeNotification(app, isUpgrade)
                } catch (e: SecurityException) {
                    app.container.logger.warn(
                        TAG,
                        "Permission denied starting WatchdogService after $actionLabel: ${e.message}"
                    )
                    postResumeNotification(app, isUpgrade)
                }
            } catch (t: Throwable) {
                app.container.logger.error(
                    TAG,
                    "Unexpected error in BootReceiver ($actionLabel): ${t.message ?: t.javaClass.simpleName}"
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun postResumeNotification(app: SignalGuardApp, isUpgrade: Boolean) {
        val title = if (isUpgrade) {
            "CellWatch updated - tap to resume"
        } else {
            "Tap to resume CellWatch"
        }
        val body = if (isUpgrade) {
            "The update completed. Open CellWatch to resume cellular monitoring."
        } else {
            "Android restricted automatic startup at boot. Tap to resume the watchdog."
        }
        app.postAlertNotification(
            title = title,
            body = body,
            notificationId = SignalGuardApp.NOTIFICATION_ID_BOOT_FALLBACK
        )
    }

    private fun postUpgradeAccessibilityNotice(app: SignalGuardApp) {
        app.postAlertNotification(
            title = "CellWatch updated - re-enable Accessibility",
            body = "Android may disable Accessibility after an APK update. Tap to re-enable it in Permissions.",
            notificationId = SignalGuardApp.NOTIFICATION_ID_BOOT_FALLBACK + 1
        )
    }

    companion object {
        private const val TAG = "BootReceiver"
        private const val RECOVERY_TIMEOUT_MS = 8_000L
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
