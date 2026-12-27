package dev.cxo.filmpack.app

internal class FocusFit(viewW: Int, viewH: Int, imageW: Int, imageH: Int) {
    val left: Float
    val top: Float
    val width: Float
    val height: Float

    init {
        if (viewW <= 0 || viewH <= 0 || imageW <= 0 || imageH <= 0) {
            left = 0f; top = 0f; width = 0f; height = 0f
        } else if (viewW.toLong() * imageH <= viewH.toLong() * imageW) {
            width = viewW.toFloat()
            height = (viewW.toDouble() * imageH / imageW).toFloat().coerceAtMost(viewH.toFloat())
            left = 0f; top = (viewH - height) * 0.5f
        } else {
            height = viewH.toFloat()
            width = (viewH.toDouble() * imageW / imageH).toFloat().coerceAtMost(viewW.toFloat())
            top = 0f; left = (viewW - width) * 0.5f
        }
    }

    fun hit(x: Float, y: Float): Pair<Float, Float>? {
        if (width <= 0f || height <= 0f || x.isNaN() || y.isNaN()) return null
        val right = left + width; val bottom = top + height
        if (x < left || x > right || y < top || y > bottom) return null
        val nx = if (x <= left) 0f else if (x >= right) 1f else ((x - left) / width).coerceIn(0f, 1f)
        val ny = if (y <= top) 0f else if (y >= bottom) 1f else ((y - top) / height).coerceIn(0f, 1f)
        return nx to ny
    }
}
