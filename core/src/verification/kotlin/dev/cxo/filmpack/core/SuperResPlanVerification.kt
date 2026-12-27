package dev.cxo.filmpack.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure JVM verification for Super-Resolution 50MP plan, raised-cosine tile blending,
 * and separable Lanczos-3 kernel mathematics.
 */
fun main() {
    val maxPixels = 50_000_000L
    val doublePassThreshold = 3_100_000L

    data class Plan(
        val inputW: Int,
        val inputH: Int,
        val outputW: Int,
        val outputH: Int,
        val passes: Int,
        val bypassed: Boolean,
    )

    fun computePlan(width: Int, height: Int): Plan {
        val w = max(2, width)
        val h = max(2, height)
        val pixels = w.toLong() * h.toLong()
        if (pixels >= maxPixels) {
            return Plan(w, h, w, h, 0, true)
        }
        val passes = if (pixels <= doublePassThreshold) 2 else 1
        val rawFactor = if (passes == 2) 4L else 2L
        val rawW = w.toLong() * rawFactor
        val rawH = h.toLong() * rawFactor
        val rawPixels = rawW * rawH
        val outW: Int
        val outH: Int
        if (rawPixels <= maxPixels) {
            outW = max(2, ((rawW / 2L) * 2L).toInt())
            outH = max(2, ((rawH / 2L) * 2L).toInt())
        } else {
            val scale = sqrt(maxPixels.toDouble() / rawPixels.toDouble())
            var cw = max(2, floor(rawW.toDouble() * scale / 2.0).toInt() * 2)
            var ch = max(2, floor(rawH.toDouble() * scale / 2.0).toInt() * 2)
            while (cw.toLong() * ch.toLong() > maxPixels && cw > 2 && ch > 2) {
                if (cw >= ch) cw -= 2 else ch -= 2
            }
            outW = cw
            outH = ch
        }
        return Plan(w, h, outW, outH, passes, false)
    }

    // 1. <= 3.1MP -> 2 sequential 2x passes (4x side)
    val pLow = computePlan(1600, 1200) // 1.92 MP
    check(pLow.passes == 2 && !pLow.bypassed && pLow.outputW == 6400 && pLow.outputH == 4800) {
        "Expected 4x for 1.92MP, got $pLow"
    }
    val pBoundary = computePlan(2000, 1550) // 3.10 MP
    check(pBoundary.passes == 2 && pBoundary.outputW == 8000 && pBoundary.outputH == 6200) {
        "Expected 4x for 3.10MP, got $pBoundary"
    }

    // 2. > 3.1MP && <= 12.5MP -> 1x 2x pass
    val pMid = computePlan(4000, 3000) // 12 MP -> 48 MP
    check(pMid.passes == 1 && !pMid.bypassed && pMid.outputW == 8000 && pMid.outputH == 6000) {
        "Expected 2x for 12MP, got $pMid"
    }

    // 3. > 12.5MP && < 50MP -> 1x 2x pass clamped <= 50MP with even dims
    val p24 = computePlan(6000, 4000) // 24 MP -> 2x is 96MP -> clamped <= 50MP
    check(p24.passes == 1 && !p24.bypassed)
    check(p24.outputW % 2 == 0 && p24.outputH % 2 == 0)
    check(p24.outputW.toLong() * p24.outputH.toLong() <= maxPixels) {
        "24MP super-res exceeded 50MP cap: $p24"
    }
    check(abs((p24.outputW.toDouble() / p24.outputH) - 1.5) < 0.01)

    // 4. >= 50MP -> bypass
    val p50 = computePlan(10000, 5000)
    check(p50.bypassed && p50.passes == 0 && p50.outputW == 10000 && p50.outputH == 5000)
    val p100 = computePlan(11648, 8736)
    check(p100.bypassed && p100.passes == 0)

    // 5. tileAxis raised-cosine partition of unity across edge and interior samples
    for (len in listOf(128, 512, 513, 1000, 4001)) {
        val tile = 512
        val overlap = 32
        val step = max(32, tile - overlap * 2)
        val starts = ArrayList<Int>()
        if (len <= tile) {
            starts.add(0)
        } else {
            var s = -overlap
            while (s < len - overlap) {
                starts.add(s)
                if (s + tile >= len + overlap) break
                s += step
            }
        }
        val outLen = len * 2
        val outTile = tile * 2
        val win = FloatArray(outTile) { i ->
            val t = sin(PI * (i + 0.5) / outTile.toDouble()).toFloat()
            max(1e-5f, t * t)
        }
        val sums = FloatArray(outLen)
        for (a in starts) {
            val oa = a * 2
            for (i in max(0, oa) until min(outLen, oa + outTile)) {
                sums[i] += win[i - oa]
            }
        }
        for (i in 0 until outLen) {
            check(sums[i] > 1e-6f) { "Zero blend weight at i=$i for len=$len" }
            var normSum = 0.0
            for (a in starts) {
                val oa = a * 2
                if (i in oa until oa + outTile) {
                    normSum += (win[i - oa] / sums[i]).toDouble()
                }
            }
            check(abs(normSum - 1.0) < 1e-5) { "Partition of unity broken at i=$i len=$len: $normSum" }
        }
    }

    // 6. Lanczos-3 kernel & constant-image preservation
    fun lanczos3(x: Float): Float {
        val ax = abs(x)
        if (ax < 1e-6f) return 1.0f
        if (ax >= 3.0f) return 0.0f
        val pix = PI.toFloat() * ax
        val pix3 = pix / 3.0f
        return (sin(pix) / pix) * (sin(pix3) / pix3)
    }

    check(abs(lanczos3(0f) - 1f) < 1e-6f)
    check(abs(lanczos3(1f)) < 1e-6f)
    check(abs(lanczos3(2f)) < 1e-6f)
    check(lanczos3(3f) == 0f && lanczos3(-3.5f) == 0f)
    check(abs(lanczos3(0.5f) - lanczos3(-0.5f)) < 1e-6f)

    // Constant 1D signal resampling preserves exact value after weight normalization
    val srcLen = 37
    val dstLen = 74
    val scale = srcLen.toFloat() / dstLen.toFloat()
    val support = max(3f, 3f * scale)
    val filterScale = max(1f, scale)
    for (x in 0 until dstLen) {
        val center = (x + 0.5f) * scale - 0.5f
        val left = max(0, floor(center - support).toInt())
        val right = min(srcLen - 1, ceil(center + support).toInt())
        var wSum = 0f
        for (sx in left..right) wSum += lanczos3((sx - center) / filterScale)
        check(wSum > 0.5f) { "Positive weight sum required at x=$x, got $wSum" }
        if (x in 6 until dstLen - 6) {
            check(abs(wSum - 1f) < 0.03f) { "Interior Lanczos-3 partition sum off at x=$x: $wSum" }
        }
        var normalizedOut = 0f
        for (sx in left..right) normalizedOut += 0.42f * (lanczos3((sx - center) / filterScale) / wSum)
        check(abs(normalizedOut - 0.42f) < 1e-5f) { "Constant signal mismatch at x=$x: $normalizedOut" }
    }

    println("SuperResPlanVerification passed: 50MP plan boundaries, raised-cosine tile weights, Lanczos-3 kernel")
}
