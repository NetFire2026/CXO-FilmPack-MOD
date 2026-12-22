package dev.cxo.filmpack.app

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.StatFs
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.UUID
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Platform HEIF decode for preview, grain and export (MP7).
 *
 * The platform decoder applies the container rotation (`irot`) itself, so every
 * bitmap returned here is already in display orientation. Callers must treat
 * the source EXIF orientation as 1 and must never rotate a second time; the
 * source EXIF block is still read from the original URI by [ExportExif].
 *
 * Direct paths (no temporary JPEG):
 * - [decodeTarget]  preview / plain bitmap at a bounded target size;
 * - [probe]         header-only dimensions, no pixels decoded;
 * - [decodeLevel]   grain preview at an explicit 0..2 level grid;
 * - [openRows]      full-size display-oriented rows for streaming export.
 *
 * [normalize] (the pre-MP7 full-size q100 JPEG cache bridge) is retained for
 * compatibility and diagnostics, but the editor and export pipeline no longer
 * call it.
 */
internal class HeifJpegStore(private val context: Context) : AutoCloseable {
    private val directory = File(context.cacheDir, "heif-jpeg/${UUID.randomUUID()}")
    init {
        val root = requireNotNull(directory.parentFile)
        if (CLEANED.compareAndSet(false, true)) root.listFiles()?.forEach { it.deleteRecursively() }
        check(directory.mkdirs()) { "无法创建HEIC缓存目录" }
    }
    private var sourceKey: String? = null
    private var cached: File? = null

    /** Display-oriented dimensions reported by the platform decoder (rotation applied). */
    internal data class Header(val width: Int, val height: Int)

    /** A decoded grain-preview grid at [level] plus the full source geometry. */
    internal class DecodedGrain(
        val bitmap: Bitmap, val sourceWidth: Int, val sourceHeight: Int, val level: Int,
    )

    /** Inspect the actual ftyp box; names/MIME must never route a renamed RAW around admission. */
    internal fun isHeif(uri: Uri): Boolean {
        val header = ByteArray(4096)
        val count = context.contentResolver.openInputStream(uri)?.use { input ->
            var read = 0
            while (read < header.size) {
                val amount = input.read(header, read, header.size - read)
                if (amount < 0) break
                if (amount == 0) {
                    val one = input.read()
                    if (one < 0) break
                    header[read++] = one.toByte()
                } else read += amount
            }
            read
        } ?: throw IOException("无法读取照片")
        if (count < 16 || String(header, 4, 4, Charsets.US_ASCII) != "ftyp") return false
        val boxSize = ByteBuffer.wrap(header, 0, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
        if (boxSize !in 16L..4096L || boxSize > count || (boxSize - 16) % 4 != 0L) return false
        val brands = mutableSetOf(String(header, 8, 4, Charsets.US_ASCII))
        var offset = 16
        while (offset + 4 <= boxSize) {
            brands.add(String(header, offset, 4, Charsets.US_ASCII)); offset += 4
        }
        return brands.none { it == "avif" || it == "avis" } &&
            brands.any { it in HEIF_BRANDS }
    }

    /** Header-only dimensions for a HEIF source (null for anything else). No pixels are decoded. */
    @Synchronized fun probe(uri: Uri, cancelled: () -> Boolean): Header? {
        checkCancelled(cancelled)
        if (uri == cached?.let(Uri::fromFile)) return null
        if (!isHeif(uri)) return null
        requireSdk()
        var header: Header? = null
        try {
            decodeInto(uri, cancelled) { _, info ->
                val width = info.size.width; val height = info.size.height
                gateSource(width, height)
                header = Header(width, height)
                throw ProbeAbort()
            }
        } catch (_: ProbeAbort) {
        }
        return header
    }

    /** Bounded preview decode directly at the target size (MP7: no full-size JPEG bridge). */
    @Synchronized fun decodeTarget(uri: Uri, maxEdge: Int, maxPixels: Long, cancelled: () -> Boolean): Bitmap? {
        checkCancelled(cancelled)
        if (uri == cached?.let(Uri::fromFile)) return null
        if (!isHeif(uri)) return null
        requireSdk()
        var resized = false
        val bitmap = decodeInto(uri, cancelled) { decoder, info ->
            val sourceWidth = info.size.width; val sourceHeight = info.size.height
            gateSource(sourceWidth, sourceHeight)
            val scale = minOf(1.0, maxEdge.toDouble() / maxOf(sourceWidth, sourceHeight),
                sqrt(maxPixels.toDouble() / (sourceWidth.toLong() * sourceHeight)))
            val targetWidth = maxOf(1, (sourceWidth * scale).roundToInt())
            val targetHeight = maxOf(1, (sourceHeight * scale).roundToInt())
            resized = targetWidth != sourceWidth || targetHeight != sourceHeight
            gateMemory(targetWidth.toLong() * targetHeight)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            if (resized) decoder.setTargetSize(targetWidth, targetHeight)
        }
        return bitmap.ensureArgb()
    }

    /** Grain preview at an explicit 0..2 level grid; the returned geometry is display-oriented. */
    @Synchronized fun decodeLevel(uri: Uri, maxEdge: Int, maxPixels: Long,
                                  cancelled: () -> Boolean): DecodedGrain? {
        checkCancelled(cancelled)
        if (uri == cached?.let(Uri::fromFile)) return null
        if (!isHeif(uri)) return null
        requireSdk()
        var sourceWidth = 0; var sourceHeight = 0; var level = 0; var targetWidth = 0; var targetHeight = 0
        val bitmap = decodeInto(uri, cancelled) { decoder, info ->
            sourceWidth = info.size.width; sourceHeight = info.size.height
            gateSource(sourceWidth, sourceHeight)
            level = (0..2).firstOrNull { scale ->
                val w = sourceWidth shr scale; val h = sourceHeight shr scale
                w > 0 && h > 0 && maxOf(w, h) <= maxEdge && w.toLong() * h <= maxPixels
            } ?: throw IllegalArgumentException("照片需要尚未支持的颗粒预览级别")
            targetWidth = sourceWidth shr level; targetHeight = sourceHeight shr level
            gateMemory(targetWidth.toLong() * targetHeight)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            decoder.setTargetSize(targetWidth, targetHeight)
        }
        var result = bitmap
        if (result.width != targetWidth || result.height != targetHeight) {
            val scaled = Bitmap.createScaledBitmap(result, targetWidth, targetHeight, true)
            if (scaled !== result) result.recycle()
            result = scaled
        }
        return DecodedGrain(result.ensureArgb(), sourceWidth, sourceHeight, level)
    }

    /** Full-size display-oriented rows for the streaming export path. */
    @Synchronized fun openRows(uri: Uri, cancelled: () -> Boolean): SrgbRowSource? {
        checkCancelled(cancelled)
        if (uri == cached?.let(Uri::fromFile)) return null
        if (!isHeif(uri)) return null
        requireSdk()
        // Streaming export keeps the established full-size memory/disk budget
        // (12 bytes/pixel free RAM + 64 MB, 4 bytes/pixel cache headroom).
        val bitmap = decodeInto(uri, cancelled) { decoder, info ->
            val width = info.size.width; val height = info.size.height
            gateSource(width, height)
            gateMemory(width.toLong() * height)
            require(StatFs(context.cacheDir.path).availableBytes >=
                width.toLong() * height * 4 + 32L * 1024 * 1024) { "缓存空间不足，无法转换HEIC" }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }.ensureArgb()
        return HeicRowSource(bitmap)
    }

    /** Pre-MP7 bridge: full-size q100 sRGB JPEG cache. Kept for compatibility tests only. */
    @Synchronized fun normalize(uri: Uri, cancelled: () -> Boolean): Uri? {
        checkCancelled(cancelled)
        if (uri == cached?.let(Uri::fromFile)) return null
        if (sourceKey == uri.toString() && cached?.isFile == true) return Uri.fromFile(cached)
        if (!isHeif(uri)) return null
        requireSdk()
        invalidate()
        checkCancelled(cancelled)
        val bitmap = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                checkCancelled(cancelled)
                gateSource(info.size.width, info.size.height)
                gateMemory(info.size.width.toLong() * info.size.height)
                require(StatFs(context.cacheDir.path).availableBytes >=
                    info.size.width.toLong() * info.size.height * 4 + 32L * 1024 * 1024) {
                    "缓存空间不足，无法转换HEIC"
                }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            }
        } catch (failure: OutOfMemoryError) {
            throw IOException("HEIC解码内存不足，请关闭其它应用后重试", failure)
        } catch (failure: IOException) {
            throw IOException("系统无法按原尺寸解码这张HEIC，请先转换为JPEG或PNG后导入", failure)
        }
        try {
            checkCancelled(cancelled)
            val file = File.createTempFile("cxo-heif-", ".jpg", directory)
            try {
                file.outputStream().buffered().use { output ->
                    ExportImageWriter.write(output, bitmap.width, bitmap.height,
                        settings = ExportSettings(jpegQuality = 100), cancelled = cancelled) { top, count, argb ->
                        bitmap.getPixels(argb, 0, bitmap.width, 0, top, bitmap.width, count)
                    }
                }
                checkCancelled(cancelled)
                cached = file; sourceKey = uri.toString()
                return Uri.fromFile(file)
            } catch (failure: Throwable) { file.delete(); throw failure }
        } finally { bitmap.recycle() }
    }

    /** Called for a fresh picker import even if its provider reuses the same URI. */
    @Synchronized fun invalidate() { cached?.delete(); cached = null; sourceKey = null }
    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("已取消")
    }
    override fun close() { invalidate(); directory.delete() }

    private fun requireSdk() {
        if (Build.VERSION.SDK_INT < 28) throw IOException("HEIC处理需要Android 9或以上及系统HEIC解码器")
    }

    private fun gateSource(width: Int, height: Int) {
        val pixels = width.toLong() * height
        require(pixels in 1..MAX_PIXELS && width <= MAX_EDGE && height <= MAX_EDGE) {
            "HEIC照片超过8000万像素或尺寸限制"
        }
    }

    private fun gateMemory(pixels: Long) {
        val memory = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memory)
        require(!memory.lowMemory && memory.availMem >= pixels * 12 + 64L * 1024 * 1024) {
            "可用内存不足，无法按原尺寸转换HEIC，请关闭其它应用后重试"
        }
    }

    /** Shared platform decode entry with the established error wording. */
    private fun decodeInto(uri: Uri, cancelled: () -> Boolean,
                           configure: (ImageDecoder, ImageDecoder.ImageInfo) -> Unit): Bitmap {
        try {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                checkCancelled(cancelled)
                configure(decoder, info)
            }
        } catch (failure: OutOfMemoryError) {
            throw IOException("HEIC解码内存不足，请关闭其它应用后重试", failure)
        } catch (failure: IOException) {
            throw IOException("系统无法按原尺寸解码这张HEIC，请先转换为JPEG或PNG后导入", failure)
        }
    }

    private fun Bitmap.ensureArgb(): Bitmap {
        if (config == Bitmap.Config.ARGB_8888) return this
        val copy = copy(Bitmap.Config.ARGB_8888, false)
            ?: run { recycle(); throw IOException("无法创建照片工作缓冲区") }
        recycle()
        return copy
    }

    /** Display-oriented full-size rows backed by the decoded frame. */
    private class HeicRowSource(private val bitmap: Bitmap) : SrgbRowSource {
        override val orientation: Int get() = 1
        override val width: Int get() = bitmap.width
        override val height: Int get() = bitmap.height
        override fun readRows(top: Int, count: Int, argb: IntArray) {
            require(top >= 0 && count > 0 && top + count <= height &&
                argb.size.toLong() >= width.toLong() * count) { "HEIC row batch out of bounds" }
            bitmap.getPixels(argb, 0, width, 0, top, width, count)
        }
        override fun close() { bitmap.recycle() }
    }

    /** Aborts the header-only probe before any pixels are decoded. */
    private class ProbeAbort : RuntimeException("heif header probe")

    companion object {
        private val CLEANED = AtomicBoolean()
        private const val MAX_PIXELS = 80_000_000L
        private const val MAX_EDGE = 65500
        private val HEIF_BRANDS = setOf("heic", "heix", "hevc", "hevx", "heim", "heis", "hevm", "hevs", "mif1", "msf1")
    }
}
