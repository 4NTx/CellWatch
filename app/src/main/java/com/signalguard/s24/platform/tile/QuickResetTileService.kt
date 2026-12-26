package com.signalguard.s24.platform.tile

import android.app.PendingIntent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.signalguard.s24.SignalGuardApp
import com.signalguard.s24.domain.model.ActiveBackend
import com.signalguard.s24.domain.model.WatchdogPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Quick Settings tile triggering an immediate L1 (mobile data) cycle or opening
 * CellWatch setup when no automated backend is active.
 */
class QuickResetTileService : TileService() {

    private val app: SignalGuardApp
        get() = application as SignalGuardApp

    private val resetInProgress = AtomicBoolean(false)
    private var uiScope: CoroutineScope? = null
    private var actionScope: CoroutineScope? = null

    override fun onCreate() {
        super.onCreate()
        actionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    override fun onStartListening() {
        super.onStartListening()
        cancelUiScope()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        uiScope = scope

        updateTileUi()
        scope.launch {
            app.container.watchdogEngine.state.collectLatest {
                updateTileUi()
            }
        }
    }

    override fun onStopListening() {
        cancelUiScope()
        super.onStopListening()
    }

    override fun onDestroy() {
        cancelUiScope()
        actionScope?.cancel()
        actionScope = null
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val activeBackend = app.container.radioBackend.activeBackendCached()
        if (activeBackend == ActiveBackend.ASSISTANT_ONLY) {
            openAppFromTile()
            return
        }

        if (activeBackend == ActiveBackend.ACCESSIBILITY && isLocked) {
            unlockAndRun {
                triggerLevel1Reset()
            }
            return
        }

        triggerLevel1Reset()
    }

    private fun triggerLevel1Reset() {
        if (!resetInProgress.compareAndSet(false, true)) {
            return
        }

        val scope = actionScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default).also {
            actionScope = it
        }

        updateTileUi()
        scope.launch {
            try {
                val result = app.container.watchdogEngine.runManualLevel1()
                app.container.logger.info(TAG, "Tile L1 finished (ok=${result.success}): ${result.detail}")

                if (result.requiresUnlock) {
                    app.postAlertNotification("Awaiting unlock", result.detail)
                } else if (!isLocked) {
                    withContext(Dispatchers.Main) {
                        val message = if (result.success) {
                            "Cellular data cycled"
                        } else {
                            result.detail
                        }
                        runCatching {
                            Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } finally {
                resetInProgress.set(false)
                withContext(Dispatchers.Main) {
                    updateTileUi()
                }
            }
        }
    }

    private fun openAppFromTile() {
        val intent = app.buildMainActivityIntent()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                REQUEST_OPEN_SETUP,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun updateTileUi() {
        val tile = qsTile ?: return
        val backend = app.container.radioBackend.activeBackendCached()
        val state = app.container.watchdogEngine.state.value
        val isRecovering = resetInProgress.get() ||
            state.phase == WatchdogPhase.RECOVERING_DNS ||
            state.phase == WatchdogPhase.RECOVERING_L1 ||
            state.phase == WatchdogPhase.RECOVERING_L2 ||
            state.phase == WatchdogPhase.RECOVERING_L3

        tile.label = TILE_LABEL
        tile.subtitle = when {
            resetInProgress.get() -> "Resetting data..."
            backend == ActiveBackend.ASSISTANT_ONLY -> "Set up permissions"
            backend == ActiveBackend.SELF_DAEMON -> "ADB Daemon"
            backend == ActiveBackend.ACCESSIBILITY -> "Accessibility"
            else -> backend.label
        }
        tile.state = when {
            isRecovering -> Tile.STATE_ACTIVE
            backend == ActiveBackend.ASSISTANT_ONLY -> Tile.STATE_INACTIVE
            state.enabled -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        runCatching { tile.updateTile() }
    }

    private fun cancelUiScope() {
        uiScope?.cancel()
        uiScope = null
    }

    companion object {
        private const val TAG = "QuickResetTile"
        private const val TILE_LABEL = "Reset Signal"
        private const val REQUEST_OPEN_SETUP = 1201
    }
}
