package dev.cxo.filmpack.app

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.post.PostEditingSettings
import dev.cxo.filmpack.core.NativeGrain8Patch
import java.io.File

/**
 * 1:1 parity of the JPEG/PNG detail tile with the preview's own 1:1 render.
 *
 * renderSrgbDetail and render() end through the same finishRgbOutput. At
 * intensity 0 the preview adds grain as an sRGB delta (entry -> grain in the
 * working space -> output CMM); the tile used to add it straight to the sRGB
 * values, which left the zoomed tile beside its preview. The tile also keeps the
 * entry's sampling0 lanes on its global column origin, so the left edge is swept
 * over all four lane offsets.
 *
 * Fixture: a synthetic PNG in the target cache (no provider, no EXIF).
 */
@Suppress("DEPRECATION")
class SrgbDetailParityTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext

    /** Luma-dependent amplitude so a domain difference changes the grain strength. */
    private fun grain() = NativeGrain8Patch(
        ByteArray(7 * 7 * 3) { (70 + (it * 37 % 115)).toByte() }, 7, 7, 7,
        IntArray(256) { 6 + it / 8 }, color = true, neutralizeRedBlue = false)

    private fun pixels(bitmap: Bitmap): IntArray =
        IntArray(bitmap.width * bitmap.height).also {
            bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        }

    private fun foreground() {
        // MIUI freezes a background instrumentation process; our own debug
        // activity in front keeps the threads runnable.
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "am start -W -n dev.cxo.filmpack.dbg/dev.cxo.filmpack.app.MainActivity")).use {
            it.bufferedReader().readLines()
        }
    }

    private fun channelDelta(a: Int, b: Int): Int = maxOf(
        kotlin.math.abs(Color.red(a) - Color.red(b)),
        kotlin.math.abs(Color.green(a) - Color.green(b)),
        kotlin.math.abs(Color.blue(a) - Color.blue(b)))

    fun testTileEqualsOneToOneRender() {
        foreground()
        val width = 384; val height = 256
        val png = File(context.cacheDir, "srgb-detail-parity-source.png")
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).let { bmp ->
            for (y in 0 until height) for (x in 0 until width)
                bmp.setPixel(x, y, Color.rgb(x * 255 / (width - 1), y * 255 / (height - 1), (x + y) * 255 / (width + height - 2)))
            png.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
        }
        try {
            val uri = Uri.fromFile(png)
            PhotoProcessor(context).use { engine ->
                val film = engine.films.single { it.token == "KodakPortra400" }
                val source = engine.decodeGrainPreview(uri).bitmap
                try {
                    assertEquals(width, source.width); assertEquals(height, source.height)
                    val layer = PhotoGrainLayer(width, height, grain(), sourceWidth = width, sourceHeight = height,
                        sourceExifOrientation = 1, invocationScale = 0)
                    val size = 40
                    for ((intensity, grainLayer) in listOf(100 to null, 100 to layer, 0 to null, 0 to layer)) {
                        val reference = engine.render(source, film, {}, { false }, intensity, grainLayer)
                        try {
                            val expected = pixels(reference)
                            for (lane in 0..3) {
                                val left = 96 + lane; val top = 60
                                val window = DetailWindow(left.toFloat(), top.toFloat(), (left + size).toFloat(),
                                    (top + size).toFloat(), 1f, width, height)
                                val tile = engine.renderDetail(uri, film, intensity, grainLayer, PostEditingSettings(), window)
                                assertNotNull("tile intensity=$intensity lane=$lane", tile)
                                try {
                                    val actual = pixels(tile!!.bitmap)
                                    var mismatched = 0; var maxDelta = 0
                                    for (dy in 0 until size) for (dx in 0 until size) {
                                        val a = actual[dy * size + dx]
                                        val b = expected[(top + dy) * width + left + dx]
                                        if (a != b) { mismatched++; maxDelta = maxOf(maxDelta, channelDelta(a, b)) }
                                    }
                                    assertTrue("intensity=$intensity grain=${grainLayer != null} left=$left: " +
                                        "$mismatched pixels differ from the 1:1 render (max delta $maxDelta)", mismatched == 0)
                                } finally { tile!!.bitmap.recycle() }
                            }
                        } finally { reference.recycle() }
                    }
                } finally { source.recycle() }
            }
        } finally { png.delete() }
    }
}
