package com.signalguard.s24.network

import com.signalguard.s24.domain.radio.BandDecoder
import com.signalguard.s24.domain.radio.DecodedBand
import com.signalguard.s24.platform.probe.buildCellTowerInfoOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BandDecoderTest {

    @Test
    fun decodesGlobal3gppLteBandsIncludingBoundaries() {
        assertEquals(DecodedBand("B1", "B1 (2100 MHz)"), BandDecoder.decodeLte(0))
        assertEquals(DecodedBand("B1", "B1 (2100 MHz)"), BandDecoder.decodeLte(599))

        assertEquals(DecodedBand("B2", "B2 (1900 MHz)"), BandDecoder.decodeLte(600))
        assertEquals(DecodedBand("B2", "B2 (1900 MHz)"), BandDecoder.decodeLte(1199))

        assertEquals(DecodedBand("B3", "B3 (1800 MHz)"), BandDecoder.decodeLte(1200))
        assertEquals(DecodedBand("B3", "B3 (1800 MHz)"), BandDecoder.decodeLte(1949))

        assertEquals(DecodedBand("B4", "B4 (1700/2100 AWS)"), BandDecoder.decodeLte(1950))
        assertEquals(DecodedBand("B4", "B4 (1700/2100 AWS)"), BandDecoder.decodeLte(2399))

        assertEquals(DecodedBand("B5", "B5 (850 MHz)"), BandDecoder.decodeLte(2400))
        assertEquals(DecodedBand("B5", "B5 (850 MHz)"), BandDecoder.decodeLte(2649))

        assertEquals(DecodedBand("B7", "B7 (2600 MHz)"), BandDecoder.decodeLte(2750))
        assertEquals(DecodedBand("B7", "B7 (2600 MHz)"), BandDecoder.decodeLte(3449))

        assertEquals(DecodedBand("B8", "B8 (900 MHz)"), BandDecoder.decodeLte(3450))
        assertEquals(DecodedBand("B8", "B8 (900 MHz)"), BandDecoder.decodeLte(3799))

        assertEquals(DecodedBand("B12", "B12 (700 MHz)"), BandDecoder.decodeLte(5010))
        assertEquals(DecodedBand("B12", "B12 (700 MHz)"), BandDecoder.decodeLte(5179))

        assertEquals(DecodedBand("B13", "B13 (700 MHz)"), BandDecoder.decodeLte(5180))
        assertEquals(DecodedBand("B13", "B13 (700 MHz)"), BandDecoder.decodeLte(5279))

        assertEquals(DecodedBand("B20", "B20 (800 MHz)"), BandDecoder.decodeLte(6150))
        assertEquals(DecodedBand("B20", "B20 (800 MHz)"), BandDecoder.decodeLte(6449))

        assertEquals(DecodedBand("B28", "B28 (700 MHz)"), BandDecoder.decodeLte(9210))
        assertEquals(DecodedBand("B28", "B28 (700 MHz)"), BandDecoder.decodeLte(9410))
        assertEquals(DecodedBand("B28", "B28 (700 MHz)"), BandDecoder.decodeLte(9659))

        assertEquals(DecodedBand("B38", "B38 (2600 TDD)"), BandDecoder.decodeLte(37750))
        assertEquals(DecodedBand("B40", "B40 (2300 TDD)"), BandDecoder.decodeLte(38650))

        assertEquals(DecodedBand("B41", "B41 (2500 TDD)"), BandDecoder.decodeLte(39650))
        assertEquals(DecodedBand("B41", "B41 (2500 TDD)"), BandDecoder.decodeLte(41589))

        assertEquals(DecodedBand("B48", "B48 (3500 CBRS)"), BandDecoder.decodeLte(55240))

        assertEquals(DecodedBand("B66", "B66 (1700/2100 AWS-3)"), BandDecoder.decodeLte(66436))
        assertEquals(DecodedBand("B66", "B66 (1700/2100 AWS-3)"), BandDecoder.decodeLte(67335))

        assertEquals(DecodedBand("B71", "B71 (600 MHz)"), BandDecoder.decodeLte(68586))
        assertEquals(DecodedBand("B71", "B71 (600 MHz)"), BandDecoder.decodeLte(68935))
    }

    @Test
    fun decodesGlobal3gppNrBandsAndResolvesOverlaps() {
        assertEquals(DecodedBand("n1", "n1 (2100 MHz)"), BandDecoder.decodeNr(422000))
        assertEquals(DecodedBand("n2", "n2 (1900 MHz)"), BandDecoder.decodeNr(386000))
        assertEquals(DecodedBand("n2", "n2 (1900 MHz)"), BandDecoder.decodeNr(398000))
        assertEquals(DecodedBand("n25", "n25 (1900 MHz)"), BandDecoder.decodeNr(398500))

        assertEquals(DecodedBand("n3", "n3 (1800 MHz)"), BandDecoder.decodeNr(361000))
        assertEquals(DecodedBand("n5", "n5 (850 MHz)"), BandDecoder.decodeNr(175000))
        assertEquals(DecodedBand("n7", "n7 (2600 MHz)"), BandDecoder.decodeNr(524000))
        assertEquals(DecodedBand("n8", "n8 (900 MHz)"), BandDecoder.decodeNr(185000))

        assertEquals(DecodedBand("n28", "n28 (700 MHz)"), BandDecoder.decodeNr(151600))
        assertEquals(DecodedBand("n28", "n28 (700 MHz)"), BandDecoder.decodeNr(160600))
        assertEquals(DecodedBand("n20", "n20 (800 MHz)"), BandDecoder.decodeNr(161000))

        assertEquals(DecodedBand("n38", "n38 (2600 TDD)"), BandDecoder.decodeNr(514000))
        assertEquals(DecodedBand("n40", "n40 (2300 TDD)"), BandDecoder.decodeNr(460000))
        assertEquals(DecodedBand("n41", "n41 (2500 TDD)"), BandDecoder.decodeNr(500000))

        assertEquals(DecodedBand("n66", "n66 (AWS-3)"), BandDecoder.decodeNr(434001))
        assertEquals(DecodedBand("n66", "n66 (AWS-3)"), BandDecoder.decodeNr(440000))

        assertEquals(DecodedBand("n71", "n71 (600 MHz)"), BandDecoder.decodeNr(123400))
        assertEquals(DecodedBand("n71", "n71 (600 MHz)"), BandDecoder.decodeNr(130400))

        assertEquals(DecodedBand("n78", "n78 (3.5 GHz)"), BandDecoder.decodeNr(620000))
        assertEquals(DecodedBand("n78", "n78 (3.5 GHz)"), BandDecoder.decodeNr(653333))

        assertEquals(DecodedBand("n77", "n77 (3.7 GHz)"), BandDecoder.decodeNr(653334))
        assertEquals(DecodedBand("n77", "n77 (3.7 GHz)"), BandDecoder.decodeNr(680000))

        assertEquals(DecodedBand("n79", "n79 (4.9 GHz)"), BandDecoder.decodeNr(693334))
        assertEquals(DecodedBand("n79", "n79 (4.9 GHz)"), BandDecoder.decodeNr(733333))
    }

    @Test
    fun decodeSelectsByCellTechAndReturnsNullForUnknownOrNull() {
        assertEquals(DecodedBand("B28", "B28 (700 MHz)"), BandDecoder.decode(9410, "LTE"))
        assertEquals(DecodedBand("n78", "n78 (3.5 GHz)"), BandDecoder.decode(630000, "5G NR"))
        assertEquals(DecodedBand("n28", "n28 (700 MHz)"), BandDecoder.decode(155000, "NR"))

        assertNull(BandDecoder.decode(null, "LTE"))
        assertNull(BandDecoder.decode(-1, "LTE"))
        assertNull(BandDecoder.decode(99999, "LTE"))
        assertNull(BandDecoder.decode(9410, "5G NR"))
        assertNull(BandDecoder.decode(630000, "LTE"))
        assertNull(BandDecoder.decode(999999, "5G NR"))
    }

    @Test
    fun isLowBandCongestedCoversGlobalLteAndNrLowBands() {
        assertTrue(BandDecoder.isLowBandCongested("B28", rsrpDbm = -99, sinrDb = 0))
        assertTrue(BandDecoder.isLowBandCongested("B12", rsrpDbm = -88, sinrDb = -2))
        assertTrue(BandDecoder.isLowBandCongested("B13", rsrpDbm = -90, sinrDb = -4))
        assertTrue(BandDecoder.isLowBandCongested("B20", rsrpDbm = -85, sinrDb = -1))
        assertTrue(BandDecoder.isLowBandCongested("B71", rsrpDbm = -95, sinrDb = 0))
        assertTrue(BandDecoder.isLowBandCongested("n28", rsrpDbm = -85, sinrDb = -5))
        assertTrue(BandDecoder.isLowBandCongested("n71", rsrpDbm = -92, sinrDb = -3))

        // Threshold boundaries and mid/high bands are not flagged as low-band congested
        assertFalse(BandDecoder.isLowBandCongested("B28", rsrpDbm = -100, sinrDb = 0))
        assertFalse(BandDecoder.isLowBandCongested("B28", rsrpDbm = -85, sinrDb = 1))
        assertFalse(BandDecoder.isLowBandCongested("B3", rsrpDbm = -85, sinrDb = -5))
        assertFalse(BandDecoder.isLowBandCongested("B66", rsrpDbm = -85, sinrDb = -5))
        assertFalse(BandDecoder.isLowBandCongested("n78", rsrpDbm = -85, sinrDb = -5))
        assertFalse(BandDecoder.isLowBandCongested(null, rsrpDbm = -85, sinrDb = -5))
        assertFalse(BandDecoder.isLowBandCongested("B28", rsrpDbm = null, sinrDb = -5))
        assertFalse(BandDecoder.isLowBandCongested("B28", rsrpDbm = -85, sinrDb = null))
    }

    @Test
    fun buildCellTowerInfoOrNullPopulatesBandAndLowBandCongestionFlag() {
        val congestedB28 = buildCellTowerInfoOrNull(
            pci = 120,
            rsrpDbm = -88,
            sinrDb = -3,
            earfcn = 9410,
            cellTech = "LTE"
        )
        assertEquals("B28", congestedB28?.bandCode)
        assertEquals("B28 (700 MHz)", congestedB28?.bandLabel)
        assertEquals(true, congestedB28?.isLowBandCongested)

        val nr = buildCellTowerInfoOrNull(
            pci = 700,
            rsrpDbm = -90,
            sinrDb = 15,
            earfcn = 630000,
            cellTech = "5G NR"
        )
        assertEquals("n78", nr?.bandCode)
        assertEquals("n78 (3.5 GHz)", nr?.bandLabel)
        assertEquals(false, nr?.isLowBandCongested)
    }
}
