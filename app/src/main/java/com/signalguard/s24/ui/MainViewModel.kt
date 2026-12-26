package com.signalguard.s24.ui

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.signalguard.s24.di.AppContainer
import com.signalguard.s24.domain.model.ActiveBackend
import com.signalguard.s24.domain.model.DeviceSnapshot
import com.signalguard.s24.domain.model.LogEntry
import com.signalguard.s24.domain.model.LogLevel
import com.signalguard.s24.domain.model.WatchdogConfig
import com.signalguard.s24.domain.model.WatchdogState
import com.signalguard.s24.platform.updater.ApkInspectionResult
import com.signalguard.s24.platform.updater.GitHubUpdateResult
import com.signalguard.s24.platform.updater.InstallLaunchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Pure MVVM ViewModel holding reactive UI state and orchestrating CellWatch actions
 * without holding any Activity, View, or Context references.
 */
class MainViewModel(
    private val container: AppContainer,
    private val appVersionName: String,
    private val appVersionCode: Int
) : ViewModel() {

    private val _snapshot = MutableStateFlow<DeviceSnapshot?>(null)
    private val _permissions = MutableStateFlow(PermissionsSnapshot())
    private val _logFilter = MutableStateFlow(LogFilter.ALL)
    private val _isRefreshing = MutableStateFlow(false)
    private val _updaterBusy = MutableStateFlow(false)
    private val _updaterStatus = MutableStateFlow<Pair<String?, StatusTone>>(null to StatusTone.NEUTRAL)

    private val _events = MutableSharedFlow<MainUiEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<MainUiEvent> = _events.asSharedFlow()

    private var updateJob: Job? = null

    private val baseState = combine(
        container.watchdogEngine.state,
        container.configStore.configFlow,
        container.logger.entries,
        _logFilter
    ) { watchdog, config, logs, filter ->
        BaseSlice(watchdog, config, filterLogs(logs, filter), filter)
    }

    private val extraState = combine(
        _snapshot,
        _permissions,
        _isRefreshing,
        _updaterBusy,
        _updaterStatus
    ) { snapshot, perms, refreshing, busy, statusPair ->
        ExtraSlice(snapshot, perms, refreshing, busy, statusPair.first, statusPair.second)
    }

    val uiState: StateFlow<MainUiState> = combine(baseState, extraState) { base, extra ->
        MainUiState(
            watchdog = base.watchdog,
            snapshot = extra.snapshot ?: base.watchdog.lastSnapshot,
            config = base.config,
            permissions = extra.permissions,
            filteredLogs = base.filteredLogs,
            logFilter = base.logFilter,
            isRefreshing = extra.isRefreshing,
            updaterBusy = extra.updaterBusy,
            updaterStatusMessage = extra.updaterStatusMessage,
            updaterStatusTone = extra.updaterStatusTone,
            backendSummary = container.radioBackend.backendStatusSummary()
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = MainUiState(
            watchdog = container.watchdogEngine.state.value,
            snapshot = container.watchdogEngine.state.value.lastSnapshot,
            config = container.configStore.current,
            backendSummary = container.radioBackend.backendStatusSummary()
        )
    )

    fun activeBackendCached(): ActiveBackend = container.radioBackend.activeBackendCached()

    fun updatePermissionsSnapshot(snapshot: PermissionsSnapshot) {
        _permissions.value = snapshot
    }

    fun refreshTelemetry() {
        if (_isRefreshing.value) return
        viewModelScope.launch {
            _isRefreshing.value = true
            try {
                val snap = withContext(Dispatchers.Default) {
                    runCatching { container.telemetry.snapshot() }.getOrNull()
                }
                if (snap != null) {
                    _snapshot.value = snap
                }
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    fun toggleWatchdog() {
        val currentlyEnabled = container.configStore.current.watchdogEnabled ||
            container.watchdogEngine.state.value.enabled
        val nextEnabled = !currentlyEnabled
        container.configStore.update { it.copy(watchdogEnabled = nextEnabled) }
        if (nextEnabled) {
            emit(MainUiEvent.RequestStartService)
            emit(MainUiEvent.ShowSnackbar("Monitoring enabled."))
        } else {
            container.watchdogEngine.stop()
            emit(MainUiEvent.RequestStopService)
            emit(MainUiEvent.ShowSnackbar("Monitoring stopped."))
        }
    }

    fun startWatchdogEngineDirectly() {
        container.watchdogEngine.start()
    }

    fun resumeFromSafePause() {
        container.watchdogEngine.resumeFromSafePause()
        emit(MainUiEvent.ShowSnackbar("Monitoring resumed."))
    }

    fun runManualProbe() {
        viewModelScope.launch {
            val result = container.watchdogEngine.runManualProbe()
            val latency = result.latencyMs?.let { " ($it ms)" }.orEmpty()
            emit(MainUiEvent.ShowSnackbar("Probe: ${result.outcome.label}$latency"))
        }
    }

    fun runManualLevel1() {
        viewModelScope.launch {
            val result = container.watchdogEngine.runManualLevel1()
            emit(MainUiEvent.ShowSnackbar(result.detail))
        }
    }

    fun runManualLevel2() {
        viewModelScope.launch {
            val result = container.watchdogEngine.runManualLevel2()
            emit(MainUiEvent.ShowSnackbar(result.detail))
        }
    }

    fun runManualLevel3() {
        viewModelScope.launch {
            val result = container.watchdogEngine.runManualLevel3()
            emit(MainUiEvent.ShowSnackbar(result.detail))
        }
    }

    fun runSafe3gTest() {
        viewModelScope.launch {
            val result = container.watchdogEngine.runSafe3gTest()
            emit(MainUiEvent.ShowSnackbar(result.detail))
        }
    }

    fun launchRadioInfoMenu() {
        if (container.radioBackend.activeBackendCached() != ActiveBackend.SELF_DAEMON) {
            emit(MainUiEvent.ShowSnackbar("Start the ADB Daemon backend first to open the hidden radio info menu."))
            return
        }
        viewModelScope.launch {
            val result = container.watchdogEngine.launchBandMenu()
            emit(MainUiEvent.ShowSnackbar(result.detail))
        }
    }

    fun applyConfiguredPrivateDns() {
        val host = container.configStore.current.privateDnsHostname
        val backend = container.radioBackend.activeBackendCached()
        if (backend.supportsPrivateDnsWrite) {
            viewModelScope.launch {
                val result = container.watchdogEngine.applyPrivateDns(host)
                emit(MainUiEvent.ShowSnackbar(result.detail))
            }
        } else {
            emit(MainUiEvent.CopyText("Private DNS", host, "Copied Private DNS hostname: $host"))
            emit(MainUiEvent.OpenPrivateDnsSettings)
        }
    }

    fun restoreAutoPrivateDns() {
        val backend = container.radioBackend.activeBackendCached()
        if (backend.supportsPrivateDnsWrite) {
            viewModelScope.launch {
                val result = container.watchdogEngine.restoreAutoPrivateDns()
                emit(MainUiEvent.ShowSnackbar(result.detail))
            }
        } else {
            emit(MainUiEvent.ShowSnackbar("Set Private DNS to Automatic in system settings."))
            emit(MainUiEvent.OpenPrivateDnsSettings)
        }
    }

    fun updateConfig(transform: (WatchdogConfig) -> WatchdogConfig) {
        container.configStore.update(transform)
    }

    fun setLogFilter(filter: LogFilter) {
        _logFilter.value = filter
    }

    fun clearLogs() {
        container.logger.clear()
        emit(MainUiEvent.ShowToast("Event log cleared."))
    }

    fun exportLogs(): String = container.logger.exportAsText()

    fun buildDiagnosticReport(androidRelease: String, deviceModel: String): String {
        return container.watchdogEngine.buildFieldDiagnosticReport(
            appVersionName = appVersionName,
            appVersionCode = appVersionCode,
            androidRelease = androidRelease,
            deviceModel = deviceModel
        )
    }

    fun canRequestPackageInstalls(): Boolean = container.updateManager.canRequestPackageInstalls()

    fun checkForGitHubUpdate() {
        updateJob?.cancel()
        _updaterBusy.value = true
        _updaterStatus.value = "Checking GitHub Releases..." to StatusTone.NEUTRAL

        updateJob = viewModelScope.launch {
            try {
                val result = container.updateManager.checkLatestGitHubRelease(appVersionName)
                emit(MainUiEvent.DismissActiveDialog)
                when (result) {
                    is GitHubUpdateResult.UpToDate -> {
                        val msg = "Up to date (${result.latestTag})."
                        _updaterStatus.value = msg to StatusTone.HEALTHY
                        emit(MainUiEvent.ShowSnackbar(msg))
                    }
                    is GitHubUpdateResult.Error -> {
                        _updaterStatus.value = result.reason to StatusTone.ERROR
                        emit(MainUiEvent.ShowErrorDialog("Update Check Failed", result.reason))
                    }
                    is GitHubUpdateResult.UpdateAvailable -> {
                        _updaterStatus.value = "Update available: ${result.tagName}" to StatusTone.WARN
                        emit(MainUiEvent.ShowGitHubUpdateDialog(result))
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                _updaterBusy.value = false
                updateJob = null
            }
        }
    }

    fun downloadAndVerifyGitHubUpdate(update: GitHubUpdateResult.UpdateAvailable) {
        updateJob?.cancel()
        _updaterBusy.value = true
        emit(MainUiEvent.ShowDownloadProgress(update.tagName, 0))

        updateJob = viewModelScope.launch {
            try {
                val downloaded = container.updateManager.downloadReleaseApk(update.downloadUrl) { pct ->
                    emit(MainUiEvent.ShowDownloadProgress(update.tagName, pct))
                }
                emit(MainUiEvent.DismissActiveDialog)
                if (downloaded == null) {
                    container.updateManager.clearStagedUpdate()
                    _updaterStatus.value = "Failed to download release APK." to StatusTone.ERROR
                    emit(
                        MainUiEvent.ShowErrorDialog(
                            "Download Failed",
                            "Failed to download release APK over HTTPS."
                        )
                    )
                    return@launch
                }
                when (val inspection = container.updateManager.inspectApk(downloaded)) {
                    is ApkInspectionResult.Invalid -> {
                        _updaterStatus.value = inspection.reason to StatusTone.ERROR
                        emit(MainUiEvent.ShowErrorDialog("Invalid APK", inspection.reason))
                    }
                    is ApkInspectionResult.Valid -> {
                        emit(MainUiEvent.ShowApkConfirmDialog(inspection))
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                _updaterBusy.value = false
                updateJob = null
            }
        }
    }

    fun inspectPickedApk(uri: Uri) {
        viewModelScope.launch {
            _updaterBusy.value = true
            emit(MainUiEvent.ShowSnackbar("Validating selected APK..."))
            try {
                when (val result = container.updateManager.inspectPickedApk(uri)) {
                    is ApkInspectionResult.Invalid -> {
                        _updaterStatus.value = result.reason to StatusTone.ERROR
                        emit(MainUiEvent.ShowErrorDialog("Invalid APK", result.reason))
                    }
                    is ApkInspectionResult.Valid -> {
                        emit(MainUiEvent.ShowApkConfirmDialog(result))
                    }
                }
            } finally {
                _updaterBusy.value = false
            }
        }
    }

    fun launchApkInstall(apkFile: File) {
        when (val launch = container.updateManager.launchInstall(apkFile)) {
            InstallLaunchResult.Launched -> {
                emit(MainUiEvent.ShowSnackbar("Opening Android package installer..."))
            }
            InstallLaunchResult.RequiresInstallPermission -> {
                emit(MainUiEvent.PromptInstallPermission(apkFile))
            }
            is InstallLaunchResult.Error -> {
                emit(MainUiEvent.ShowSnackbar(launch.reason))
            }
        }
    }

    fun cancelUpdateJob(clearStaged: Boolean = false) {
        updateJob?.cancel()
        updateJob = null
        _updaterBusy.value = false
        if (clearStaged) {
            container.updateManager.clearStagedUpdate()
        }
    }

    fun clearStagedUpdate() {
        container.updateManager.clearStagedUpdate()
    }

    private fun emit(event: MainUiEvent) {
        _events.tryEmit(event)
    }

    override fun onCleared() {
        updateJob?.cancel()
        updateJob = null
        super.onCleared()
    }

    private data class BaseSlice(
        val watchdog: WatchdogState,
        val config: WatchdogConfig,
        val filteredLogs: List<LogEntry>,
        val logFilter: LogFilter
    )

    private data class ExtraSlice(
        val snapshot: DeviceSnapshot?,
        val permissions: PermissionsSnapshot,
        val isRefreshing: Boolean,
        val updaterBusy: Boolean,
        val updaterStatusMessage: String?,
        val updaterStatusTone: StatusTone
    )

    companion object {
        fun filterLogs(entries: List<LogEntry>, filter: LogFilter): List<LogEntry> {
            return when (filter) {
                LogFilter.ALL -> entries
                LogFilter.ERRORS -> entries.filter {
                    it.level == LogLevel.ERROR || it.level == LogLevel.WARN
                }
                LogFilter.RECOVERIES -> entries.filter { it.level == LogLevel.RECOVERY }
            }.asReversed()
        }

        fun factory(
            container: AppContainer,
            appVersionName: String,
            appVersionCode: Int
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass.isAssignableFrom(MainViewModel::class.java)) {
                    "Unsupported ViewModel class: ${modelClass.name}"
                }
                return MainViewModel(container, appVersionName, appVersionCode) as T
            }
        }
    }
}
