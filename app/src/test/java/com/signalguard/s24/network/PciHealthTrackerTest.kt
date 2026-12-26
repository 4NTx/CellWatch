package com.signalguard.s24.network

import com.signalguard.s24.domain.radio.PciHealthTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PciHealthTrackerTest {

    @Test
    fun accumulatesOkFailCountsAndUpdatesLatency() {
        val tracker = PciHealthTracker()
        tracker.record(bandCode = "B28", pci = 110, healthy = true, latencyMs = 45L, nowMs = 1_000L)
        tracker.record(bandCode = "B28", pci = 110, healthy = true, latencyMs = 60L, nowMs = 2_000L)
        tracker.record(bandCode = "B28", pci = 110, healthy = false, latencyMs = null, nowMs = 3_000L)
        tracker.record(bandCode = "B3", pci = 110, healthy = false, latencyMs = 999L, nowMs = 4_000L)
        tracker.record(bandCode = null, pci = null, healthy = true, latencyMs = 10L, nowMs = 5_000L)

        val snapshot = tracker.snapshot(limit = 8)
        assertEquals(2, snapshot.size)

        // Ordenado por lastSeenMs decrescente
        val b3 = snapshot[0]
        assertEquals("B3", b3.bandCode)
        assertEquals(110, b3.pci)
        assertEquals(0, b3.okCount)
        assertEquals(1, b3.failCount)
        assertEquals(999L, b3.lastLatencyMs)
        assertEquals(4_000L, b3.lastSeenMs)

        val b28 = snapshot[1]
        assertEquals("B28", b28.bandCode)
        assertEquals(110, b28.pci)
        assertEquals(2, b28.okCount)
        assertEquals(1, b28.failCount)
        assertEquals(60L, b28.lastLatencyMs)
        assertEquals(3_000L, b28.lastSeenMs)
    }

    @Test
    fun handlesUnknownBandAndClear() {
        val tracker = PciHealthTracker()
        tracker.record(bandCode = null, pci = 42, healthy = true, latencyMs = null, nowMs = 100L)

        val records = tracker.snapshot()
        assertEquals(1, records.size)
        assertEquals(PciHealthTracker.UNKNOWN_BAND, records.first().bandCode)
        assertNull(records.first().lastLatencyMs)

        tracker.clear()
        assertTrue(tracker.snapshot().isEmpty())
    }

    @Test
    fun enforcesStrict32EntryLruCapByLastSeenMs() {
        val tracker = PciHealthTracker()

        // Insere 32 registros (PCI 1..32) com timestamps 100..3200
        for (pci in 1..32) {
            tracker.record(
                bandCode = "B3",
                pci = pci,
                healthy = true,
                latencyMs = pci.toLong(),
                nowMs = pci * 100L
            )
        }

        // Atualiza PCI 1 para ficar mais recente; PCI 2 passa a ser o mais antigo (LRU)
        tracker.record(bandCode = "B3", pci = 1, healthy = false, latencyMs = 200L, nowMs = 5_000L)

        // Inserir PCI 33 deve remover exatamente PCI 2
        tracker.record(bandCode = "B7", pci = 33, healthy = true, latencyMs = 30L, nowMs = 6_000L)

        val all = tracker.snapshot(limit = 100)
        assertEquals(PciHealthTracker.MAX_ENTRIES, all.size)
        assertEquals(33, all.first().pci)
        assertEquals(1, all[1].pci)
        assertFalse(all.any { it.pci == 2 })
        assertTrue(all.any { it.pci == 1 })
        assertTrue(all.any { it.pci == 3 })
        assertTrue(all.any { it.pci == 33 })
    }
}
