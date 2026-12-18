package dev.cxo.filmpack.app

import kotlin.math.floor
import kotlin.math.pow

/** sRGB alpha compositing over white in linear light. Both the bitmap export
 *  path and the streaming export path use this single table, so an alpha pixel
 *  produces the same 8-bit value regardless of which pipeline encoded it.
 *  IEC 61966-2-1 decode -> linear [0,1] blend with white -> encode, half-up. */
internal object SrgbAlpha {
    private const val SIZE = 256

    // Index = alpha * 256 + encoded channel. Encoding is the expensive part
    // and there are only 65536 distinct (alpha, channel) inputs.
    private val overWhiteTable: IntArray by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val linear = DoubleArray(SIZE) { code ->
            val c = code / 255.0
            if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        IntArray(SIZE * SIZE) { index ->
            val alpha = index ushr 8
            val encoded = index and 255
            if (alpha == 255) {
                encoded
            } else if (alpha == 0) {
                255
            } else {
                val weight = alpha / 255.0
                val mixed = linear[encoded] * weight + (1.0 - weight)
                val srgb = if (mixed <= 0.0031308) {
                    mixed * 12.92
                } else {
                    1.055 * mixed.pow(1.0 / 2.4) - 0.055
                }
                floor(srgb * 255.0 + 0.5).toInt().coerceIn(0, 255)
            }
        }
    }

    fun overWhite(encoded: Int, alpha: Int): Int {
        require(encoded in 0..255) { "sRGB channel must be 0..255" }
        require(alpha in 0..255) { "alpha must be 0..255" }
        if (alpha == 255) return encoded
        if (alpha == 0) return 255
        return overWhiteTable[(alpha shl 8) or encoded]
    }

    fun overWhitePixel(pixel: Int): Int {
        val alpha = (pixel ushr 24) and 255
        if (alpha == 255) return pixel
        return (0xff shl 24) or
            (overWhite((pixel ushr 16) and 255, alpha) shl 16) or
            (overWhite((pixel ushr 8) and 255, alpha) shl 8) or
            overWhite(pixel and 255, alpha)
    }
}
