package dev.cxo.filmpack.app

import kotlin.math.abs

class FocusFitTest : junit.framework.TestCase() {
    fun testFit() = verifyFit()
}

private fun verifyFit() {
    fun near(a: Float, b: Float) = abs(a - b) <= 1e-4f
    fun roundTrip(f: FocusFit) {
        for (u in floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)) for (v in floatArrayOf(0f, 0.3f, 1f)) {
            val p = f.hit(f.left + u * f.width, f.top + v * f.height)
            check(p != null && near(p.first, u) && near(p.second, v))
        }
    }
    val land = FocusFit(1080, 1920, 1920, 1080)
    check(land.left == 0f && land.width == 1080f && near(land.height, 607.5f) && near(land.top, 656.25f))
    check(land.hit(0f, land.top - 0.01f) == null && land.hit(0f, land.top + land.height + 0.01f) == null)
    check(land.hit(0f, land.top) == (0f to 0f) && land.hit(1080f, land.top + land.height) == (1f to 1f))
    check(land.hit(Float.NaN, land.top) == null && land.hit(10f, Float.NaN) == null)
    roundTrip(land)
    val port = FocusFit(1920, 1080, 1080, 1920)
    check(port.top == 0f && port.height == 1080f && near(port.width, 607.5f) && near(port.left, 656.25f))
    check(port.hit(port.left - 0.01f, 10f) == null && port.hit(port.left + port.width + 0.01f, 10f) == null)
    check(port.hit(port.left, 0f) == (0f to 0f) && port.hit(port.left + port.width, 1080f) == (1f to 1f))
    roundTrip(port)
    val odd = FocusFit(101, 203, 7, 11)
    check(near(odd.left, 101f - (odd.left + odd.width)) && near(odd.top, 203f - (odd.top + odd.height)))
    check(near(odd.width / odd.height, 7f / 11f) && odd.hit(50f, odd.top - 0.01f) == null)
    check(odd.hit(odd.left, odd.top) == (0f to 0f) && odd.hit(odd.left + odd.width, odd.top + odd.height) == (1f to 1f))
    roundTrip(odd)
    for (d in arrayOf(intArrayOf(0, 10, 10, 10), intArrayOf(10, 0, 10, 10), intArrayOf(10, 10, 0, 10), intArrayOf(10, 10, 10, 0), intArrayOf(-1, 10, 10, 10), intArrayOf(10, 10, -1, 10))) {
        val bad = FocusFit(d[0], d[1], d[2], d[3])
        check(bad.left == 0f && bad.top == 0f && bad.width == 0f && bad.height == 0f && bad.hit(0f, 0f) == null)
    }
}
