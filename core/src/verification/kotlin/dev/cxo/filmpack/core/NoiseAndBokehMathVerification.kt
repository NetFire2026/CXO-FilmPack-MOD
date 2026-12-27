package dev.cxo.filmpack.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.expm1
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure JVM verification for AI Denoise log-domain & YCbCr math and LensBokeh CoC/composite math.
 */
fun main() {
    // 1. Denoise log1p / expm1 roundtrip
    fun encode(x: Float, k: Float, peak: Float): Float =
        (ln1p((k * max(x, 0f)).toDouble()) / ln1p((k * peak).toDouble())).toFloat()

    fun decode(y: Float, k: Float, peak: Float): Float =
        (expm1(y.toDouble() * ln1p((k * peak).toDouble())) / k.toDouble()).toFloat()

    for (peak in listOf(0.5f, 1.0f, 8.0f)) {
        val k = 10f
        for (step in 0..100) {
            val x = peak * (step / 100f)
            val rt = decode(encode(x, k, peak), k, peak)
            check(abs(rt - x) < 1e-5f) { "Denoise log roundtrip error at x=$x peak=$peak: $rt" }
        }
    }

    // 2. Auto sigma formula
    fun autoSigma(iso: Float): Float = min(1f, 0.01f * sqrt(max(1f, iso) / 100f))
    check(abs(autoSigma(100f) - 0.01f) < 1e-6f)
    check(abs(autoSigma(400f) - 0.02f) < 1e-6f)
    check(abs(autoSigma(10000f) - 0.10f) < 1e-6f)
    check(abs(autoSigma(2_000_000f) - 1.0f) < 1e-6f)

    // 3. Denoise 512x512 stride 448 Hann window partition of unity
    for (n in listOf(64, 512, 513, 1000, 4000)) {
        val limit = max(0, n - 64)
        val starts = ArrayList<Int>()
        var s = -32
        while (s < limit) {
            starts.add(s)
            s += 448
        }
        if (starts.isEmpty()) starts.add(-32)
        val win = FloatArray(512) { i ->
            val t = sin(PI * (i + 0.5) / 512.0).toFloat()
            t * t
        }
        val sums = FloatArray(n)
        for (a in starts) {
            for (i in max(0, a) until min(n, a + 512)) sums[i] += win[i - a]
        }
        for (i in 0 until n) {
            check(sums[i] > 1e-4f) { "Denoise Hann zero weight at $i for n=$n" }
            var total = 0.0
            for (a in starts) {
                if (i in a until a + 512) total += win[i - a] / sums[i]
            }
            check(abs(total - 1.0) < 1e-5) { "Denoise Hann partition error at $i for n=$n: $total" }
        }
    }

    // 4. BT.709 YCbCr luma/chroma separation equivalence
    fun mixNoise(base: FloatArray, denoised: FloatArray, shift: FloatArray, lumaS: Float, chromaS: Float): FloatArray {
        val d = FloatArray(3) { denoised[it] - base[it] - shift[it] }
        val y = 0.2126f * d[0] + 0.7152f * d[1] + 0.0722f * d[2]
        return FloatArray(3) { base[it] + d[it] * chromaS + y * (lumaS - chromaS) }
    }

    val base = floatArrayOf(0.4f, 0.4f, 0.4f)
    val zeroShift = floatArrayOf(0f, 0f, 0f)
    // Pure luma delta: all channels equal
    val lumaOnly = mixNoise(base, floatArrayOf(0.6f, 0.6f, 0.6f), zeroShift, lumaS = 0.35f, chromaS = 0.85f)
    for (c in 0..2) {
        check(abs(lumaOnly[c] - (0.4f + 0.2f * 0.35f)) < 1e-6f) { "Pure luma delta did not scale by lumaStrength" }
    }
    // Pure chroma delta (zero BT.709 luma)
    val dR = 0.10f
    val dG = 0.0f
    val dB = -(0.2126f * dR) / 0.0722f
    val chromaOnly = mixNoise(base, floatArrayOf(base[0] + dR, base[1] + dG, base[2] + dB), zeroShift, lumaS = 0.35f, chromaS = 0.85f)
    check(abs(chromaOnly[0] - (base[0] + dR * 0.85f)) < 1e-5f)
    check(abs(chromaOnly[2] - (base[2] + dB * 0.85f)) < 1e-5f)

    // 5. LensBokeh CoC & composite math
    fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    fun cocRadius(depth: Float, focusDepth: Float, dofWidth: Float, maxRadiusPx: Float): Float {
        val dist = abs(depth - focusDepth)
        val halfDof = dofWidth * 0.5f
        val raw = ((dist - halfDof) / max(0.08f, 1.0f - halfDof)).coerceIn(0f, 1f)
        return maxRadiusPx * smoothstep(0f, 1f, raw)
    }

    check(cocRadius(0.50f, 0.50f, 0.14f, 32f) == 0f)
    check(cocRadius(0.56f, 0.50f, 0.14f, 32f) == 0f) // within halfDof = 0.07
    check(cocRadius(0.65f, 0.50f, 0.14f, 32f) > 0f)
    check(cocRadius(0.0f, 1.0f, 0.14f, 32f) == 32f)
    // Narrower dofWidth increases CoC at mid distance
    check(cocRadius(0.65f, 0.50f, 0.04f, 32f) > cocRadius(0.65f, 0.50f, 0.24f, 32f))

    // Composite blend smoothstep(0.6, 2.5, cCoC)
    check(smoothstep(0.6f, 2.5f, 0.0f) == 0f)
    check(smoothstep(0.6f, 2.5f, 0.6f) == 0f)
    check(smoothstep(0.6f, 2.5f, 1.55f) in 0.45f..0.55f)
    check(smoothstep(0.6f, 2.5f, 2.5f) == 1f)

    println("NoiseAndBokehMathVerification passed: log1p/expm1, autoSigma, Hann tiling, BT.709 YCbCr, CoC & composite")
}
