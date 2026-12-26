package com.signalguard.s24.domain.radio

import androidx.annotation.Keep

@Keep
data class DecodedBand(
    val code: String,
    val label: String
)

/**
 * Pure Kotlin EARFCN / NRARFCN decoder covering global 3GPP LTE and 5G NR bands.
 * Zero Android framework dependencies.
 */
@Keep
object BandDecoder {

    private val LTE_BANDS: List<Pair<IntRange, DecodedBand>> = listOf(
        (0..599) to DecodedBand("B1", "B1 (2100 MHz)"),
        (600..1199) to DecodedBand("B2", "B2 (1900 MHz)"),
        (1200..1949) to DecodedBand("B3", "B3 (1800 MHz)"),
        (1950..2399) to DecodedBand("B4", "B4 (1700/2100 AWS)"),
        (2400..2649) to DecodedBand("B5", "B5 (850 MHz)"),
        (2750..3449) to DecodedBand("B7", "B7 (2600 MHz)"),
        (3450..3799) to DecodedBand("B8", "B8 (900 MHz)"),
        (5010..5179) to DecodedBand("B12", "B12 (700 MHz)"),
        (5180..5279) to DecodedBand("B13", "B13 (700 MHz)"),
        (5280..5379) to DecodedBand("B14", "B14 (700 MHz)"),
        (5730..5849) to DecodedBand("B17", "B17 (700 MHz)"),
        (6150..6449) to DecodedBand("B20", "B20 (800 MHz)"),
        (8040..8689) to DecodedBand("B25", "B25 (1900 MHz)"),
        (8690..9039) to DecodedBand("B26", "B26 (850 MHz)"),
        (9210..9659) to DecodedBand("B28", "B28 (700 MHz)"),
        (9770..9869) to DecodedBand("B30", "B30 (2300 MHz)"),
        (37750..38249) to DecodedBand("B38", "B38 (2600 TDD)"),
        (38650..39649) to DecodedBand("B40", "B40 (2300 TDD)"),
        (39650..41589) to DecodedBand("B41", "B41 (2500 TDD)"),
        (55240..56739) to DecodedBand("B48", "B48 (3500 CBRS)"),
        (66436..67335) to DecodedBand("B66", "B66 (1700/2100 AWS-3)"),
        (68586..68935) to DecodedBand("B71", "B71 (600 MHz)")
    )

    // Ordering resolves 3GPP NR-ARFCN overlaps: n2 before n25, n28 before n20,
    // n7 and n38 before n41, n1 before n66, n78 before n77.
    private val NR_BANDS: List<Pair<IntRange, DecodedBand>> = listOf(
        (422000..434000) to DecodedBand("n1", "n1 (2100 MHz)"),
        (386000..398000) to DecodedBand("n2", "n2 (1900 MHz)"),
        (361000..376000) to DecodedBand("n3", "n3 (1800 MHz)"),
        (173800..178800) to DecodedBand("n5", "n5 (850 MHz)"),
        (524000..538000) to DecodedBand("n7", "n7 (2600 MHz)"),
        (185000..192000) to DecodedBand("n8", "n8 (900 MHz)"),
        (151600..160600) to DecodedBand("n28", "n28 (700 MHz)"),
        (158200..164200) to DecodedBand("n20", "n20 (800 MHz)"),
        (386000..399000) to DecodedBand("n25", "n25 (1900 MHz)"),
        (514000..524000) to DecodedBand("n38", "n38 (2600 TDD)"),
        (460000..480000) to DecodedBand("n40", "n40 (2300 TDD)"),
        (499200..537999) to DecodedBand("n41", "n41 (2500 TDD)"),
        (434001..440000) to DecodedBand("n66", "n66 (AWS-3)"),
        (123400..130400) to DecodedBand("n71", "n71 (600 MHz)"),
        (620000..653333) to DecodedBand("n78", "n78 (3.5 GHz)"),
        (653334..680000) to DecodedBand("n77", "n77 (3.7 GHz)"),
        (693334..733333) to DecodedBand("n79", "n79 (4.9 GHz)")
    )

    private val LOW_BAND_CODES: Set<String> = setOf(
        "B5", "B8", "B12", "B13", "B14", "B17", "B20", "B26", "B28", "B71",
        "n5", "n8", "n20", "n28", "n71"
    )

    fun decodeLte(earfcn: Int?): DecodedBand? {
        if (earfcn == null) return null
        return LTE_BANDS.firstOrNull { earfcn in it.first }?.second
    }

    fun decodeNr(nrarfcn: Int?): DecodedBand? {
        if (nrarfcn == null) return null
        return NR_BANDS.firstOrNull { nrarfcn in it.first }?.second
    }

    fun decode(earfcn: Int?, cellTech: String): DecodedBand? {
        if (earfcn == null) return null
        val upper = cellTech.uppercase()
        return if (upper.contains("NR") || upper.contains("5G")) {
            decodeNr(earfcn)
        } else {
            decodeLte(earfcn)
        }
    }

    fun isLowBandCongested(bandCode: String?, rsrpDbm: Int?, sinrDb: Int?): Boolean {
        return bandCode != null &&
            bandCode in LOW_BAND_CODES &&
            rsrpDbm != null && rsrpDbm > -100 &&
            sinrDb != null && sinrDb <= 0
    }
}
