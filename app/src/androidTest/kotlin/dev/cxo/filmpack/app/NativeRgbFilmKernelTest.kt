package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import android.util.Log
import dev.cxo.filmpack.core.HsvFilmLut
import dev.cxo.filmpack.core.HsvFilmLutIO
import kotlin.random.Random

/** Bit-exact differential check of the native HSV film kernel (cxo_film)
 *  against the Kotlin HsvFilmLut gold reference over real production assets. */
@Suppress("DEPRECATION")
class NativeRgbFilmKernelTest : InstrumentationTestCase() {
    fun testNativeMatchesKotlinBitForBitAcrossFilmAssets() {
        assertTrue("native RGB film kernel must load on ARM64", NativeRgbFilm.isSupported)
        val context = instrumentation.targetContext
        // hsv shared post, hsv three-curve channel post, bw runtime flag, direct (toneMode 1), provider-bw.
        val assets = listOf(
            "films/shared-catalog/ColorModeArgentiqueKodakPortra400.cxohsv" to false,
            "films/threecurve-catalog/ColorModeArgentiqueFujiSuperia200E6.cxohsv" to false,
            "films/bw-catalog/ColorModeArgentiqueKodakTriX400.cxohsv" to false,
            "films/dynamic-direct-catalog/ColorModeArgentiqueAstia.cxohsv" to true,
            "films/dynamic-provider-bw-catalog/ColorModeArgentiqueKodakHIEFiltre.cxohsv" to true,
        )
        val random = Random(20261217)
        val pixels = 2048
        val randomTile = FloatArray(pixels * 3) { random.nextFloat() }
        val edgeTile = FloatArray(pixels * 3) { i ->
            when (i % 7) {
                0 -> 0f; 1 -> 1f; 2 -> 0.5f; 3 -> 1e-7f; 4 -> 0.49999997f
                5 -> 0.99999994f; else -> (i * 37 % 1000) / 1000f
            }
        }
        for ((asset, direct) in assets) {
            val lut: HsvFilmLut = context.assets.open(asset).use { HsvFilmLutIO.read(it, direct) }
            val native = requireNotNull(NativeRgbFilm.create(lut)) { "native film unavailable" }
            Log.i("CXOPerf", "filmKernel asset=${asset.substringAfterLast('/')} toneMode=${lut.jpegToneMode} " +
                "runtimeBw=${lut.runtimeBw} postChannels=${lut.postCurveChannels}")
            for (strength in floatArrayOf(0f, 0.01f, 0.35f, 0.5f, 0.75f, 1f)) {
                // runtimeBw films intentionally apply gray before the strength
                // blend in native (the slider fix), while the Kotlin reference
                // still blends first; they coincide at full strength only.
                if (lut.runtimeBw && strength != 1f) continue
                for ((label, tile) in listOf("random" to randomTile, "edge" to edgeTile)) {
                    val expected = FloatArray(tile.size)
                    val actual = FloatArray(tile.size)
                    lut.renderRgb(tile.copyOf(), expected, strength)
                    native.render(tile.copyOf(), actual, strength)
                    for (i in tile.indices) {
                        assertEquals(
                            "bit mismatch asset=${asset.substringAfterLast('/')} strength=$strength $label index=$i",
                            expected[i].toRawBits(), actual[i].toRawBits(),
                        )
                    }
                }
            }
        }
    }
}
