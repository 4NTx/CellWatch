package com.signalguard.s24.platform.service

import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.annotation.ColorRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.signalguard.s24.R
import com.signalguard.s24.SignalGuardApp
import com.signalguard.s24.domain.model.ActiveBackend
import com.signalguard.s24.domain.model.WatchdogPhase
import com.signalguard.s24.domain.model.WatchdogState
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Foreground service (`specialUse`) keeping the CellWatch watchdog active,
 * updating the silent status notification in real time, and triggering unlock checks.
 */
class WatchdogService : LifecycleService() {

    private val app: SignalGuardApp
        get() = application as SignalGuardApp

    private var unlockReceiverRegistered = false
    private var stateObserverJob: Job? = null
    private var lastRenderedFingerprint: NotificationFingerprint? = null

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_PRESENT) {
                app.container.watchdogEngine.onDeviceUnlocked()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerUnlockReceiver()
        observeWatchdogState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        // Promote immediately to Foreground Service (strict Android 14/15+ requirement).
        promoteToForeground(app.container.watchdogEngine.state.value)

        when (intent?.action) {
            ACTION_STOP -> {
                app.container.configStore.update { it.copy(watchdogEnabled = false) }
                app.container.watchdogEngine.stop()
                stopForegroundAndSelf()
                return START_NOT_STICKY
            }

            ACTION_PROBE_NOW -> {
                if (app.container.configStore.current.watchdogEnabled &&
                    !app.container.watchdogEngine.state.value.enabled
                ) {
                    app.container.watchdogEngine.start()
                }
                lifecycleScope.launch {
                    app.container.watchdogEngine.runManualProbe()
                }
                return START_STICKY
            }

            ACTION_RESUME_SAFE_PAUSE -> {
                if (!app.container.watchdogEngine.state.value.enabled) {
                    app.container.configStore.update { it.copy(watchdogEnabled = true) }
                    app.container.watchdogEngine.start()
                }
                app.container.watchdogEngine.resumeFromSafePause()
                return START_STICKY
            }

            ACTION_START -> {
                if (!app.container.configStore.current.watchdogEnabled) {
                    app.container.configStore.update { it.copy(watchdogEnabled = true) }
                }
                app.container.watchdogEngine.start()
                return START_STICKY
            }

            else -> {
                // System sticky restart (intent == null) or direct start.
                if (!app.container.configStore.current.watchdogEnabled) {
                    stopForegroundAndSelf()
                    return START_NOT_STICKY
                }
                app.container.watchdogEngine.start()
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        stateObserverJob?.cancel()
        stateObserverJob = null
        unregisterUnlockReceiver()
        if (app.container.watchdogEngine.state.value.enabled) {
            app.container.watchdogEngine.stop()
        }
        super.onDestroy()
    }

    private fun registerUnlockReceiver() {
        if (unlockReceiverRegistered) return
        val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
        ContextCompat.registerReceiver(
            this,
            unlockReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        unlockReceiverRegistered = true
    }

    private fun unregisterUnlockReceiver() {
        if (!unlockReceiverRegistered) return
        unlockReceiverRegistered = false
        runCatching { unregisterReceiver(unlockReceiver) }
    }

    private fun observeWatchdogState() {
        stateObserverJob?.cancel()
        stateObserverJob = lifecycleScope.launch {
            app.container.watchdogEngine.state.collectLatest { state ->
                updateStatusNotification(state)
            }
        }
    }

    private fun promoteToForeground(state: WatchdogState) {
        val content = buildNotificationContent(state)
        val notification = buildStatusNotification(state, content)
        lastRenderedFingerprint = content.fingerprint
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            SignalGuardApp.NOTIFICATION_ID_STATUS,
            notification,
            serviceType
        )
    }

    private fun updateStatusNotification(state: WatchdogState) {
        val content = buildNotificationContent(state)
        if (content.fingerprint == lastRenderedFingerprint) {
            return
        }
        lastRenderedFingerprint = content.fingerprint
        val notification = buildStatusNotification(state, content)
        runCatching {
            NotificationManagerCompat.from(this)
                .notify(SignalGuardApp.NOTIFICATION_ID_STATUS, notification)
        }
    }

    private fun buildStatusNotification(
        state: WatchdogState,
        content: NotificationContent
    ): Notification {
        val builder = NotificationCompat.Builder(this, SignalGuardApp.NOTIFICATION_CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_notif_signal)
            .setColor(ContextCompat.getColor(this, content.colorRes))
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setSubText(content.subText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content.text))
            .setContentIntent(app.buildMainActivityPendingIntent(REQUEST_OPEN_APP))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(
                0,
                ACTION_LABEL_PROBE,
                buildServicePendingIntent(ACTION_PROBE_NOW, REQUEST_PROBE_NOW)
            )

        if (state.phase == WatchdogPhase.SAFE_PAUSED) {
            builder.addAction(
                0,
                ACTION_LABEL_RESUME,
                buildServicePendingIntent(ACTION_RESUME_SAFE_PAUSE, REQUEST_RESUME)
            )
        } else {
            builder.addAction(
                0,
                ACTION_LABEL_PAUSE,
                buildServicePendingIntent(ACTION_STOP, REQUEST_PAUSE)
            )
        }

        return builder.build()
    }

    private fun buildNotificationContent(state: WatchdogState): NotificationContent {
        val config = app.container.configStore.current
        val snapshot = state.lastSnapshot
        val probe = state.lastProbe

        val title = when (state.phase) {
            WatchdogPhase.IDLE -> "CellWatch paused"
            WatchdogPhase.MONITORING -> {
                val latency = probe?.takeIf { it.outcome.isHealthy }?.latencyMs
                if (latency != null) {
                    "CellWatch - ${latency} ms"
                } else {
                    "CellWatch active"
                }
            }
            WatchdogPhase.CONFIRMING_FAILURE -> "Confirming outage"
            WatchdogPhase.RECOVERING_DNS -> "Applying Private DNS fallback"
            WatchdogPhase.RECOVERING_L1 -> "Recovering - L1 (Mobile Data)"
            WatchdogPhase.RECOVERING_L2 -> "Recovering - L2 (Network Mode)"
            WatchdogPhase.RECOVERING_L3 -> "Recovering - L3 (Airplane Cycle)"
            WatchdogPhase.COOLDOWN -> "Stabilizing connection"
            WatchdogPhase.SAFE_PAUSED -> "Safe pause active"
            WatchdogPhase.WAITING_UNLOCK -> "Awaiting unlock"
        }

        val badges = buildList {
            snapshot?.networkGenLabel
                ?.takeIf { it.isNotBlank() && it != "No signal" }
                ?.let { add(it) }

            val isPocketActive = config.pocketPowerSave && snapshot?.screenInteractive == false
            if (isPocketActive) {
                add("Pocket ${state.activeIntervalMin}m")
            } else {
                add("${state.activeIntervalMin}m")
            }

            val isMobilityActive = config.mobilityProtection &&
                (snapshot?.isCarMode == true || snapshot?.isMovingPci == true)
            if (isMobilityActive) {
                add("Mobility (${state.strikeThreshold}x)")
            }
        }

        val baseMessage = state.statusMessage.ifBlank { "Monitoring cellular data health" }
        val text = if (badges.isNotEmpty()) {
            "$baseMessage | ${badges.joinToString(" | ")}"
        } else {
            baseMessage
        }

        val subText = shortBackendLabel(state.activeBackend)

        @ColorRes
        val colorRes = when (state.phase) {
            WatchdogPhase.IDLE -> R.color.sg_text_secondary
            WatchdogPhase.MONITORING -> {
                if (probe?.outcome?.isFailure == true) R.color.sg_warn else R.color.sg_healthy
            }
            WatchdogPhase.RECOVERING_DNS,
            WatchdogPhase.RECOVERING_L1,
            WatchdogPhase.RECOVERING_L2,
            WatchdogPhase.RECOVERING_L3 -> R.color.sg_info
            WatchdogPhase.CONFIRMING_FAILURE,
            WatchdogPhase.COOLDOWN,
            WatchdogPhase.WAITING_UNLOCK -> R.color.sg_warn
            WatchdogPhase.SAFE_PAUSED -> R.color.sg_error
        }

        return NotificationContent(
            title = title,
            text = text,
            subText = subText,
            colorRes = colorRes
        )
    }

    private fun shortBackendLabel(backend: ActiveBackend): String {
        return when (backend) {
            ActiveBackend.SELF_DAEMON -> "ADB Daemon"
            ActiveBackend.ACCESSIBILITY -> "Accessibility"
            ActiveBackend.ASSISTANT_ONLY -> "Manual"
        }
    }

    private fun buildServicePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, WatchdogService::class.java).setAction(action)
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun stopForegroundAndSelf() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private data class NotificationFingerprint(
        val title: String,
        val text: String,
        val subText: String,
        @ColorRes val colorRes: Int
    )

    private data class NotificationContent(
        val title: String,
        val text: String,
        val subText: String,
        @ColorRes val colorRes: Int
    ) {
        val fingerprint: NotificationFingerprint
            get() = NotificationFingerprint(title, text, subText, colorRes)
    }

    companion object {
        const val ACTION_START = "com.signalguard.s24.action.START_WATCHDOG"
        const val ACTION_STOP = "com.signalguard.s24.action.STOP_WATCHDOG"
        const val ACTION_PROBE_NOW = "com.signalguard.s24.action.PROBE_NOW"
        const val ACTION_RESUME_SAFE_PAUSE = "com.signalguard.s24.action.RESUME_SAFE_PAUSE"

        private const val ACTION_LABEL_PROBE = "Probe now"
        private const val ACTION_LABEL_PAUSE = "Pause"
        private const val ACTION_LABEL_RESUME = "Resume"

        private const val REQUEST_OPEN_APP = 1100
        private const val REQUEST_PROBE_NOW = 1101
        private const val REQUEST_PAUSE = 1102
        private const val REQUEST_RESUME = 1103

        fun startIntent(context: Context): Intent {
            return Intent(context, WatchdogService::class.java).setAction(ACTION_START)
        }

        fun stopIntent(context: Context): Intent {
            return Intent(context, WatchdogService::class.java).setAction(ACTION_STOP)
        }

        fun probeNowIntent(context: Context): Intent {
            return Intent(context, WatchdogService::class.java).setAction(ACTION_PROBE_NOW)
        }

        fun resumeIntent(context: Context): Intent {
            return Intent(context, WatchdogService::class.java).setAction(ACTION_RESUME_SAFE_PAUSE)
        }

        fun startForegroundSafe(context: Context): Boolean {
            return runCatching {
                ContextCompat.startForegroundService(context, startIntent(context))
                true
            }.getOrDefault(false)
        }

        fun stopServiceSafe(context: Context) {
            runCatching {
                context.stopService(Intent(context, WatchdogService::class.java))
            }
        }
    }
}
