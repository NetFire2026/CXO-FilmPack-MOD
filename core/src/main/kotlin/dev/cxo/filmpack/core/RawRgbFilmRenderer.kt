package dev.cxo.filmpack.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** RAW RGB0 65^3 grid application with native working-space strength blending.
 *
 * Input is linear working Q15 from [RawSensorToWorking]. Output is Naka-encoded
 * working Q15 and still requires output ICC conversion. The grid is native
 * B65,G65,R65,C4 packing, with R fastest and endpoint guards at index 64.
 */
class RawRgbFilmRenderer(
    gridBgr: FloatArray,
    private val runtimeBw: Boolean = false,
) {
    private val grid = gridBgr.copyOf()

    init {
        require(grid.size == RawRgbGridBaker.GRID_FLOATS) { "Expected B65,G65,R65,C4 grid" }
        for (index in grid.indices step 4) {
            require(grid[index].isFinite() && grid[index + 1].isFinite() && grid[index + 2].isFinite())
            require(grid[index + 3] == 0f) { "Expected zero alpha/padding component" }
        }
    }

    /** Exact native port of the loop below. Null means "use the Kotlin reference".
     *  Created after the init validation so a rejected grid never publishes a
     *  native snapshot or a "ready" status. */
    private val native = RawRgbFilmNative.create(grid, runtimeBw)

    /** Interleaved nonnegative signed Q15. Exact in-place use is supported. */
    fun renderQ15(source: ShortArray, destination: ShortArray, intensity: Int = 100) {
        require(intensity in 0..200) { "Expected rendering intensity in 0..200" }
        val strength = min(intensity, 100) / 100f
        // The nonnegative Q15 invariant is the producer's (RawSensorToWorking),
        // and asserting it here meant a second full pass over a 145M-element
        // export; see RawHsvFilmRenderer. Covered by tests.
        require(source.size % 3 == 0 && destination.size == source.size)
        val kernel = native
        if (kernel != null) {
            kernel.renderQ15(source, destination, intensity)
            return
        }
        val interpolated = FloatArray(3)
        var offset = 0
        while (offset < source.size) {
            val red = source[offset].toFloat() * RECIP * 63f
            val green = source[offset + 1].toFloat() * RECIP * 63f
            val blue = source[offset + 2].toFloat() * RECIP * 63f
            val redIndex = min(red.toInt(), 63)
            val greenIndex = min(green.toInt(), 63)
            val blueIndex = min(blue.toInt(), 63)
            val redFraction = red - redIndex
            val greenFraction = green - greenIndex
            val blueFraction = blue - blueIndex
            interpolate3(redIndex, greenIndex, blueIndex, redFraction, greenFraction, blueFraction, interpolated)
            var rr = interpolated[0]
            var gg = interpolated[1]
            var bb = interpolated[2]
            // Blend before clamping: RGB grids may legitimately overshoot.
            if (strength < 1f) {
                val baseR = source[offset].toFloat() * RECIP
                val baseG = source[offset + 1].toFloat() * RECIP
                val baseB = source[offset + 2].toFloat() * RECIP
                rr = baseR + (rr - baseR) * strength
                gg = baseG + (gg - baseG) * strength
                bb = baseB + (bb - baseB) * strength
            }
            rr = rr.coerceIn(0f, 1f)
            gg = gg.coerceIn(0f, 1f)
            bb = bb.coerceIn(0f, 1f)
            if (runtimeBw) {
                val gray = (rr * .390625f + 0f + gg * .546875f) + bb * .0625f
                rr = gray
                gg = gray
                bb = gray
            }
            val low = min(rr, min(gg, bb))
            val high = max(rr, max(gg, bb))
            val mappedLow = low * 11f / (1f + low * 10f)
            val mappedHigh = high * 11f / (1f + high * 10f)
            val rootLow = sqrt(low)
            val rootSpan = max(sqrt(high) - rootLow, EPS)
            destination[offset] = encode(mappedLow + (mappedHigh - mappedLow) * ((sqrt(rr) - rootLow) / rootSpan))
            destination[offset + 1] = encode(mappedLow + (mappedHigh - mappedLow) * ((sqrt(gg) - rootLow) / rootSpan))
            destination[offset + 2] = encode(mappedLow + (mappedHigh - mappedLow) * ((sqrt(bb) - rootLow) / rootSpan))
            offset += 3
        }
    }

    /** One pass over the eight corners for all three components. Every channel
     * keeps the original per-channel multiply/add order bit for bit; only the
     * repeated corner indexing and weight computation are shared. */
    private fun interpolate3(
        red: Int,
        green: Int,
        blue: Int,
        redFraction: Float,
        greenFraction: Float,
        blueFraction: Float,
        out: FloatArray,
    ) {
        val base = ((blue * 65 + green) * 65 + red) * 4
        val blueInv = 1f - blueFraction
        val greenInv = 1f - greenFraction
        val redInv = 1f - redFraction
        for (channel in 0 until 3) {
            val b00 = grid[base + channel] * blueInv +
                grid[base + BLUE_STEP + channel] * blueFraction
            val b01 = grid[base + GREEN_STEP + BLUE_STEP + channel] * blueFraction +
                blueInv * grid[base + GREEN_STEP + channel]
            val b10 = grid[base + RED_STEP + BLUE_STEP + channel] * blueFraction +
                blueInv * grid[base + RED_STEP + channel]
            val b11 = grid[base + RED_STEP + GREEN_STEP + BLUE_STEP + channel] * blueFraction +
                blueInv * grid[base + RED_STEP + GREEN_STEP + channel]
            val greenAtRedOne = b11 * greenFraction + greenInv * b10
            val greenAtRedZero = b01 * greenFraction + greenInv * b00
            out[channel] = greenAtRedOne * redFraction + redInv * greenAtRedZero
        }
    }

    private fun encode(value: Float): Short =
        Math.rint((value.coerceIn(0f, 1f) * 32767f).toDouble()).toInt().toShort()

    private companion object {
        const val RECIP = 1f / 32767f
        const val EPS = 1.1920928955078125e-7f
        const val RED_STEP = 4
        const val GREEN_STEP = 65 * 4
        const val BLUE_STEP = 65 * 65 * 4
    }
}
