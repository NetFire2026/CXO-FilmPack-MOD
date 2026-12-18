package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import kotlin.math.floor
import kotlin.math.pow

/** Linear-light compositing over white matches the independent double-precision
 *  IEC 61966-2-1 reference and the baseline worst cases from report 19.5. */
@Suppress("DEPRECATION")
class SrgbAlphaTest : InstrumentationTestCase() {
    fun testBaselineWorstCasesAndBoundaries() {
        assertEquals(136, SrgbAlpha.overWhite(0, 192))
        assertEquals(189, SrgbAlpha.overWhite(160, 192))
        assertEquals(187, SrgbAlpha.overWhite(0, 128))
        assertEquals(255, SrgbAlpha.overWhite(0, 0))
        assertEquals(0, SrgbAlpha.overWhite(0, 255))
        assertEquals(160, SrgbAlpha.overWhite(160, 255))
        assertEquals(255, SrgbAlpha.overWhite(255, 128))
        assertEquals(0xff8888bd.toInt(), SrgbAlpha.overWhitePixel(0xc00000a0.toInt()))
        assertEquals(0xff123456.toInt(), SrgbAlpha.overWhitePixel(0xff123456.toInt()))
    }

    fun testAllPairsMatchIndependentReference() {
        for (alpha in 0..255) for (encoded in 0..255) {
            assertEquals(
                "alpha=$alpha encoded=$encoded",
                reference(encoded, alpha),
                SrgbAlpha.overWhite(encoded, alpha),
            )
        }
    }

    private fun reference(encoded: Int, alpha: Int): Int {
        val c = encoded / 255.0
        val linear = if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        val t = alpha / 255.0
        val mixed = linear * t + (1.0 - t)
        val srgb = if (mixed <= 0.0031308) mixed * 12.92 else 1.055 * mixed.pow(1.0 / 2.4) - 0.055
        return floor(srgb * 255.0 + 0.5).toInt().coerceIn(0, 255)
    }
}
