package dev.cxo.filmpack.app

import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import android.util.Log
import dev.cxo.filmpack.core.RawRgbBakeParameters
import dev.cxo.filmpack.core.RawRgbFilmRenderer
import dev.cxo.filmpack.core.RawRgbFilmStatus
import dev.cxo.filmpack.core.RawRgbGridBaker
import kotlin.random.Random

/** Bit-exact differential check of the native RAW RGB0 kernel (cxo_rawrgb)
 *  against the Kotlin RawRgbFilmRenderer reference. */
@Suppress("DEPRECATION")
class NativeRawRgbFilmKernelTest : InstrumentationTestCase() {

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes() }
    }

    private fun <T> withMode(mode: String, block: () -> T): T {
        shell("setprop debug.cxo.rgbfilm $mode")
        try { return block() } finally { shell("setprop debug.cxo.rgbfilm ''") }
    }

    private fun kotlinRenderer(grid: FloatArray, runtimeBw: Boolean): RawRgbFilmRenderer =
        withMode("kotlin") {
            RawRgbFilmRenderer(grid, runtimeBw).also {
                assertEquals("kotlin-ab", RawRgbFilmStatus.reason)
            }
        }

    private fun nativeRenderer(grid: FloatArray, runtimeBw: Boolean): RawRgbFilmRenderer {
        val renderer = RawRgbFilmRenderer(grid, runtimeBw)
        assertEquals("native kernel must be active", "ready", RawRgbFilmStatus.reason)
        return renderer
    }

    /** Random grid with overshoot values outside 0..1, finite, zero alpha. */
    private fun randomGrid(seed: Int, scale: Float = 1.4f, offset: Float = -0.2f): FloatArray {
        val random = Random(seed)
        val grid = FloatArray(RawRgbGridBaker.GRID_FLOATS)
        for (i in 0 until grid.size step 4) {
            grid[i] = random.nextFloat() * scale + offset
            grid[i + 1] = random.nextFloat() * scale + offset
            grid[i + 2] = random.nextFloat() * scale + offset
            grid[i + 3] = 0f
        }
        // Guard faces repeat the endpoint at 63, as the baker writes them.
        fun node(b: Int, g: Int, r: Int, c: Int) = ((b * 65 + g) * 65 + r) * 4 + c
        for (a in 0 until 65) for (b in 0 until 65) for (c in 0..2) {
            grid[node(a, b, 64, c)] = grid[node(a, b, 63, c)]
            grid[node(a, 64, b, c)] = grid[node(a, 63, b, c)]
            grid[node(64, a, b, c)] = grid[node(63, a, b, c)]
        }
        return grid
    }

    private fun bakedGrid(): FloatArray {
        val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val curve = FloatArray(RawRgbBakeParameters.CURVE_SAMPLES) { i -> i.toFloat() }
        return RawRgbGridBaker.bake(RawRgbBakeParameters(
            ev = 0.3f, renderingEv = 0.1f, preMatrix = identity.copyOf(), postMatrix = identity.copyOf(),
            extraMatrix = identity.copyOf(), filmCurves = arrayOf(curve)))
    }

    private fun compare(
        kotlin: RawRgbFilmRenderer, native: RawRgbFilmRenderer,
        source: ShortArray, intensity: Int, label: String,
    ) {
        val expected = ShortArray(source.size)
        kotlin.renderQ15(source, expected, intensity)
        val outOfPlace = ShortArray(source.size)
        native.renderQ15(source, outOfPlace, intensity)
        for (i in source.indices) {
            assertEquals("$label out-of-place index=$i", expected[i], outOfPlace[i])
        }
        val inPlace = source.copyOf()
        native.renderQ15(inPlace, inPlace, intensity)
        for (i in source.indices) {
            assertEquals("$label in-place index=$i", expected[i], inPlace[i])
        }
    }

    fun testNativeMatchesKotlinBitForBit() {
        val random = Random(20261219)
        val pixels = 2048
        val randomTile = ShortArray(pixels * 3) { random.nextInt(0, 32768).toShort() }
        val edgeTile = ShortArray(pixels * 3) { i ->
            when (i % 11) {
                0 -> 0; 1 -> 32767; 2 -> 1; 3 -> 2; 4 -> 16384; 5 -> 32766
                6 -> 32767; 7 -> 0; 8 -> 63; 9 -> 32256; else -> (i * 37 % 32768)
            }.toShort()
        }
        // Every 64th sample at the grid knots and their neighbours.
        val knotTile = ShortArray(pixels * 3) { i ->
            val step = (i / 3) % 66
            val v = when (step) {
                0 -> 0; 1 -> 1; 2 -> 32767; 65 -> 32767
                else -> ((step - 1) * 32767 / 63).coerceIn(0, 32767)
            }
            v.toShort()
        }
        val grids = listOf("random" to randomGrid(1), "baked" to bakedGrid())
        for ((gridLabel, grid) in grids) {
            for (runtimeBw in booleanArrayOf(false, true)) {
                val kotlin = kotlinRenderer(grid, runtimeBw)
                val native = nativeRenderer(grid, runtimeBw)
                for (intensity in intArrayOf(0, 1, 50, 100, 200)) {
                    for ((tileLabel, tile) in listOf("random" to randomTile, "edge" to edgeTile, "knot" to knotTile)) {
                        compare(kotlin, native, tile, intensity, "grid=$gridLabel bw=$runtimeBw i=$intensity $tileLabel")
                    }
                }
            }
        }
        Log.i("CXOPerf", "rawRgbKernel bit-exact grids=${grids.size} tiles=3 intensities=5 runtimeBw=2")
    }

    fun testRejectsShapeAndIntensityLikeReference() {
        val grid = randomGrid(2)
        val renderer = nativeRenderer(grid, false)
        assertTrue(runCatching { renderer.renderQ15(ShortArray(2), ShortArray(2)) }.isFailure)
        assertTrue(runCatching { renderer.renderQ15(ShortArray(3), ShortArray(6)) }.isFailure)
        assertTrue(runCatching { renderer.renderQ15(ShortArray(3), ShortArray(3), 201) }.isFailure)
        assertTrue(runCatching { renderer.renderQ15(ShortArray(3), ShortArray(3), -1) }.isFailure)
        renderer.renderQ15(ShortArray(0), ShortArray(0))
        assertTrue(runCatching { RawRgbFilmRenderer(FloatArray(1)) }.isFailure)
        val badAlpha = grid.copyOf().also { it[3] = 1f }
        assertTrue(runCatching { RawRgbFilmRenderer(badAlpha) }.isFailure)
        // A rejected grid must not have published a native snapshot.
        val before = RawRgbFilmStatus.reason
        assertTrue(runCatching { RawRgbFilmRenderer(randomGrid(3).also { it[0] = Float.NaN }) }.isFailure)
        assertEquals(before, RawRgbFilmStatus.reason)
    }
}
