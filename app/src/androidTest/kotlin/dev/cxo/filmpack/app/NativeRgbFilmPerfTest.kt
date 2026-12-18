package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import android.util.Log
import dev.cxo.filmpack.core.HsvFilmLutIO
import kotlin.random.Random

/** Device-only throughput baseline for the HSV film kernel (cxo_film):
 *  native scalar port against the Kotlin gold reference on a real asset. */
@Suppress("DEPRECATION")
class NativeRgbFilmPerfTest : InstrumentationTestCase() {
    fun testFilmKernelThroughputAB() {
        assertTrue("native RGB film kernel must load on ARM64", NativeRgbFilm.isSupported)
        val context = instrumentation.targetContext
        val lut = context.assets.open("films/shared-catalog/ColorModeArgentiqueKodakPortra400.cxohsv")
            .use { HsvFilmLutIO.read(it) }
        val native = requireNotNull(NativeRgbFilm.create(lut))
        val pixels = 512 * 512
        val random = Random(20261217)
        val tile = FloatArray(pixels * 3) { random.nextFloat() }
        val outNative = FloatArray(tile.size)
        val outKotlin = FloatArray(tile.size)
        val repeats = 4
        fun timed(block: () -> Unit): Long {
            val start = System.nanoTime()
            repeat(repeats) { block() }
            return System.nanoTime() - start
        }
        lut.renderRgb(tile, outKotlin, 1f)
        native.render(tile, outNative, 1f)
        val native1 = timed { native.render(tile, outNative, 1f) }
        val kotlin1 = timed { lut.renderRgb(tile, outKotlin, 1f) }
        val native2 = timed { native.render(tile, outNative, 1f) }
        val kotlin2 = timed { lut.renderRgb(tile, outKotlin, 1f) }
        val mp = repeats * pixels / 1_000_000.0
        Log.i("CXOPerf", "filmPerf KodakPortra400 toneMode=${lut.jpegToneMode} " +
            "postChannels=${lut.postCurveChannels} megapixels=$mp " +
            "nativeMs1=${native1 / 1_000_000} kotlinMs1=${kotlin1 / 1_000_000} " +
            "nativeMs2=${native2 / 1_000_000} kotlinMs2=${kotlin2 / 1_000_000} " +
            "nativeMsPerMP=${native2 / 1_000_000.0 / mp} kotlinMsPerMP=${kotlin2 / 1_000_000.0 / mp} " +
            "speedup=${kotlin2.toDouble() / native2}")
    }
}
