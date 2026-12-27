package dev.cxo.filmpack.app.perspective

import android.graphics.Bitmap
import dev.cxo.filmpack.app.ExperimentalLinearFrame
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal data class Vec3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: Vec3): Vec3 = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3): Vec3 = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Double): Vec3 = Vec3(x * s, y * s, z * s)
    operator fun div(s: Double): Vec3 = Vec3(x / s, y / s, z / s)

    operator fun get(i: Int): Double = when (i) {
        0 -> x
        1 -> y
        2 -> z
        else -> throw IndexOutOfBoundsException("Vec3 index $i")
    }

    fun dot(o: Vec3): Double = x * o.x + y * o.y + z * o.z

    fun cross(o: Vec3): Vec3 = Vec3(
        y * o.z - z * o.y,
        z * o.x - x * o.z,
        x * o.y - y * o.x,
    )

    fun length(): Double = sqrt(x * x + y * y + z * z)

    fun normalized(): Vec3 {
        val len = length()
        return if (len > 0.0) this / len else ZERO
    }

    companion object {
        val ZERO = Vec3(0.0, 0.0, 0.0)
    }
}

internal class Mat3(val m: DoubleArray) {
    init {
        require(m.size == 9) { "Mat3 requires 9 elements" }
    }

    operator fun times(o: Mat3): Mat3 {
        val out = DoubleArray(9)
        for (r in 0..2) {
            for (c in 0..2) {
                out[r * 3 + c] =
                    m[r * 3] * o.m[c] +
                    m[r * 3 + 1] * o.m[3 + c] +
                    m[r * 3 + 2] * o.m[6 + c]
            }
        }
        return Mat3(out)
    }

    operator fun times(v: Vec3): Vec3 = Vec3(
        m[0] * v.x + m[1] * v.y + m[2] * v.z,
        m[3] * v.x + m[4] * v.y + m[5] * v.z,
        m[6] * v.x + m[7] * v.y + m[8] * v.z,
    )

    fun transpose(): Mat3 = Mat3(
        doubleArrayOf(
            m[0], m[3], m[6],
            m[1], m[4], m[7],
            m[2], m[5], m[8],
        )
    )

    fun determinant(): Double {
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val g = m[6]; val h = m[7]; val i = m[8]
        return a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
    }

    fun inverse(minAbsDet: Double = 1e-12): Mat3? {
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val g = m[6]; val h = m[7]; val i = m[8]
        val c00 = e * i - f * h
        val c01 = c * h - b * i
        val c02 = b * f - c * e
        val c10 = f * g - d * i
        val c11 = a * i - c * g
        val c12 = c * d - a * f
        val c20 = d * h - e * g
        val c21 = b * g - a * h
        val c22 = a * e - b * d
        val det = a * c00 + b * c10 + c * c20
        if (!det.isFinite() || abs(det) < minAbsDet) return null
        return Mat3(
            doubleArrayOf(
                c00 / det, c01 / det, c02 / det,
                c10 / det, c11 / det, c12 / det,
                c20 / det, c21 / det, c22 / det,
            )
        )
    }

    fun toColumnMajorFloatArray(): FloatArray = floatArrayOf(
        m[0].toFloat(), m[3].toFloat(), m[6].toFloat(),
        m[1].toFloat(), m[4].toFloat(), m[7].toFloat(),
        m[2].toFloat(), m[5].toFloat(), m[8].toFloat(),
    )

    companion object {
        val IDENTITY = Mat3(
            doubleArrayOf(
                1.0, 0.0, 0.0,
                0.0, 1.0, 0.0,
                0.0, 0.0, 1.0,
            )
        )

        fun fromColumns(c0: Vec3, c1: Vec3, c2: Vec3): Mat3 = Mat3(
            doubleArrayOf(
                c0.x, c1.x, c2.x,
                c0.y, c1.y, c2.y,
                c0.z, c1.z, c2.z,
            )
        )

        fun fromRows(r0: Vec3, r1: Vec3, r2: Vec3): Mat3 = Mat3(
            doubleArrayOf(
                r0.x, r0.y, r0.z,
                r1.x, r1.y, r1.z,
                r2.x, r2.y, r2.z,
            )
        )

        /** Exact port of `Perspective.swift` `rotation(_ yaw, _ pitch, _ roll)` = Rz(roll) * Rx(pitch) * Ry(yaw). */
        fun rotation(yawRad: Double, pitchRad: Double, rollRad: Double): Mat3 {
            val cz = cos(rollRad); val sz = sin(rollRad)
            val cx = cos(pitchRad); val sx = sin(pitchRad)
            val cy = cos(yawRad); val sy = sin(yawRad)
            val rz = Mat3(
                doubleArrayOf(
                    cz, -sz, 0.0,
                    sz, cz, 0.0,
                    0.0, 0.0, 1.0,
                )
            )
            val rx = Mat3(
                doubleArrayOf(
                    1.0, 0.0, 0.0,
                    0.0, cx, -sx,
                    0.0, sx, cx,
                )
            )
            val ry = Mat3(
                doubleArrayOf(
                    cy, 0.0, sy,
                    0.0, 1.0, 0.0,
                    -sy, 0.0, cy,
                )
            )
            return rz * rx * ry
        }
    }
}

/**
 * Downsampled luminance proxy (max edge 1024px) matching iOS `Perspective.swift` `Proxy`.
 */
internal class ProxyFrame(
    val width: Int,
    val height: Int,
    val pixels: FloatArray,
    val focalLengthPx: Double,
) {
    init {
        require(width >= 2 && height >= 2) { "ProxyFrame dimensions must be >= 2: ${width}x$height" }
        require(pixels.size == width * height) { "ProxyFrame pixel count mismatch" }
        require(focalLengthPx > 0.0 && focalLengthPx.isFinite()) { "Invalid focal length: $focalLengthPx" }
    }

    companion object {
        const val MAX_EDGE = 1024

        fun focalLengthForSize(width: Int, height: Int, focalLengthMm: Double = 35.0): Double {
            val mm = if (focalLengthMm > 0.0 && focalLengthMm.isFinite()) focalLengthMm else 35.0
            return hypot(width.toDouble(), height.toDouble()) * mm / hypot(36.0, 24.0)
        }

        fun fromBitmap(bitmap: Bitmap, focalLengthMm: Double = 35.0): ProxyFrame {
            val srcW = bitmap.width
            val srcH = bitmap.height
            val scale = min(1.0, MAX_EDGE.toDouble() / max(srcW, srcH).toDouble())
            val w = max(2, (srcW * scale).roundToInt())
            val h = max(2, (srcH * scale).roundToInt())
            val focal = focalLengthForSize(w, h, focalLengthMm)
            val out = FloatArray(w * h)

            var maxRowSpan = 1
            for (y in 0 until h) {
                val j0 = y * srcH / h
                val j1 = (y + 1) * srcH / h
                maxRowSpan = max(maxRowSpan, max(1, j1 - j0))
            }
            val stripPixels = IntArray(srcW * maxRowSpan)

            for (y in 0 until h) {
                val j0 = y * srcH / h
                val j1 = max(j0 + 1, (y + 1) * srcH / h).coerceAtMost(srcH)
                val rows = j1 - j0
                bitmap.getPixels(stripPixels, 0, srcW, 0, j0, srcW, rows)
                for (x in 0 until w) {
                    val i0 = x * srcW / w
                    val i1 = max(i0 + 1, (x + 1) * srcW / w).coerceAtMost(srcW)
                    var sum = 0.0
                    var count = 0
                    for (j in 0 until rows) {
                        val rowBase = j * srcW
                        for (i in i0 until i1) {
                            val argb = stripPixels[rowBase + i]
                            val r = ((argb ushr 16) and 0xFF) / 255.0
                            val g = ((argb ushr 8) and 0xFF) / 255.0
                            val b = (argb and 0xFF) / 255.0
                            sum += 0.2126 * r + 0.7152 * g + 0.0722 * b
                            count++
                        }
                    }
                    out[y * w + x] = if (count > 0) (sum / count).toFloat() else 0f
                }
            }
            return ProxyFrame(w, h, out, focal)
        }

        fun fromLinearFrame(frame: ExperimentalLinearFrame, focalLengthMm: Double = 35.0): ProxyFrame {
            val srcW = frame.width
            val srcH = frame.height
            val ch = frame.channels
            val scale = min(1.0, MAX_EDGE.toDouble() / max(srcW, srcH).toDouble())
            val w = max(2, (srcW * scale).roundToInt())
            val h = max(2, (srcH * scale).roundToInt())
            val focal = focalLengthForSize(w, h, focalLengthMm)
            val out = FloatArray(w * h)

            var maxRowSpan = 1
            for (y in 0 until h) {
                val j0 = y * srcH / h
                val j1 = (y + 1) * srcH / h
                maxRowSpan = max(maxRowSpan, max(1, j1 - j0))
            }
            val stripFloats = FloatArray(srcW * maxRowSpan * ch)

            for (y in 0 until h) {
                val j0 = y * srcH / h
                val j1 = max(j0 + 1, (y + 1) * srcH / h).coerceAtMost(srcH)
                val rows = j1 - j0
                frame.readRows(j0, rows, stripFloats)
                for (x in 0 until w) {
                    val i0 = x * srcW / w
                    val i1 = max(i0 + 1, (x + 1) * srcW / w).coerceAtMost(srcW)
                    var sum = 0.0
                    var count = 0
                    for (j in 0 until rows) {
                        val rowBase = j * srcW * ch
                        for (i in i0 until i1) {
                            val idx = rowBase + i * ch
                            val r = stripFloats[idx].toDouble()
                            val g = if (ch >= 2) stripFloats[idx + 1].toDouble() else r
                            val b = if (ch >= 3) stripFloats[idx + 2].toDouble() else r
                            sum += 0.2126 * r + 0.7152 * g + 0.0722 * b
                            count++
                        }
                    }
                    out[y * w + x] = if (count > 0) (sum / count).toFloat() else 0f
                }
            }
            return ProxyFrame(w, h, out, focal)
        }
    }
}

/**
 * LSD gradient-region-growing line segment detector ported from `Perspective.swift` `Lines.segments`.
 */
internal object LineDetector {
    private const val GRADIENT_THRESHOLD = 0.035
    private const val ANGLE_COS_TOLERANCE = 0.9238795 // cos(22.5 deg)
    private const val MAX_SEGMENTS = 256

    fun detectSegments(proxy: ProxyFrame): List<Vec3> {
        val w = proxy.width
        val h = proxy.height
        if (w < 3 || h < 3) return emptyList()

        val a = proxy.pixels.copyOf()
        val src = FloatArray(a.size)
        val steps = intArrayOf(1, w, 1, w)
        for (step in steps) {
            System.arraycopy(a, 0, src, 0, a.size)
            for (y in 1 until h - 1) {
                val rowBase = y * w
                for (x in 1 until w - 1) {
                    val i = rowBase + x
                    a[i] = (src[i - step] + 2f * src[i] + src[i + step]) * 0.25f
                }
            }
        }

        val count = w * h
        val nx = DoubleArray(count)
        val ny = DoubleArray(count)
        val hasNormal = BooleanArray(count)
        val seedIndices = IntArray(count)
        val seedMags = DoubleArray(count)
        var seedCount = 0

        for (y in 0 until h - 1) {
            val rowBase = y * w
            for (x in 0 until w - 1) {
                val i = rowBase + x
                val d = (a[i + w + 1] - a[i]).toDouble()
                val e = (a[i + 1] - a[i + w]).toDouble()
                val gx = d + e
                val gy = d - e
                val mag = hypot(gx, gy)
                if (mag > GRADIENT_THRESHOLD) {
                    nx[i] = gx / mag
                    ny[i] = gy / mag
                    hasNormal[i] = true
                    seedIndices[seedCount] = i
                    seedMags[seedCount] = mag
                    seedCount++
                }
            }
        }

        if (seedCount == 0) return emptyList()

        val order = Array(seedCount) { it }
        order.sortWith { ia, ib -> seedMags[ib].compareTo(seedMags[ia]) }

        val region = IntArray(count)
        val minLen = max(16.0, max(w, h) * 0.035)
        val logAreaTerm = 2.5 * ln(count.toDouble())
        val halfCenterX = (w - 1) / 2.0
        val halfCenterY = (h - 1) / 2.0

        val detected = ArrayList<Pair<Double, Vec3>>()

        for (ordIdx in 0 until seedCount) {
            val s = seedIndices[order[ordIdx]]
            if (!hasNormal[s]) continue

            var regionSize = 1
            region[0] = s
            var k = 0
            var accNx = nx[s]
            var accNy = ny[s]
            hasNormal[s] = false

            while (k < regionSize) {
                val i = region[k]
                val x = i % w
                val y = i / w
                val nLen = hypot(accNx, accNy)
                val dirX = if (nLen > 0.0) accNx / nLen else 0.0
                val dirY = if (nLen > 0.0) accNy / nLen else 0.0
                k++

                val yMin = max(0, y - 1)
                val yMax = min(h - 1, y + 1)
                val xMin = max(0, x - 1)
                val xMax = min(w - 1, x + 1)
                for (j in yMin..yMax) {
                    val jBase = j * w
                    for (u in xMin..xMax) {
                        val r = jBase + u
                        if (hasNormal[r] && (nx[r] * dirX + ny[r] * dirY) > ANGLE_COS_TOLERANCE) {
                            accNx += nx[r]
                            accNy += ny[r]
                            hasNormal[r] = false
                            region[regionSize++] = r
                        }
                    }
                }
            }

            if (regionSize < 16) continue

            var centerX = 0.0
            var centerY = 0.0
            for (idx in 0 until regionSize) {
                val p = region[idx]
                centerX += (p % w) + 0.5
                centerY += (p / w) + 0.5
            }
            centerX /= regionSize.toDouble()
            centerY /= regionSize.toDouble()

            var xx = 0.0
            var yy = 0.0
            var xy = 0.0
            for (idx in 0 until regionSize) {
                val p = region[idx]
                val vx = (p % w) + 0.5 - centerX
                val vy = (p / w) + 0.5 - centerY
                xx += vx * vx
                yy += vy * vy
                xy += vx * vy
            }

            val angle = 0.5 * atan2(2.0 * xy, xx - yy)
            val tx = cos(angle)
            val ty = sin(angle)
            val rx = -ty
            val ry = tx

            var low = 0.0
            var high = 0.0
            var radius = 0.0
            for (idx in 0 until regionSize) {
                val p = region[idx]
                val vx = (p % w) + 0.5 - centerX
                val vy = (p / w) + 0.5 - centerY
                val z = vx * tx + vy * ty
                if (z < low) low = z
                if (z > high) high = z
                val perp = abs(vx * rx + vy * ry)
                if (perp > radius) radius = perp
            }

            val len = high - low
            val area = len * max(1.0, 2.0 * radius)
            val density = min(1.0, regionSize.toDouble() / area)
            val score = regionSize.toDouble() * ln(density / 0.125) - logAreaTerm
            if (len < minLen || density < 0.45 || score < 0.0 || radius > len * 0.06) {
                continue
            }

            val cx = centerX - halfCenterX
            val cy = centerY - halfCenterY
            val lineHomog = Vec3(rx, ry, -(cx * rx + cy * ry) / proxy.focalLengthPx)
            detected.add(len to lineHomog)
        }

        detected.sortWith { p1, p2 -> p2.first.compareTo(p1.first) }
        val limit = min(MAX_SEGMENTS, detected.size)
        return List(limit) { detected[it].second }
    }
}
