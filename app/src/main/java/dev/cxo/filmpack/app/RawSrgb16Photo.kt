package dev.cxo.filmpack.app

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import android.provider.OpenableColumns
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal object NativeRawBridge {
    init {
        try {
            System.loadLibrary("cxo_raw")
        } catch (error: UnsatisfiedLinkError) {
            throw ExceptionInInitializerError("RAW native decoder unavailable: ${error.message}")
        }
    }

    external fun decode(inputPath: String, outputPath: String, cancellation: RawCancellationProbe): String

    /** Raw camera-linear RGB16 boundary for the independent DxO RAW color pipeline. */
    external fun decodeCamera(inputPath: String, outputPath: String, cancellation: RawCancellationProbe): String

    /** Apple three-channel Linear DNG, developed with its embedded profile; null for other RAWs. */
    external fun decodeAppleProRaw(inputPath: String, outputPath: String, cancellation: RawCancellationProbe): String?

    /** Indigo / DNG 1.7 advanced-config route (RGBTables, ProfileGainTableMap2, semantic
     * masks, ProfileToneCurve). Accepts CFA Bayer and LinearRaw files whose embedded
     * profile carries masked RGBTables or the Bonsai SDR profile name; null for other
     * RAWs. Output cache contract matches decodeAppleProRaw (prophoto_linear_q15). */
    external fun decodeIndigoDng(inputPath: String, outputPath: String, cancellation: RawCancellationProbe): String?

    /** Metadata-only RAW probe for TIFF streams whose provider lost name/MIME. */
    external fun probeRaw(inputPath: String, cancellation: RawCancellationProbe): Boolean

    /** Metadata-only pixel count (max of image and sensor area) for a staged RAW,
     * read from LibRaw's open_file() sizes without unpacking. 0 when unknown. */
    external fun probeRawDimensions(inputPath: String, cancellation: RawCancellationProbe): Long

    /** Largest embedded JPEG preview of a RAW the calibrated pipeline cannot
     * render. Layout: [4-byte LE flip][jpeg bytes]. */
    external fun decodeEmbeddedJpeg(inputPath: String, cancellation: RawCancellationProbe): ByteArray

    /** Deliberate native fault, called only inside the isolated sandbox from
     * androidTest crash-injection. Never reachable from the product UI. */
    external fun nativeCrashForTest()
}

internal class RawCancellationProbe(private val cancelled: () -> Boolean) {
    fun isCancelled(): Boolean = cancelled() || Thread.currentThread().isInterrupted
}

/** Largest frame the native decoders admit: kMaxFramePixels in raw_limits.h,
 * which keeps 64 MP on 32-bit builds and admits 200 MP on LP64. Every pixel
 * becomes six bytes of RGB16 cache, so both caches below are bounded by it. */
private const val MAX_FRAME_PIXELS = 200_000_000L
private const val MAX_RGB_BYTES = MAX_FRAME_PIXELS * 6L

/** Headerless native RGB16LE cache. The source layout is unrotated; export can stream rows. */
internal class RawSrgb16Photo private constructor(
    private val rgbFile: File,
    val width: Int,
    val height: Int,
    val orientation: Int,
    val model: String,
    val rawBps: Int,
    val colorDomain: String,
    internal val metadata: JSONObject,
) : Closeable {
    val displayWidth: Int get() = if (orientation >= 5) height else width
    val displayHeight: Int get() = if (orientation >= 5) width else height

    private val rowBytes = width.toLong() * 6L
    private val file = RandomAccessFile(rgbFile, "r")
    private val bytes = ByteArray(width * 6)
    private val shorts = ShortArray(width * 3)
    private var closed = false

    fun readRows(top: Int, count: Int, dst: ShortArray) {
        check(!closed) { "RAW photo is closed" }
        require(top >= 0 && count > 0 && top.toLong() + count <= height)
        require(dst.size >= width * count * 3)
        file.seek(top.toLong() * rowBytes)
        for (row in 0 until count) {
            file.readFully(bytes)
            var byteIndex = 0
            var shortIndex = row * width * 3
            repeat(width * 3) {
                dst[shortIndex++] = ((bytes[byteIndex].toInt() and 255) or
                    ((bytes[byteIndex + 1].toInt() and 255) shl 8)).toShort()
                byteIndex += 2
            }
        }
    }

    private fun previewInternal(maxEdge: Int, maxPixels: Long, cancelled: () -> Boolean, level: Int?): Bitmap {
        require(colorDomain == "srgb_encoded") { "Linear DNG must pass its RAW rendering pipeline" }
        require(maxEdge > 0 && maxPixels > 0)
        val target = if (level != null) {
            require(level in 0..30 && (width shr level) > 0 && (height shr level) > 0) {
                "Invalid RAW preview level"
            }
            val divisor = 1 shl level
            width / divisor to height / divisor
        } else {
            val edgeScale = minOf(1.0, maxEdge.toDouble() / maxOf(width, height))
            val pixelScale = minOf(1.0, kotlin.math.sqrt(maxPixels.toDouble() / (width.toDouble() * height)))
            val scale = minOf(edgeScale, pixelScale)
            maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
        }
        val outWidth = target.first.coerceAtLeast(1)
        val outHeight = target.second.coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
        val argb = IntArray(outWidth)
        try {
            for (dy in 0 until outHeight) {
                checkCancelled(cancelled)
                val sourceY = (dy.toLong() * height / outHeight).toInt().coerceIn(0, height - 1)
                readRows(sourceY, 1, shorts)
                for (dx in 0 until outWidth) {
                    val sourceX = (dx.toLong() * width / outWidth).toInt().coerceIn(0, width - 1)
                    val index = sourceX * 3
                    val r = (shorts[index].toInt() and 0xffff) ushr 8
                    val g = (shorts[index + 1].toInt() and 0xffff) ushr 8
                    val b = (shorts[index + 2].toInt() and 0xffff) ushr 8
                    argb[dx] = -0x1000000 or (r shl 16) or (g shl 8) or b
                }
                bitmap.setPixels(argb, 0, outWidth, 0, dy, outWidth, 1)
            }
            checkCancelled(cancelled)
            return applyOrientation(bitmap)
        } catch (failure: Throwable) {
            bitmap.recycle()
            throw failure
        }
    }

    fun preview(maxEdge: Int, maxPixels: Long, cancelled: () -> Boolean = { false }, level: Int? = null): Bitmap =
        previewInternal(maxEdge, maxPixels, cancelled, level)

    internal fun applyOrientation(source: Bitmap): Bitmap {
        if (orientation == 1) return source
        val matrix = Matrix()
        when (orientation) {
            2 -> matrix.setScale(-1f, 1f)
            3 -> matrix.setRotate(180f)
            4 -> matrix.setScale(1f, -1f)
            5 -> { matrix.setRotate(90f); matrix.postScale(-1f, 1f) }
            6 -> matrix.setRotate(90f)
            7 -> { matrix.setRotate(-90f); matrix.postScale(-1f, 1f) }
            8 -> matrix.setRotate(-90f)
            else -> return source
        }
        val rotated = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, false)
        if (rotated !== source) source.recycle()
        return rotated
    }

    /** A second handle on the same immutable RGB16 cache. `readRows` owns a
     * file cursor and a byte buffer, so parallel tile workers must not share a
     * handle; a sibling reopens the cache without paying for a native decode. */
    internal fun openSibling(): RawSrgb16Photo = open(rgbFile, metadata)

    override fun close() {
        if (!closed) {
            closed = true
            file.close()
        }
    }

    companion object {
        private fun checkCancelled(cancelled: () -> Boolean) {
            if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("RAW 操作已取消")
        }

        internal fun open(rgbFile: File, metadata: JSONObject): RawSrgb16Photo {
            val width = metadata.getInt("width")
            val height = metadata.getInt("height")
            val orientation = metadata.optInt("orientation", 1).coerceIn(1, 8)
            val rawBps = metadata.getInt("rawBps")
            require(width in 1..65535 && height in 1..65535 && rawBps in 1..16) { "RAW native metadata unsupported" }
            val expected = width.toLong() * height * 6L
            require(expected <= MAX_RGB_BYTES) { "RAW RGB16 cache exceeds the ${MAX_RGB_BYTES / 1_000_000}MB limit" }
            require(rgbFile.isFile && rgbFile.length() == expected) { "RAW RGB16 cache is incomplete" }
            val domain = metadata.optString("colorDomain", "srgb_encoded")
            require(domain == "srgb_encoded" || domain == "prophoto_linear_q15") { "Unsupported RGB16 cache domain" }
            return RawSrgb16Photo(rgbFile, width, height, orientation, metadata.optString("model"), rawBps, domain, metadata)
        }
    }
}

/** Headerless camera-linear RGB16LE cache. It deliberately has no display preview method:
 * camera-domain values must pass the RAW color pipeline before becoming a Bitmap. */
internal class RawCameraLinear16Photo private constructor(
    private val rgbFile: File,
    val width: Int,
    val height: Int,
    val orientation: Int,
    val model: String,
    val make: String,
    val rawBps: Int,
    val black: Int,
    val maximumAfterProcess: Int,
    val dataMaximumAfterProcess: Int,
    val camMul: FloatArray,
    val preMul: FloatArray,
    val cameraLinearScale: Double,
    /** Identifies this immutable decoded cache, including reimports of the same URI. */
    internal val decodeId: String,
    /** Decoder metadata, immutable with the file. Carried so a decimated copy of
     * this grid can be rebuilt and opened under the same guarantees. */
    internal val metadata: JSONObject,
) : Closeable {
    val displayWidth: Int get() = if (orientation >= 5) height else width
    val displayHeight: Int get() = if (orientation >= 5) width else height
    /** The RGB16LE file itself, so an off-path builder can re-open it by path. */
    internal val cacheFile: File get() = rgbFile
    private val rowBytes = width.toLong() * 6L
    private val file = RandomAccessFile(rgbFile, "r")
    private val bytes = ByteArray(width * 6)
    private var closed = false

    fun readRows(top: Int, count: Int, dst: ShortArray) {
        check(!closed) { "RAW camera photo is closed" }
        require(top >= 0 && count > 0 && top.toLong() + count <= height)
        require(dst.size >= width * count * 3)
        file.seek(top.toLong() * rowBytes)
        for (row in 0 until count) {
            file.readFully(bytes)
            var byteIndex = 0
            var shortIndex = row * width * 3
            repeat(width * 3) {
                dst[shortIndex++] = ((bytes[byteIndex].toInt() and 255) or
                    ((bytes[byteIndex + 1].toInt() and 255) shl 8)).toShort()
                byteIndex += 2
            }
        }
    }

    override fun close() {
        if (!closed) { closed = true; file.close() }
    }

    /** Read one column span of a single row. A detail tile covers a few hundred
     * pixels of a 6000 px sensor, so whole rows would pull ~8x the bytes its
     * pixels consume. Same buffer, same single-thread contract as [readRows]:
     * one decoded photo handle is used by one caller at a time. */
    fun readRowWindow(top: Int, left: Int, pixels: Int, dst: ShortArray) {
        check(!closed) { "RAW camera photo is closed" }
        require(top in 0 until height)
        require(left >= 0 && pixels >= 1 && left + pixels <= width)
        require(dst.size >= pixels * 3)
        val windowBytes = pixels * 6
        file.seek(top.toLong() * rowBytes + left.toLong() * 6L)
        file.readFully(bytes, 0, windowBytes)
        var byteIndex = 0
        var shortIndex = 0
        repeat(pixels * 3) {
            dst[shortIndex++] = ((bytes[byteIndex].toInt() and 255) or
                ((bytes[byteIndex + 1].toInt() and 255) shl 8)).toShort()
            byteIndex += 2
        }
    }

    companion object {
        internal fun open(rgbFile: File, metadata: JSONObject): RawCameraLinear16Photo {
            require(metadata.optString("colorDomain") == "camera_linear_rgb16") {
                "Expected camera-linear RGB16 metadata"
            }
            val width = metadata.getInt("width")
            val height = metadata.getInt("height")
            val expected = width.toLong() * height * 6L
            require(width in 1..65535 && height in 1..65535 && expected <= MAX_RGB_BYTES)
            require(rgbFile.isFile && rgbFile.length() == expected) { "RAW camera RGB16 cache is incomplete" }
            val rawBps = metadata.getInt("rawBps")
            val black = metadata.getInt("black")
            val maximum = metadata.getInt("maximumAfterProcess")
            val dataMaximum = metadata.getInt("dataMaximumAfterProcess")
            require(rawBps in 1..16) { "RAW bit depth unsupported" }
            require(black >= 0 && maximum > 0 && dataMaximum > 0) { "RAW level metadata invalid" }
            fun floats(name: String): FloatArray {
                val a = metadata.getJSONArray(name)
                require(a.length() == 4)
                return FloatArray(4) { a.getDouble(it).toFloat().also { value -> require(value.isFinite()) } }
            }
            val cameraLinearScale = when (metadata.optString("cameraLinearEncoding")) {
                "" -> 1.0.also {
                    require(!metadata.has("cameraLinearScale")) { "Missing camera-linear encoding" }
                }
                "wb_max_v2" -> metadata.getDouble("cameraLinearScale").also {
                    require(it.isFinite() && it >= 1.0) { "Invalid camera-linear scale" }
                }
                else -> error("Unsupported camera-linear encoding")
            }
            return RawCameraLinear16Photo(
                rgbFile, width, height, metadata.optInt("orientation", 1).coerceIn(1, 8),
                metadata.optString("model"), metadata.optString("make"), rawBps, black,
                maximum, dataMaximum,
                floats("camMul"), floats("preMul"),
                cameraLinearScale,
                metadata.optString("decodeId", rgbFile.absolutePath),
                metadata,
            )
        }
    }
}

internal class RawPhotoStore(context: Context) : Closeable {
    private val context = context.applicationContext
    private val directory = File(this.context.cacheDir, "raw-srgb16/${UUID.randomUUID()}")
    private val inputFile = File(directory, "source.raw")
    private val rgbFile = File(directory, "image.rgb16le")
    private val metadataFile = File(directory, "image.json")
    /** Decoded camera-linear frames, least-recently-used first. Switching back to
     * a photo opened moments ago is then a file open instead of another ~670 ms
     * native decode. Entries are keyed by provider identity, so in-place edits
     * and reused URIs miss instead of serving stale pixels. */
    private val cameraDirectory = File(directory, "camera")
    private val cameraSlots = LinkedHashMap<String, File>(4, .75f, true)
    private var stagedUri: String? = null
    private var currentUri: String? = null
    private var currentMetadata: JSONObject? = null
    private var closed = false

    init {
        val root = directory.parentFile ?: directory
        if (CLEANED.compareAndSet(false, true)) {
            root.listFiles()?.forEach { child -> if (child.isDirectory) child.deleteRecursively() }
        }
        directory.mkdirs()
    }

    @Synchronized
    fun openIfRaw(uri: Uri, cancelled: () -> Boolean = { false }): RawSrgb16Photo? {
        check(!closed) { "RAW photo store is closed" }
        checkCancelled(cancelled)
        val key = uri.toString()
        if (key == currentUri && currentMetadata?.optString("colorDomain") == "srgb_encoded" && rgbFile.isFile) {
            return RawSrgb16Photo.open(rgbFile, currentMetadata!!)
        }
        clearCurrent(deleteFiles = true)
        val probe = RawCancellationProbe(cancelled)
        try {
            if (!stageRawSource(uri, probe)) return null
            val output = decodeSrgb(cancelled, probe)
            probe.isCancelled().let { if (it) throw CancellationException("RAW 解码已取消") }
            val metadata = JSONObject(output)
            val photo = RawSrgb16Photo.open(rgbFile, metadata)
            metadataFile.writeText(metadata.toString())
            inputFile.delete()
            currentUri = key
            currentMetadata = metadata
            return photo
        } catch (failure: Throwable) {
            clearCurrent(deleteFiles = true)
            inputFile.delete(); rgbFile.delete(); metadataFile.delete()
            throw unavailableDecoder(failure)
        }
    }

    /** Whether the resident decode of [uri] is a profiled linear DNG (Apple ProRAW
     * or Indigo advanced-config). Pure in-memory read: no provider access, no
     * staging, no decode, which is what lets the zoom path ask on every tile
     * request without paying for a metadata pass. A miss simply means the caller
     * must go through [openAppleProRaw] once (which decides and caches) or
     * through the Bayer route. */
    @Synchronized
    fun isAppleProRaw(uri: Uri): Boolean = !closed && uri.toString() == currentUri &&
        rgbFile.isFile && currentMetadata?.optString("colorDomain") == "prophoto_linear_q15"

    /** Explicit profiled DNG route (Apple ProRAW, then Indigo advanced-config),
     * separate from camera-calibrated Bayer RAW. */
    @Synchronized
    fun openAppleProRaw(uri: Uri, cancelled: () -> Boolean = { false }): RawSrgb16Photo? {
        check(!closed) { "RAW photo store is closed" }
        checkCancelled(cancelled)
        val key = uri.toString()
        if (key == currentUri && rgbFile.isFile) {
            return if (currentMetadata?.optString("colorDomain") == "prophoto_linear_q15")
                RawSrgb16Photo.open(rgbFile, currentMetadata!!) else null
        }
        val probe = RawCancellationProbe(cancelled)
        try {
            if (stagedUri != key || !inputFile.isFile) {
                clearCurrent(deleteFiles = true)
                if (!stageRawSource(uri, probe)) return null
                stagedUri = key
            }
            val output = decodeProfiLEDng(probe)
                ?: return null // Keep the staged source for the calibrated RAW decoder.
            checkCancelled(cancelled)
            val metadata = JSONObject(output).put("decodeId", UUID.randomUUID().toString())
            val photo = RawSrgb16Photo.open(rgbFile, metadata)
            metadataFile.writeText(metadata.toString())
            inputFile.delete(); stagedUri = null
            currentUri = key; currentMetadata = metadata
            Log.i("CXOPerf", "Profiled-DNG decoded ${photo.width}x${photo.height} " +
                "renderer=${metadata.optString("renderer", "Adobe DNG SDK 1.7.1")}")
            return photo
        } catch (failure: Throwable) {
            clearCurrent(deleteFiles = true)
            throw unavailableDecoder(failure)
        }
    }

    /** Decode a supported RAW into the explicit camera-linear boundary for the RAW renderer.
     * openIfRaw() is retained for decoder research/tests; product RAW entries do not fall back to it.
     *
     * Several recent decodes are retained (bounded by count and bytes), so the
     * A→B→A pattern in a gallery costs one decode for two photos rather than
     * one per switch. The entry key is the provider identity: a re-import or an
     * in-place edit changes it and misses deliberately. */
    @Synchronized
    fun openCameraIfRaw(uri: Uri, cancelled: () -> Boolean = { false }): RawCameraLinear16Photo? {
        check(!closed) { "RAW photo store is closed" }
        checkCancelled(cancelled)
        val start = SystemClock.elapsedRealtime()
        val key = cameraKey(uri)
        cameraHit(key)?.let { return it }
        val alreadyStaged = stagedUri == uri.toString() && inputFile.isFile
        if (!alreadyStaged) clearCurrent(deleteFiles = true)
        val probe = RawCancellationProbe(cancelled)
        cameraDirectory.mkdirs()
        val image = File(cameraDirectory, "$key.rgb16le")
        val sidecar = File(cameraDirectory, "$key.json")
        val tempImage = File(cameraDirectory, "$key.rgb16le.tmp")
        val tempSidecar = File(cameraDirectory, "$key.json.tmp")
        try {
            if (!alreadyStaged && !stageRawSource(uri, probe)) return null
            val staged = SystemClock.elapsedRealtime()
            // Above 50 MP the LibRaw unpack/develop workspace dominates process
            // memory. Let the UI release resident thumbnail bitmaps before the
            // native allocation starts (mirrors iOS 1.1.2's pre-decode reclaim).
            // The decode itself is the only LibRaw open on this route: the old
            // metadata-only probeRawDimensions() preflight was diagnostics plus
            // one redundant open, and the returned metadata already carries the
            // settled grid size.
            val output = decodeCameraLinear(tempImage, cancelled, probe)
            probe.isCancelled().let { if (it) throw CancellationException("RAW 解码已取消") }
            // Identity doubles as the decode id, so scene statistics survive a
            // reopen of the same untouched file instead of being recomputed.
            val metadata = JSONObject(output).put("decodeId", key)
            tempSidecar.writeText(metadata.toString())
            if (!tempSidecar.renameTo(sidecar)) throw IOException("RAW 解码索引落盘失败")
            if (!tempImage.renameTo(image)) throw IOException("RAW 解码缓存落盘失败")
            inputFile.delete(); stagedUri = null
            val opened = RawCameraLinear16Photo.open(image, metadata)
            registerCamera(key, image)
            Log.i("CXOPerf", "RAW-decode cacheHit=false grid=${opened.width}x${opened.height} stageMs=${staged - start} " +
                "nativeMs=${SystemClock.elapsedRealtime() - staged} elapsedMs=${SystemClock.elapsedRealtime() - start}")
            return opened
        } catch (failure: Throwable) {
            tempImage.delete(); tempSidecar.delete()
            inputFile.delete(); stagedUri = null
            throw unavailableDecoder(failure)
        }
    }

    // ---- RAW decode sandbox dispatch -------------------------------------
    // The isolated :rawsandbox process runs the decoder JNI so a native fault
    // cannot kill the UI. These helpers fall back in-process ONLY when the
    // service is unavailable (not installed / `debug.cxo.sandbox=off`); a
    // service crash is retried by the client and never downgraded to a decode
    // in this process, which would reproduce the same crash here.

    private val sandbox: RawSandboxClient get() = RawSandboxClient.get(context)

    private fun decodeSrgb(cancelled: () -> Boolean, probe: RawCancellationProbe): String {
        if (sandbox.enabled) {
            try {
                return sandbox.decode(RawSandboxService.MODE_SRGB, inputFile, rgbFile, cancelled)
                    ?: throw IOException("RAW sandbox sRGB decoder returned no metadata")
            } catch (_: RawSandboxClient.SandboxUnavailable) {
                // service not usable -> unchanged in-process path
            }
        }
        return NativeRawBridge.decode(inputFile.absolutePath, rgbFile.absolutePath, probe)
    }

    private fun decodeCameraLinear(tempImage: File, cancelled: () -> Boolean,
                                   probe: RawCancellationProbe): String {
        if (sandbox.enabled) {
            try {
                return sandbox.decode(RawSandboxService.MODE_CAMERA, inputFile, tempImage, cancelled)
                    ?: throw IOException("RAW sandbox camera decoder returned no metadata")
            } catch (_: RawSandboxClient.SandboxUnavailable) {
                // in-process fallback
            }
        }
        return NativeRawBridge.decodeCamera(inputFile.absolutePath, tempImage.absolutePath, probe)
    }

    private fun decodeProfiLEDng(probe: RawCancellationProbe): String? {
        if (sandbox.enabled) {
            try {
                sandbox.decode(RawSandboxService.MODE_APPLE_PRORAW, inputFile, rgbFile) { probe.isCancelled() }
                    ?.let { return it }
                sandbox.decode(RawSandboxService.MODE_INDIGO, inputFile, rgbFile) { probe.isCancelled() }
                    ?.let { return it }
                return null
            } catch (_: RawSandboxClient.SandboxUnavailable) {
                // in-process fallback below
            }
        }
        return NativeRawBridge.decodeAppleProRaw(inputFile.absolutePath, rgbFile.absolutePath, probe)
            ?: NativeRawBridge.decodeIndigoDng(inputFile.absolutePath, rgbFile.absolutePath, probe)
    }

    private fun decodeEmbedded(probe: RawCancellationProbe): ByteArray {
        // Deliberately NOT routed through the sandbox: the service stages the
        // input PFD with a full-file copy before LibRaw runs, and unpack_thumb
        // pays that copy for a few hundred KB of embedded JPEG. The library
        // thumbnail path calls this serially per photo right after an import,
        // so a 211 MB medium-format file turned the grid's instant first paint
        // into a seconds-per-photo crawl (regression of 2026-12-18). The
        // extraction itself is the cheapest native call here (no unpack or
        // demosaic), well inside the crash risk the sandbox is meant to contain.
        return NativeRawBridge.decodeEmbeddedJpeg(inputFile.absolutePath, probe)
    }

    private fun probeIsRaw(probe: RawCancellationProbe): Boolean {
        if (sandbox.enabled) {
            try {
                return sandbox.probeRaw(inputFile) { probe.isCancelled() }
            } catch (_: RawSandboxClient.SandboxUnavailable) {
                // in-process fallback
            }
        }
        return NativeRawBridge.probeRaw(inputFile.absolutePath, probe)
    }

    /** A library that failed to load surfaces as an Error from the first call
     * into it, and as a NoClassDefFoundError from every later one. Each route
     * reports that as a visible condition, not a crash. */
    private fun unavailableDecoder(failure: Throwable): Throwable = when (failure) {
        is UnsatisfiedLinkError, is ExceptionInInitializerError, is NoClassDefFoundError ->
            IllegalStateException("RAW native decoder unavailable", failure)
        else -> failure
    }

    /** Cheap identity digest; falls back to a URI-only key when the provider
     * refuses the projection, which still separates photos correctly. */
    private fun cameraKey(uri: Uri): String = try {
        PhotoIdentity.digest(context.contentResolver, uri, CAMERA_SCHEMA)
    } catch (failure: Throwable) {
        "u" + Integer.toHexString(uri.toString().hashCode())
    }

    /** Embedded JPEG preview of a RAW the calibrated pipeline cannot render
     * (missing body profile, monochrome/linear DNG, over-budget pixels, JXL
     * ProRAW). Returns flip (LibRaw orientation, 0..8) and the JPEG bytes, or
     * null when the source does not stage as a RAW or carries no JPEG preview.
     * The staged source is deliberately kept so a follow-up call (thumbnail
     * after editor, export after preview) reuses it instead of re-copying. */
    @Synchronized
    fun openEmbeddedJpeg(uri: Uri, cancelled: () -> Boolean = { false }): Pair<Int, ByteArray>? {
        check(!closed) { "RAW photo store is closed" }
        checkCancelled(cancelled)
        val probe = RawCancellationProbe(cancelled)
        try {
            if (stagedUri != uri.toString() || !inputFile.isFile) {
                clearCurrent(deleteFiles = true)
                if (!stageRawSource(uri, probe)) return null
                stagedUri = uri.toString()
            }
            val blob = decodeEmbedded(probe)
            checkCancelled(cancelled)
            if (blob.size < 5) return null
            var flip = 0
            for (i in 0..3) flip = flip or ((blob[i].toInt() and 255) shl (8 * i))
            return flip.coerceIn(0, 8) to blob.copyOfRange(4, blob.size)
        } catch (failure: Throwable) {
            clearCurrent(deleteFiles = true)
            throw unavailableDecoder(failure)
        }
    }

    private fun cameraHit(key: String): RawCameraLinear16Photo? {
        val image = cameraSlots[key] ?: return null
        val sidecar = File(cameraDirectory, "$key.json")
        if (!image.isFile || !sidecar.isFile) {
            cameraSlots.remove(key); image.delete(); sidecar.delete(); return null
        }
        return try {
            val metadata = JSONObject(sidecar.readText())
            RawCameraLinear16Photo.open(image, metadata).also {
                Log.i("CXOPerf", "RAW-decode cacheHit=true key=${key.take(8)} grid=${it.width}x${it.height}")
            }
        } catch (failure: Throwable) {
            Log.w("CXOPerf", "RAW-decode cacheBroken ${failure.message}")
            cameraSlots.remove(key); image.delete(); sidecar.delete(); null
        }
    }

    /** Keeps the last few decodes, oldest evicted first, under both a slot count
     * and a byte budget: a 24 MP frame is 144 MB, so three slots alone would be
     * 432 MB of cacheDir on a phone that must also hold an export. */
    private fun registerCamera(key: String, image: File) {
        cameraSlots[key] = image
        fun bytes(): Long = cameraSlots.values.sumOf { it.length() }
        while (cameraSlots.size > MAX_SLOTS || (cameraSlots.size > 1 && bytes() > MAX_BYTES)) {
            val eldest = cameraSlots.entries.first()
            eldest.value.delete()
            File(cameraDirectory, "${eldest.key}.json").delete()
            cameraSlots.remove(eldest.key)
        }
        Log.i("CXOPerf", "RAW-decode slots=${cameraSlots.size} bytes=${bytes()}")
    }

    @Synchronized
    private fun copySource(uri: Uri, probe: RawCancellationProbe) {
        val resolver = context.contentResolver
        val input = resolver.openInputStream(uri) ?: throw IOException("无法读取 RAW 文件")
        input.use { source ->
            FileOutputStream(inputFile).use { output ->
                val buffer = ByteArray(512 * 1024)
                var total = 0L
                while (true) {
                    if (probe.isCancelled()) throw CancellationException("RAW 导入已取消")
                    val count = source.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_INPUT_BYTES) throw IOException("RAW 文件超过 256MB 限制")
                    output.write(buffer, 0, count)
                }
            }
        }
    }

    /** Use provider identity as a hint, never as proof that a TIFF is rendered RGB.
     * Unknown TIFF streams are probed by LibRaw metadata before Android may decode
     * them, so opaque document names cannot silently select an embedded JPEG.
     */
    private fun stageRawSource(uri: Uri, probe: RawCancellationProbe): Boolean {
        val input = context.contentResolver.openInputStream(uri) ?: return false
        val header = ByteArray(12)
        val count = input.use { stream ->
            var offset = 0
            while (offset < header.size) {
                if (probe.isCancelled()) throw CancellationException("RAW 导入已取消")
                val n = stream.read(header, offset, header.size - offset)
                if (n < 0) break
                if (n == 0) {
                    val one = stream.read()
                    if (one < 0) break
                    header[offset++] = one.toByte()
                } else offset += n
            }
            offset
        }
        if (count < 4) return false
        // A rendered JPEG/PNG remains RGB even if its filename has a RAW suffix.
        if ((header[0] == 0xff.toByte() && header[1] == 0xd8.toByte()) ||
            header.copyOfRange(0, 4).contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47))) return false
        val prefix = header.copyOfRange(0, 4)
        val rw2 = prefix.contentEquals(byteArrayOf(0x49, 0x49, 0x55, 0))
        val tiff = prefix.contentEquals(byteArrayOf(0x49, 0x49, 0x2a, 0)) ||
            prefix.contentEquals(byteArrayOf(0x4d, 0x4d, 0, 0x2a))
        val declaredRaw = rw2 || hasRawIdentity(uri)
        if (!tiff && !declaredRaw) return false
        if (declaredRaw) checkCapacity()
        copySource(uri, probe)
        if (!declaredRaw && !probeIsRaw(probe)) {
            inputFile.delete()
            return false
        }
        if (!declaredRaw) checkCapacity()
        return true
    }

    private fun hasRawIdentity(uri: Uri): Boolean {
        val resolver = context.contentResolver
        val name = if (uri.scheme == "content") {
            try {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
                }
            } catch (_: Exception) { null }
        } else uri.lastPathSegment
        fun rawName(value: String?): Boolean = value != null &&
            RAW_EXTENSIONS.any { value.endsWith(it, ignoreCase = true) }
        if (rawName(name) || rawName(uri.lastPathSegment)) return true
        val mime = try { resolver.getType(uri) } catch (_: Exception) { null }
        return RAW_MIME_TYPES.any { it.equals(mime, ignoreCase = true) }
    }

    private fun checkCapacity() {
        val stat = android.os.StatFs(directory.absolutePath)
        require(stat.availableBytes >= MIN_FREE_BYTES) { "存储空间不足，RAW 解码至少需要约 1GB 可用空间" }
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(memory)
        require(memory.availMem >= MIN_FREE_BYTES) { "可用内存不足，RAW 解码至少需要约 1GB" }
    }

    private fun clearCurrent(deleteFiles: Boolean) {
        stagedUri = null
        currentUri = null
        currentMetadata = null
        if (deleteFiles) {
            inputFile.delete(); rgbFile.delete(); metadataFile.delete()
        }
    }

    /** A new import must reread the provider, even when its URI was reused. */
    @Synchronized
    fun invalidate() {
        check(!closed) { "RAW photo store is closed" }
        clearCurrent(deleteFiles = true)
        cameraSlots.clear()
        cameraDirectory.listFiles()?.forEach { it.delete() }
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("RAW 操作已取消")
    }

    @Synchronized
    override fun close() {
        if (!closed) {
            closed = true
            clearCurrent(deleteFiles = true)
            cameraSlots.clear()
            directory.deleteRecursively()
        }
    }

    companion object {
        // Identity hints only. LibRaw validates the full file and the decoder
        // enforces its sensor/size limits; this list is not a camera acceptance list.
        private val RAW_EXTENSIONS = listOf(
            ".rw2", ".arw", ".nef", ".dng", ".nrw", ".cr2", ".cr3", ".crw", ".raf",
            ".orf", ".pef", ".srw", ".sr2", ".srf", ".rwl", ".3fr", ".fff", ".iiq",
            ".mos", ".mrw", ".x3f", ".raw", ".erf", ".kdc", ".dcr", ".gpr",
        )
        private val RAW_MIME_TYPES = listOf(
            "image/x-panasonic-rw2", "image/x-sony-arw", "image/x-nikon-nef", "image/x-nikon-nrw",
            "image/x-adobe-dng", "image/dng", "image/x-canon-cr2", "image/x-canon-cr3",
            "image/x-canon-crw", "image/x-fuji-raf", "image/x-olympus-orf", "image/x-pentax-pef",
            "image/x-samsung-srw", "image/x-raw", "image/x-dcraw",
        )
        private val CLEANED = AtomicBoolean(false)
        private const val MAX_INPUT_BYTES = 256L * 1024L * 1024L
        private const val MIN_FREE_BYTES = 1L * 1024L * 1024L * 1024L
        private const val CAMERA_SCHEMA = "raw-camera-v1"
        /** Three recent frames, but never more than ~400 MB: at 24 MP one frame
         * is 144 MB, so the byte budget usually settles on two; one 64 MP
         * frame (384 MB) still fits and evicts the rest. The budget applies
         * only while more than one frame is cached, so a medium-format frame
         * above it (600 MB at 100 MP) is kept on its own: such a frame is
         * bounded by MAX_RGB_BYTES, not by this pool. */
        private const val MAX_SLOTS = 3
        private const val MAX_BYTES = 400L * 1024L * 1024L
    }
}
