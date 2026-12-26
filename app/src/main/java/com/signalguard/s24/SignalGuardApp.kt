package com.signalguard.s24

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.signalguard.s24.di.AppContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Application entry point holding the manual DI [AppContainer] and notification channels
 * for CellWatch.
 */
class SignalGuardApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val container: AppContainer by lazy {
        AppContainer(
            context = this,
            onAlert = ::postAlertNotification
        )
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        container.logger.info(TAG, "CellWatch initialized (v${BuildConfig.VERSION_NAME}).")

        appScope.launch {
            runCatching {
                container.watchdogEngine.recoverPendingRadioStateIfNeeded()
            }.onFailure { error ->
                container.logger.warn(
                    TAG,
                    "Failed to check pending radio recovery on startup: ${error.message}"
                )
            }
        }
    }

    fun canPostNotifications(): Boolean {
        val runtimeGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        return runtimeGranted && NotificationManagerCompat.from(this).areNotificationsEnabled()
    }

    fun buildMainActivityIntent(): Intent {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent().setComponent(ComponentName(packageName, MAIN_ACTIVITY_CLASS_NAME))
        return launchIntent.apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
    }

    fun buildMainActivityPendingIntent(requestCode: Int = REQUEST_OPEN_MAIN): PendingIntent {
        return PendingIntent.getActivity(
            this,
            requestCode,
            buildMainActivityIntent(),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    fun postAlertNotification(
        title: String,
        body: String,
        notificationId: Int = alertNotificationIdFor(title)
    ) {
        if (!canPostNotifications()) {
            return
        }

        val notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_notif_signal)
            .setColor(ContextCompat.getColor(this, R.color.sg_warn))
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(buildMainActivityPendingIntent(notificationId))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()

        runCatching {
            NotificationManagerCompat.from(this).notify(notificationId, notification)
        }
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java) ?: return

        val statusChannel = NotificationChannel(
            NOTIFICATION_CHANNEL_STATUS,
            CHANNEL_NAME_MONITORING,
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = CHANNEL_DESC_MONITORING
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
        }

        val alertChannel = NotificationChannel(
            NOTIFICATION_CHANNEL_ALERT,
            CHANNEL_NAME_ALERTS,
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = CHANNEL_DESC_ALERTS
            enableVibration(true)
            setShowBadge(true)
        }

        manager.createNotificationChannel(statusChannel)
        manager.createNotificationChannel(alertChannel)
    }

    private fun alertNotificationIdFor(title: String): Int {
        return NOTIFICATION_ID_ALERT_BASE + ((title.hashCode() and Int.MAX_VALUE) % ALERT_ID_SLOTS)
    }

    companion object {
        private const val TAG = "CellWatchApp"
        private const val MAIN_ACTIVITY_CLASS_NAME = "com.signalguard.s24.ui.MainActivity"

        // Keep fixed channel IDs for seamless in-place upgrades.
        const val NOTIFICATION_CHANNEL_STATUS = "signalguard_status"
        const val NOTIFICATION_CHANNEL_ALERT = "signalguard_alerts"

        private const val CHANNEL_NAME_MONITORING = "CellWatch Monitoring"
        private const val CHANNEL_DESC_MONITORING =
            "Persistent notification displaying cellular connection health and watchdog status."
        private const val CHANNEL_NAME_ALERTS = "CellWatch Alerts"
        private const val CHANNEL_DESC_ALERTS =
            "Alerts for outages, automatic recoveries, safe pauses, and unlock requests."

        const val NOTIFICATION_ID_STATUS = 1001
        const val NOTIFICATION_ID_BOOT_FALLBACK = 1002
        const val NOTIFICATION_ID_ALERT_BASE = 2000

        private const val ALERT_ID_SLOTS = 100
        private const val REQUEST_OPEN_MAIN = 3001
    }
}
