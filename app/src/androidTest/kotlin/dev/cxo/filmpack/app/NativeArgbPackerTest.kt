package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import kotlin.random.Random

/** Native float-RGB -> ARGB packer must be bit-for-bit identical to the Kotlin
 *  reference (clamp 0..1, scale by 255, round half up) including NaN/inf/ties. */
@Suppress("DEPRECATION")
class NativeArgbPackerTest : InstrumentationTestCase() {
    fun testMatchesKotlinReferenceBitForBitAcrossEdgesAndSizes() {
        assertTrue("native ARGB packer must load on ARM64", NativeArgbPacker.supported)
        val random = Random(0x5041434b32303236L)
        val edges = floatArrayOf(
            0f, -0f, 1f, 1.0000001f, 0.99999994f, 0.5f, 0.5f / 255f, 1.5f / 255f,
            -1e-30f, -1f, 2f, -2f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
            Float.MIN_VALUE, -Float.MIN_VALUE, 1f / 255f, 254.5f / 255f, 255f / 255f,
        )
        val sizes = intArrayOf(1, 2, 3, 4, 5, 7, 8, 9, 15, 16, 17, 33, 101, 1001, 4099)
        for (pixels in sizes) {
            val source = FloatArray(pixels * 3)
            for (i in source.indices) {
                source[i] = when {
                    i < edges.size * 2 -> edges[i % edges.size]
                    i % 11 == 0 -> random.nextInt(-65536, 131072) / 65535f - 0.5f
                    else -> random.nextFloat() * 1.4f - 0.2f
                }
            }
            val expected = IntArray(pixels) { i ->
                val o = i * 3
                referencePack(source[o], source[o + 1], source[o + 2])
            }
            val actual = IntArray(pixels) { 0x12345678 }
            NativeArgbPacker.quantize(source, actual, pixels)
            for (i in 0 until pixels) {
                assertEquals("pixel $i of $pixels", expected[i], actual[i])
            }
            // Only the first `pixels` destination entries are written.
            val guard = IntArray(pixels + 3) { 0x5A5A5A5A }
            NativeArgbPacker.quantize(source, guard, pixels)
            for (i in 0 until pixels) assertEquals("guard pixel $i of $pixels", expected[i], guard[i])
            for (i in pixels until guard.size) assertEquals("tail must stay intact", 0x5A5A5A5A, guard[i])
        }
    }

    fun testRejectsShortBuffersAndIgnoresNonPositiveCount() {
        assertTrue(NativeArgbPacker.supported)
        val destination = IntArray(2) { 0x11111111 }
        assertFails { NativeArgbPacker.quantize(FloatArray(5), destination, 2) }
        assertFails { NativeArgbPacker.quantize(FloatArray(6), IntArray(1), 2) }
        assertTrue(destination.contentEquals(intArrayOf(0x11111111, 0x11111111)))
        // Non-positive counts are no-ops, even with null-sized arrays.
        NativeArgbPacker.quantize(FloatArray(0), IntArray(0), 0)
        NativeArgbPacker.quantize(FloatArray(0), IntArray(0), -5)
    }

    private fun assertFails(block: () -> Unit) {
        val error = runCatching(block).exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $error", error is IllegalArgumentException)
    }

    private fun referencePack(r: Float, g: Float, b: Float): Int {
        fun channel(f: Float): Int {
            // Kotlin reference: coerceIn(0f,1f) * 255f then roundToInt (floor(x+0.5)).
            val clamped = if (f < 0f) 0f else if (f > 1f) 1f else f
            val scaled = clamped * 255f
            if (!(scaled > 0f)) return 0
            val v = (scaled + 0.5f).toInt()
            return if (v > 255) 255 else v
        }
        return (0xFF shl 24) or (channel(r) shl 16) or (channel(g) shl 8) or channel(b)
    }
}
