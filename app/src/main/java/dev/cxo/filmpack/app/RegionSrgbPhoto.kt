package dev.cxo.filmpack.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ColorSpace
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import java.io.Closeable
import java.io.IOException
import java.io.InputStream

/** Sequential raw-layout sRGB rows with at most two megapixels of decoded source retained.
 * JPEG/PNG only: other containers retain the managed bounded-bitmap fallback.
 * JPEG EXIF orientation is retained for the encoder to write once in its output.
 * JPEG prefers the native sequential libjpeg-turbo reader (one forward pass,
 * bounded band of rows); the platform BitmapRegionDecoder strips remain the
 * fallback and the golden oracle, including for ICC-profiled sources.
 */
@Suppress("DEPRECATION")
internal class RegionSrgbPhoto private constructor(
    private val input: InputStream?,
    private val decoder: BitmapRegionDecoder?,
    private val native: NativeJpegSourceHandle?,
    val orientation: Int,
    val width: Int,
    val height: Int,
) : Closeable {
    val displayWidth: Int get() = if (orientation >= 5) height else width
    val displayHeight: Int get() = if (orientation >= 5) width else height
    private val stripHeight = minOf(256,maxOf(16,(2_097_152/width/16)*16))
    private var strip: Bitmap? = null
    private var stripTop = -1
    private val options = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
    }

    fun readRows(top: Int, count: Int, argb: IntArray) {
        // Overflow-safe: width*count must not wrap before the buffer check.
        require(top >= 0 && count > 0 && top + count <= height &&
            argb.size.toLong() >= width.toLong() * count)
        val nativeSource = native
        if (nativeSource != null) {
            nativeSource.readRows(top,count,argb)
            return
        }
        val platform = requireNotNull(decoder) { "Photo source is closed" }
        var row = top
        while (row < top+count) {
            var current = strip
            if (current == null || row !in stripTop until stripTop+current.height) {
                current?.recycle(); strip = null
                stripTop = row/stripHeight*stripHeight
                current = platform.decodeRegion(Rect(0,stripTop,width,minOf(height,stripTop+stripHeight)),options)
                    ?: throw IOException("无法读取照片区域")
                strip = current
                require(current.width == width && current.height > 0) { "照片区域尺寸错误" }
            }
            // Tail batches decode fewer rows than requested; clamp against
            // the actual strip height AND the writable capacity so a decoder
            // that returns a short strip can neither overwrite argb nor spin
            // without progress on the last band.
            val rows = minOf(top+count-row,stripTop+current.height-row, argb.size/width - (row-top))
            if (rows <= 0) throw IOException("照片区域读取停滞")
            current.getPixels(argb,(row-top)*width,width,0,row-stripTop,width,rows)
            row += rows
        }
    }

    override fun close() {
        native?.close()
        decoder?.let { platform ->
            strip?.recycle(); strip = null
            platform.recycle()
        }
        input?.close()
    }

    companion object {
        fun open(context: Context, uri: Uri, nativeEnabled: Boolean = true): RegionSrgbPhoto? {
            JpegSourceNativeStatus.reason = "unused"
            val resolver = context.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it,null,bounds) }
            if (bounds.outMimeType !in listOf("image/jpeg","image/png") ||
                bounds.outWidth !in 1..65535 || bounds.outHeight !in 1..65535) return null
            // PNG normally has no orientation; use the platform parser for
            // supported EXIF-bearing sources without making the decoder rotate.
            val orientation = try {
                resolver.openInputStream(uri)?.use {
                    ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION,1).takeIf { value -> value in 1..8 }
                } ?: 1
            } catch (_: IOException) { 1 } catch (_: IllegalArgumentException) { 1 }
            if (bounds.outMimeType == "image/jpeg") {
                NativeJpegSource.open(context,uri,bounds.outWidth,bounds.outHeight,nativeEnabled)?.let { source ->
                    return RegionSrgbPhoto(null,null,source,orientation,source.width,source.height)
                }
            }
            val input = resolver.openInputStream(uri) ?: throw IOException("无法打开照片")
            try {
                val decoder = BitmapRegionDecoder.newInstance(input,false) ?: run { input.close(); return null }
                return RegionSrgbPhoto(input,decoder,null,orientation,decoder.width,decoder.height)
            } catch (_: IOException) {
                input.close(); return null
            } catch (_: IllegalArgumentException) {
                input.close(); return null
            }
        }
    }
}
