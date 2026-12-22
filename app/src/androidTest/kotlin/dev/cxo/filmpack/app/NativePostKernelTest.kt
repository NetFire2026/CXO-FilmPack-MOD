package dev.cxo.filmpack.app

import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import android.util.Log
import dev.cxo.filmpack.core.PostProcessSettings
import dev.cxo.filmpack.core.PostProcessTransform
import dev.cxo.filmpack.core.PostTransformNativeStatus
import dev.cxo.filmpack.core.ToneCurvePreset
import kotlin.random.Random

/** Bit-exact differential check of the native post transform kernel (cxo_post)
 *  against the pure Kotlin PostProcessTransform reference: 65^3 tetrahedral
 *  evaluation for RGB16/Q15 carriers, RAW gain-table lookup, in-place and
 *  chunk-boundary behavior, and the debug.cxo.post=kotlin A/B switch. */
@Suppress("DEPRECATION")
class NativePostKernelTest : InstrumentationTestCase() {

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes().toString(Charsets.UTF_8) }

    /** Values are passed unquoted: executeShellCommand forwards the string to
     *  sh -c, but a quoted literal survives as part of the property value here.
     *  The reset value is a non-empty token that is not "kotlin" so the native
     *  path is selected again; device cleanup uses adb setprop to clear it. */
    private fun <T> withMode(mode: String, block: () -> T): T {
        shell("setprop debug.cxo.post $mode")
        val readBack = shell("getprop debug.cxo.post").trim()
        Log.i("CXOPerf", "postMode requested='$mode' readBack='$readBack'")
        try { return block() } finally { shell("setprop debug.cxo.post default") }
    }

    /** The evaluator choice is a per-transform lazy value; a one-pixel apply
     *  forces it to evaluate while the property override is still active. */
    private fun PostProcessTransform.arm(): PostProcessTransform = also {
        applyRgb16InPlace(ShortArray(3) { 1 })
    }

    /** True when the ARM64 native kernel loaded and is not overridden. */
    private fun nativeAvailable(): Boolean = withMode("native") {
        PostProcessTransform(PostProcessSettings(exposureEv = 1f)).arm()
        PostTransformNativeStatus.reason == "ready"
    }

    private fun kotlinTransform(settings: PostProcessSettings): PostProcessTransform =
        withMode("kotlin") {
            PostProcessTransform(settings).arm().also {
                assertEquals("kotlin-ab", PostTransformNativeStatus.reason)
            }
        }

    private fun nativeTransform(settings: PostProcessSettings): PostProcessTransform =
        withMode("native") {
            PostProcessTransform(settings).arm().also {
                assertEquals("ready", PostTransformNativeStatus.reason)
            }
        }

    private val settingsVariants = listOf(
        PostProcessSettings(exposureEv = .4f, temperature = 15, contrast = 25),
        PostProcessSettings(exposureEv = -3f, brightness = 100, contrast = 100, temperature = -100,
            tint = 100, hue = 180, saturation = 100, vibrance = 100, highlights = 100,
            shadows = -100, whites = -100, blacks = 100, curve = ToneCurvePreset.MATTE),
        PostProcessSettings(exposureEv = 3f, brightness = -100, contrast = -100, temperature = 100,
            tint = -100, hue = -180, saturation = -100, vibrance = -100, highlights = -100,
            shadows = 100, whites = 100, blacks = -100, curve = ToneCurvePreset.STRONG_CONTRAST),
        PostProcessSettings(curve = ToneCurvePreset.SOFT_CONTRAST),
    )

    private fun randomRgb16(seed: Int, size: Int): ShortArray {
        val random = Random(seed)
        return ShortArray(size) { random.nextInt(65536).toShort() }
    }

    private fun compareRgb16(settings: PostProcessSettings, source: ShortArray, label: String) {
        val expected = source.copyOf()
        kotlinTransform(settings).applyRgb16InPlace(expected)

        val outOfPlace = source.copyOf()
        nativeTransform(settings).applyRgb16InPlace(outOfPlace)
        for (i in source.indices) {
            assertEquals("$label rgb16 index=$i settings=$settings", expected[i], outOfPlace[i])
        }
        // chunk boundaries must not affect the result (worker slices)
        val split = source.copyOfRange(0, 147)
        val tail = source.copyOfRange(147, source.size)
        val transform = nativeTransform(settings)
        transform.applyRgb16InPlace(split)
        transform.applyRgb16InPlace(tail)
        for (i in source.indices) {
            val actual = if (i < 147) split[i] else tail[i - 147]
            assertEquals("$label rgb16 chunk index=$i", expected[i], actual)
        }
    }

    private fun compareLinearQ15(settings: PostProcessSettings, source: ShortArray, label: String) {
        val expected = source.copyOf()
        kotlinTransform(settings).applyLinearQ15InPlace(expected)

        val actual = source.copyOf()
        nativeTransform(settings).applyLinearQ15InPlace(actual)
        for (i in source.indices) {
            assertEquals("$label linearQ15 index=$i settings=$settings", expected[i], actual[i])
        }
        val split = source.copyOfRange(0, 147)
        val tail = source.copyOfRange(147, source.size)
        val transform = nativeTransform(settings)
        transform.applyLinearQ15InPlace(split)
        transform.applyLinearQ15InPlace(tail)
        for (i in source.indices) {
            val value = if (i < 147) split[i] else tail[i - 147]
            assertEquals("$label linearQ15 chunk index=$i", expected[i], value)
        }
    }

    fun testRgb16KernelBitExactOverRandomAndRampTiles() {
        if (!nativeAvailable()) {
            Log.i("CXOPerf", "postKernel skipped: ${PostTransformNativeStatus.reason}")
            return
        }
        // Fully saturated single-channel sweeps cover every code 0..65535.
        val ramp = ShortArray(65536 * 3) { i -> ((i / 3) and 65535).toShort() }
        for (settings in settingsVariants) {
            compareRgb16(settings, ramp, "ramp")
            compareRgb16(settings, randomRgb16(20261221, 16384 * 3), "random")
        }
        // Every boundary/corner code around the 64-step grid.
        val corners = ShortArray(9 * 3 * 9 * 3) { i ->
            val c = (i / 3) % 3
            val step = (i / 9) / 3
            val edge = listOf(0, 1, 512, 1023, 1024, 1025, 32767, 32768, 65535)[step % 9]
            (edge + c * 0).toShort()
        }
        for (settings in settingsVariants) compareRgb16(settings, corners, "corners")
    }

    fun testLinearQ15KernelBitExactWithNegativeCarriers() {
        if (!nativeAvailable()) return
        val random = Random(20261222)
        val samples = ShortArray(16384 * 3) { random.nextInt(32768).toShort() }
        // Negative Q15 carriers are clamped to zero by coerceIn(0, 32767).
        val withNegative = ShortArray(512 * 3) { i ->
            when (i % 7) {
                0 -> (-1 - i % 300).toShort()
                1 -> 0
                2 -> 32767
                else -> random.nextInt(32768).toShort()
            }
        }
        for (settings in settingsVariants) {
            compareLinearQ15(settings, samples, "random")
            compareLinearQ15(settings, withNegative, "negative")
        }
    }

    fun testGainsLookupBitExactAndInPlace() {
        if (!nativeAvailable()) return
        val allCarriers = ShortArray(65536 * 3) { ((it / 3) and 65535).toShort() }
        val scales = listOf(1.0 / 65535.0, 3.25 / 65535.0, 2.0 / 65535.0, 0.5, 1e-4)
        val settings = listOf(
            PostProcessSettings(exposureEv = .4f, temperature = 15, tint = -20),
            PostProcessSettings(exposureEv = -2f, temperature = 100, tint = 100, contrast = 25),
        )
        for (s in settings) {
            for (scale in scales) {
                val expected = ShortArray(allCarriers.size)
                kotlinTransform(s).applyScaledLinearRgb16ToQ15(allCarriers, expected, scale)

                val actual = ShortArray(allCarriers.size)
                nativeTransform(s).applyScaledLinearRgb16ToQ15(allCarriers, actual, scale)
                for (i in allCarriers.indices) {
                    assertEquals("gains index=$i scale=$scale settings=$s", expected[i], actual[i])
                }
                val inPlace = allCarriers.copyOf()
                nativeTransform(s).applyScaledLinearRgb16ToQ15(inPlace, inPlace, scale)
                for (i in allCarriers.indices) {
                    assertEquals("gains in-place index=$i scale=$scale", expected[i], inPlace[i])
                }
            }
        }
    }
}
