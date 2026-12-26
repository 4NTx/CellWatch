package com.signalguard.s24.domain.radio

import com.signalguard.s24.domain.model.PciHealthRecord

/**
 * Thread-safe per-cell (bandCode + PCI) health tracker with a strictly bounded
 * LRU cap ([MAX_ENTRIES] = 32) to prevent unbounded memory growth.
 */
class PciHealthTracker {

    private data class PciKey(val bandCode: String, val pci: Int)

    private val lock = Any()
    private val entries = LinkedHashMap<PciKey, PciHealthRecord>(MAX_ENTRIES + 1, 0.75f, true)

    fun record(
        bandCode: String?,
        pci: Int?,
        healthy: Boolean,
        latencyMs: Long?,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (pci == null) return
        val normalizedBand = bandCode?.trim()?.takeIf { it.isNotEmpty() } ?: UNKNOWN_BAND
        val key = PciKey(normalizedBand, pci)

        synchronized(lock) {
            val existing = entries[key]
            val updated = if (existing == null) {
                PciHealthRecord(
                    bandCode = normalizedBand,
                    pci = pci,
                    okCount = if (healthy) 1 else 0,
                    failCount = if (healthy) 0 else 1,
                    lastLatencyMs = latencyMs,
                    lastSeenMs = nowMs
                )
            } else {
                existing.copy(
                    okCount = existing.okCount + if (healthy) 1 else 0,
                    failCount = existing.failCount + if (healthy) 0 else 1,
                    lastLatencyMs = latencyMs ?: existing.lastLatencyMs,
                    lastSeenMs = maxOf(existing.lastSeenMs, nowMs)
                )
            }
            entries[key] = updated
            evictIfNeededLocked()
        }
    }

    fun snapshot(limit: Int = DEFAULT_SNAPSHOT_LIMIT): List<PciHealthRecord> {
        if (limit <= 0) return emptyList()
        synchronized(lock) {
            return entries.values
                .sortedByDescending { it.lastSeenMs }
                .take(limit)
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    private fun evictIfNeededLocked() {
        while (entries.size > MAX_ENTRIES) {
            val lruEntry = entries.entries.minByOrNull { it.value.lastSeenMs } ?: return
            entries.remove(lruEntry.key)
        }
    }

    companion object {
        const val MAX_ENTRIES = 32
        const val DEFAULT_SNAPSHOT_LIMIT = 8
        const val UNKNOWN_BAND = "--"
    }
}
