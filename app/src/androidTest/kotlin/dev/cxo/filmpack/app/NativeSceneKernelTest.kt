package dev.cxo.filmpack.app

import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import android.util.Log
import dev.cxo.filmpack.core.PostProcessSettings
import dev.cxo.filmpack.core.PostProcessTransform
import dev.cxo.filmpack.core.RawColorIntentEstimator
import dev.cxo.filmpack.core.ToneCurvePreset
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.random.Random

/** Bit-exact differential check of the native RAW scene statistics sampler
 * (cxo_scene: NativeScene) against the Kotlin meanDownsampleQ15 reference:
 * camera RGB16 gain path, residual 65^3 grid, ProPhoto Q15 path, identity
 * settings and the strided population used by RawRenderPipeline. */
@Suppress("DEPRECATION")
class NativeSceneKernelTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext

    private fun writeRgb16(file: File, data: ShortArray) {
        val bytes = ByteArray(data.size * 2)
        for (i in data.indices) {
            val value = data[i].toInt() and 0xffff
            bytes[i * 2] = (value and 0xff).toByte()
            bytes[i * 2 + 1] = (value ushr 8).toByte()
        }
        file.writeBytes(bytes)
    }

    private fun reference(width: Int, height: Int, data: ShortArray,
                           transform: PostProcessTransform, scale: Double?, stride: Int): ShortArray {
        val row = ShortArray(width * 3)
        val sampled = RawColorIntentEstimator.meanDownsampleQ15(width, height, { y, destination ->
            data.copyInto(row, 0, y * width * 3, (y + 1) * width * 3)
            if (scale == null) {
                row.copyInto(destination)
                transform.applyLinearQ15InPlace(destination)
            } else {
                transform.applyScaledLinearRgb16ToQ15(row, destination, scale)
            }
        }, { false }, stride)
        return sampled.pixels
    }

    private fun native(width: Int, height: Int, file: File,
                       transform: PostProcessTransform, scale: Double?, stride: Int): ShortArray? {
        val sampled = NativeScene.sample(width, height, transform, scale, stride,
            { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) }, { false })
        return sampled?.pixels
    }

    fun testMatchesKotlinReferenceBitForBit() {
        assertTrue("cxo_scene must load on ARM64", NativeScene.supported)
        val random = Random(0x5343454e45323032L)
        val settingsVariants = listOf(
            PostProcessSettings(),
            PostProcessSettings(exposureEv = .4f, temperature = 15, tint = -10),
            PostProcessSettings(exposureEv = -2f, brightness = 40, contrast = 30, hue = -70,
                saturation = 25, curve = ToneCurvePreset.MATTE),
            PostProcessSettings(brightness = 100, contrast = 100, temperature = -100, tint = 100,
                hue = 180, saturation = 100, vibrance = 100, highlights = 100, shadows = -100,
                whites = -100, blacks = 100, curve = ToneCurvePreset.STRONG_CONTRAST),
            PostProcessSettings(curve = ToneCurvePreset.SOFT_CONTRAST),
        )
        val sizes = listOf(321 to 173, 640 to 360, 97 to 53)
        val directory = File(context.cacheDir, "scene-kernel-test").apply { mkdirs() }
        try {
            for ((width, height) in sizes) {
                // Camera-linear RGB16 cache: unsigned codes across the full range.
                val cameraData = ShortArray(width * height * 3) { random.nextInt(65536).toShort() }
                val cameraFile = File(directory, "camera-$width-$height.rgb16le")
                writeRgb16(cameraFile, cameraData)
                for ((index, settings) in settingsVariants.withIndex()) {
                    val transform = PostProcessTransform(settings)
                    for (stride in intArrayOf(1, 2, 4)) {
                        val expected = reference(width, height, cameraData, transform, 1.0 / 65535.0, stride)
                        val actual = native(width, height, cameraFile, transform, 1.0 / 65535.0, stride)
                        assertNotNull("native declined camera ${width}x$height settings=$index stride=$stride", actual)
                        for (i in expected.indices) {
                            assertEquals("camera index=$i ${width}x$height settings=$index stride=$stride",
                                expected[i], actual!![i])
                        }
                    }
                }
                // ProPhoto Q15 carrier (ProRAW/Indigo): nonnegative Q15 codes only.
                val dngData = ShortArray(width * height * 3) { random.nextInt(32768).toShort() }
                val dngFile = File(directory, "dng-$width-$height.rgb16le")
                writeRgb16(dngFile, dngData)
                for ((index, settings) in settingsVariants.withIndex()) {
                    val transform = PostProcessTransform(settings)
                    for (stride in intArrayOf(1, 2, 4)) {
                        val expected = reference(width, height, dngData, transform, null, stride)
                        val actual = native(width, height, dngFile, transform, null, stride)
                        assertNotNull("native declined dng ${width}x$height settings=$index stride=$stride", actual)
                        for (i in expected.indices) {
                            assertEquals("dng index=$i ${width}x$height settings=$index stride=$stride",
                                expected[i], actual!![i])
                        }
                    }
                }
            }
        } finally {
            directory.deleteRecursively()
        }
        Log.i("CXOPerf", "NativeSceneKernelTest bit-exact")
    }

    fun testCancellationThrowsBeforeOpening() {
        val transform = PostProcessTransform(PostProcessSettings())
        val error = runCatching {
            NativeScene.sample(64, 64, transform, 1.0 / 65535.0, 1,
                { error("must not open the cache") }, { true })
        }.exceptionOrNull()
        assertTrue("expected CancellationException, got $error", error is CancellationException)
    }
}
