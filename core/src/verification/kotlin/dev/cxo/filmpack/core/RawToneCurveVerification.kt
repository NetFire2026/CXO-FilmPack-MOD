package dev.cxo.filmpack.core

import kotlin.math.abs
import kotlin.random.Random

private fun randomPixels(random: Random, count: Int): ShortArray =
    ShortArray(count * 3) { random.nextInt(0, 32768).toShort() }

private fun luma(r: Int, g: Int, b: Int): Float =
    (r * (1f / 32767f)) * .2126f + (g * (1f / 32767f)) * .7152f + (b * (1f / 32767f)) * .0722f

private fun checkIdentity() {
    val identity = RawLumaCurve.fromPoints(floatArrayOf(0f, .5f, 1f), floatArrayOf(0f, .5f, 1f))
    check(identity.isIdentity) { "identity curve must report identity" }
    val pixels = randomPixels(Random(7), 512)
    val untouched = pixels.copyOf()
    identity.applyQ15(pixels)
    check(pixels.contentEquals(untouched)) { "identity curve changed pixels" }
    println("identity curve: pixels untouched")
}

/** A curve must pass through every knot it was built from, and never leave the
 * bracket between two neighbouring knots. */
private fun checkKnotInterpolation() {
    val xs = floatArrayOf(0f, .05f, .18f, .42f, .7f, .88f, 1f)
    val ys = floatArrayOf(0f, .008f, .09f, .38f, .74f, .93f, 1f)
    val curve = RawLumaCurve.fromPoints(xs, ys)
    for (i in xs.indices) {
        check(abs(curve.map(xs[i]) - ys[i]) < 1e-5f) { "knot $i not honoured: ${curve.map(xs[i])} vs ${ys[i]}" }
    }
    for (i in 0 until xs.size - 1) {
        for (step in 1..63) {
            val x = xs[i] + (xs[i + 1] - xs[i]) * step / 64f
            val mapped = curve.map(x)
            check(mapped >= ys[i] - 1e-4f && mapped <= ys[i + 1] + 1e-4f) {
                "overshoot in segment $i at $x: $mapped outside ${ys[i]}..${ys[i + 1]}"
            }
        }
    }
    var previous = -1f
    for (i in 0..2048) {
        val mapped = curve.map(i / 2048f)
        check(mapped >= previous) { "curve decreased at ${i / 2048f}" }
        check(mapped in 0f..1f) { "curve left 0..1 at ${i / 2048f}" }
        previous = mapped
    }
    println("knot interpolation and monotonicity hold")
}

/** The point of a curve over a single power: one response can hold a toe and a
 * shoulder at once, which is what a film tail needs and a gamma cannot express. */
private fun checkShoulderAndToe() {
    val curve = RawLumaCurve.fromPoints(
        floatArrayOf(0f, .12f, .35f, .62f, .85f, 1f),
        floatArrayOf(0f, .045f, .28f, .66f, .92f, 1f),
    )
    check(curve.map(.12f) < .12f) { "toe did not compress shadows" }
    check(curve.map(.35f) < .35f) { "lower midtones must stay compressed" }
    check(curve.map(.85f) > .85f) { "shoulder did not lift highlights" }
    println("S-curve toe/shoulder: .12->${curve.map(.12f)} .85->${curve.map(.85f)}")
}

private fun checkHuePreserved() {
    val curve = RawLumaCurve.fromPoints(
        floatArrayOf(0f, .3f, .6f, 1f),
        floatArrayOf(0f, .18f, .55f, 1f),
    )
    val pixels = shortArrayOf(18000, 9000, 4500, 30000, 31000, 12000, 900, 1200, 300)
    val before = (0 until 3).map { i ->
        val r = pixels[i * 3].toDouble(); val g = pixels[i * 3 + 1].toDouble(); val b = pixels[i * 3 + 2].toDouble()
        val y = r * .2126 + g * .7152 + b * .0722
        listOf(r / y, g / y, b / y)
    }
    curve.applyQ15(pixels)
    for (i in 0 until 3) {
        val r = pixels[i * 3].toDouble(); val g = pixels[i * 3 + 1].toDouble(); val b = pixels[i * 3 + 2].toDouble()
        val y = r * .2126 + g * .7152 + b * .0722
        before[i].zip(listOf(r / y, g / y, b / y)).forEach { (was, now) ->
            check(abs(was - now) < .01) { "hue/saturation drifted: $was -> $now" }
        }
    }
    println("hue and saturation preserved")
}

private fun checkEndpointCodes() {
    val curve = RawLumaCurve.fromPoints(floatArrayOf(0f, .5f, 1f), floatArrayOf(0f, .2f, 1f))
    val pixels = shortArrayOf(0, 0, 0, 8, 8, 8, 32767, 32767, 32767)
    curve.applyQ15(pixels)
    for (i in 0..2) check(pixels[i].toInt() == 0) { "black must stay black" }
    for (i in 6..8) check(pixels[i].toInt() == 32767) { "white must stay white" }
    // The lowest lookup bin keeps the same zero-gain sentinel as RawOriginalLift, so
    // code 0 and 1 land on 0; every code above the first bin must stay above zero.
    check(luma(pixels[3].toInt(), pixels[4].toInt(), pixels[5].toInt()) > 0f) {
        "near-black must not be crushed to zero"
    }
    println("endpoint codes preserved")
}

private fun checkRejections() {
    fun rejects(name: String, block: () -> Unit) {
        var threw = false
        try { block() } catch (_: IllegalArgumentException) { threw = true }
        check(threw) { "expected rejection: $name" }
    }
    rejects("decreasing y") {
        RawLumaCurve.fromPoints(floatArrayOf(0f, .5f, 1f), floatArrayOf(0f, .4f, .3f))
    }
    rejects("non increasing x") {
        RawLumaCurve.fromPoints(floatArrayOf(0f, .5f, .5f, 1f), floatArrayOf(0f, .3f, .4f, 1f))
    }
    rejects("out of range y") {
        RawLumaCurve.fromPoints(floatArrayOf(0f, 1f), floatArrayOf(0f, 1.2f))
    }
    rejects("single point") {
        RawLumaCurve.fromPoints(floatArrayOf(0f), floatArrayOf(0f))
    }
    rejects("too many points") {
        val n = 34
        RawLumaCurve.fromPoints(FloatArray(n) { it / (n - 1f) }, FloatArray(n) { it / (n - 1f) })
    }
    rejects("length mismatch") {
        RawLumaCurve.fromPoints(floatArrayOf(0f, 1f), floatArrayOf(0f, .5f, 1f))
    }
    rejects("non finite") {
        RawLumaCurve.fromPoints(floatArrayOf(0f, Float.NaN, 1f), floatArrayOf(0f, .5f, 1f))
    }
    println("invalid curves rejected")
}

fun main() {
    checkIdentity()
    checkKnotInterpolation()
    checkShoulderAndToe()
    checkHuePreserved()
    checkEndpointCodes()
    checkRejections()
    println("RAW tone curve verification passed")
}
