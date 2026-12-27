package dev.cxo.filmpack.app
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class PortraitMaskPlane(
    val width: Int,
    val height: Int,
    val bytes: ByteArray,
    val isAccurate: Boolean = true,
)

internal object PortraitMasks {

    fun maskSize(frameWidth: Int, frameHeight: Int, maxEdge: Int = 512): Pair<Int, Int> {
        val longest = max(1, max(frameWidth, frameHeight))
        val scale = min(1.0, maxEdge.toDouble() / longest.toDouble())
        val mw = max(64, (frameWidth * scale).roundToInt())
        val mh = max(64, (frameHeight * scale).roundToInt())
        return mw to mh
    }

    fun resample(src: PortraitMaskPlane, w: Int, h: Int): ByteArray =
        resample(src.bytes, src.width, src.height, w, h)

    fun blur(src: PortraitMaskPlane, r: Int): PortraitMaskPlane =
        PortraitMaskPlane(
            width = src.width,
            height = src.height,
            bytes = blur(src.bytes, src.width, src.height, r),
            isAccurate = src.isAccurate,
        )

    fun packRgba(
        width: Int,
        height: Int,
        r: ByteArray,
        g: ByteArray,
        b: ByteArray,
        a: ByteArray,
    ): ByteArray {
        val count = width * height
        require(r.size == count && g.size == count && b.size == count && a.size == count) {
            "Mask channel plane sizes must all equal $count"
        }
        val rgba = ByteArray(count * 4)
        for (i in 0 until count) {
            val o = i * 4
            rgba[o] = r[i]
            rgba[o + 1] = g[i]
            rgba[o + 2] = b[i]
            rgba[o + 3] = a[i]
        }
        return rgba
    }

    private fun Byte.u8(): Int = toInt() and 0xFF

    private fun roundHalfAwayFromZero(v: Float): Int =
        if (v >= 0f) v.roundToInt() else -(-v).roundToInt()

    private fun validatePlane(src: ByteArray, w: Int, h: Int) {
        require(w > 0) { "Width must be > 0, got $w" }
        require(h > 0) { "Height must be > 0, got $h" }
        val expectedSize = w.toLong() * h.toLong()
        require(expectedSize == src.size.toLong()) {
            "Buffer size (${src.size}) must equal width * height ($expectedSize)"
        }
    }

    fun resample(src: ByteArray, sw: Int, sh: Int, w: Int, h: Int): ByteArray {
        validatePlane(src, sw, sh)
        require(w > 0) { "Target width must be > 0, got $w" }
        require(h > 0) { "Target height must be > 0, got $h" }
        val dstSize = w.toLong() * h.toLong()
        require(dstSize <= Int.MAX_VALUE.toLong()) {
            "Target size $w * $h overflows Int"
        }

        if (sw == w && sh == h) return src.copyOf()

        val dst = ByteArray(dstSize.toInt())
        val sxScale = (sw - 1).toFloat() / max(1, w - 1).toFloat()
        val syScale = (sh - 1).toFloat() / max(1, h - 1).toFloat()

        for (y in 0 until h) {
            val fy = y.toFloat() * syScale
            val y0 = min(sh - 1, fy.toInt())
            val y1 = min(sh - 1, y0 + 1)
            val wy = fy - y0.toFloat()
            val row0 = y0 * sw
            val row1 = y1 * sw
            val dstRow = y * w
            for (x in 0 until w) {
                val fx = x.toFloat() * sxScale
                val x0 = min(sw - 1, fx.toInt())
                val x1 = min(sw - 1, x0 + 1)
                val wx = fx - x0.toFloat()
                val c00 = src[row0 + x0].u8().toFloat()
                val c10 = src[row0 + x1].u8().toFloat()
                val c01 = src[row1 + x0].u8().toFloat()
                val c11 = src[row1 + x1].u8().toFloat()
                val top = c00 + (c10 - c00) * wx
                val bot = c01 + (c11 - c01) * wx
                val value = min(255, max(0, roundHalfAwayFromZero(top + (bot - top) * wy)))
                dst[dstRow + x] = value.toByte()
            }
        }
        return dst
    }

    fun blur(src: ByteArray, w: Int, h: Int, r: Int): ByteArray {
        validatePlane(src, w, h)
        if (r < 1 || w <= 1 || h <= 1) return src.copyOf()

        val size = w * h
        val temp = ByteArray(size)
        val dst = ByteArray(size)
        val rLong = r.toLong()
        val win = 2L * rLong + 1L
        val maxX = (w - 1).toLong()
        val maxY = (h - 1).toLong()

        for (y in 0 until h) {
            val row = y * w
            var sum = src[row].u8().toLong() * (rLong + 1L)
            for (x in 1..r) {
                sum += src[row + min(w - 1, x)].u8().toLong()
            }
            for (x in 0 until w) {
                temp[row + x] = min(255L, sum / win).toInt().toByte()
                val addX = min(maxX, x.toLong() + rLong + 1L).toInt()
                val subX = max(0L, x.toLong() - rLong).toInt()
                sum += src[row + addX].u8().toLong() - src[row + subX].u8().toLong()
            }
        }

        for (x in 0 until w) {
            var sum = temp[x].u8().toLong() * (rLong + 1L)
            for (y in 1..r) {
                sum += temp[min(h - 1, y) * w + x].u8().toLong()
            }
            for (y in 0 until h) {
                dst[y * w + x] = min(255L, sum / win).toInt().toByte()
                val addY = min(maxY, y.toLong() + rLong + 1L).toInt()
                val subY = max(0L, y.toLong() - rLong).toInt()
                sum += temp[addY * w + x].u8().toLong() - temp[subY * w + x].u8().toLong()
            }
        }

        return dst
    }
}
