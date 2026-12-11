package dev.cxo.filmpack.core

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Luminance curve for the encoded RAW tail, carried by a camera profile.
 *
 * [RawOriginalLift] can only open the whole range with one power, which works while
 * a single camera needs a matching midtone but cannot hold a shoulder and a toe at
 * the same time. This curve accepts an explicit monotone point list instead:
 * `(input luminance, output luminance)` in 0..1, first point at 0, last at 1.
 * Interior segments use Fritsch-Carlson monotone cubic Hermite, so the curve passes
 * through every supplied point and never overshoots between knots.
 *
 * Application matches [RawOriginalLift] exactly in shape: one luminance lookup and
 * three multiplies per pixel, RGB ratios untouched, so either stage can sit at the
 * same pipeline point. A knot list is not a power law at exact black (a cubic cannot
 * carry the infinite slope a gamma has at zero), so a profile measured as a single
 * exponent keeps using [RawOriginalLift]; this curve is for responses that were
 * measured as a shape, toe and shoulder included.
 */
class RawLumaCurve private constructor(
    private val xs: FloatArray,
    private val ys: FloatArray,
) : RawToneStage {

    private val tangents: FloatArray = monotoneTangents(xs, ys)
    private val gainTable: FloatArray? = buildGainTable()

    override val isIdentity: Boolean get() = gainTable == null

    /** Mapped luminance for one input luminance; public so tooling can inspect the fit. */
    fun map(value: Float): Float {
        require(value.isFinite()) { "luminance must be finite" }
        val clamped = value.coerceIn(0f, 1f)
        val segment = segmentOf(clamped)
        val x0 = xs[segment]
        val width = xs[segment + 1] - x0
        val t = (clamped - x0) / width
        val t2 = t * t
        val t3 = t2 * t
        val h00 = 2f * t3 - 3f * t2 + 1f
        val h10 = t3 - 2f * t2 + t
        val h01 = -2f * t3 + 3f * t2
        val h11 = t3 - t2
        return (ys[segment] * h00 + width * tangents[segment] * h10 +
            ys[segment + 1] * h01 + width * tangents[segment + 1] * h11).coerceIn(0f, 1f)
    }

    override fun applyQ15(pixels: ShortArray) {
        require(pixels.size % 3 == 0) { "encoded RGB must be interleaved" }
        val table = gainTable ?: return
        var i = 0
        while (i < pixels.size) {
            val r = pixels[i].toFloat() * (1f / 32767f)
            val g = pixels[i + 1].toFloat() * (1f / 32767f)
            val b = pixels[i + 2].toFloat() * (1f / 32767f)
            val luminance = r * .2126f + g * .7152f + b * .0722f
            val index = (luminance * (LUT_SIZE - 1)).toInt().coerceIn(0, LUT_SIZE - 1)
            val gain = table[index]
            pixels[i] = q15(r * gain)
            pixels[i + 1] = q15(g * gain)
            pixels[i + 2] = q15(b * gain)
            i += 3
        }
    }

    private fun segmentOf(value: Float): Int {
        var low = 0
        var high = xs.size - 2
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (value >= xs[middle]) low = middle else high = middle - 1
        }
        return low
    }

    private fun buildGainTable(): FloatArray? {
        val table = FloatArray(LUT_SIZE)
        var identity = true
        for (index in 1 until LUT_SIZE) {
            val value = index.toFloat() / (LUT_SIZE - 1)
            val gain = map(value) / value
            table[index] = gain
            if (identity && abs(gain - 1f) > IDENTITY_EPSILON) identity = false
        }
        return if (identity) null else table
    }

    private fun q15(value: Float): Short =
        Math.rint((value.coerceIn(0f, 1f) * 32767f).toDouble()).toInt().toShort()

    companion object {
        private const val LUT_SIZE = 16384
        private const val IDENTITY_EPSILON = 1e-5f
        private const val MAX_POINTS = 33

        /**
         * Builds a curve from parallel knot arrays, both in 0..1.
         *
         * The list must start at 0 and end at 1 so every input luminance is covered;
         * x must increase strictly and y must never decrease, otherwise the stage
         * would invert local contrast.
         */
        fun fromPoints(xs: FloatArray, ys: FloatArray): RawLumaCurve {
            require(xs.size == ys.size) { "curve x/y length mismatch" }
            require(xs.size in 2..MAX_POINTS) { "curve needs 2..$MAX_POINTS points" }
            require(xs.all(Float::isFinite) && ys.all(Float::isFinite)) { "curve points must be finite" }
            val x = xs.copyOf()
            val y = ys.copyOf()
            x[0] = 0f
            x[x.size - 1] = 1f
            for (i in x.indices) require(x[i] in 0f..1f) { "curve x must be within 0..1" }
            for (i in y.indices) require(y[i] in 0f..1f) { "curve y must be within 0..1" }
            for (i in 1 until x.size) {
                require(x[i] > x[i - 1]) { "curve x must strictly increase" }
                require(y[i] >= y[i - 1]) { "curve y must not decrease" }
            }
            return RawLumaCurve(x, y)
        }

        /** Fritsch-Carlson tangents: monotone data stays monotone after interpolation. */
        private fun monotoneTangents(xs: FloatArray, ys: FloatArray): FloatArray {
            val n = xs.size
            val slopes = FloatArray(n - 1) { (ys[it + 1] - ys[it]) / (xs[it + 1] - xs[it]) }
            val tangents = FloatArray(n)
            tangents[0] = slopes[0]
            tangents[n - 1] = slopes[n - 2]
            for (i in 1 until n - 1) {
                tangents[i] = if (slopes[i - 1] * slopes[i] <= 0f) 0f else (slopes[i - 1] + slopes[i]) / 2f
            }
            for (i in 0 until n - 1) {
                if (slopes[i] == 0f) {
                    tangents[i] = 0f
                    tangents[i + 1] = 0f
                    continue
                }
                val a = tangents[i] / slopes[i]
                val b = tangents[i + 1] / slopes[i]
                val radius = a * a + b * b
                if (radius > 9f) {
                    val scale = 3f / sqrt(radius)
                    tangents[i] = scale * a * slopes[i]
                    tangents[i + 1] = scale * b * slopes[i]
                }
            }
            return tangents
        }
    }
}
