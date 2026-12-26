package com.signalguard.s24.platform.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.text.TextUtils
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.Keep
import com.signalguard.s24.domain.model.ActiveBackend
import com.signalguard.s24.domain.model.RadioActionResult
import com.signalguard.s24.platform.oem.OemDeviceHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.Normalizer
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * Multi-OEM Quick Settings automation service for Android 10-16+ (Samsung One UI,
 * Xiaomi HyperOS / MIUI, Pixel/AOSP, and generic skins). Survives reboots and executes
 * L1 (Mobile Data) and L3 (Airplane Mode) toggles without root or PC access.
 *
 * Tile and confirmation matching supports English, Portuguese, Spanish, German, and French.
 */
@Keep
class QuickSettingsAccessibilityService : AccessibilityService() {

    private val actionMutex = Mutex()
    @Volatile
    private var shadeOpened = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef.set(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Action-driven automation; continuous event observation is disabled to save battery.
    }

    override fun onInterrupt() {
        // No persistent action queue to interrupt.
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instanceRef.compareAndSet(this, null)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instanceRef.compareAndSet(this, null)
        super.onDestroy()
    }

    fun isDeviceLocked(): Boolean {
        val keyguard = getSystemService(KeyguardManager::class.java)
        val power = getSystemService(PowerManager::class.java)
        val locked = (keyguard?.isDeviceLocked == true) || (keyguard?.isKeyguardLocked == true)
        val screenOff = power?.isInteractive == false
        return locked || screenOff
    }

    fun isAirplaneModeOn(): Boolean {
        return runCatching {
            Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
        }.getOrDefault(false)
    }

    fun isMobileDataEnabled(): Boolean? {
        val defaultSubId = runCatching {
            SubscriptionManager.getDefaultDataSubscriptionId()
        }.getOrDefault(SubscriptionManager.INVALID_SUBSCRIPTION_ID)

        val telephonyValue = runCatching {
            val tm = getSystemService(TelephonyManager::class.java) ?: return@runCatching null
            if (defaultSubId > 0) {
                runCatching { tm.createForSubscriptionId(defaultSubId).isDataEnabled }
                    .getOrElse { tm.isDataEnabled }
            } else {
                tm.isDataEnabled
            }
        }.getOrNull()

        if (telephonyValue != null) {
            return resolveMobileDataEnabled(telephonyValue, -1, -1)
        }

        val perSub = if (defaultSubId > 0) {
            runCatching {
                Settings.Global.getInt(contentResolver, "mobile_data$defaultSubId", -1)
            }.getOrDefault(-1)
        } else {
            -1
        }

        val globalVal = runCatching {
            Settings.Global.getInt(contentResolver, "mobile_data", -1)
        }.getOrDefault(-1)

        return resolveMobileDataEnabled(telephonyValue, perSub, globalVal)
    }

    suspend fun toggleMobileData(disableSec: Int): RadioActionResult {
        if (!actionMutex.tryLock()) {
            return RadioActionResult(
                success = false,
                backend = ActiveBackend.ACCESSIBILITY,
                detail = "Another radio automation action is already in progress."
            )
        }

        var turnedOff = false
        shadeOpened = false
        try {
            if (isDeviceLocked()) {
                return RadioActionResult(
                    success = false,
                    backend = ActiveBackend.ACCESSIBILITY,
                    requiresUnlock = true,
                    detail = "Device is locked. Unlock the screen to toggle mobile data."
                )
            }

            val holdMs = disableSec.coerceIn(MIN_DATA_DISABLE_SEC, MAX_DATA_DISABLE_SEC) * 1000L
            val initialEnabled = isMobileDataEnabled()

            // If mobile data is already off, only re-enable it.
            if (initialEnabled == false) {
                val restored = ensureMobileDataState(targetEnabled = true)
                return if (restored) {
                    RadioActionResult(
                        success = true,
                        backend = ActiveBackend.ACCESSIBILITY,
                        detail = "Mobile data was off and was re-enabled via Quick Settings."
                    )
                } else {
                    RadioActionResult(
                        success = false,
                        backend = ActiveBackend.ACCESSIBILITY,
                        detail = "Unable to re-enable mobile data via Quick Settings."
                    )
                }
            }

            val disabledOk = ensureMobileDataState(targetEnabled = false)
            if (!disabledOk) {
                return RadioActionResult(
                    success = false,
                    backend = ActiveBackend.ACCESSIBILITY,
                    detail = "Unable to disable mobile data via Quick Settings (verify the Mobile Data or Internet tile is visible)."
                )
            }

            turnedOff = true
            delay(holdMs)

            val enabledOk = ensureMobileDataState(targetEnabled = true)
            if (enabledOk) {
                turnedOff = false
                return RadioActionResult(
                    success = true,
                    backend = ActiveBackend.ACCESSIBILITY,
                    detail = "Mobile data cycled via Accessibility (${holdMs / 1000L}s)."
                )
            }
            return RadioActionResult(
                success = false,
                backend = ActiveBackend.ACCESSIBILITY,
                detail = "Mobile data was disabled, but automatic re-enable failed."
            )
        } catch (ce: CancellationException) {
            if (turnedOff) {
                withContext(NonCancellable) {
                    runCatching { ensureMobileDataState(targetEnabled = true) }
                }
            }
            throw ce
        } catch (t: Throwable) {
            if (turnedOff) {
                withContext(NonCancellable) {
                    runCatching { ensureMobileDataState(targetEnabled = true) }
                }
            }
            return RadioActionResult(
                success = false,
                backend = ActiveBackend.ACCESSIBILITY,
                detail = "Mobile data automation error: ${t.message ?: t.javaClass.simpleName}"
            )
        } finally {
            if (shadeOpened) {
                shadeOpened = false
                withContext(NonCancellable) {
                    collapseShadeSafely()
                }
            }
            actionMutex.unlock()
        }
    }

    suspend fun cycleAirplaneMode(waitSec: Int): RadioActionResult {
        if (!actionMutex.tryLock()) {
            return RadioActionResult(
                success = false,
                backend = ActiveBackend.ACCESSIBILITY,
                detail = "Another radio automation action is already in progress."
            )
        }

        var turnedOn = false
        shadeOpened = false
        try {
            if (isDeviceLocked()) {
                return RadioActionResult(
                    success = false,
                    backend = ActiveBackend.ACCESSIBILITY,
                    requiresUnlock = true,
                    detail = "Device is locked. Unlock the screen to toggle airplane mode."
                )
            }

            val holdMs = waitSec.coerceIn(MIN_AIRPLANE_WAIT_SEC, MAX_AIRPLANE_WAIT_SEC) * 1000L

            // If airplane mode is already on, only ensure it gets turned off.
            if (isAirplaneModeOn()) {
                val offOk = ensureAirplaneState(targetOn = false)
                return if (offOk) {
                    RadioActionResult(
                        success = true,
                        backend = ActiveBackend.ACCESSIBILITY,
                        detail = "Airplane mode was active and was disabled via Quick Settings."
                    )
                } else {
                    RadioActionResult(
                        success = false,
                        backend = ActiveBackend.ACCESSIBILITY,
                        detail = "Unable to disable airplane mode via Quick Settings."
                    )
                }
            }

            val onOk = ensureAirplaneState(targetOn = true)
            if (!onOk) {
                return RadioActionResult(
                    success = false,
                    backend = ActiveBackend.ACCESSIBILITY,
                    detail = "Unable to enable airplane mode via Quick Settings (verify the Airplane/Flight Mode tile is visible)."
                )
            }

            turnedOn = true
            delay(holdMs)

            val offOk = ensureAirplaneState(targetOn = false)
            if (offOk) {
                turnedOn = false
                return RadioActionResult(
                    success = true,
                    backend = ActiveBackend.ACCESSIBILITY,
                    detail = "Airplane mode cycle completed via Accessibility (${holdMs / 1000L}s)."
                )
            }
            return RadioActionResult(
                success = false,
                backend = ActiveBackend.ACCESSIBILITY,
                detail = "Airplane mode was enabled, but automatic disable failed."
            )
        } catch (ce: CancellationException) {
            if (turnedOn) {
                withContext(NonCancellable) {
                    runCatching { ensureAirplaneState(targetOn = false) }
                }
            }
            throw ce
        } catch (t: Throwable) {
            if (turnedOn) {
                withContext(NonCancellable) {
                    runCatching { ensureAirplaneState(targetOn = false) }
                }
            }
            return RadioActionResult(
                success = false,
                backend = ActiveBackend.ACCESSIBILITY,
                detail = "Airplane mode automation error: ${t.message ?: t.javaClass.simpleName}"
            )
        } finally {
            if (shadeOpened) {
                shadeOpened = false
                withContext(NonCancellable) {
                    collapseShadeSafely()
                }
            }
            actionMutex.unlock()
        }
    }

    suspend fun ensureDataEnabledOnly(): RadioActionResult {
        if (!actionMutex.tryLock()) {
            return RadioActionResult(
                success = false,
                backend = ActiveBackend.ACCESSIBILITY,
                detail = "Another radio automation action is already in progress."
            )
        }
        shadeOpened = false
        try {
            if (isMobileDataEnabled() == true) {
                return RadioActionResult(
                    success = true,
                    backend = ActiveBackend.ACCESSIBILITY,
                    detail = "Mobile data is already enabled."
                )
            }
            if (isDeviceLocked()) {
                return RadioActionResult(
                    success = false,
                    backend = ActiveBackend.ACCESSIBILITY,
                    requiresUnlock = true,
                    detail = "Device is locked. Unlock the screen to re-enable mobile data."
                )
            }
            val ok = ensureMobileDataState(targetEnabled = true)
            return RadioActionResult(
                success = ok,
                backend = ActiveBackend.ACCESSIBILITY,
                detail = if (ok) {
                    "Mobile data re-enabled via Accessibility."
                } else {
                    "Failed to re-enable mobile data via Quick Settings."
                }
            )
        } finally {
            if (shadeOpened) {
                shadeOpened = false
                withContext(NonCancellable) { collapseShadeSafely() }
            }
            actionMutex.unlock()
        }
    }

    suspend fun ensureAirplaneDisabledOnly(): RadioActionResult {
        if (!actionMutex.tryLock()) {
            return RadioActionResult(
                success = false,
                backend = ActiveBackend.ACCESSIBILITY,
                detail = "Another radio automation action is already in progress."
            )
        }
        shadeOpened = false
        try {
            if (!isAirplaneModeOn()) {
                return RadioActionResult(
                    success = true,
                    backend = ActiveBackend.ACCESSIBILITY,
                    detail = "Airplane mode is already disabled."
                )
            }
            if (isDeviceLocked()) {
                return RadioActionResult(
                    success = false,
                    backend = ActiveBackend.ACCESSIBILITY,
                    requiresUnlock = true,
                    detail = "Device is locked. Unlock the screen to disable airplane mode."
                )
            }
            val ok = ensureAirplaneState(targetOn = false)
            return RadioActionResult(
                success = ok,
                backend = ActiveBackend.ACCESSIBILITY,
                detail = if (ok) {
                    "Airplane mode disabled via Accessibility."
                } else {
                    "Failed to disable airplane mode via Quick Settings."
                }
            )
        } finally {
            if (shadeOpened) {
                shadeOpened = false
                withContext(NonCancellable) { collapseShadeSafely() }
            }
            actionMutex.unlock()
        }
    }

    private suspend fun ensureMobileDataState(targetEnabled: Boolean): Boolean {
        if (isMobileDataEnabled() == targetEnabled) return true

        val tile = findQuickSettingsTile(MOBILE_DATA_LABELS) ?: return false
        val tileCheckedBefore = inferNodeCheckedState(tile)
        if (!clickNodeOrCenter(tile)) return false

        delay(DIALOG_INITIAL_WAIT_MS)
        confirmDialogIfPresent()

        return waitForMobileDataState(
            targetEnabled = targetEnabled,
            tileLabels = MOBILE_DATA_LABELS,
            previousChecked = tileCheckedBefore
        )
    }

    private suspend fun ensureAirplaneState(targetOn: Boolean): Boolean {
        if (isAirplaneModeOn() == targetOn) return true

        val tile = findQuickSettingsTile(AIRPLANE_LABELS) ?: return false
        if (!clickNodeOrCenter(tile)) return false

        delay(DIALOG_INITIAL_WAIT_MS)
        confirmDialogIfPresent()

        return waitForAirplaneState(targetOn)
    }

    private suspend fun findQuickSettingsTile(normalizedLabels: Set<String>): AccessibilityNodeInfo? {
        // Reuse the already-open shade on the second half of an L1/L3 toggle so MIUI/HyperOS
        // does not close or reset the Control Center scroll position.
        if (shadeOpened) {
            findMatchingTileInWindows(normalizedLabels)?.let { return it }
        }

        // 1) Open the native Quick Settings shade BEFORE scanning windows to avoid matching notifications.
        shadeOpened = true
        performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        delay(QS_OPEN_WAIT_MS)
        findMatchingTileInWindows(normalizedLabels)?.let { return it }

        val (width, height) = screenSize()

        if (OemDeviceHelper.isXiaomiFamily()) {
            // 2) Direct pull-down from top-right opens HyperOS / MIUI Control Center directly.
            performSwipe(
                startX = width * 0.85f,
                startY = height * 0.02f,
                endX = width * 0.85f,
                endY = height * 0.55f,
                durationMs = SWIPE_DURATION_MS
            )
            delay(QS_OPEN_WAIT_MS)
            findMatchingTileInWindows(normalizedLabels)?.let { return it }

            // 3) Vertical scroll up in the Control Center grid (MIUI 13/14 & HyperOS below-the-fold tiles).
            repeat(3) {
                performSwipe(
                    startX = width * 0.50f,
                    startY = height * 0.78f,
                    endX = width * 0.50f,
                    endY = height * 0.30f,
                    durationMs = SWIPE_DURATION_MS
                )
                delay(QS_SWIPE_WAIT_MS)
                findMatchingTileInWindows(normalizedLabels)?.let { return it }
            }

            // 4) Classic MIUI horizontal pagination fallback.
            repeat(2) {
                performSwipe(
                    startX = width * 0.85f,
                    startY = height * 0.55f,
                    endX = width * 0.15f,
                    endY = height * 0.55f,
                    durationMs = SWIPE_DURATION_MS
                )
                delay(QS_SWIPE_WAIT_MS)
                findMatchingTileInWindows(normalizedLabels)?.let { return it }
            }

            // 5) ACTION_SCROLL_FORWARD fallback for scrollable QS containers.
            if (scrollAnyScrollableWindowForward()) {
                delay(QS_SWIPE_WAIT_MS)
                findMatchingTileInWindows(normalizedLabels)?.let { return it }
            }

            return null
        }

        // 2) Split Quick Panel support (e.g., One UI 7+: notifications on left, Quick Settings on right).
        performSwipe(
            startX = width * 0.85f,
            startY = height * 0.35f,
            endX = width * 0.15f,
            endY = height * 0.35f,
            durationMs = SWIPE_DURATION_MS
        )
        delay(QS_SWIPE_WAIT_MS)
        findMatchingTileInWindows(normalizedLabels)?.let { return it }

        // 3) Reversed split-panel layout fallback.
        performSwipe(
            startX = width * 0.15f,
            startY = height * 0.35f,
            endX = width * 0.85f,
            endY = height * 0.35f,
            durationMs = SWIPE_DURATION_MS
        )
        delay(QS_SWIPE_WAIT_MS)
        findMatchingTileInWindows(normalizedLabels)?.let { return it }

        // 4) Direct pull-down from top-right quadrant (split panel gesture).
        performSwipe(
            startX = width * 0.85f,
            startY = height * 0.03f,
            endX = width * 0.85f,
            endY = height * 0.55f,
            durationMs = SWIPE_DURATION_MS
        )
        delay(QS_OPEN_WAIT_MS)
        findMatchingTileInWindows(normalizedLabels)?.let { return it }

        // 5) Horizontal QS page pagination (up to 3 additional pages).
        repeat(MAX_QS_PAGE_SWIPES) {
            performSwipe(
                startX = width * 0.85f,
                startY = height * 0.45f,
                endX = width * 0.15f,
                endY = height * 0.45f,
                durationMs = SWIPE_DURATION_MS
            )
            delay(QS_SWIPE_WAIT_MS)
            findMatchingTileInWindows(normalizedLabels)?.let { return it }
        }

        // 6) Vertical grid scroll fallback for vertical Quick Settings skins.
        performSwipe(
            startX = width * 0.50f,
            startY = height * 0.78f,
            endX = width * 0.50f,
            endY = height * 0.30f,
            durationMs = SWIPE_DURATION_MS
        )
        delay(QS_SWIPE_WAIT_MS)
        findMatchingTileInWindows(normalizedLabels)?.let { return it }

        // 7) ACTION_SCROLL_FORWARD fallback for scrollable QS containers.
        if (scrollAnyScrollableWindowForward()) {
            delay(QS_SWIPE_WAIT_MS)
            findMatchingTileInWindows(normalizedLabels)?.let { return it }
        }

        return null
    }

    private fun findMatchingTileInWindows(normalizedLabels: Set<String>): AccessibilityNodeInfo? {
        for (root in collectRoots()) {
            val found = searchNodeBfs(root) { node ->
                isLikelyQuickSettingsTile(node, normalizedLabels)
            }
            if (found != null) return found
        }
        return null
    }

    private fun isLikelyQuickSettingsTile(
        node: AccessibilityNodeInfo,
        normalizedLabels: Set<String>
    ): Boolean {
        val pkg = node.packageName?.toString().orEmpty()
        if (!isAllowedQuickSettingsPackage(pkg, packageName)) {
            return false
        }

        if (isInsideNotificationContainer(node)) {
            return false
        }

        val text = normalizeLabel(node.text?.toString())
        val desc = normalizeLabel(node.contentDescription?.toString())

        if (text.length > MAX_TILE_LABEL_LENGTH && desc.length > MAX_TILE_LABEL_LENGTH) {
            return false
        }

        if (text in NEGATIVE_DIALOG_LABELS || desc in NEGATIVE_DIALOG_LABELS) {
            return false
        }

        val hasTileHint = hasQuickSettingsTileHint(node)
        return matchesTileLabel(text, normalizedLabels, hasTileHint) ||
            matchesTileLabel(desc, normalizedLabels, hasTileHint)
    }

    private fun isInsideNotificationContainer(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < MAX_NOTIFICATION_ANCESTOR_DEPTH) {
            val viewId = current.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
            if (viewId.contains("notification") ||
                viewId.contains("noti_") ||
                viewId.contains("heads_up") ||
                viewId.contains("banner") ||
                viewId.contains("toast")
            ) {
                return true
            }
            current = current.parent
            depth++
        }
        return false
    }

    private fun hasQuickSettingsTileHint(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 3) {
            val viewId = current.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
            val className = current.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
            if (viewId.contains("qs_tile") ||
                viewId.contains("tile_label") ||
                viewId.contains("tile_view") ||
                viewId.contains("tile_container") ||
                viewId.contains("qs_pager") ||
                viewId.contains("qs_control") ||
                viewId.contains("control_center") ||
                viewId.contains("miui_qs") ||
                className.endsWith("switch") ||
                className.endsWith("checkbox") ||
                current.isCheckable
            ) {
                return true
            }
            current = current.parent
            depth++
        }
        return false
    }

    private suspend fun confirmDialogIfPresent() {
        repeat(MAX_DIALOG_POLLS) {
            val confirmButton = findConfirmDialogButton()
            if (confirmButton != null) {
                clickNodeOrCenter(confirmButton)
                delay(DIALOG_AFTER_CLICK_MS)
                return
            }
            delay(DIALOG_POLL_INTERVAL_MS)
        }
    }

    private fun findConfirmDialogButton(): AccessibilityNodeInfo? {
        for (root in collectRoots()) {
            val rootPkg = root.packageName?.toString().orEmpty()
            if (rootPkg == packageName) continue

            val found = searchNodeBfs(root) { node ->
                val text = normalizeLabel(node.text?.toString())
                val desc = normalizeLabel(node.contentDescription?.toString())
                val candidate = if (text.isNotEmpty()) text else desc
                if (candidate.isEmpty() || candidate.length > MAX_DIALOG_BUTTON_LENGTH) {
                    return@searchNodeBfs false
                }
                if (candidate in NEGATIVE_DIALOG_LABELS) {
                    return@searchNodeBfs false
                }
                val isPositiveExact = candidate in POSITIVE_DIALOG_LABELS
                if (!isPositiveExact) return@searchNodeBfs false

                val className = node.className?.toString().orEmpty()
                val viewId = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
                node.isClickable ||
                    className.endsWith("Button", ignoreCase = true) ||
                    viewId.contains("button1") ||
                    viewId.contains("positive")
            }
            if (found != null) return found
        }
        return null
    }

    private suspend fun waitForMobileDataState(
        targetEnabled: Boolean,
        tileLabels: Set<String>,
        previousChecked: Boolean?
    ): Boolean {
        repeat(MAX_STATE_POLLS) {
            val settingsState = isMobileDataEnabled()
            if (settingsState == targetEnabled) {
                return true
            }
            if (settingsState == null && previousChecked != null) {
                val updatedTile = findMatchingTileInWindows(tileLabels)
                val currentChecked = updatedTile?.let { inferNodeCheckedState(it) }
                if (currentChecked != null && currentChecked != previousChecked) {
                    return true
                }
            }
            delay(STATE_POLL_INTERVAL_MS)
        }
        return isMobileDataEnabled() == targetEnabled
    }

    private suspend fun waitForAirplaneState(targetOn: Boolean): Boolean {
        repeat(MAX_STATE_POLLS) {
            if (isAirplaneModeOn() == targetOn) {
                return true
            }
            delay(STATE_POLL_INTERVAL_MS)
        }
        return isAirplaneModeOn() == targetOn
    }

    private suspend fun clickNodeOrCenter(node: AccessibilityNodeInfo): Boolean {
        val clickable = findClickableAncestor(node)
        if (clickable != null) {
            val clicked = runCatching {
                clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }.getOrDefault(false)
            if (clicked) return true
        }

        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.isEmpty) return false
        return performTap(rect.exactCenterX(), rect.exactCenterY())
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < MAX_PARENT_TRAVERSAL) {
            if (current.isClickable && current.isEnabled) {
                return current
            }
            current = current.parent
            depth++
        }
        return null
    }

    private fun inferNodeCheckedState(node: AccessibilityNodeInfo): Boolean? {
        if (node.isCheckable) return node.isChecked
        var parent = node.parent
        var depth = 0
        while (parent != null && depth < 3) {
            if (parent.isCheckable) return parent.isChecked
            val desc = normalizeLabel(parent.contentDescription?.toString())
            inferCheckedStateFromDescription(desc)?.let { return it }
            parent = parent.parent
            depth++
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val state = normalizeLabel(node.stateDescription?.toString())
            if (state in STATE_OFF_LABELS) return false
            if (state in STATE_ON_LABELS) return true
        }
        return null
    }

    private fun collectRoots(): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        runCatching {
            val active = rootInActiveWindow
            if (active != null) roots.add(active)
        }
        runCatching {
            windows?.forEach { window ->
                val root = window.root
                if (root != null && roots.none { it == root }) {
                    roots.add(root)
                }
            }
        }
        return roots
    }

    private fun searchNodeBfs(
        root: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0

        while (queue.isNotEmpty() && visited < MAX_NODES_PER_WINDOW) {
            val node = queue.removeFirst()
            visited++
            if (predicate(node)) {
                return node
            }
            val count = node.childCount
            for (i in 0 until count) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                queue.addLast(child)
            }
        }
        return null
    }

    private fun scrollAnyScrollableWindowForward(): Boolean {
        for (root in collectRoots()) {
            val scrollable = searchNodeBfs(root) { it.isScrollable }
            if (scrollable != null) {
                val scrolled = runCatching {
                    scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                }.getOrDefault(false)
                if (scrolled) return true
            }
        }
        return false
    }

    private fun screenSize(): Pair<Float, Float> {
        val wm = getSystemService(WindowManager::class.java)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width().toFloat() to bounds.height().toFloat()
        } else {
            val metrics = resources.displayMetrics
            metrics.widthPixels.toFloat() to metrics.heightPixels.toFloat()
        }
    }

    private suspend fun performSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): Boolean {
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(gesture)
    }

    private suspend fun performTap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, TAP_DURATION_MS)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(gesture)
    }

    private suspend fun dispatchGestureAwait(gesture: GestureDescription): Boolean {
        return withTimeoutOrNull(GESTURE_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val dispatched = runCatching {
                    dispatchGesture(
                        gesture,
                        object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(true)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(false)
                            }
                        },
                        null
                    )
                }.getOrDefault(false)
                if (!dispatched && cont.isActive) {
                    cont.resume(false)
                }
            }
        } ?: false
    }

    private fun collapseShadeSafely() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            } else {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
        }
    }

    companion object {
        private val instanceRef = AtomicReference<QuickSettingsAccessibilityService?>(null)

        val instance: QuickSettingsAccessibilityService?
            get() = instanceRef.get()

        private const val PKG_SYSTEM_UI = "com.android.systemui"
        private const val PKG_SETTINGS = "com.android.settings"
        private const val PKG_MIUI_SYSTEM_UI_PLUGIN = "miui.systemui.plugin"
        private const val PKG_MIUI_SYSTEM_UI = "com.miui.systemui"

        internal val ALLOWED_SYSTEM_PACKAGES = setOf(
            PKG_SYSTEM_UI,
            PKG_SETTINGS,
            PKG_MIUI_SYSTEM_UI_PLUGIN,
            PKG_MIUI_SYSTEM_UI
        )

        internal fun isAllowedQuickSettingsPackage(pkg: String, ownPackageName: String): Boolean {
            if (pkg == ownPackageName) return false
            return pkg.isEmpty() || pkg in ALLOWED_SYSTEM_PACKAGES
        }

        internal fun resolveMobileDataEnabled(
            telephonyValue: Boolean?,
            perSubSetting: Int,
            globalSetting: Int
        ): Boolean? {
            if (telephonyValue != null) return telephonyValue
            if (perSubSetting == 0 || perSubSetting == 1) return perSubSetting == 1
            if (globalSetting == 0 || globalSetting == 1) return globalSetting == 1
            return null
        }

        private const val MIN_DATA_DISABLE_SEC = 2
        private const val MAX_DATA_DISABLE_SEC = 20
        private const val MIN_AIRPLANE_WAIT_SEC = 5
        private const val MAX_AIRPLANE_WAIT_SEC = 20

        private const val QS_OPEN_WAIT_MS = 650L
        private const val QS_SWIPE_WAIT_MS = 450L
        private const val DIALOG_INITIAL_WAIT_MS = 350L
        private const val DIALOG_POLL_INTERVAL_MS = 250L
        private const val DIALOG_AFTER_CLICK_MS = 300L
        private const val STATE_POLL_INTERVAL_MS = 400L
        private const val SWIPE_DURATION_MS = 260L
        private const val TAP_DURATION_MS = 80L
        private const val GESTURE_TIMEOUT_MS = 1_500L

        private const val MAX_QS_PAGE_SWIPES = 3
        private const val MAX_DIALOG_POLLS = 4
        private const val MAX_STATE_POLLS = 6
        private const val MAX_NODES_PER_WINDOW = 250
        private const val MAX_PARENT_TRAVERSAL = 5
        private const val MAX_NOTIFICATION_ANCESTOR_DEPTH = 6
        private const val MAX_TILE_LABEL_LENGTH = 48
        private const val MAX_DIALOG_BUTTON_LENGTH = 24

        // Multilingual Quick Settings tile labels (EN, PT, ES, DE, FR).
        internal val MOBILE_DATA_LABELS = setOf(
            "mobile data",
            "cellular data",
            "internet",
            "dados moveis",
            "dados celulares",
            "datos moviles",
            "mobile daten",
            "donnees mobiles"
        )

        internal val AIRPLANE_LABELS = setOf(
            "airplane mode",
            "flight mode",
            "modo aviao",
            "modo de voo",
            "modo offline",
            "modo avion",
            "flugmodus",
            "mode avion"
        )

        internal val POSITIVE_DIALOG_LABELS = setOf(
            "turn off",
            "disable",
            "turn on",
            "enable",
            "ok",
            "yes",
            "done",
            "desativar",
            "ativar",
            "desligar",
            "ligar",
            "sim",
            "concluir",
            "desactivar",
            "activar",
            "ausschalten",
            "einschalten",
            "desactiver",
            "activer"
        )

        internal val NEGATIVE_DIALOG_LABELS = setOf(
            "cancel",
            "not now",
            "cancelar",
            "agora nao",
            "ahora no",
            "abbrechen",
            "annuler",
            "pas maintenant"
        )

        private val STATE_ON_LABELS = setOf(
            "on",
            "enabled",
            "ativado",
            "ligado",
            "activado",
            "ein",
            "an",
            "active"
        )
        private val STATE_OFF_LABELS = setOf(
            "off",
            "disabled",
            "desativado",
            "desligado",
            "desactivado",
            "aus",
            "desactive",
            "inactif"
        )
        // OFF tokens MUST be evaluated before ON tokens: PT/ES OFF words ("desativado",
        // "desligado", "desactivado") contain ON words as substrings. Boundaries prevent
        // partial matches such as ", online" matching ", on".
        private val STATE_OFF_TOKEN_REGEX = Regex(
            "(?:^|[,\\s;])(?:desativado|desativada|desligado|desligada|desactivado|desactivada|disabled|off|aus|desactive|inactif)(?:$|[,\\s;])"
        )
        private val STATE_ON_TOKEN_REGEX = Regex(
            "(?:^|[,\\s;])(?:ativado|ativada|ligado|ligada|activado|activada|enabled|on|ein|active)(?:$|[,\\s;])"
        )

        private val DIACRITICS_REGEX = Regex("\\p{M}+")

        internal fun inferCheckedStateFromDescription(normalizedDesc: String): Boolean? {
            if (normalizedDesc.isEmpty()) return null
            if (STATE_OFF_TOKEN_REGEX.containsMatchIn(normalizedDesc)) return false
            if (STATE_ON_TOKEN_REGEX.containsMatchIn(normalizedDesc)) return true
            return null
        }

        fun isServiceEnabled(context: Context): Boolean {
            if (instanceRef.get() != null) return true
            val enabledFlag = runCatching {
                Settings.Secure.getInt(
                    context.contentResolver,
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    0
                )
            }.getOrDefault(0)
            if (enabledFlag != 1) return false

            val enabledServices = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            }.getOrNull().orEmpty()
            if (enabledServices.isBlank()) return false

            val targetComponent = ComponentName(context, QuickSettingsAccessibilityService::class.java)
            val fullName = targetComponent.flattenToString()
            val shortName = targetComponent.flattenToShortString()

            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabledServices)
            while (splitter.hasNext()) {
                val entry = splitter.next()
                if (entry.equals(fullName, ignoreCase = true) ||
                    entry.equals(shortName, ignoreCase = true)
                ) {
                    return true
                }
            }
            return false
        }

        internal fun normalizeLabel(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            val decomposed = Normalizer.normalize(raw.trim(), Normalizer.Form.NFD)
            return DIACRITICS_REGEX.replace(decomposed, "")
                .lowercase(Locale.ROOT)
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        internal fun matchesAnyLabel(normalizedText: String, targets: Set<String>): Boolean =
            matchesTileLabel(normalizedText, targets, hasTileHint = false)

        internal fun matchesTileLabel(
            normalizedText: String,
            targets: Set<String>,
            hasTileHint: Boolean
        ): Boolean {
            if (normalizedText.isEmpty()) return false
            if (normalizedText in targets) return true
            return targets.any { target ->
                if (normalizedText.startsWith("$target,")) {
                    // Standard Android QS accessibility pattern: "<label>, <state>"
                    val suffix = normalizedText.removePrefix("$target,").trim()
                    hasTileHint || suffix in STATE_ON_LABELS || suffix in STATE_OFF_LABELS ||
                        suffix.contains("ativad") || suffix.contains("desativad") ||
                        suffix.contains("ligad") || suffix.contains("desligad") ||
                        suffix.contains("activad") || suffix.contains("desactivad") ||
                        suffix.startsWith("on ") || suffix.startsWith("off ")
                } else if (hasTileHint) {
                    normalizedText.startsWith("$target ") || normalizedText.endsWith(" $target")
                } else {
                    false
                }
            }
        }
    }
}
