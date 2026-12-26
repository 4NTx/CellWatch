package com.signalguard.s24.ui

import com.signalguard.s24.domain.model.DeviceSnapshot
import com.signalguard.s24.domain.model.LogEntry
import com.signalguard.s24.domain.model.WatchdogConfig
import com.signalguard.s24.domain.model.WatchdogState
import com.signalguard.s24.platform.updater.ApkInspectionResult
import com.signalguard.s24.platform.updater.GitHubUpdateResult
import java.io.File

enum class LogFilter {
    ALL,
    ERRORS,
    RECOVERIES
}

enum class StatusTone {
    NEUTRAL,
    HEALTHY,
    WARN,
    ERROR
}

data class PermissionsSnapshot(
    val accessibility: Boolean = false,
    val battery: Boolean = false,
    val notifications: Boolean = false,
    val phone: Boolean = false,
    val location: Boolean = false,
    val daemonAlive: Boolean = false,
    val canInstallApks: Boolean = false
) {
    val grantedCount: Int
        get() = listOf(accessibility, battery, notifications, phone, location).count { it }

    val totalCount: Int = 5
}

data class MainUiState(
    val watchdog: WatchdogState,
    val snapshot: DeviceSnapshot? = null,
    val config: WatchdogConfig,
    val permissions: PermissionsSnapshot = PermissionsSnapshot(),
    val filteredLogs: List<LogEntry> = emptyList(),
    val logFilter: LogFilter = LogFilter.ALL,
    val isRefreshing: Boolean = false,
    val updaterBusy: Boolean = false,
    val updaterStatusMessage: String? = null,
    val updaterStatusTone: StatusTone = StatusTone.NEUTRAL,
    val backendSummary: String = ""
)

sealed interface MainUiEvent {
    data class ShowSnackbar(val message: String) : MainUiEvent
    data class ShowToast(val message: String, val long: Boolean = false) : MainUiEvent
    data class CopyText(val label: String, val text: String, val toastMessage: String? = null) : MainUiEvent
    data class ShowErrorDialog(val title: String, val message: String) : MainUiEvent
    data class ShowGitHubUpdateDialog(val update: GitHubUpdateResult.UpdateAvailable) : MainUiEvent
    data class ShowDownloadProgress(val tagName: String, val percent: Int) : MainUiEvent
    data object DismissActiveDialog : MainUiEvent
    data class ShowApkConfirmDialog(val inspection: ApkInspectionResult.Valid) : MainUiEvent
    data class PromptInstallPermission(val apkFile: File) : MainUiEvent
    data object RequestStartService : MainUiEvent
    data object RequestStopService : MainUiEvent
    data object OpenPrivateDnsSettings : MainUiEvent
    data object OpenUnknownAppSources : MainUiEvent
}
