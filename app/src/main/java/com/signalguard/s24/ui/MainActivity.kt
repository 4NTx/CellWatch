package com.signalguard.s24.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.snackbar.Snackbar
import com.signalguard.s24.BuildConfig
import com.signalguard.s24.R
import com.signalguard.s24.SignalGuardApp
import com.signalguard.s24.databinding.ActivityMainBinding
import com.signalguard.s24.domain.model.ActiveBackend
import com.signalguard.s24.domain.model.BackendMode
import com.signalguard.s24.domain.model.NetworkModeTarget
import com.signalguard.s24.domain.model.PRIVATE_DNS_CLOUDFLARE
import com.signalguard.s24.domain.model.PRIVATE_DNS_GOOGLE
import com.signalguard.s24.domain.model.ProbeOutcome
import com.signalguard.s24.domain.model.WatchdogPhase
import com.signalguard.s24.platform.accessibility.QuickSettingsAccessibilityService
import com.signalguard.s24.platform.daemon.DaemonBinderProvider
import com.signalguard.s24.platform.oem.OemDeviceHelper
import com.signalguard.s24.platform.service.WatchdogService
import com.signalguard.s24.platform.updater.ApkInspectionResult
import com.signalguard.s24.platform.updater.GitHubUpdateResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: SignalGuardApp
    private lateinit var viewModel: MainViewModel
    private lateinit var logAdapter: LogAdapter

    private var isBindingConfig = false
    private var pendingApkFileAfterPerm: File? = null
    private var activeDialog: AlertDialog? = null
    private var downloadProgressBar: LinearProgressIndicator? = null
    private var downloadProgressText: TextView? = null

    private val corePermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshTelemetry()
        updatePermissionsSnapshot()
    }

    private val notificationsPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        showSnackbar(
            if (granted) "Notifications enabled."
            else "Notification permission denied. Enable it in App Info."
        )
        updatePermissionsSnapshot()
    }

    private val phonePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        showSnackbar(
            if (granted) "Phone state permission granted."
            else "Phone state permission denied. Needed for carrier info and call protection."
        )
        updatePermissionsSnapshot()
        viewModel.refreshTelemetry()
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        showSnackbar(
            if (granted) "Tower telemetry (Band, PCI, RSRP, SINR) enabled."
            else "Location permission denied. Core watchdog monitoring remains active."
        )
        updatePermissionsSnapshot()
        viewModel.refreshTelemetry()
    }

    private val pickApkLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.inspectPickedApk(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        app = application as SignalGuardApp
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        viewModel = ViewModelProvider(
            this,
            MainViewModel.factory(app.container, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        )[MainViewModel::class.java]

        pendingApkFileAfterPerm = savedInstanceState
            ?.getString(KEY_PENDING_APK_PATH)
            ?.let { path -> File(path).takeIf { it.exists() && it.isFile } }

        applyEdgeToEdgeInsets()
        setupNavigation()
        setupHomeControls()
        setupSetupControls()
        setupAdvancedControls()
        setupLogsControls()
        requestStartupPermissionsIfNeeded()
        observeStateAndEvents()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingApkFileAfterPerm?.absolutePath?.let { outState.putString(KEY_PENDING_APK_PATH, it) }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionsSnapshot()
        viewModel.refreshTelemetry()
        val stagedFile = pendingApkFileAfterPerm
        if (stagedFile != null && viewModel.canRequestPackageInstalls()) {
            pendingApkFileAfterPerm = null
            if (stagedFile.exists() && stagedFile.isFile) {
                viewModel.launchApkInstall(stagedFile)
            } else {
                showSnackbar("Staged APK is no longer in cache. Select it again.")
            }
        }
    }

    override fun onDestroy() {
        dismissActiveDialog()
        super.onDestroy()
    }

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, windowInsets ->
            val bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.rootContainer.updatePadding(left = bars.left, right = bars.right)
            binding.contentContainer.updatePadding(top = bars.top)
            binding.bottomNav.updatePadding(bottom = bars.bottom)
            windowInsets
        }
    }

    private fun setupNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_dashboard -> showTab(0)
                R.id.nav_guide -> showTab(1)
                R.id.nav_settings -> showTab(2)
                else -> return@setOnItemSelectedListener false
            }
            true
        }
        showTab(0)
    }

    private fun showTab(index: Int) {
        binding.viewDashboard.root.visibility = if (index == 0) View.VISIBLE else View.GONE
        binding.viewGuide.root.visibility = if (index == 1) View.VISIBLE else View.GONE
        binding.viewSettings.root.visibility = if (index == 2) View.VISIBLE else View.GONE
        if (index == 1) updatePermissionsSnapshot()
    }

    private fun setupHomeControls() {
        val home = binding.viewDashboard
        home.btnWatchdogToggle.setOnClickListener { viewModel.toggleWatchdog() }
        home.btnResumeSafePause.setOnClickListener { viewModel.resumeFromSafePause() }
        home.btnOpenGuide.setOnClickListener { binding.bottomNav.selectedItemId = R.id.nav_guide }
        home.btnManualProbe.setOnClickListener { viewModel.runManualProbe() }
    }

    private fun setupSetupControls() {
        val setup = binding.viewGuide
        setup.tvAppVersion.text = getString(
            R.string.ui_guide_version_format,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE
        )
        setup.btnGuideAppInfo.setOnClickListener { openAppInfoSettings() }
        setup.btnGuideAccessibility.setOnClickListener {
            openFirstSupportedIntent(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), Intent(Settings.ACTION_SETTINGS))
        }
        setup.btnGuideBattery.setOnClickListener { requestBatteryUnrestricted() }
        setup.btnGuideNotifications.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
            ) {
                notificationsPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                openNotificationSettings()
            }
        }
        setup.btnGuidePhone.setOnClickListener {
            phonePermissionLauncher.launch(Manifest.permission.READ_PHONE_STATE)
        }
        setup.btnGuideLocation.setOnClickListener {
            locationPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val isXiaomi = OemDeviceHelper.isXiaomiFamily()
        setup.sectionXiaomiSetup.visibility = if (isXiaomi) View.VISIBLE else View.GONE
        setup.btnXiaomiAutostart.setOnClickListener {
            openFirstSupportedIntent(*OemDeviceHelper.createXiaomiAutostartIntents(packageName))
        }
        setup.btnXiaomiBatterySaver.setOnClickListener {
            openFirstSupportedIntent(
                *OemDeviceHelper.createXiaomiBatterySaverIntents(packageName, getString(R.string.app_name))
            )
        }
        setup.btnXiaomiOtherPerms.setOnClickListener {
            openFirstSupportedIntent(*OemDeviceHelper.createXiaomiOtherPermissionsIntents(packageName))
        }
        setup.btnGuideCopyCloudflareDns.setOnClickListener {
            copyToClipboard(
                label = "Private DNS Cloudflare",
                text = PRIVATE_DNS_CLOUDFLARE,
                toastMessage = getString(R.string.ui_dns_copied_toast, PRIVATE_DNS_CLOUDFLARE)
            )
        }
        setup.btnGuideCopyGoogleDns.setOnClickListener {
            copyToClipboard(
                label = "Private DNS Google",
                text = PRIVATE_DNS_GOOGLE,
                toastMessage = getString(R.string.ui_dns_copied_toast, PRIVATE_DNS_GOOGLE)
            )
        }
        setup.btnGuideOpenConnections.setOnClickListener { openPrivateDnsSettings() }
        setup.btnGuideOpenDevOptions.setOnClickListener {
            openFirstSupportedIntent(
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
                Intent(Settings.ACTION_SETTINGS)
            )
        }
        setup.btnGuideCopyAdbCommand.setOnClickListener {
            copyToClipboard(
                label = "CellWatch ADB Daemon Command",
                text = ADB_START_DAEMON_CMD,
                toastMessage = getString(R.string.ui_daemon_adb_copied_toast)
            )
        }
        setup.btnGuideBandMenu.setOnClickListener { viewModel.launchRadioInfoMenu() }
        setup.btnGuideAllowUpdates.setOnClickListener {
            openSafeIntent(app.container.updateManager.createUnknownAppSourcesIntent())
        }
        setup.btnCheckGithubUpdate.setOnClickListener {
            showDialog(
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.ui_github_checking_title)
                    .setMessage(R.string.ui_github_checking_body)
                    .setNegativeButton(R.string.ui_update_dialog_cancel) { _, _ -> viewModel.cancelUpdateJob() }
                    .setOnCancelListener { viewModel.cancelUpdateJob() }
                    .create()
            )
            viewModel.checkForGitHubUpdate()
        }
        setup.btnPickApkUpdate.setOnClickListener {
            pickApkLauncher.launch(arrayOf("application/vnd.android.package-archive", "application/octet-stream", "*/*"))
        }
    }

    private fun setupAdvancedControls() {
        val adv = binding.viewSettings

        adv.btnExportDiagnostic.setOnClickListener {
            val report = viewModel.buildDiagnosticReport(
                androidRelease = Build.VERSION.RELEASE ?: "?",
                deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
            )
            copyToClipboard("CellWatch Diagnostic Report", report)
            showSnackbar(getString(R.string.ui_diagnostic_copied_toast))
        }

        adv.btnToggleLogs.setOnClickListener {
            val willShow = adv.layoutLogsContainer.visibility != View.VISIBLE
            adv.layoutLogsContainer.visibility = if (willShow) View.VISIBLE else View.GONE
            adv.btnToggleLogs.setText(if (willShow) R.string.ui_btn_hide_logs else R.string.ui_btn_show_logs)
        }

        adv.btnToggleAdvanced.setOnClickListener {
            val willShow = adv.layoutAdvancedOptions.visibility != View.VISIBLE
            adv.layoutAdvancedOptions.visibility = if (willShow) View.VISIBLE else View.GONE
            adv.btnToggleAdvanced.setText(
                if (willShow) R.string.ui_btn_hide_advanced else R.string.ui_btn_show_advanced
            )
        }

        adv.switchAutoDns.setOnCheckedChangeListener { _, checked ->
            if (!isBindingConfig) viewModel.updateConfig { it.copy(autoFixPrivateDns = checked) }
        }
        adv.switchPocketSave.setOnCheckedChangeListener { _, checked ->
            if (!isBindingConfig) viewModel.updateConfig { it.copy(pocketPowerSave = checked) }
        }
        adv.switchMobility.setOnCheckedChangeListener { _, checked ->
            if (!isBindingConfig) viewModel.updateConfig { it.copy(mobilityProtection = checked) }
        }

        adv.btnManualL1.setOnClickListener { viewModel.runManualLevel1() }
        adv.btnManualL2.setOnClickListener { viewModel.runManualLevel2() }
        adv.btnManualL3.setOnClickListener { viewModel.runManualLevel3() }
        adv.btnSafe3gTest.setOnClickListener {
            showDialog(
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.ui_safe3g_dialog_title)
                    .setMessage(R.string.ui_safe3g_dialog_body)
                    .setNegativeButton(R.string.ui_update_dialog_cancel, null)
                    .setPositiveButton(R.string.ui_safe3g_dialog_confirm) { _, _ -> viewModel.runSafe3gTest() }
                    .create()
            )
        }

        adv.sliderInterval.addOnChangeListener { _, value, fromUser ->
            val minutes = value.toInt()
            adv.tvIntervalValue.text = "$minutes min"
            if (fromUser && !isBindingConfig) viewModel.updateConfig { it.copy(checkIntervalMin = minutes) }
        }
        adv.sliderAirplaneWait.addOnChangeListener { _, value, fromUser ->
            val seconds = value.toInt()
            adv.tvAirplaneWaitValue.text = "$seconds s"
            if (fromUser && !isBindingConfig) viewModel.updateConfig { it.copy(airplaneWaitSec = seconds) }
        }
        adv.sliderCooldown.addOnChangeListener { _, value, fromUser ->
            val minutes = value.toInt()
            adv.tvCooldownValue.text = "$minutes min"
            if (fromUser && !isBindingConfig) viewModel.updateConfig { it.copy(baseCooldownMin = minutes) }
        }
        adv.sliderMaxFailures.addOnChangeListener { _, value, fromUser ->
            val count = value.toInt()
            adv.tvMaxFailuresValue.text = if (count == 1) "1 retry" else "$count retries"
            if (fromUser && !isBindingConfig) viewModel.updateConfig { it.copy(maxConsecutiveFailures = count) }
        }

        adv.switchEnableL2.setOnCheckedChangeListener { _, checked ->
            if (!isBindingConfig) viewModel.updateConfig { it.copy(enableLevel2 = checked) }
        }
        adv.switchSafe3gFallback.setOnCheckedChangeListener { _, checked ->
            if (!isBindingConfig) viewModel.updateConfig { it.copy(enableSafe3gFallback = checked) }
        }
        adv.switchSkipVpn.setOnCheckedChangeListener { _, checked ->
            if (!isBindingConfig) viewModel.updateConfig { it.copy(skipWhenVpnActive = checked) }
        }
        adv.switchAutoBoot.setOnCheckedChangeListener { _, checked ->
            if (!isBindingConfig) viewModel.updateConfig { it.copy(autoStartOnBoot = checked) }
        }

        adv.radioGroupDnsProvider.setOnCheckedChangeListener { _, checkedId ->
            if (isBindingConfig) return@setOnCheckedChangeListener
            val host = if (checkedId == R.id.radioDnsGoogle) PRIVATE_DNS_GOOGLE else PRIVATE_DNS_CLOUDFLARE
            viewModel.updateConfig { it.copy(privateDnsHostname = host) }
        }
        adv.btnApplyPrivateDns.setOnClickListener { viewModel.applyConfiguredPrivateDns() }
        adv.btnRestoreAutoDns.setOnClickListener { viewModel.restoreAutoPrivateDns() }

        adv.radioGroupNetworkMode.setOnCheckedChangeListener { _, checkedId ->
            if (isBindingConfig) return@setOnCheckedChangeListener
            val target = when (checkedId) {
                R.id.radioNetLteOnly -> NetworkModeTarget.LTE_ONLY
                R.id.radioNetNrLte -> NetworkModeTarget.NR_LTE_AUTO
                R.id.radioNetNrLte3g -> NetworkModeTarget.NR_LTE_3G
                else -> return@setOnCheckedChangeListener
            }
            viewModel.updateConfig { it.copy(level2Target = target) }
        }

        adv.radioGroupBackend.setOnCheckedChangeListener { _, checkedId ->
            if (isBindingConfig) return@setOnCheckedChangeListener
            val mode = when (checkedId) {
                R.id.radioBackendAuto -> BackendMode.AUTO
                R.id.radioBackendDaemon -> BackendMode.SELF_DAEMON
                R.id.radioBackendAccessibility -> BackendMode.ACCESSIBILITY
                else -> return@setOnCheckedChangeListener
            }
            viewModel.updateConfig { it.copy(backendMode = mode) }
            updatePermissionsSnapshot()
        }
    }

    private fun setupLogsControls() {
        val adv = binding.viewSettings
        logAdapter = LogAdapter()
        adv.rvLogs.layoutManager = LinearLayoutManager(this)
        adv.rvLogs.adapter = logAdapter

        adv.chipGroupLogFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            val filter = when (checkedIds.firstOrNull()) {
                R.id.chipFilterErrors -> LogFilter.ERRORS
                R.id.chipFilterRecoveries -> LogFilter.RECOVERIES
                else -> LogFilter.ALL
            }
            viewModel.setLogFilter(filter)
        }
        adv.btnCopyLogs.setOnClickListener {
            copyToClipboard(
                label = "CellWatch Event Log",
                text = viewModel.exportLogs(),
                toastMessage = getString(R.string.ui_logs_copied_toast)
            )
        }
        adv.btnClearLogs.setOnClickListener {
            showDialog(
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.ui_clear_logs_title)
                    .setMessage(R.string.ui_clear_logs_body)
                    .setNegativeButton(R.string.ui_update_dialog_cancel, null)
                    .setPositiveButton(R.string.ui_clear_logs_confirm) { _, _ -> viewModel.clearLogs() }
                    .create()
            )
        }
    }

    private fun observeStateAndEvents() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.uiState.collect(::renderState) }
                launch { viewModel.events.collect(::handleEvent) }
                launch {
                    while (isActive) {
                        viewModel.refreshTelemetry()
                        delay(FOREGROUND_REFRESH_MS)
                    }
                }
            }
        }
    }

    private fun renderState(state: MainUiState) {
        renderHome(state)
        renderSetup(state)
        renderAdvanced(state)
    }

    private fun renderHome(state: MainUiState) {
        val home = binding.viewDashboard
        val backend = viewModel.activeBackendCached()
        val (badgeRes, badgeColorRes, badgeBgRes) = when (backend) {
            ActiveBackend.SELF_DAEMON -> Triple(R.string.ui_badge_self_daemon, R.color.sg_healthy, R.drawable.bg_badge_pill_healthy)
            ActiveBackend.ACCESSIBILITY -> Triple(R.string.ui_badge_accessibility, R.color.sg_info, R.drawable.bg_badge_pill)
            ActiveBackend.ASSISTANT_ONLY -> Triple(R.string.ui_badge_assistant, R.color.sg_warn, R.drawable.bg_badge_pill_warn)
        }
        home.tvBackendBadge.setText(badgeRes)
        home.tvBackendBadge.setTextColor(color(badgeColorRes))
        home.tvBackendBadge.setBackgroundResource(badgeBgRes)

        val watchdog = state.watchdog
        val isActive = state.config.watchdogEnabled || watchdog.enabled
        val (phaseTitleRes, dotColorRes, detailText) = resolvePhasePresentation(isActive, watchdog, backend)

        home.tvPhaseTitle.setText(phaseTitleRes)
        home.viewStatusDot.backgroundTintList = ColorStateList.valueOf(color(dotColorRes))
        home.tvStatusDetail.text = detailText
        home.tvRecoveryCounter.text = "${watchdog.successfulRecoveries}/${watchdog.totalRecoveries} OK"

        if (isActive) {
            home.btnWatchdogToggle.setText(R.string.ui_action_stop_monitoring)
            home.btnWatchdogToggle.backgroundTintList = ColorStateList.valueOf(color(R.color.sg_error_container))
            home.btnWatchdogToggle.setTextColor(color(R.color.sg_error))
            home.btnWatchdogToggle.strokeColor = ColorStateList.valueOf(color(R.color.sg_error))
            home.btnWatchdogToggle.strokeWidth = resources.displayMetrics.density.toInt().coerceAtLeast(1)
        } else {
            home.btnWatchdogToggle.setText(R.string.ui_action_start_monitoring)
            home.btnWatchdogToggle.backgroundTintList = ColorStateList.valueOf(color(R.color.sg_info))
            home.btnWatchdogToggle.setTextColor(color(R.color.sg_text_on_accent))
            home.btnWatchdogToggle.strokeWidth = 0
        }

        home.btnResumeSafePause.visibility =
            if (watchdog.phase == WatchdogPhase.SAFE_PAUSED) View.VISIBLE else View.GONE

        // 2x2 Monospace Telemetry Grid with honest "--" fallbacks
        val snap = state.snapshot
        val tower = snap?.towerInfo
        val fallback = getString(R.string.ui_status_fallback)

        val carrierText = snap?.let {
            val name = it.carrierName.ifBlank { fallback }
            if (it.simSlotLabel.isNotBlank() && !it.simSlotLabel.contains(name, ignoreCase = true)) {
                "$name\n${it.simSlotLabel}"
            } else {
                name
            }
        } ?: fallback
        val networkText = snap?.let {
            val gen = it.networkGenLabel.ifBlank { fallback }
            val band = tower?.bandCode ?: tower?.bandLabel
            if (!band.isNullOrBlank()) "$gen\n$band" else gen
        } ?: fallback
        val signalText = if (tower != null || snap?.signalDbm != null) {
            val pci = tower?.pci?.let { "PCI $it" } ?: "PCI $fallback"
            val rsrp = (tower?.rsrpDbm ?: snap?.signalDbm)?.let { "$it dBm" } ?: fallback
            val sinr = tower?.sinrDb?.let { " / $it dB" }.orEmpty()
            "$pci\n$rsrp$sinr"
        } else {
            fallback
        }
        val ipPart = snap?.localCellularIp?.takeIf { it.isNotBlank() } ?: fallback
        val latencyPart = watchdog.lastProbe?.latencyMs?.let { "$it ms" } ?: fallback
        home.tvTelemetryCarrier.text = carrierText
        home.tvTelemetryNetwork.text = networkText
        home.tvTelemetrySignal.text = signalText
        home.tvTelemetryIpLatency.text = "$ipPart\n$latencyPart"

        // Subtle warning bar (shown only when conditions are active)
        val warnings = buildList {
            if (isActive && backend == ActiveBackend.ASSISTANT_ONLY) add(getString(R.string.ui_status_error_backend))
            if (tower?.isLowBandCongested == true) add(getString(R.string.ui_warn_low_band))
            if (snap != null && state.config.mobilityProtection && (snap.isCarMode || snap.isMovingPci)) {
                add(getString(R.string.ui_warn_mobility))
            }
            if (snap != null && state.config.pocketPowerSave && !snap.screenInteractive) {
                add(getString(R.string.ui_warn_pocket))
            }
            if (snap?.vpnActive == true) add(getString(R.string.ui_warn_vpn))
        }
        if (warnings.isNotEmpty()) {
            home.tvWarningBarText.text = warnings.joinToString("\n")
            home.cardWarningBar.visibility = View.VISIBLE
        } else {
            home.cardWarningBar.visibility = View.GONE
        }

        // Compact setup banner (shown only when essential permissions < 5)
        val perms = state.permissions
        if (perms.grantedCount < perms.totalCount) {
            home.tvSetupHintText.text = getString(R.string.ui_setup_banner_format, perms.grantedCount)
            home.cardSetupHint.visibility = View.VISIBLE
        } else {
            home.cardSetupHint.visibility = View.GONE
        }
    }

    private fun resolvePhasePresentation(
        isActive: Boolean,
        state: com.signalguard.s24.domain.model.WatchdogState,
        backend: ActiveBackend
    ): Triple<Int, Int, String> {
        if (state.phase == WatchdogPhase.SAFE_PAUSED) {
            return Triple(R.string.ui_phase_safe_paused, R.color.sg_error, getString(R.string.ui_status_safe_paused_detail))
        }
        if (!isActive) {
            return Triple(R.string.ui_phase_idle, R.color.sg_text_muted, getString(R.string.ui_status_idle_detail))
        }
        return when (state.phase) {
            WatchdogPhase.CONFIRMING_FAILURE -> Triple(R.string.ui_phase_confirming, R.color.sg_warn, state.statusMessage)
            WatchdogPhase.RECOVERING_DNS -> Triple(R.string.ui_phase_recovering_dns, R.color.sg_info, state.statusMessage)
            WatchdogPhase.RECOVERING_L1 -> Triple(R.string.ui_phase_recovering_l1, R.color.sg_info, state.statusMessage)
            WatchdogPhase.RECOVERING_L2 -> Triple(R.string.ui_phase_recovering_l2, R.color.sg_info, state.statusMessage)
            WatchdogPhase.RECOVERING_L3 -> Triple(R.string.ui_phase_recovering_l3, R.color.sg_info, state.statusMessage)
            WatchdogPhase.COOLDOWN -> Triple(R.string.ui_phase_cooldown, R.color.sg_warn, state.statusMessage)
            WatchdogPhase.WAITING_UNLOCK -> Triple(R.string.ui_phase_waiting_unlock, R.color.sg_warn, getString(R.string.ui_status_waiting_unlock_detail))
            WatchdogPhase.SAFE_PAUSED -> Triple(R.string.ui_phase_safe_paused, R.color.sg_error, getString(R.string.ui_status_safe_paused_detail))
            WatchdogPhase.MONITORING, WatchdogPhase.IDLE -> {
                val probe = state.lastProbe
                when {
                    backend == ActiveBackend.ASSISTANT_ONLY ->
                        Triple(R.string.ui_phase_monitoring, R.color.sg_warn, getString(R.string.ui_status_error_backend))
                    probe == null ->
                        Triple(R.string.ui_phase_monitoring, R.color.sg_info, getString(R.string.ui_status_checking_detail))
                    probe.outcome.isHealthy ->
                        Triple(R.string.ui_phase_monitoring, R.color.sg_healthy, probe.detail.ifBlank { getString(R.string.ui_status_healthy_detail) })
                    probe.outcome.isFailure ->
                        Triple(R.string.ui_phase_monitoring, R.color.sg_warn, "${probe.outcome.label}: ${probe.detail}")
                    probe.outcome == ProbeOutcome.SKIPPED_WIFI ->
                        Triple(R.string.ui_phase_monitoring, R.color.sg_text_secondary, probe.outcome.label)
                    else ->
                        Triple(R.string.ui_phase_monitoring, R.color.sg_text_secondary, probe.outcome.label)
                }
            }
        }
    }

    private fun renderSetup(state: MainUiState) {
        val setup = binding.viewGuide
        val perms = state.permissions
        val granted = perms.grantedCount

        setup.progressReadiness.progress = granted
        if (granted >= perms.totalCount) {
            setup.tvPermReadinessTitle.setText(R.string.ui_setup_readiness_complete)
            setup.tvPermReadinessTitle.setTextColor(color(R.color.sg_healthy))
            setup.progressReadiness.setIndicatorColor(color(R.color.sg_healthy))
        } else {
            setup.tvPermReadinessTitle.text = getString(R.string.ui_setup_readiness_format, granted)
            setup.tvPermReadinessTitle.setTextColor(color(R.color.sg_text_primary))
            setup.progressReadiness.setIndicatorColor(color(R.color.sg_info))
        }

        bindPermissionRow(setup.ivIconAccessibility, setup.tvStatusAccessibility, perms.accessibility, required = true)
        setup.tvHintAccessibilityRestricted.visibility = if (perms.accessibility) View.GONE else View.VISIBLE
        setup.layoutActionsAccessibility.visibility = if (perms.accessibility) View.GONE else View.VISIBLE

        bindPermissionRow(setup.ivIconBattery, setup.tvStatusBattery, perms.battery, required = true)
        setup.btnGuideBattery.visibility = if (perms.battery) View.GONE else View.VISIBLE

        bindPermissionRow(setup.ivIconNotifications, setup.tvStatusNotifications, perms.notifications, required = true)
        setup.btnGuideNotifications.visibility = if (perms.notifications) View.GONE else View.VISIBLE

        bindPermissionRow(setup.ivIconPhone, setup.tvStatusPhone, perms.phone, required = true)
        setup.btnGuidePhone.visibility = if (perms.phone) View.GONE else View.VISIBLE

        bindPermissionRow(setup.ivIconLocation, setup.tvStatusLocation, perms.location, required = false)
        setup.btnGuideLocation.visibility = if (perms.location) View.GONE else View.VISIBLE

        if (perms.daemonAlive) {
            setup.tvGuideDaemonStatus.setText(R.string.ui_tag_active)
            setup.tvGuideDaemonStatus.setTextColor(color(R.color.sg_healthy))
            setup.tvGuideDaemonStatus.setBackgroundResource(R.drawable.bg_badge_pill_healthy)
        } else {
            setup.tvGuideDaemonStatus.setText(R.string.ui_tag_not_started)
            setup.tvGuideDaemonStatus.setTextColor(color(R.color.sg_text_secondary))
            setup.tvGuideDaemonStatus.setBackgroundResource(R.drawable.bg_badge_pill_neutral)
        }

        bindPermissionRow(null, setup.tvStatusInstallPerm, perms.canInstallApks, required = true)
        setup.btnGuideAllowUpdates.visibility = if (perms.canInstallApks) View.GONE else View.VISIBLE

        setup.btnCheckGithubUpdate.isEnabled = !state.updaterBusy
        setup.btnPickApkUpdate.isEnabled = !state.updaterBusy
        val msg = state.updaterStatusMessage
        if (!msg.isNullOrBlank()) {
            setup.tvUpdaterStatus.text = msg
            val toneColor = when (state.updaterStatusTone) {
                StatusTone.HEALTHY -> R.color.sg_healthy
                StatusTone.WARN -> R.color.sg_warn
                StatusTone.ERROR -> R.color.sg_error
                StatusTone.NEUTRAL -> R.color.sg_text_secondary
            }
            setup.tvUpdaterStatus.setTextColor(color(toneColor))
            setup.tvUpdaterStatus.visibility = View.VISIBLE
        } else {
            setup.tvUpdaterStatus.visibility = View.GONE
        }
    }

    private fun bindPermissionRow(icon: ImageView?, badge: TextView, granted: Boolean, required: Boolean) {
        if (granted) {
            icon?.setImageResource(R.drawable.ic_status_ok)
            icon?.imageTintList = ColorStateList.valueOf(color(R.color.sg_healthy))
            badge.setText(R.string.ui_tag_granted)
            badge.setTextColor(color(R.color.sg_healthy))
            badge.setBackgroundResource(R.drawable.bg_badge_pill_healthy)
        } else if (required) {
            icon?.setImageResource(R.drawable.ic_status_pending)
            icon?.imageTintList = ColorStateList.valueOf(color(R.color.sg_warn))
            badge.setText(R.string.ui_tag_required)
            badge.setTextColor(color(R.color.sg_warn))
            badge.setBackgroundResource(R.drawable.bg_badge_pill_warn)
        } else {
            icon?.setImageResource(R.drawable.ic_status_pending)
            icon?.imageTintList = ColorStateList.valueOf(color(R.color.sg_text_muted))
            badge.setText(R.string.ui_tag_optional)
            badge.setTextColor(color(R.color.sg_text_secondary))
            badge.setBackgroundResource(R.drawable.bg_badge_pill_neutral)
        }
    }

    private fun renderAdvanced(state: MainUiState) {
        val adv = binding.viewSettings
        val config = state.config
        isBindingConfig = true
        try {
            adv.sliderInterval.value = config.checkIntervalMin.toFloat()
            adv.tvIntervalValue.text = "${config.checkIntervalMin} min"
            adv.sliderAirplaneWait.value = config.airplaneWaitSec.toFloat()
            adv.tvAirplaneWaitValue.text = "${config.airplaneWaitSec} s"
            adv.sliderCooldown.value = config.baseCooldownMin.toFloat()
            adv.tvCooldownValue.text = "${config.baseCooldownMin} min"
            adv.sliderMaxFailures.value = config.maxConsecutiveFailures.toFloat()
            adv.tvMaxFailuresValue.text = if (config.maxConsecutiveFailures == 1) "1 retry" else "${config.maxConsecutiveFailures} retries"

            adv.switchAutoDns.isChecked = config.autoFixPrivateDns
            adv.switchPocketSave.isChecked = config.pocketPowerSave
            adv.switchMobility.isChecked = config.mobilityProtection
            adv.switchEnableL2.isChecked = config.enableLevel2
            adv.switchSafe3gFallback.isChecked = config.enableSafe3gFallback
            adv.switchSkipVpn.isChecked = config.skipWhenVpnActive
            adv.switchAutoBoot.isChecked = config.autoStartOnBoot

            val dnsId = if (config.privateDnsHostname == PRIVATE_DNS_GOOGLE) R.id.radioDnsGoogle else R.id.radioDnsCloudflare
            if (adv.radioGroupDnsProvider.checkedRadioButtonId != dnsId) adv.radioGroupDnsProvider.check(dnsId)

            val netId = when (config.level2Target) {
                NetworkModeTarget.LTE_ONLY, NetworkModeTarget.WCDMA_SAFE_TEST -> R.id.radioNetLteOnly
                NetworkModeTarget.NR_LTE_AUTO -> R.id.radioNetNrLte
                NetworkModeTarget.NR_LTE_3G -> R.id.radioNetNrLte3g
            }
            if (adv.radioGroupNetworkMode.checkedRadioButtonId != netId) adv.radioGroupNetworkMode.check(netId)

            val backendId = when (config.backendMode) {
                BackendMode.AUTO -> R.id.radioBackendAuto
                BackendMode.SELF_DAEMON -> R.id.radioBackendDaemon
                BackendMode.ACCESSIBILITY -> R.id.radioBackendAccessibility
                BackendMode.ASSISTANT_ONLY -> View.NO_ID
            }
            if (backendId == View.NO_ID) {
                adv.radioGroupBackend.clearCheck()
            } else if (adv.radioGroupBackend.checkedRadioButtonId != backendId) {
                adv.radioGroupBackend.check(backendId)
            }
        } finally {
            isBindingConfig = false
        }

        adv.btnManualL2.setText(
            when (config.level2Target) {
                NetworkModeTarget.NR_LTE_AUTO -> R.string.ui_action_l2_nr_lte
                NetworkModeTarget.NR_LTE_3G -> R.string.ui_action_l2_nr_lte_3g
                else -> R.string.ui_action_l2
            }
        )
        adv.tvBackendSummary.text = state.backendSummary

        logAdapter.submitList(state.filteredLogs)
        adv.tvLogsEmpty.visibility = if (state.filteredLogs.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun handleEvent(event: MainUiEvent) {
        when (event) {
            is MainUiEvent.ShowSnackbar -> showSnackbar(event.message)
            is MainUiEvent.ShowToast -> Toast.makeText(
                this,
                event.message,
                if (event.long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            ).show()
            is MainUiEvent.CopyText -> copyToClipboard(event.label, event.text, event.toastMessage)
            is MainUiEvent.ShowErrorDialog -> showDialog(
                MaterialAlertDialogBuilder(this)
                    .setTitle(event.title)
                    .setMessage(event.message)
                    .setPositiveButton("OK", null)
                    .create()
            )
            is MainUiEvent.ShowGitHubUpdateDialog -> showGitHubUpdateDialog(event.update)
            is MainUiEvent.ShowDownloadProgress -> showOrUpdateDownloadDialog(event.tagName, event.percent)
            MainUiEvent.DismissActiveDialog -> dismissActiveDialog()
            is MainUiEvent.ShowApkConfirmDialog -> showApkConfirmationDialog(event.inspection)
            is MainUiEvent.PromptInstallPermission -> promptInstallPermission(event.apkFile)
            MainUiEvent.RequestStartService -> {
                if (!WatchdogService.startForegroundSafe(this)) viewModel.startWatchdogEngineDirectly()
            }
            MainUiEvent.RequestStopService -> WatchdogService.stopServiceSafe(this)
            MainUiEvent.OpenPrivateDnsSettings -> openPrivateDnsSettings()
            MainUiEvent.OpenUnknownAppSources -> openSafeIntent(app.container.updateManager.createUnknownAppSourcesIntent())
        }
    }

    private fun showGitHubUpdateDialog(update: GitHubUpdateResult.UpdateAvailable) {
        val sizeMb = if (update.assetSizeBytes > 0L) {
            String.format(Locale.US, "%.2f MB", update.assetSizeBytes / (1024.0 * 1024.0))
        } else {
            "unknown size"
        }
        val notes = update.releaseNotes.takeIf { it.isNotBlank() }?.take(800) ?: "No release notes provided."
        val msg = "Current: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n" +
            "Latest: ${update.tagName} ($sizeMb)\n\n$notes"
        showDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.ui_github_available_title)
                .setMessage(msg)
                .setNegativeButton(R.string.ui_update_dialog_cancel, null)
                .setPositiveButton(R.string.ui_github_download_cta) { _, _ ->
                    viewModel.downloadAndVerifyGitHubUpdate(update)
                }
                .create()
        )
    }

    private fun showOrUpdateDownloadDialog(tagName: String, percent: Int) {
        val bar = downloadProgressBar
        val txt = downloadProgressText
        if (activeDialog?.isShowing == true && bar != null && txt != null) {
            bar.progress = percent
            txt.text = "Downloading $tagName... $percent%"
            return
        }
        val padH = resources.getDimensionPixelSize(R.dimen.space_lg)
        val padV = resources.getDimensionPixelSize(R.dimen.space_md)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
        }
        val newBar = LinearProgressIndicator(this).apply {
            max = 100
            progress = percent
            isIndeterminate = false
        }
        val newTxt = TextView(this).apply {
            text = "Downloading $tagName... $percent%"
            setTextColor(color(R.color.sg_text_secondary))
            textSize = 13f
            gravity = Gravity.START
            setPadding(0, resources.getDimensionPixelSize(R.dimen.space_sm), 0, 0)
        }
        container.addView(newBar)
        container.addView(newTxt)
        downloadProgressBar = newBar
        downloadProgressText = newTxt

        showDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.ui_github_downloading_title)
                .setView(container)
                .setCancelable(false)
                .setNegativeButton(R.string.ui_update_dialog_cancel) { _, _ ->
                    viewModel.cancelUpdateJob(clearStaged = true)
                }
                .create()
        )
    }

    private fun showApkConfirmationDialog(result: ApkInspectionResult.Valid) {
        val note = when {
            result.isNewer -> "Newer version verified. Settings and logs will be preserved."
            result.isSameVersion -> "This APK has the same versionCode as the installed build."
            else -> "This APK is older than the installed build; Android may reject a downgrade."
        }
        val message = "Package: ${result.packageName}\n" +
            "Installed: v${result.currentVersionName} (${result.currentVersionCode})\n" +
            "New APK: v${result.versionName} (${result.versionCode})\n\n$note"
        showDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.ui_update_dialog_title)
                .setMessage(message)
                .setOnCancelListener {
                    pendingApkFileAfterPerm = null
                    viewModel.clearStagedUpdate()
                }
                .setNegativeButton(R.string.ui_update_dialog_cancel) { _, _ ->
                    pendingApkFileAfterPerm = null
                    viewModel.clearStagedUpdate()
                }
                .setPositiveButton(R.string.ui_update_dialog_install) { _, _ ->
                    viewModel.launchApkInstall(result.file)
                }
                .create()
        )
    }

    private fun promptInstallPermission(apkFile: File) {
        pendingApkFileAfterPerm = apkFile
        showDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.ui_update_perm_title)
                .setMessage(R.string.ui_update_perm_body)
                .setOnCancelListener { pendingApkFileAfterPerm = null }
                .setNegativeButton(R.string.ui_update_dialog_cancel) { _, _ -> pendingApkFileAfterPerm = null }
                .setPositiveButton(R.string.ui_update_perm_action) { _, _ ->
                    openSafeIntent(app.container.updateManager.createUnknownAppSourcesIntent())
                }
                .create()
        )
    }

    private fun updatePermissionsSnapshot() {
        val pm = getSystemService(PowerManager::class.java)
        val notificationsGranted = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            true
        } else {
            hasPermission(Manifest.permission.POST_NOTIFICATIONS) &&
                NotificationManagerCompat.from(this).areNotificationsEnabled()
        }
        viewModel.updatePermissionsSnapshot(
            PermissionsSnapshot(
                accessibility = QuickSettingsAccessibilityService.isServiceEnabled(this),
                battery = pm != null && pm.isIgnoringBatteryOptimizations(packageName),
                notifications = notificationsGranted,
                phone = hasPermission(Manifest.permission.READ_PHONE_STATE),
                location = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION),
                daemonAlive = DaemonBinderProvider.isAlive(),
                canInstallApks = viewModel.canRequestPackageInstalls()
            )
        )
    }

    private fun requestStartupPermissionsIfNeeded() {
        val toRequest = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
            ) add(Manifest.permission.POST_NOTIFICATIONS)
            if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) {
                add(Manifest.permission.READ_PHONE_STATE)
            }
        }
        if (toRequest.isNotEmpty()) corePermissionsLauncher.launch(toRequest.toTypedArray())
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun color(resId: Int): Int = ContextCompat.getColor(this, resId)

    private fun showDialog(dialog: AlertDialog) {
        if (isFinishing || isDestroyed) return
        dismissActiveDialog()
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) {
                activeDialog = null
                downloadProgressBar = null
                downloadProgressText = null
            }
        }
        dialog.show()
    }

    private fun dismissActiveDialog() {
        val dialog = activeDialog
        activeDialog = null
        downloadProgressBar = null
        downloadProgressText = null
        if (dialog != null && dialog.isShowing) runCatching { dialog.dismiss() }
    }

    private fun copyToClipboard(label: String, text: String, toastMessage: String? = null) {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        manager.setPrimaryClip(ClipData.newPlainText(label, text))
        if (!toastMessage.isNullOrBlank()) Toast.makeText(this, toastMessage, Toast.LENGTH_SHORT).show()
    }

    private fun showSnackbar(message: String) {
        Snackbar.make(binding.contentContainer, message, Snackbar.LENGTH_SHORT).show()
    }

    private fun openAppInfoSettings() {
        openFirstSupportedIntent(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
            Intent(Settings.ACTION_SETTINGS)
        )
    }

    private fun openNotificationSettings() {
        openFirstSupportedIntent(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
            Intent(Settings.ACTION_SETTINGS)
        )
    }

    private fun openPrivateDnsSettings() {
        openFirstSupportedIntent(
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(ACTION_PRIVATE_DNS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryUnrestricted() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm != null && pm.isIgnoringBatteryOptimizations(packageName)) {
            showSnackbar("Battery optimization is already disabled for CellWatch.")
            return
        }
        openFirstSupportedIntent(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
    }

    private fun openFirstSupportedIntent(vararg intents: Intent) {
        for (intent in intents) if (openSafeIntent(intent)) return
        showSnackbar("Unable to open the requested system settings screen.")
    }

    private fun openSafeIntent(intent: Intent): Boolean = runCatching {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        true
    }.getOrDefault(false)

    companion object {
        private const val FOREGROUND_REFRESH_MS = 5_000L
        private const val ACTION_PRIVATE_DNS_SETTINGS = "android.settings.PRIVATE_DNS_SETTINGS"
        private const val KEY_PENDING_APK_PATH = "pending_apk_path_after_perm"
        private const val ADB_START_DAEMON_CMD =
            "adb shell 'P=\$(pm path com.signalguard.s24 | head -n1 | cut -d: -f2); " +
                "nohup env CLASSPATH=\"\$P\" app_process /system/bin com.signalguard.s24.platform.daemon.DaemonMain " +
                "</dev/null >/data/local/tmp/cellwatch_daemon.log 2>&1 &'"
    }
}
