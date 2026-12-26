package com.signalguard.s24.domain.radio

import com.signalguard.s24.domain.model.ActiveBackend
import com.signalguard.s24.domain.model.NetworkModeTarget
import com.signalguard.s24.domain.model.RadioActionResult

interface RadioExecutor {
    fun activeBackend(): ActiveBackend
    fun isAvailable(): Boolean
    suspend fun toggleMobileData(disableSec: Int): RadioActionResult
    suspend fun switchNetworkMode(target: NetworkModeTarget, subId: Int): RadioActionResult
    suspend fun cycleAirplaneMode(waitSec: Int): RadioActionResult
    suspend fun applyPrivateDns(mode: String, specifier: String): RadioActionResult
    suspend fun ensureDataEnabled(): RadioActionResult
    suspend fun ensureAirplaneDisabled(): RadioActionResult

    suspend fun launchBandMenu(): RadioActionResult = RadioActionResult(
        success = false,
        backend = activeBackend(),
        detail = "Hidden radio menu requires the ADB Daemon backend."
    )
}
