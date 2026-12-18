package dev.cxo.filmpack.app

import kotlin.math.floor
import kotlin.math.pow

/** Linear-light fixed-point tables for the area downscaler. Both the Kotlin
 *  reference and the native kernels consume exactly these tables, so their
 *  integer arithmetic stays bit-identical across languages. Resolution is
 *  24 bits in linear light (1/16.7M), far below one 8-bit sRGB code even at
 *  the steep dark end (~0.001 code). */
internal object SrgbLinear {
    const val SCALE = 1 shl 24

    // sRGB 8-bit -> linear * SCALE, rounded to nearest integer.
    val table: IntArray by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        IntArray(256) { code ->
            val c = code / 255.0
            val linear = if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
            floor(linear * SCALE + 0.5).toInt().coerceIn(0, SCALE)
        }
    }

    // thresholds[k - 1] is the smallest linear value (in SCALE units) whose
    // rounded 8-bit sRGB encoding is at least k, for k = 1..255.
    val thresholds: IntArray by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        IntArray(255) { index ->
            val target = index + 1
            var low = 0
            var high = SCALE
            while (low < high) {
                val mid = (low + high) ushr 1
                if (encodeDirect(mid) >= target) high = mid else low = mid + 1
            }
            low
        }
    }

    /** Encode a linear value in [0, SCALE] to sRGB 8-bit via threshold search. */
    fun encode(linear: Int): Int {
        val bounds = thresholds
        var low = 0
        var high = bounds.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (bounds[mid] <= linear) low = mid + 1 else high = mid
        }
        return low.coerceIn(0, 255)
    }

    private fun encodeDirect(linear: Int): Int {
        val l = linear / SCALE.toDouble()
        val s = if (l <= 0.0031308) l * 12.92 else 1.055 * l.pow(1.0 / 2.4) - 0.055
        return floor(s * 255.0 + 0.5).toInt().coerceIn(0, 255)
    }
}
