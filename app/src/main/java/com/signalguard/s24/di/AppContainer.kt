package com.signalguard.s24.di

import android.content.Context
import com.signalguard.s24.data.ConfigStore
import com.signalguard.s24.data.CrashRecoveryStore
import com.signalguard.s24.data.EventLogger
import com.signalguard.s24.domain.watchdog.WatchdogEngine
import com.signalguard.s24.platform.probe.CellularProbe
import com.signalguard.s24.platform.probe.DeviceTelemetry
import com.signalguard.s24.platform.radio.RadioBackendManager
import com.signalguard.s24.platform.updater.AppUpdateManager

/**
 * Manual dependency injection container for CellWatch.
 * Zero Hilt/Dagger overhead.
 */
class AppContainer(
    context: Context,
    onAlert: (title: String, body: String) -> Unit = { _, _ -> }
) {
    private val appContext: Context = context.applicationContext

    val configStore: ConfigStore by lazy { ConfigStore(appContext) }
    val crashStore: CrashRecoveryStore by lazy { CrashRecoveryStore(appContext) }
    val logger: EventLogger by lazy { EventLogger(appContext) }
    val cellularProbe: CellularProbe by lazy { CellularProbe(appContext) }
    val telemetry: DeviceTelemetry by lazy { DeviceTelemetry(appContext) }
    val radioBackend: RadioBackendManager by lazy {
        RadioBackendManager(
            context = appContext,
            configStore = configStore,
            logger = logger
        )
    }
    val watchdogEngine: WatchdogEngine by lazy {
        WatchdogEngine(
            probe = cellularProbe,
            telemetry = telemetry,
            radio = radioBackend,
            configStore = configStore,
            crashStore = crashStore,
            logger = logger,
            onAlert = onAlert
        )
    }
    val updateManager: AppUpdateManager by lazy { AppUpdateManager(appContext) }
}
