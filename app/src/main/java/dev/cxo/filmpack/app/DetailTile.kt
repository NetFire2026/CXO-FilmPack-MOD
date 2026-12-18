package dev.cxo.filmpack.app

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import java.util.LinkedHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * A viewport that wants sensor detail, in drawable (preview-bitmap) units plus
 * the current screen-to-drawable scale.
 *
 * The preview drawable is at most 1280 px on its long edge, so past ~3x zoom the
 * screen is already magnifying it: one screen pixel covers more than one preview
 * pixel, and every extra zoom level just enlarges the interpolation. The tile
 * built from this window is sampled at [scale] — exactly the screen's own pixel
 * density — so the viewport is covered by real sensor samples instead.
 */
data class DetailWindow(
    val left: Float, val top: Float, val right: Float, val bottom: Float, val scale: Float,
    /** Drawable size the window was measured in. A window measured against a
     * different frame (the 640 px interactive one) must not be mistaken for
     * this one: the region would land on the wrong part of the photograph. */
    val drawableWidth: Int, val drawableHeight: Int,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

/** A rendered tile and the drawable rectangle it replaces. The rect is
 * fractional on purpose: at 8x one drawable pixel is eight screen pixels, so
 * rounding the origin to a whole preview pixel would shift the whole tile by
 * up to four of them the moment it appears. */
data class DetailTile(
    val bitmap: Bitmap, val left: Float, val top: Float, val right: Float, val bottom: Float,
    /** The drawable frame the rect was measured against and the screen-to-
     * drawable scale it was sampled at. The editor swaps between a 640 px
     * interactive frame and the 1280 px base; a rect measured on one of them
     * lands somewhere else on the other, so the view refuses a tile whose
     * frame is not the frame it is currently drawing. */
    val drawableWidth: Int = 0, val drawableHeight: Int = 0, val scale: Float = 0f,
)

/**
 * Integer geometry of one tile: which sensor columns and rows feed which tile
 * pixel, and where the tile sits in the drawable.
 *
 * Two invariants make the tile pixel-identical to what a full-resolution render
 * of the same area would produce:
 *
 *  * columns/rows are absolute sensor coordinates, obtained through the same
 *    EXIF transform [RawRenderPipeline] applies after rendering, inverted;
 *  * each tile pixel takes the nearest sample of its own centre, which is the
 *    law `renderPreview` uses (`dx * source / out`), just evaluated from an
 *    offset origin.
 */
internal class DetailGrid private constructor(
    val displayLeft: Int, val displayTop: Int, val displayRight: Int, val displayBottom: Int,
    /** Tile size in display orientation (what the view draws). */
    val tileWidth: Int, val tileHeight: Int,
    /** Size of the rendered crop before its EXIF turn; swapped with the display
     * size for a quarter turn, because the turn happens after rendering. */
    val bitmapWidth: Int, val bitmapHeight: Int,
    val columns: IntArray, val rows: IntArray,
    /** Where the tile belongs on the preview drawable, which is what the view
     * draws through: its matrix maps drawable units, not display pixels. */
    val placeLeft: Float, val placeTop: Float, val placeRight: Float, val placeBottom: Float,
) {
    val displayWidth: Int get() = displayRight - displayLeft
    val displayHeight: Int get() = displayBottom - displayTop

    fun logLabel(): String = "display=${displayWidth}x$displayHeight" +
        " tile=${tileWidth}x$tileHeight bitmap=${bitmapWidth}x$bitmapHeight" +
        " cols=${columns.first()}..${columns.last()} rows=${rows.first()}..${rows.last()}"

    companion object {
        /** Null when the window belongs to a different-shaped frame. */
        fun resolve(window: DetailWindow, sensorWidth: Int, sensorHeight: Int,
                    orientation: Int): DetailGrid? {
            val swap = orientation >= 5
            val displayWidth = if (swap) sensorHeight else sensorWidth
            val displayHeight = if (swap) sensorWidth else sensorHeight
            if (window.drawableWidth <= 0 || window.drawableHeight <= 0) return null
            if (!window.width.isFinite() || !window.height.isFinite() || !window.scale.isFinite() || window.scale <= 0f) return null
            // The window is measured in *preview drawable* units (1280 px, or the
            // 640 px interactive frame), not in sensor pixels. Scale it into the
            // display grid; a frame of a different shape cannot be mapped at all,
            // which is what keeps a stale tile off another photograph.
            val scaleX = displayWidth.toDouble() / window.drawableWidth
            val scaleY = displayHeight.toDouble() / window.drawableHeight
            if (abs(scaleX - scaleY) > 0.02 * max(scaleX, scaleY)) return null
            val drawableLeft = floor(window.left.toDouble()).toInt()
            val drawableRight = ceil(window.right.toDouble()).toInt()
            val drawableTop = floor(window.top.toDouble()).toInt()
            val drawableBottom = ceil(window.bottom.toDouble()).toInt()
            val left = floor(window.left * scaleX).toInt().coerceIn(0, displayWidth - 1)
            val top = floor(window.top * scaleY).toInt().coerceIn(0, displayHeight - 1)
            val right = ceil(window.right * scaleX).toInt().coerceIn(left + 1, displayWidth)
            val bottom = ceil(window.bottom * scaleY).toInt().coerceIn(top + 1, displayHeight)
            // Tile density is the screen's own: the visible rect always covers
            // about one viewport, whatever the zoom level or drawable size.
            val tileWidth = max(1, ((drawableRight - drawableLeft) * window.scale).roundToInt())
            val tileHeight = max(1, ((drawableBottom - drawableTop) * window.scale).roundToInt())
            val stepX = (right - left).toFloat() / tileWidth
            val stepY = (bottom - top).toFloat() / tileHeight

            // display = M * sensor, exactly as Bitmap.createBitmap applies it:
            // the rotation is followed by the translation that makes the result
            // non-negative. The pipeline renders the crop in *sensor* layout and
            // only then turns it, so this inverse is half of the chain: the
            // tables below must also run the crop's own turn backwards.
            val toSensor = Matrix()
            if (!orientationMatrix(sensorWidth, sensorHeight, orientation).invert(toSensor)) return null
            val inverse = FloatArray(9)
            toSensor.getValues(inverse)
            // A quarter turn maps sensor x to display y (and back), so the bitmap
            // width may be fed by the display height and vice versa.
            val swapAxes = abs(inverse[0]) < abs(inverse[1])
            val bitmapWidth = if (swapAxes) tileHeight else tileWidth
            val bitmapHeight = if (swapAxes) tileWidth else tileHeight
            // Bitmap -> the rectangle it occupies on the display: the crop's own
            // EXIF turn (sized by the bitmap, since a quarter turn swaps its
            // width and height), then the span scaled into display pixels and
            // moved to the window's corner.
            val placed = Matrix()
            placed.setScale(stepX, stepY)
            placed.postTranslate(left.toFloat(), top.toFloat())
            val composed = Matrix(orientationMatrix(bitmapWidth, bitmapHeight, orientation))
            composed.postConcat(placed)
            composed.postConcat(toSensor)
            val values = FloatArray(9)
            composed.getValues(values)
            val a = values[0]; val c = values[1]; val e = values[2]
            val b = values[3]; val d = values[4]; val f = values[5]
            // Every EXIF turn is axis aligned, so after the composition each
            // table is a function of one bitmap index only: columns of the
            // bitmap's x, rows of its y. Evaluating at pixel centres matches how
            // the turn resamples. Dropping the other axis (the constant 0.5f) is
            // exactly what that separability allows.
            val columns = IntArray(bitmapWidth) { index ->
                floor((a * (index + .5f) + c * .5f + e).toDouble()).toInt().coerceIn(0, sensorWidth - 1)
            }
            val rows = IntArray(bitmapHeight) { index ->
                floor((b * .5f + d * (index + .5f) + f).toDouble()).toInt().coerceIn(0, sensorHeight - 1)
            }
            return DetailGrid(left, top, right, bottom, tileWidth, tileHeight,
                bitmapWidth, bitmapHeight, columns, rows,
                // The rendered rect expressed back on the drawable grid, kept
                // fractional so the blit lands where the base already was.
                (left / scaleX).toFloat(), (top / scaleY).toFloat(),
                (right / scaleX).toFloat(), (bottom / scaleY).toFloat())
        }

        /** Sensor -> display for [orientation], including the translation that
         * `Bitmap.createBitmap` applies. Unknown values are the identity. */
        private fun orientationMatrix(width: Int, height: Int, orientation: Int): Matrix {
            val matrix = Matrix()
            when (orientation) {
                2 -> matrix.setScale(-1f, 1f)
                3 -> matrix.setRotate(180f)
                4 -> matrix.setScale(1f, -1f)
                5 -> { matrix.setRotate(90f); matrix.postScale(-1f, 1f) }
                6 -> matrix.setRotate(90f)
                7 -> { matrix.setRotate(-90f); matrix.postScale(-1f, 1f) }
                8 -> matrix.setRotate(-90f)
                else -> return matrix
            }
            val bounds = RectF(0f, 0f, width.toFloat(), height.toFloat())
            matrix.mapRect(bounds)
            matrix.postTranslate(-bounds.left, -bounds.top)
            return matrix
        }
    }
}

/** A few recent tiles. They are dropped, never recycled: the view may still be
 * drawing the bitmap that a newer request evicts. */
internal class DetailTileCache(private val slots: Int = 2) {
    private val tiles = object : LinkedHashMap<String, DetailTile>(4, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DetailTile>?): Boolean =
            size > slots
    }

    @Synchronized
    fun get(key: String): DetailTile? = tiles[key]

    @Synchronized
    fun put(key: String, tile: DetailTile) {
        tiles[key] = tile
    }

    @Synchronized
    fun clear() = tiles.clear()
}
