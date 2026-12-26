package com.signalguard.s24.domain.radio

import com.signalguard.s24.domain.model.DeviceSnapshot
import com.signalguard.s24.domain.model.ProbeResult

interface ProbeProvider {
    suspend fun probe(): ProbeResult
}

interface TelemetryProvider {
    fun snapshot(): DeviceSnapshot
}
