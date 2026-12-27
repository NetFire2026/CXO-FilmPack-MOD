package dev.cxo.filmpack.app

internal object DepthLab {
    val bridge: LensBridge? = null
    const val enabled = false
    @Suppress("UNUSED_PARAMETER")
    fun show(activity: MainActivity, original: android.graphics.Bitmap, result: android.graphics.Bitmap, input: LensInput): android.app.Dialog? = null
}
