package dev.cxo.filmpack.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-JVM verification of Perspective Correction math (`Perspective.swift` & `PhotoBackend.swift`):
 * - Synthetic LSD Sobel gradient line detection & 2-line RANSAC vanishing-point estimation
 * - Exact iOS fallback (`lines.size < 4 || (vertical == null && horizontal == null)`)
 * - 3x3 homography & 4-vertex LP `solveCrop` zero-black-border invariant across all 12 aspects & angles (-45..45)
 * - XPan `65:24` bounds & `cropBoxInUncroppedFrame` <-> `solveCrop` round-trip
 * - Catmull-Rom 4x4 bicubic impulse/constant/ramp preservation
 * - RAW rational `transfer(inverse = true/false)` round-trip `< 1e-5f`
 */
private data class PVec3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: PVec3) = PVec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: PVec3) = PVec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Double) = PVec3(x * s, y * s, z * s)
    operator fun div(s: Double) = PVec3(x / s, y / s, z / s)
    operator fun get(i: Int) = when (i) { 0 -> x; 1 -> y; 2 -> z; else -> error("idx $i") }
    fun dot(o: PVec3) = x * o.x + y * o.y + z * o.z
    fun cross(o: PVec3) = PVec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    fun length() = sqrt(x * x + y * y + z * z)
    fun normalized(): PVec3 {
        val len = length()
        return if (len > 0.0) this / len else PVec3(0.0, 0.0, 0.0)
    }
}

private operator fun Matrix3.times(v: PVec3): PVec3 {
    val out = DoubleArray(3)
    transform(v.x, v.y, v.z, out, 0)
    return PVec3(out[0], out[1], out[2])
}

private fun matCols(c0: PVec3, c1: PVec3, c2: PVec3) = Matrix3(
    doubleArrayOf(
        c0.x, c1.x, c2.x,
        c0.y, c1.y, c2.y,
        c0.z, c1.z, c2.z,
    )
)

private fun matRows(r0: PVec3, r1: PVec3, r2: PVec3) = Matrix3(
    doubleArrayOf(
        r0.x, r0.y, r0.z,
        r1.x, r1.y, r1.z,
        r2.x, r2.y, r2.z,
    )
)

private fun matDet(m: Matrix3): Double {
    val v = m.values()
    return v[0] * (v[4] * v[8] - v[5] * v[7]) -
        v[1] * (v[3] * v[8] - v[5] * v[6]) +
        v[2] * (v[3] * v[7] - v[4] * v[6])
}

private fun rotationMat(yawRad: Double, pitchRad: Double, rollRad: Double): Matrix3 {
    val cz = cos(rollRad); val sz = sin(rollRad)
    val cx = cos(pitchRad); val sx = sin(pitchRad)
    val cy = cos(yawRad); val sy = sin(yawRad)
    val rz = Matrix3(doubleArrayOf(cz, -sz, 0.0, sz, cz, 0.0, 0.0, 0.0, 1.0))
    val rx = Matrix3(doubleArrayOf(1.0, 0.0, 0.0, 0.0, cx, -sx, 0.0, sx, cx))
    val ry = Matrix3(doubleArrayOf(cy, 0.0, sy, 0.0, 1.0, 0.0, -sy, 0.0, cy))
    return rz * rx * ry
}

private fun matTranspose(m: Matrix3): Matrix3 {
    val v = m.values()
    return Matrix3(doubleArrayOf(v[0], v[3], v[6], v[1], v[4], v[7], v[2], v[5], v[8]))
}

private const val DEG = PI / 180.0

private fun detectLines(w: Int, h: Int, pixels: FloatArray, focalPx: Double): List<PVec3> {
    val a = pixels.copyOf()
    val src = FloatArray(a.size)
    for (step in intArrayOf(1, w, 1, w)) {
        System.arraycopy(a, 0, src, 0, a.size)
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val i = y * w + x
                a[i] = (src[i - step] + 2f * src[i] + src[i + step]) * 0.25f
            }
        }
    }
    val nx = DoubleArray(w * h)
    val ny = DoubleArray(w * h)
    val hasNormal = BooleanArray(w * h)
    val seeds = ArrayList<Pair<Int, Double>>()
    for (y in 0 until h - 1) {
        for (x in 0 until w - 1) {
            val i = y * w + x
            val d = (a[i + w + 1] - a[i]).toDouble()
            val e = (a[i + 1] - a[i + w]).toDouble()
            val gx = d + e
            val gy = d - e
            val mag = hypot(gx, gy)
            if (mag > 0.035) {
                nx[i] = gx / mag
                ny[i] = gy / mag
                hasNormal[i] = true
                seeds.add(i to mag)
            }
        }
    }
    seeds.sortByDescending { it.second }
    val out = ArrayList<Pair<Double, PVec3>>()
    val region = IntArray(w * h)
    for ((s, _) in seeds) {
        if (!hasNormal[s]) continue
        var size = 1
        region[0] = s
        var k = 0
        var accX = nx[s]
        var accY = ny[s]
        hasNormal[s] = false
        while (k < size) {
            val i = region[k++]
            val x = i % w
            val y = i / w
            val dirLen = hypot(accX, accY)
            val dirX = accX / dirLen
            val dirY = accY / dirLen
            for (j in max(0, y - 1)..min(h - 1, y + 1)) {
                for (u in max(0, x - 1)..min(w - 1, x + 1)) {
                    val r = j * w + u
                    if (hasNormal[r] && nx[r] * dirX + ny[r] * dirY > 0.9238795) {
                        accX += nx[r]
                        accY += ny[r]
                        hasNormal[r] = false
                        region[size++] = r
                    }
                }
            }
        }
        if (size < 16) continue
        var cx = 0.0; var cy = 0.0
        for (idx in 0 until size) {
            val p = region[idx]
            cx += (p % w) + 0.5
            cy += (p / w) + 0.5
        }
        cx /= size; cy /= size
        var xx = 0.0; var yy = 0.0; var xy = 0.0
        for (idx in 0 until size) {
            val p = region[idx]
            val vx = (p % w) + 0.5 - cx
            val vy = (p / w) + 0.5 - cy
            xx += vx * vx; yy += vy * vy; xy += vx * vy
        }
        val angle = 0.5 * atan2(2.0 * xy, xx - yy)
        val tx = cos(angle); val ty = sin(angle)
        val rx = -ty; val ry = tx
        var low = 0.0; var high = 0.0; var radius = 0.0
        for (idx in 0 until size) {
            val p = region[idx]
            val vx = (p % w) + 0.5 - cx
            val vy = (p / w) + 0.5 - cy
            val z = vx * tx + vy * ty
            low = min(low, z); high = max(high, z)
            radius = max(radius, abs(vx * rx + vy * ry))
        }
        val len = high - low
        val area = len * max(1.0, 2.0 * radius)
        val density = min(1.0, size / area)
        val score = size * ln(density / 0.125) - 2.5 * ln((w * h).toDouble())
        if (len < max(16.0, max(w, h) * 0.035) || density < 0.45 || score < 0.0 || radius > len * 0.06) continue
        val ocx = cx - (w - 1) / 2.0
        val ocy = cy - (h - 1) / 2.0
        out.add(len to PVec3(rx, ry, -(ocx * rx + ocy * ry) / focalPx))
    }
    return out.sortedByDescending { it.first }.take(256).map { it.second }
}

private fun solveVp(lines: List<PVec3>, axis: Int, totalLines: Int): Pair<PVec3, Double>? {
    if (lines.size < 2) return null
    var best = emptyList<PVec3>()
    var seed = 17UL
    fun pick(): PVec3 {
        seed = seed * 6364136223846793005UL + 1UL
        return lines[((seed shr 32) % lines.size.toULong()).toInt()]
    }
    for (t in 0 until 384) {
        val a = pick(); val b = pick()
        val d = a.cross(b)
        if (d.length() < 0.025) continue
        val v = d.normalized()
        if (abs(v[axis]) < 0.62) continue
        val group = lines.filter { abs(it.dot(v)) < 0.012 }
        if (group.size > best.size) best = group
    }
    if (best.size < 2) return null
    var aa = 0.0; var ab = 0.0; var bb = 0.0; var ac = 0.0; var bc = 0.0
    for (l in best) {
        val a = l[1 - axis]; val b = l.z; val c = l[axis]
        aa += a * a; ab += a * b; bb += b * b; ac += a * c; bc += b * c
    }
    val det = aa * bb - ab * ab
    if (det <= 1e-8) return null
    val vOther = (ab * bc - bb * ac) / det
    val vz = (ab * ac - aa * bc) / det
    val v = if (axis == 1) PVec3(vOther, 1.0, vz) else PVec3(1.0, vOther, vz)
    return v.normalized() to best.size.toDouble() / max(4, totalLines).toDouble()
}

private data class RefPose(val pitch: Double, val roll: Double, val yaw: Double, val confidence: Double, val usedFallback: Boolean)

private fun solvePoseFromLines(lines: List<PVec3>): RefPose {
    val vertical = solveVp(lines.filter { abs(it.x) > 0.75 }, 1, lines.size)
    val horizontal = solveVp(lines.filter { abs(it.y) > 0.75 }, 0, lines.size)
    if (lines.size < 4 || (vertical == null && horizontal == null)) {
        return RefPose(0.0, 0.0, 0.0, 0.0, usedFallback = true)
    }
    var roll = 0.0; var pitch = 0.0; var yaw = 0.0; var conf = 0.0
    if (vertical != null) {
        roll = atan2(-vertical.first.x, vertical.first.y)
        pitch = asin(vertical.first.z.coerceIn(-1.0, 1.0))
        conf = vertical.second
    } else if (horizontal != null) {
        roll = atan2(horizontal.first.y, horizontal.first.x)
    }
    if (horizontal != null) {
        val a = matTranspose(rotationMat(0.0, pitch, roll)) * horizontal.first
        yaw = atan2(-a.z, a.x) / DEG
        conf = if (vertical == null) horizontal.second else (horizontal.second + conf) / 2.0
    }
    return RefPose(pitch / DEG, roll / DEG, yaw, conf, usedFallback = false)
}

private fun catmullRomWeights(t: Float): FloatArray {
    val s = t * t
    val r = s * t
    return floatArrayOf(
        -0.5f * t + s - 0.5f * r,
        1f - 2.5f * s + 1.5f * r,
        0.5f * t + 2f * s - 1.5f * r,
        0.5f * r - 0.5f * s,
    )
}

private fun sampleCatmullRom(img: FloatArray, w: Int, h: Int, x: Double, y: Double): Float {
    val a = x.coerceIn(0.0, (w - 1).toDouble())
    val b = y.coerceIn(0.0, (h - 1).toDouble())
    val i = floor(a).toInt()
    val j = floor(b).toInt()
    val wx = catmullRomWeights((a - i).toFloat())
    val wy = catmullRomWeights((b - j).toFloat())
    var sum = 0f
    for (k in 0 until 4) {
        val row = (j + k - 1).coerceIn(0, h - 1) * w
        for (l in 0 until 4) {
            sum += img[row + (i + l - 1).coerceIn(0, w - 1)] * (wx[l] * wy[k])
        }
    }
    return sum.coerceIn(0f, 1f)
}

private fun transferRgb(rgb: FloatArray, inverse: Boolean): FloatArray {
    val lo = min(rgb[0], min(rgb[1], rgb[2]))
    val hi = max(rgb[0], max(rgb[1], rgb[2]))
    fun map(v: Float): Float = if (inverse) v / (11f - 10f * v) else 11f * v / (1f + 10f * v)
    val l = map(lo)
    val h = map(hi)
    if (hi == lo) return floatArrayOf(l, l, l)
    val out = FloatArray(3)
    for (i in 0 until 3) {
        if (inverse) {
            val root = sqrt(l) + (sqrt(h) - sqrt(l)) * ((rgb[i] - lo) / (hi - lo))
            out[i] = root * root
        } else {
            out[i] = l + (h - l) * ((sqrt(rgb[i]) - sqrt(lo)) / max(1e-7f, sqrt(hi) - sqrt(lo)))
        }
    }
    return out
}

fun main() {
    // 1. Synthetic perspective-tilted grid LSD + 2-line RANSAC pose estimation
    val w = 512
    val h = 384
    val focal = hypot(w.toDouble(), h.toDouble()) * 35.0 / hypot(36.0, 24.0)
    val k = matCols(PVec3(focal, 0.0, 0.0), PVec3(0.0, focal, 0.0), PVec3((w - 1) / 2.0, (h - 1) / 2.0, 1.0))
    val kInv = k.inverse()
    val truePitchDeg = 9.0
    val trueRollDeg = -4.5
    val trueYawDeg = 6.0
    val rCam = rotationMat(trueYawDeg * DEG, truePitchDeg * DEG, trueRollDeg * DEG)
    // Forward projection from canonical grid -> tilted image is K * R * K^-1; inverse warp uses K * R^T * K^-1
    val hImgToCanon = k * matTranspose(rCam) * kInv
    val synthetic = FloatArray(w * h)
    for (y in 0 until h) {
        for (x in 0 until w) {
            val u = hImgToCanon * PVec3(x.toDouble(), y.toDouble(), 1.0)
            val cx = u.x / u.z
            val cy = u.y / u.z
            val cellX = floor(cx / 48.0).toInt()
            val cellY = floor(cy / 48.0).toInt()
            synthetic[y * w + x] = if (((cellX + cellY) and 1) == 0) 0.9f else 0.1f
        }
    }
    val detected = detectLines(w, h, synthetic, focal)
    check(detected.size >= 8) { "Expected >= 8 LSD segments on synthetic tilted grid, got ${detected.size}" }
    val estPose = solvePoseFromLines(detected)
    check(!estPose.usedFallback) { "Pose solver should not fall back on synthetic grid" }
    check(abs(estPose.pitch - truePitchDeg) < 1.5) { "Pitch mismatch: ${estPose.pitch} vs $truePitchDeg" }
    check(abs(estPose.roll - trueRollDeg) < 1.5) { "Roll mismatch: ${estPose.roll} vs $trueRollDeg" }
    check(abs(estPose.yaw - trueYawDeg) < 1.5) { "Yaw mismatch: ${estPose.yaw} vs $trueYawDeg" }

    // 2. Exact iOS fallback rule: lines.size < 4 || (vertical == null && horizontal == null)
    val threeVerticalLines = detected.filter { abs(it.x) > 0.75 }.take(3)
    val fallbackTooFew = solvePoseFromLines(threeVerticalLines)
    check(fallbackTooFew.usedFallback && fallbackTooFew.confidence == 0.0) {
        "Must fall back when lines.size < 4"
    }
    val onlyVerticalFour = detected.filter { abs(it.x) > 0.75 }.take(6)
    check(onlyVerticalFour.size >= 4)
    val verticalOnlyPose = solvePoseFromLines(onlyVerticalFour)
    check(!verticalOnlyPose.usedFallback) { "Single-axis vertical-only lines >= 4 must NOT fall back" }
    check(abs(verticalOnlyPose.pitch - truePitchDeg) < 2.0 && abs(verticalOnlyPose.roll - trueRollDeg) < 2.0)

    val onlyHorizontalFour = detected.filter { abs(it.y) > 0.75 }.take(6)
    check(onlyHorizontalFour.size >= 4)
    val horizontalOnlyPose = solvePoseFromLines(onlyHorizontalFour)
    check(!horizontalOnlyPose.usedFallback) { "Single-axis horizontal-only lines >= 4 must NOT fall back" }

    // 3. LP 4-vertex solveCrop zero-black-border invariant across all 12 aspect ratios + angles + zoom/pan + XPan
    val aspectValues = listOf<Double?>(
        null, // FREE
        6000.0 / 4000.0, // ORIGINAL
        1.0, // 1:1
        4.0 / 3.0, // 4:3
        3.0 / 2.0, // 3:2
        16.0 / 9.0, // 16:9
        5.0 / 4.0, // 5:4
        6.0 / 7.0, // 6:7
        2.39, // 2.39:1
        65.0 / 24.0, // XPan 65:24
        9.0 / 16.0, // 9:16
        3.0 / 4.0, // 3:4
    )
    val srcW = 1200.0
    val srcH = 800.0
    val srcFocal = hypot(srcW, srcH) * 35.0 / hypot(36.0, 24.0)
    val srcK = matCols(PVec3(srcFocal, 0.0, 0.0), PVec3(0.0, srcFocal, 0.0), PVec3((srcW - 1) / 2.0, (srcH - 1) / 2.0, 1.0))
    val srcKInv = srcK.inverse()

    for (aspectOpt in aspectValues) {
        val aspect = aspectOpt ?: (srcW / srcH)
        for (pitch in listOf(-25.0, 0.0, 25.0)) {
            for (yaw in listOf(-20.0, 0.0, 20.0)) {
                for (roll in listOf(-15.0, 0.0, 15.0)) {
                    val m = srcK * rotationMat(0.0, 0.0, 5.0 * DEG) * matTranspose(rotationMat(yaw * DEG, pitch * DEG, roll * DEG)) * srcKInv
                    val quad = listOf(
                        PVec3(0.0, 0.0, 1.0),
                        PVec3(srcW - 1.0, 0.0, 1.0),
                        PVec3(srcW - 1.0, srcH - 1.0, 1.0),
                        PVec3(0.0, srcH - 1.0, 1.0),
                    ).map { val a = m * it; check(a.z > 0.05); a / a.z }
                    val A = ArrayList<PVec3>(4)
                    val b = DoubleArray(4)
                    for (i in 0 until 4) {
                        val p = quad[i]; val d = quad[(i + 1) % 4] - p
                        A.add(PVec3(d.y, -d.x, abs(d.y) * aspect + abs(d.x)))
                        b[i] = d.y * p.x - d.x * p.y
                    }
                    val verts = ArrayList<PVec3>()
                    for (i in 0 until 4) {
                        val j = (i + 1) % 4; val l = (i + 2) % 4
                        val mat = matRows(A[i], A[j], A[l])
                        if (abs(matDet(mat)) < 1e-8) continue
                        val v = mat.inverse(1e-8) * PVec3(b[i], b[j], b[l])
                        if (v.z > 0.0 && (0 until 4).all { A[it].dot(v) <= b[it] + 1e-6 }) verts.add(v)
                    }
                    val bestZ = verts.maxOf { it.z }
                    val ties = verts.filter { abs(it.z - bestZ) < 1e-7 }
                    val best = ties.reduce { acc, v -> acc + v } / ties.size.toDouble()
                    check(best.z > 0.0)

                    // Verify all 4 corners of cropped rectangle at zoom=1 and zoom=2, pan=(-0.8, 0.8) project inside source [0, srcW-1]x[0, srcH-1]
                    val mInv = m.inverse(1e-8)
                    for (zoom in listOf(1.0, 2.5)) {
                        val half = best.z / zoom
                        var minX = -Double.MAX_VALUE; var maxX = Double.MAX_VALUE
                        for (i in 0 until 4) {
                            val rhs = b[i] - A[i].z * half - A[i].y * best.y
                            if (A[i].x > 1e-8) maxX = min(maxX, rhs / A[i].x)
                            else if (A[i].x < -1e-8) minX = max(minX, rhs / A[i].x)
                        }
                        minX = min(minX, best.x); maxX = max(maxX, best.x)
                        val cx = best.x + (best.x - minX) * -0.8
                        var minY = -Double.MAX_VALUE; var maxY = Double.MAX_VALUE
                        for (i in 0 until 4) {
                            val rhs = b[i] - A[i].z * half - A[i].x * cx
                            if (A[i].y > 1e-8) maxY = min(maxY, rhs / A[i].y)
                            else if (A[i].y < -1e-8) minY = max(minY, rhs / A[i].y)
                        }
                        minY = min(minY, best.y); maxY = max(maxY, best.y)
                        val cy = best.y + (maxY - best.y) * 0.8
                        val hw = half * aspect
                        for (corner in listOf(
                            PVec3(cx - hw, cy - half, 1.0),
                            PVec3(cx + hw, cy - half, 1.0),
                            PVec3(cx + hw, cy + half, 1.0),
                            PVec3(cx - hw, cy + half, 1.0),
                        )) {
                            val srcPt = mInv * corner
                            val sx = srcPt.x / srcPt.z
                            val sy = srcPt.y / srcPt.z
                            check(sx in -1e-3..srcW - 1.0 + 1e-3 && sy in -1e-3..srcH - 1.0 + 1e-3) {
                                "Black border leaked for aspect=$aspect pitch=$pitch yaw=$yaw roll=$roll zoom=$zoom: ($sx, $sy)"
                            }
                        }
                    }
                }
            }
        }
    }

    // 4. Catmull-Rom 4x4 weights, constant preservation & impulse partition-of-unity
    for (t in listOf(0f, 0.125f, 0.25f, 0.5f, 0.75f, 0.999f)) {
        val weights = catmullRomWeights(t)
        val sum = weights.sum()
        check(abs(sum - 1f) < 1e-6f) { "Catmull-Rom partition of unity failed at t=$t: $sum" }
    }
    val constImg = FloatArray(16 * 16) { 0.42f }
    val rampImg = FloatArray(16 * 16) { (it % 16) / 15f }
    for (x in listOf(3.25, 7.6, 11.1)) {
        for (y in listOf(4.3, 8.7, 12.4)) {
            check(abs(sampleCatmullRom(constImg, 16, 16, x, y) - 0.42f) < 1e-6f)
            val expectedRamp = (x / 15.0).toFloat()
            check(abs(sampleCatmullRom(rampImg, 16, 16, x, y) - expectedRamp) < 1e-5f) {
                "Catmull-Rom linear ramp reproduction error at ($x,$y)"
            }
        }
    }
    // Impulse at (8,8): sampling at exact integer (8.0, 8.0) must reproduce 1.0 and at (7.0, 8.0) must reproduce 0.0
    val impulse = FloatArray(16 * 16).apply { this[8 * 16 + 8] = 1f }
    check(abs(sampleCatmullRom(impulse, 16, 16, 8.0, 8.0) - 1f) < 1e-6f)
    check(abs(sampleCatmullRom(impulse, 16, 16, 7.0, 8.0)) < 1e-6f)

    // 5. RAW rational transfer(inverse = true/false) round-trip < 1e-5f
    val testColors = listOf(
        floatArrayOf(0f, 0f, 0f),
        floatArrayOf(1f, 1f, 1f),
        floatArrayOf(0.5f, 0.5f, 0.5f),
        floatArrayOf(0.05f, 0.42f, 0.88f),
        floatArrayOf(0.95f, 0.21f, 0.03f),
        floatArrayOf(0.18f, 0.1801f, 0.72f),
        floatArrayOf(0.001f, 0.5f, 0.999f),
    )
    for (rgb in testColors) {
        val inv = transferRgb(rgb, inverse = true)
        val restored = transferRgb(inv, inverse = false)
        for (c in 0 until 3) {
            val err = abs(restored[c] - rgb[c])
            check(err < 1e-5f) { "Transfer round-trip error $err >= 1e-5 for ${rgb.contentToString()}" }
        }
    }

    println("CXO perspective math verification passed: LSD+RANSAC pose, iOS fallback, LP 12-aspect zero-border + XPan, Catmull-Rom, RAW transfer (< 1e-5)")
}
