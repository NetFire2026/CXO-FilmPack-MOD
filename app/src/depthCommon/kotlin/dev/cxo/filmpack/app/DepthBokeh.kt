package dev.cxo.filmpack.app

import kotlin.math.*

/** Preview reference. Aligned normalized disparity (near = 1), interleaved linear RGB. */
internal object DepthBokeh {
    private val disks = Array(33) { radius ->
        buildList {
            for (i in 0 until min(48, 4 * radius * radius)) {
                val a = i * 2.399963229728653
                val r = radius * sqrt((i + 0.5) / min(48, 4 * radius * radius))
                add((cos(a) * r).roundToInt() to (sin(a) * r).roundToInt())
            }
        }.distinct()
    }

    fun render(rgb: FloatArray, width: Int, height: Int, disparity: FloatArray,
               focusX: Int, focusY: Int, radius: Int): FloatArray {
        require(width > 0 && height > 0 && width.toLong() * height == disparity.size.toLong())
        require(disparity.size * 3L == rgb.size.toLong() && radius in disks.indices)
        require(focusX in 0 until width && focusY in 0 until height)
        val result = rgb.copyOf()
        if (radius == 0) return result
        require(disparity.all { it in 0f..1f })
        val focus = disparity[focusY * width + focusX]
        for (p in disparity.indices) {
            val z = disparity[p]
            val radiusPx = (radius * (abs(z - focus) - 0.03f)).roundToInt()
            if (radiusPx <= 0) continue
            val x = p % width
            val y = p / width
            var weight = 1f
            val k = p * 3
            for ((dx, dy) in disks[radiusPx]) {
                if (x + dx !in 0 until width || y + dy !in 0 until height) continue
                val q = p + dy * width + dx
                // Reject samples across discontinuities to avoid foreground colour halos.
                val w = 1f - abs(disparity[q] - z) * 10f
                if (w <= 0f) continue
                weight += w
                for (c in 0..2) result[k + c] += w * rgb[q * 3 + c]
            }
            for (c in 0..2) result[k + c] /= weight
        }
        return result
    }

    fun srgbToLinear(x: Float): Float {
        val c = x.coerceIn(0f, 1f)
        return if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    }

    fun linearToSrgb(x: Float): Float {
        val c = x.coerceIn(0f, 1f)
        return if (c <= 0.0031308f) 12.92f * c else 1.055f * c.pow(1f / 2.4f) - 0.055f
    }
}
