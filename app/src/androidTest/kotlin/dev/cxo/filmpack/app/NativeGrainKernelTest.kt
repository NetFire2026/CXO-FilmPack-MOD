package dev.cxo.filmpack.app

import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import android.util.Log
import dev.cxo.filmpack.core.NativeGrain8Patch
import dev.cxo.filmpack.core.NativeGrainNativeStatus
import kotlin.random.Random

/** Bit-exact differential check of the native grain kernel (cxo_grain) against
 *  the Kotlin NativeGrain8Patch reference, including the source-layout paths
 *  and the write-before-validate rejection contract. */
@Suppress("DEPRECATION")
class NativeGrainKernelTest : InstrumentationTestCase() {

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes() }
    }

    private fun <T> withMode(mode: String, block: () -> T): T {
        shell("setprop debug.cxo.grain $mode")
        try { return block() } finally { shell("setprop debug.cxo.grain ''") }
    }

    private fun kotlinPatch(patch: ByteArray, width: Int, height: Int, period: Int, amplitude: IntArray,
                            color: Boolean, neutralize: Boolean): NativeGrain8Patch =
        withMode("kotlin") {
            NativeGrain8Patch(patch, width, height, period, amplitude, color, neutralize).also {
                assertEquals("kotlin-ab", NativeGrainNativeStatus.reason)
            }
        }

    private fun nativePatch(patch: ByteArray, width: Int, height: Int, period: Int, amplitude: IntArray,
                            color: Boolean, neutralize: Boolean): NativeGrain8Patch {
        val kernel = NativeGrain8Patch(patch, width, height, period, amplitude, color, neutralize)
        assertEquals("native kernel must be active", "ready", NativeGrainNativeStatus.reason)
        return kernel
    }

    private fun patchBytes(width: Int, height: Int, seed: Int): ByteArray {
        val random = Random(seed)
        return ByteArray(width * height * 3) { random.nextInt(0, 256).toByte() }
    }

    private fun compareQ15(kotlin: NativeGrain8Patch, native: NativeGrain8Patch,
                           source: ShortArray, width: Int, x: Int, y: Int, label: String) {
        val expected = ShortArray(source.size)
        kotlin.renderRgbQ15(source, expected, width, x, y)
        val actual = ShortArray(source.size)
        native.renderRgbQ15(source, actual, width, x, y)
        for (i in source.indices) assertEquals("$label out-of-place index=$i", expected[i], actual[i])
        val inPlace = source.copyOf()
        native.renderRgbQ15(inPlace, inPlace, width, x, y)
        for (i in source.indices) assertEquals("$label in-place index=$i", expected[i], inPlace[i])
    }

    private fun compareNormalized(kotlin: NativeGrain8Patch, native: NativeGrain8Patch,
                                  source: FloatArray, width: Int, x: Int, y: Int, label: String) {
        val expected = FloatArray(source.size)
        kotlin.renderNormalizedRgb(source, expected, width, x, y)
        val actual = FloatArray(source.size)
        native.renderNormalizedRgb(source, actual, width, x, y)
        for (i in source.indices) {
            assertEquals("$label out-of-place index=$i", expected[i].toRawBits(), actual[i].toRawBits())
        }
        val inPlace = source.copyOf()
        native.renderNormalizedRgb(inPlace, inPlace, width, x, y)
        for (i in source.indices) {
            assertEquals("$label in-place index=$i", expected[i].toRawBits(), inPlace[i].toRawBits())
        }
    }

    fun testNativeMatchesKotlinBitForBit() {
        val random = Random(20261219)
        val amplitude = IntArray(256) { i -> if (i == 0) 0 else (i * 37 + 13) % 2000 }
        // width, height, period, seed
        val patches = listOf(
            intArrayOf(7, 7, 7, 1),
            intArrayOf(1, 1, 1, 2),
            intArrayOf(13, 9, 5, 3),
        )
        val width = 37
        val height = 19
        val pixels = width * height
        val randomTile = ShortArray(pixels * 3) { random.nextInt(0, 32768).toShort() }
        val edgeTile = ShortArray(pixels * 3) { i ->
            when (i % 9) {
                0 -> 0; 1 -> 32767; 2 -> 1; 3 -> 2; 4 -> 63; 5 -> 32766
                6 -> 32767; 7 -> 0; else -> (i * 53 % 32768)
            }.toShort()
        }
        val darkTile = ShortArray(pixels * 3) { i -> (i % 64).toShort() }
        for (shape in patches) {
            val patchWidth = shape[0]; val patchHeight = shape[1]; val period = shape[2]; val seed = shape[3]
            val bytes = patchBytes(patchWidth, patchHeight, seed)
            for ((color, neutralize) in listOf(true to false, false to false, true to true)) {
                val kotlin = kotlinPatch(bytes, patchWidth, patchHeight, period, amplitude, color, neutralize)
                val native = nativePatch(bytes, patchWidth, patchHeight, period, amplitude, color, neutralize)
                for ((x, y) in listOf(0 to 0, 3 to 5, 67 to 53, 1021 to 17)) {
                    for ((tileLabel, tile) in listOf("random" to randomTile, "edge" to edgeTile, "dark" to darkTile)) {
                        val label = "patch=${patchWidth}x$patchHeight p=$period c=$color n=$neutralize ($x,$y) $tileLabel"
                        compareQ15(kotlin, native, tile, width, x, y, label)
                        val normalized = FloatArray(tile.size) { tile[it].toFloat() / 32767f }
                        compareNormalized(kotlin, native, normalized, width, x, y, label)
                    }
                }
            }
        }
        Log.i("CXOPerf", "grainKernel bit-exact patches=${patches.size} variants=3 offsets=4 tiles=3")
    }

    fun testSourceLayoutMatchesKotlinForEveryOrientation() {
        val random = Random(20261220)
        val bytes = patchBytes(7, 7, 11)
        val amplitude = IntArray(256) { i -> if (i == 0) 0 else (i * 29 + 7) % 1500 }
        val sourceWidth = 23
        val sourceHeight = 17
        val width = 9
        val height = 5
        val pixels = width * height
        val tileQ15 = ShortArray(pixels * 3) { random.nextInt(0, 32768).toShort() }
        val tileNormalized = FloatArray(pixels * 3) { random.nextFloat() }
        for ((color, neutralize) in listOf(true to false, false to false, true to true)) {
            val kotlin = kotlinPatch(bytes, 7, 7, 7, amplitude, color, neutralize)
            val native = nativePatch(bytes, 7, 7, 7, amplitude, color, neutralize)
            for (orientation in 0..7) {
                for ((x, y) in listOf(0 to 0, 4 to 3, 14 to 12)) {
                    val label = "layout c=$color n=$neutralize o=$orientation ($x,$y)"
                    val expectedQ15 = ShortArray(tileQ15.size)
                    kotlin.renderRgbQ15InSourceLayout(tileQ15, expectedQ15, width, sourceWidth, sourceHeight,
                        orientation, x, y)
                    val actualQ15 = ShortArray(tileQ15.size)
                    native.renderRgbQ15InSourceLayout(tileQ15, actualQ15, width, sourceWidth, sourceHeight,
                        orientation, x, y)
                    for (i in tileQ15.indices) assertEquals("$label q15 index=$i", expectedQ15[i], actualQ15[i])
                    val inPlaceQ15 = tileQ15.copyOf()
                    native.renderRgbQ15InSourceLayout(inPlaceQ15, inPlaceQ15, width, sourceWidth, sourceHeight,
                        orientation, x, y)
                    for (i in tileQ15.indices) assertEquals("$label q15 in-place index=$i", expectedQ15[i], inPlaceQ15[i])

                    val expectedN = FloatArray(tileNormalized.size)
                    kotlin.renderNormalizedRgbInSourceLayout(tileNormalized, expectedN, width, sourceWidth, sourceHeight,
                        orientation, x, y)
                    val actualN = FloatArray(tileNormalized.size)
                    native.renderNormalizedRgbInSourceLayout(tileNormalized, actualN, width, sourceWidth, sourceHeight,
                        orientation, x, y)
                    for (i in tileNormalized.indices) {
                        assertEquals("$label normalized index=$i", expectedN[i].toRawBits(), actualN[i].toRawBits())
                    }
                    val inPlaceN = tileNormalized.copyOf()
                    native.renderNormalizedRgbInSourceLayout(inPlaceN, inPlaceN, width, sourceWidth, sourceHeight,
                        orientation, x, y)
                    for (i in tileNormalized.indices) {
                        assertEquals("$label normalized in-place index=$i", expectedN[i].toRawBits(), inPlaceN[i].toRawBits())
                    }
                }
            }
        }
    }

    fun testRejectsInvalidInputBeforeWriting() {
        val amplitude = IntArray(256) { 40 }
        val native = nativePatch(patchBytes(7, 7, 5), 7, 7, 7, amplitude, true, false)
        // Negative Q15 input: rejected, destination untouched.
        val badQ15 = ShortArray(9) { 100 }.also { it[4] = -1 }
        val target = ShortArray(9) { 1234 }
        val failure = runCatching { native.renderRgbQ15(badQ15, target, 3) }.exceptionOrNull()
        assertTrue("negative input rejected", failure is IllegalArgumentException)
        assertTrue("destination untouched", target.all { it.toInt() == 1234 })
        // Normalized out-of-range / non-finite input: rejected, destination untouched.
        val sentinel = floatArrayOf(.2f, .3f, .4f)
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, -.01f, 1.01f)) {
            val snapshot = sentinel.copyOf()
            assertTrue(runCatching { native.renderNormalizedRgb(floatArrayOf(.5f, bad, .5f), sentinel, 1) }.isFailure)
            assertTrue(sentinel.contentEquals(snapshot))
        }
        // Invalid shape and coordinates fail like the reference.
        assertTrue(runCatching { native.renderRgbQ15(ShortArray(9), ShortArray(6), 3) }.isFailure)
        assertTrue(runCatching { native.renderRgbQ15(ShortArray(9), ShortArray(9), 2) }.isFailure)
        assertTrue(runCatching { native.renderRgbQ15(ShortArray(9), ShortArray(9), 3, -1, 0) }.isFailure)
        assertTrue(runCatching { native.renderRgbQ15(ShortArray(9), ShortArray(9), 3, 0, -1) }.isFailure)
        assertTrue(runCatching {
            native.renderRgbQ15InSourceLayout(ShortArray(9), ShortArray(9), 3, 10, 10, 8)
        }.isFailure)
        assertTrue(runCatching {
            native.renderRgbQ15InSourceLayout(ShortArray(9), ShortArray(9), 3, 10, 10, 0, 8, 0)
        }.isFailure)
        // A rejected patch must not publish a native snapshot.
        val before = NativeGrainNativeStatus.reason
        assertTrue(runCatching { NativeGrain8Patch(ByteArray(3), 1, 1, 1, IntArray(256).also { it[0] = -1 }) }.isFailure)
        assertEquals(before, NativeGrainNativeStatus.reason)
    }

    /** In-place source-layout rendering must not read pixels already written by
     *  the same call (the mapping is a permutation, not an identity). */
    fun testSourceLayoutInPlaceUsesOriginalPixels() {
        val random = Random(20261221)
        val amplitude = IntArray(256) { i -> if (i == 0) 0 else 700 }
        val native = nativePatch(patchBytes(5, 5, 7), 5, 5, 5, amplitude, true, false)
        val kotlin = kotlinPatch(patchBytes(5, 5, 7), 5, 5, 5, amplitude, true, false)
        val tile = ShortArray(7 * 5 * 3) { random.nextInt(0, 32768).toShort() }
        for (orientation in 0..7) {
            val expected = ShortArray(tile.size)
            kotlin.renderRgbQ15InSourceLayout(tile, expected, 7, 19, 13, orientation, 3, 2)
            val inPlace = tile.copyOf()
            native.renderRgbQ15InSourceLayout(inPlace, inPlace, 7, 19, 13, orientation, 3, 2)
            for (i in tile.indices) assertEquals("orientation=$orientation index=$i", expected[i], inPlace[i])
        }
    }
}
