package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import android.util.Log
import dev.cxo.filmpack.core.RawSensorToWorking
import kotlin.random.Random

/** Bit-exact differential check of the ARM64 sensor kernel (cxo_scene:
 * SensorPass) against RawSensorToWorking.renderQ15 over exposure, highlight,
 * matrix and vector-tail shapes, in place and out of place. */
@Suppress("DEPRECATION")
class SensorPassKernelTest : InstrumentationTestCase() {
    private fun matrix(seed: Int): FloatArray {
        val random = Random(seed)
        return FloatArray(9) { index ->
            val base = if (index % 4 == 0) 2f else 0f
            base + (random.nextFloat() - 0.5f) * 4f
        }
    }

    fun testMatchesKotlinReferenceBitForBit() {
        assertTrue("cxo_scene must load on ARM64", NativeScene.supported)
        val random = Random(0x53454e534f523230L)
        val sizes = intArrayOf(1, 2, 3, 4, 5, 7, 8, 9, 11, 12, 13, 15, 16, 17, 33, 64, 255, 1001)
        val combos = listOf(
            Triple(0.0f, 0.0f, matrix(1)),
            Triple(-2.5f, 0.0f, matrix(2)),
            Triple(1.75f, 0.35f, matrix(3)),
            Triple(3.0f, 1.0f, matrix(4)),
            Triple(-6.0f, -0.2f, matrix(5)),
        )
        val nativeBefore = SensorPass.nativePixels.get()
        for ((exposureEv, highlight, m) in combos) {
            val reference = RawSensorToWorking(m, exposureEv, highlight)
            val pass = SensorPass(reference)
            for (pixels in sizes) {
                val input = ShortArray(pixels * 3) { random.nextInt(32768).toShort() }
                val expected = input.copyOf()
                reference.renderQ15(expected, expected)
                val actual = ShortArray(input.size)
                pass.render(input, actual)
                for (i in input.indices) {
                    assertEquals("out-of-place pixels=$pixels index=$i ev=$exposureEv highlight=$highlight",
                        expected[i], actual[i])
                }
                val inPlace = input.copyOf()
                pass.render(inPlace, inPlace)
                for (i in input.indices) {
                    assertEquals("in-place pixels=$pixels index=$i ev=$exposureEv highlight=$highlight",
                        expected[i], inPlace[i])
                }
            }
        }
        val expectedNativePixels = combos.size * 2L * sizes.sumOf { it.toLong() }
        assertEquals("every tile must run on the native sensor kernel",
            expectedNativePixels, SensorPass.nativePixels.get() - nativeBefore)
        Log.i("CXOPerf", "SensorPassKernelTest bit-exact")
    }
}
