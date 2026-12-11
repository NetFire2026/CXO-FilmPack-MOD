package dev.cxo.filmpack.core

import kotlin.math.pow

/**
 * Optional display lift for the no-film RAW tail.
 *
 * Some vendors deliver a flat linear DNG container and rely on an embedded
 * tone map for the native rendering (Google HDR+ is the reference case).
 * CXO's shared RAW tail does not include that vendor tone map, so the
 * original output keeps the container's low contrast: shadows are crushed
 * and the midtones sit far below the native JPEG.
 *
 * The lift is applied in the encoded working domain and is luminance
 * preserving: the RGB ratios are left untouched, so the source hue and
 * saturation are retained while the tonal range is opened up. It is a
 * per-camera calibration value, not a global default; cameras without the
 * optional profile fields keep an identity transform.
 */
class RawOriginalLift(gamma: Float = 1f, blackLift: Float = 0f) : RawToneStage {
    private val scale: FloatArray?

    init {
        require(gamma.isFinite() && gamma > 0f) { "original lift gamma must be finite and positive" }
        require(blackLift.isFinite() && blackLift in 0f..0.2f) {
            "original lift black must be finite and within 0..0.2"
        }
        scale = if (gamma == 1f && blackLift == 0f) null else FloatArray(LUT_SIZE) { index ->
            if (index == 0) 0f else {
                val value = index.toFloat() / (LUT_SIZE - 1)
                val lifted = blackLift + (1f - blackLift) * value.pow(gamma)
                lifted / value
            }
        }
    }

    override val isIdentity: Boolean get() = scale == null

    /** Interleaved encoded RGB Q15, modified in place. */
    override fun applyQ15(pixels: ShortArray) {
        require(pixels.size % 3 == 0)
        val table = scale ?: return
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

    private fun q15(value: Float): Short =
        Math.rint((value.coerceIn(0f, 1f) * 32767f).toDouble()).toInt().toShort()

    private companion object {
        // 12-bit tonal resolution is enough for a luminance-only gain table and
        // keeps the per-pixel cost to one lookup plus three multiplies.
        const val LUT_SIZE = 16384
    }
}
