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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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

    /** Project Indigo / Adobe-profiled non-Apple three-channel Linear DNG; null for other RAWs. */
    external fun decodeIndigoLinearDng(inputPath: String, outputPath: String, cancellation: RawCancellationProbe): String?

    /** Metadata-only RAW probe for TIFF streams whose provider lost name/MIME. */
    external fun probeRaw(inputPath: String, cancellation: RawCancellationProbe): Boolean

    /** TrueLinearDNG core (truelinear/): 12-tap scene-linear reconstruction over a
     * decoded RGB16LE cache. Returns JSON `{width,height,backend,ms}` or throws. */
    external fun trueLinearRender(
        inputPath: String,
        width: Int,
        height: Int,
        domain: String,
        outputPath: String,
        mp: Int,
        stage: Int,
        diffusion: Float,
        glow: Float,
        halation: Float,
        mild: Boolean,
        cubePath: String?,
        encodedSrgbLut: Boolean,
        backend: Int,
        cancellation: RawCancellationProbe,
    ): String?

    external fun trueLinearVulkanAvailable(): Boolean
    external fun trueLinearVulkanDevice(): String

    /** Metadata-only pixel count (max of image and sensor area) for a staged RAW,
     * read from LibRaw's open_file() sizes without unpacking. 0 when unknown. */
    external fun probeRawDimensions(inputPath: String, cancellation: RawCancellationProbe): Long

    /** Largest embedded JPEG preview of a RAW the calibrated pipeline cannot
     * render. Layout: [4-byte LE flip][jpeg bytes]. */
    external fun decodeEmbeddedJpeg(inputPath: String, cancellation: RawCancellationProbe): ByteArray

    /** Deliberate native fault, called only inside the isolated sandbox from
     * androidTest crash-injection. Never reachable from the product UI. */
    external fun nativeCrashForTest()

    /** L18 diagnostic: FlashRaw fallback handles abandoned instead of closed. */
    external fun nativeAbandonedHandleCount(): Long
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
    /** The RGB16LE file itself, so the TrueLinear bridge can read the cache by path. */
    internal val cacheFile: File get() = rgbFile
    val displayWidth: Int get() = if (orientation >= 5) height else width
    val displayHeight: Int get() = if (orientation >= 5) width else height

    private val rowBytes = width.toLong() * 6L
    private val file = RandomAccessFile(rgbFile, "r")
    private val bytes = ByteArray(width * 6)
    private val shorts = ShortArray(width * 3)
    /** MP4: one batch get per row instead of a per-sample byte loop. The cache
     * is headerless RGB16LE, so a little-endian short view is the exact same
     * value the loop produced (low byte | high byte << 8). */
    private val shortView = java.nio.ByteBuffer.wrap(bytes)
        .order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    private var closed = false
    /** A profiled keyed slot may be evicted while a zoom worker still holds a
     * sibling handle. Mirror the camera grid's lease so unlink is deferred to
     * the last close instead of breaking a re-open by path. */
    private val openPath = rgbFile.absolutePath

    init {
        openCounts.computeIfAbsent(openPath) { AtomicInteger(0) }.incrementAndGet()
    }

    /** Independent descriptor for the native scene sampler: its pread64 reads
     * do not disturb this handle's RandomAccessFile position. */
    internal fun duplicateForStatistics() = android.os.ParcelFileDescriptor.dup(file.fd)

    fun readRows(top: Int, count: Int, dst: ShortArray) {
        check(!closed) { "RAW photo is closed" }
        require(top >= 0 && count > 0 && top.toLong() + count <= height)
        require(dst.size.toLong() >= width.toLong() * count * 3L)
        file.seek(top.toLong() * rowBytes)
        for (row in 0 until count) {
            file.readFully(bytes)
            shortView.clear()
            shortView.get(dst, row * width * 3, width * 3)
        }
    }

    /** P10: column-window read on the sRGB bridge handle (mirrors
     * RawCameraLinear16Photo.readRowWindow). Same single-thread contract as
     * [readRows]. */
    fun readRowWindow(top: Int, left: Int, pixels: Int, dst: ShortArray) {
        check(!closed) { "RAW photo is closed" }
        require(top in 0 until height)
        require(left >= 0 && pixels >= 1 && left.toLong() + pixels <= width)
        require(dst.size.toLong() >= pixels.toLong() * 3L)
        val windowBytes = pixels * 6
        file.seek(top.toLong() * rowBytes + left.toLong() * 6L)
        file.readFully(bytes, 0, windowBytes)
        shortView.position(0)
        shortView.get(dst, 0, pixels * 3)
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
            synchronized(evictionLock) {
                val remaining = openCounts[openPath]?.decrementAndGet() ?: 0
                if (remaining <= 0) {
                    openCounts.remove(openPath)
                    pendingEviction.remove(openPath)?.let { sidecar ->
                        runCatching { File(openPath).delete() }
                        runCatching { sidecar.delete() }
                    }
                }
            }
        }
    }

    companion object {
        /** Live handles by cache path; unlink is deferred until the last one closes
         * (see RawCameraLinear16Photo for the same contract). */
        private val openCounts = ConcurrentHashMap<String, AtomicInteger>()
        private val pendingEviction = ConcurrentHashMap<String, File>()
        /** L14: guards the open/markForEviction/close counter transitions. */
        private val evictionLock = Any()

        internal fun markForEviction(image: File, sidecar: File) {
            val path = image.absolutePath
            synchronized(evictionLock) {
                if ((openCounts[path]?.get() ?: 0) == 0) {
                    image.delete()
                    sidecar.delete()
                } else {
                    pendingEviction[path] = sidecar
                    Log.i("CXOPerf", "ProRAW-decode eviction deferred path=${path.takeLast(24)}")
                }
            }
        }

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
            val domain = metadata.optString("colorDomain", "srgb_encoded")
            val allowIndigoDomain = domain == "indigo_linear_srgb" && ExperimentalLab.isAvailable
            require(domain == "srgb_encoded" || domain == "prophoto_linear_q15" || allowIndigoDomain) {
                "Unsupported RGB16 cache domain"
            }
            // L14: register the handle and open the file under the same lock
            // markForEviction() and close() use. Without it, a concurrent
            // eviction could see zero handles, then this constructor's
            // increment could land after the check and leave the evicted file
            // open (or the eviction could unlink it between check and open).
            return synchronized(evictionLock) {
                require(rgbFile.isFile && rgbFile.length() == expected) { "RAW RGB16 cache is incomplete" }
                RawSrgb16Photo(rgbFile, width, height, orientation, metadata.optString("model"), rawBps, domain, metadata)
            }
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
    /** MP4: a little-endian short view of the row buffer; one bulk get per row
     * replaces the per-sample byte loop with identical values. */
    private val shortView = java.nio.ByteBuffer.wrap(bytes)
        .order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    private var closed = false
    private val openPath = rgbFile.absolutePath

    init {
        openCounts.computeIfAbsent(openPath) { AtomicInteger(0) }.incrementAndGet()
    }

    /** Independent descriptor for the native scene sampler: its pread64 reads
     * do not disturb this handle's RandomAccessFile position. */
    internal fun duplicateForStatistics() = android.os.ParcelFileDescriptor.dup(file.fd)

    fun readRows(top: Int, count: Int, dst: ShortArray) {
        check(!closed) { "RAW camera photo is closed" }
        require(top >= 0 && count > 0 && top.toLong() + count <= height)
        require(dst.size.toLong() >= width.toLong() * count * 3L)
        file.seek(top.toLong() * rowBytes)
        for (row in 0 until count) {
            file.readFully(bytes)
            shortView.clear()
            shortView.get(dst, row * width * 3, width * 3)
        }
    }

    override fun close() {
        if (!closed) {
            closed = true
            file.close()
            synchronized(evictionLock) {
                val remaining = openCounts[openPath]?.decrementAndGet() ?: 0
                if (remaining <= 0) {
                    openCounts.remove(openPath)
                    // A lease may have deferred eviction of this very file; finish
                    // it now that no reader can still seek/follow the old path.
                    pendingEviction.remove(openPath)?.let { sidecar ->
                        runCatching { rgbFile.delete() }
                        runCatching { sidecar.delete() }
                    }
                }
            }
        }
    }

    /** Read one column span of a single row. A detail tile covers a few hundred
     * pixels of a 6000 px sensor, so whole rows would pull ~8x the bytes its
     * pixels consume. Same buffer, same single-thread contract as [readRows]:
     * one decoded photo handle is used by one caller at a time. */
    fun readRowWindow(top: Int, left: Int, pixels: Int, dst: ShortArray) {
        check(!closed) { "RAW camera photo is closed" }
        require(top in 0 until height)
        require(left >= 0 && pixels >= 1 && left.toLong() + pixels <= width)
        require(dst.size.toLong() >= pixels.toLong() * 3L)
        val windowBytes = pixels * 6
        file.seek(top.toLong() * rowBytes + left.toLong() * 6L)
        file.readFully(bytes, 0, windowBytes)
        shortView.position(0)
        shortView.get(dst, 0, pixels * 3)
    }

    companion object {
        /**
         * Live handles by cache path. Eviction may unlink a file that still has
         * an open reader (the fd stays valid), but a later re-open by path must
         * not succeed against a half-retired entry, so the deletion is deferred
         * until the last handle closes. Several handles can exist for one file
         * (a cache hit opens a fresh instance), hence the counter.
         */
        private val openCounts = ConcurrentHashMap<String, AtomicInteger>()
        private val pendingEviction = ConcurrentHashMap<String, File>()
        /** L14: guards the open/markForEviction/close counter transitions. */
        private val evictionLock = Any()

        internal fun markForEviction(image: File, sidecar: File) {
            val path = image.absolutePath
            synchronized(evictionLock) {
                if ((openCounts[path]?.get() ?: 0) == 0) {
                    image.delete()
                    sidecar.delete()
                } else {
                    pendingEviction[path] = sidecar
                    Log.i("CXOPerf", "RAW-decode eviction deferred path=${path.takeLast(24)}")
                }
            }
        }

        internal fun open(rgbFile: File, metadata: JSONObject): RawCameraLinear16Photo {
            require(metadata.optString("colorDomain") == "camera_linear_rgb16") {
                "Expected camera-linear RGB16 metadata"
            }
            val width = metadata.getInt("width")
            val height = metadata.getInt("height")
            val expected = width.toLong() * height * 6L
            require(width in 1..65535 && height in 1..65535 && expected <= MAX_RGB_BYTES)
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
            // L14: same lock as markForEviction()/close() so the handle count
            // transition and the file open are atomic with respect to eviction.
            return synchronized(evictionLock) {
                require(rgbFile.isFile && rgbFile.length() == expected) { "RAW camera RGB16 cache is incomplete" }
                RawCameraLinear16Photo(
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
    /** Profiled linear DNGs (Apple ProRAW / Indigo) share the single-slot
     * rgbFile during native decode, then publish a named keyed copy here so
     * A→B→A gallery swipes reopen the cache instead of re-running the ~1.5 s
     * full-frame DNG build. Same identity/budget rules as cameraSlots. */
    private val profiledDirectory = File(directory, "profiled")
    private val profiledSlots = LinkedHashMap<String, File>(4, .75f, true)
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
            checkCapacityForStagedRaw(probe)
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
        currentMetadata?.optString("colorDomain") == "prophoto_linear_q15"

    /** A named keyed copy, so a swipe back reopens the ~1.5 s DNG build's output
     * instead of paying for it again. Same deferred-unlink contract as the
     * camera grid: a stale sidecar/raster pair is dropped and rebuilt. */
    private fun profiledHit(key: String): RawSrgb16Photo? {
        val image = profiledSlots[key] ?: return null
        val sidecar = File(profiledDirectory, "$key.json")
        if (!image.isFile || !sidecar.isFile) {
            profiledSlots.remove(key); image.delete(); sidecar.delete(); return null
        }
        return try {
            val metadata = JSONObject(sidecar.readText())
            require(metadata.optString("colorDomain") == "prophoto_linear_q15") {
                "Profiled cache holds a different domain"
            }
            RawSrgb16Photo.open(image, metadata).also {
                Log.i("CXOPerf", "ProRAW-decode cacheHit=true key=${key.take(8)} grid=${it.width}x${it.height}")
            }
        } catch (failure: Throwable) {
            Log.w("CXOPerf", "ProRAW-decode cacheBroken ${failure.message}")
            profiledSlots.remove(key); image.delete(); sidecar.delete(); null
        }
    }

    /** Explicit profiled DNG route (Apple ProRAW, then Indigo advanced-config),
     * separate from camera-calibrated Bayer RAW. */
    @Synchronized
    fun openAppleProRaw(uri: Uri, cancelled: () -> Boolean = { false }): RawSrgb16Photo? {
        check(!closed) { "RAW photo store is closed" }
        checkCancelled(cancelled)
        val uriKey = uri.toString()
        val key = cameraKey(uri)
        profiledHit(key)?.let { hit ->
            currentUri = uriKey; currentMetadata = hit.metadata
            return hit
        }
        // MP2: a photo already decoded through the calibrated Bayer route is
        // known not to be Apple ProRAW/Indigo (those return non-null before the
        // camera route is ever tried). Skip staging + the DNG profile probe so
        // a prefetched RAW is not re-staged just to be rejected again.
        if (cameraSlots[key]?.let { image ->
                image.isFile && File(cameraDirectory, "$key.json").isFile
            } == true) return null
        val probe = RawCancellationProbe(cancelled)
        try {
            if (stagedUri != uriKey || !inputFile.isFile) {
                clearCurrent(deleteFiles = true)
                if (!stageRawSource(uri, probe)) return null
                stagedUri = uriKey
            }
            checkCapacityForStagedRaw(probe)
            val output = decodeProfiLEDng(probe)
                ?: return null // Keep the staged source for the calibrated RAW decoder.
            checkCancelled(cancelled)
            val metadata = JSONObject(output).put("decodeId", UUID.randomUUID().toString())
            profiledDirectory.mkdirs()
            val image = File(profiledDirectory, "$key.rgb16le")
            val sidecar = File(profiledDirectory, "$key.json")
            val tempImage = File(profiledDirectory, "$key.rgb16le.tmp")
            val tempSidecar = File(profiledDirectory, "$key.json.tmp")
            try {
                // Native wrote the single-slot file; rename is atomic on the same
                // filesystem, so publishing a 292 MB frame costs no copy. Raster
                // first, sidecar second: a crash never leaves "new index / old raster".
                if (!rgbFile.renameTo(tempImage)) throw IOException("ProRAW 缓存落盘失败")
                tempSidecar.writeText(metadata.toString())
                if (!tempImage.renameTo(image)) throw IOException("ProRAW 栅格提交失败")
                if (!tempSidecar.renameTo(sidecar)) {
                    image.delete()
                    throw IOException("ProRAW 索引提交失败")
                }
            } finally {
                tempImage.delete(); tempSidecar.delete()
            }
            inputFile.delete(); stagedUri = null
            val photo = RawSrgb16Photo.open(image, metadata)
            registerProfiled(key, image)
            currentUri = uriKey; currentMetadata = metadata
            Log.i("CXOPerf", "Profiled-DNG decoded ${photo.width}x${photo.height} " +
                "renderer=${metadata.optString("renderer", "Adobe DNG SDK 1.7.1")} " +
                "perfStageMs=${metadata.optDouble("perfStageMs", -1.0)} " +
                "perfWriteMs=${metadata.optDouble("perfWriteMs", -1.0)} " +
                "perfTotalMs=${metadata.optDouble("perfTotalMs", -1.0)}")
            return photo
        } catch (failure: Throwable) {
            clearCurrent(deleteFiles = true)
            throw unavailableDecoder(failure)
        }
    }

    /** Project Indigo / Adobe-profiled Linear DNG route (experimental depthLab only; 100% no-op in stable). */
    @Synchronized
    fun openIndigoLinearDng(uri: Uri, cancelled: () -> Boolean = { false }): RawSrgb16Photo? {
        if (!ExperimentalLab.isAvailable) return null
        check(!closed) { "RAW photo store is closed" }
        checkCancelled(cancelled)
        val key = uri.toString()
        if (key == currentUri && rgbFile.isFile) {
            return if (currentMetadata?.optString("colorDomain") == "indigo_linear_srgb")
                RawSrgb16Photo.open(rgbFile, currentMetadata!!) else null
        }
        val probe = RawCancellationProbe(cancelled)
        try {
            if (stagedUri != key || !inputFile.isFile) {
                clearCurrent(deleteFiles = true)
                if (!stageRawSource(uri, probe)) return null
                stagedUri = key
            }
            val output = decodeIndigoLinear(probe) ?: return null
            checkCancelled(cancelled)
            val metadata = JSONObject(output).put("decodeId", UUID.randomUUID().toString())
            val photo = RawSrgb16Photo.open(rgbFile, metadata)
            metadataFile.writeText(metadata.toString())
            inputFile.delete(); stagedUri = null
            currentUri = key; currentMetadata = metadata
            Log.i("CXOPerf", "Indigo-LinearDNG decoded ${photo.width}x${photo.height} isIndigo=${metadata.optBoolean("isIndigo")}")
            return photo
        } catch (failure: Throwable) {
            clearCurrent(deleteFiles = true)
            throw failure
        }
    }

    private fun decodeIndigoLinear(probe: RawCancellationProbe): String? {
        if (sandbox.enabled) {
            try {
                sandbox.decode(RawSandboxService.MODE_INDIGO_LINEAR, inputFile, rgbFile) { probe.isCancelled() }
                    ?.let { return it }
            } catch (unavailable: RawSandboxClient.SandboxUnavailable) {
                logSandboxFallback(unavailable)
            }
        }
        return NativeRawBridge.decodeIndigoLinearDng(inputFile.absolutePath, rgbFile.absolutePath, probe)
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
            checkCapacityForStagedRaw(probe)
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
            // The sidecar is the commit marker: publish the raster first so a
            // crash can never leave a "new index / old or missing raster" pair.
            if (!tempImage.renameTo(image)) throw IOException("RAW 解码缓存落盘失败")
            if (!tempSidecar.renameTo(sidecar)) {
                image.delete()
                throw IOException("RAW 解码索引落盘失败")
            }
            inputFile.delete(); stagedUri = null
            val opened = RawCameraLinear16Photo.open(image, metadata)
            registerCamera(key, image)
            Log.i("CXOPerf", "RAW-decode cacheHit=false grid=${opened.width}x${opened.height} stageMs=${staged - start} " +
                "nativeMs=${SystemClock.elapsedRealtime() - staged} elapsedMs=${SystemClock.elapsedRealtime() - start} " +
                "sandbox=${if (sandbox.enabled) (if (sandbox.pathTransportEnabled) "path" else "pfd") else "off"}")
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

    /** Logs each distinct sandbox-unavailable reason once so a bind timeout is
     * visible in the field without spamming one line per decode. */
    private val sandboxFallbackLogged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun logSandboxFallback(failure: RawSandboxClient.SandboxUnavailable) {
        val reason = failure.message ?: "unavailable"
        if (sandboxFallbackLogged.add(reason)) {
            Log.w("CXOPerf", "RAW-decode sandbox=off-fallback reason=$reason")
        }
    }

    private fun decodeSrgb(cancelled: () -> Boolean, probe: RawCancellationProbe): String {
        if (sandbox.enabled) {
            try {
                return sandbox.decode(RawSandboxService.MODE_SRGB, inputFile, rgbFile, cancelled)
                    ?: throw IOException("RAW sandbox sRGB decoder returned no metadata")
            } catch (unavailable: RawSandboxClient.SandboxUnavailable) {
                logSandboxFallback(unavailable)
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
            } catch (unavailable: RawSandboxClient.SandboxUnavailable) {
                logSandboxFallback(unavailable)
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
            } catch (unavailable: RawSandboxClient.SandboxUnavailable) {
                logSandboxFallback(unavailable)
                // in-process fallback below
            }
        }
        return NativeRawBridge.decodeAppleProRaw(inputFile.absolutePath, rgbFile.absolutePath, probe)
            ?: NativeRawBridge.decodeIndigoDng(inputFile.absolutePath, rgbFile.absolutePath, probe)
    }

    /** Which way the last [decodeEmbedded] ran, for the RAW-embedded log line
     * and the instrumentation tests (kept by name, see proguard-rules.pro). */
    @Volatile var lastEmbeddedRoute: String = "in-process"
        private set

    private fun decodeEmbedded(probe: RawCancellationProbe): ByteArray {
        // Routed through the sandbox like the other decoders: LibRaw's thumbnail
        // parser reads the same untrusted bytes as its raw parser, and a fault
        // there should cost a thumbnail, not the app. Only the path transport is
        // used: the staged file already lives in the shared cache, the sandbox
        // reads it in place and hands back just the JPEG. (The PFD transport
        // stages a second full copy, which is what made the library grid crawl
        // on a 211 MB frame on 2026-12-18; that is no longer on this path.)
        // `debug.cxo.sandboxEmbedded=off` keeps the extraction in-process for A/B.
        if (sandbox.enabled && DebugFlags.flag("debug.cxo.sandboxEmbedded", true)) {
            try {
                val bytes = sandbox.decodeEmbeddedJpeg(inputFile) { probe.isCancelled() }
                lastEmbeddedRoute = if (sandbox.pathTransportEnabled) "path" else "pfd"
                return bytes
            } catch (unavailable: RawSandboxClient.SandboxUnavailable) {
                logSandboxFallback(unavailable)
                // service not usable -> unchanged in-process path
            }
        }
        lastEmbeddedRoute = "in-process"
        return NativeRawBridge.decodeEmbeddedJpeg(inputFile.absolutePath, probe)
    }

    private fun probeIsRaw(probe: RawCancellationProbe): Boolean {
        if (sandbox.enabled) {
            try {
                return sandbox.probeRaw(inputFile) { probe.isCancelled() }
            } catch (unavailable: RawSandboxClient.SandboxUnavailable) {
                logSandboxFallback(unavailable)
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
        val started = SystemClock.elapsedRealtime()
        val probe = RawCancellationProbe(cancelled)
        try {
            if (stagedUri != uri.toString() || !inputFile.isFile) {
                clearCurrent(deleteFiles = true)
                if (!stageRawSource(uri, probe)) return null
                stagedUri = uri.toString()
            }
            val staged = SystemClock.elapsedRealtime()
            val blob = decodeEmbedded(probe)
            val extracted = SystemClock.elapsedRealtime()
            checkCancelled(cancelled)
            if (blob.size < 5) return null
            Log.i("CXOPerf", "RAW-embedded bytes=${blob.size} stageMs=${staged - started} " +
                "extractMs=${extracted - staged} elapsedMs=${extracted - started} sandbox=$lastEmbeddedRoute")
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

    /** Keeps recent decodes, oldest evicted first, under a pure byte budget
     * (no slot cap): a small 12 MP frame (69 MB) can stack up to ~11 frames,
     * while the budget only trims once a third slot would join (size > 2), so
     * any pair of frames — e.g. 60 MP + 105 MP ≈ 950 MB or two 105 MP frames —
     * still coexists for A→B→A swiping. */
    private fun registerCamera(key: String, image: File) {
        cameraSlots[key] = image
        fun bytes(): Long = cameraSlots.values.sumOf { it.length() }
        while (cameraSlots.size > 2 && bytes() > MAX_BYTES) {
            val eldest = cameraSlots.entries.first()
            // Defer deletion when a reader still holds this file; an unlink is
            // harmless to an open fd but a re-open by path must not see a stale
            // slot. The last close() finishes the eviction.
            RawCameraLinear16Photo.markForEviction(
                eldest.value, File(cameraDirectory, "${eldest.key}.json"))
            cameraSlots.remove(eldest.key)
        }
        Log.i("CXOPerf", "RAW-decode slots=${cameraSlots.size} bytes=${bytes()}")
    }

    private fun registerProfiled(key: String, image: File) {
        profiledSlots[key] = image
        fun bytes(): Long = profiledSlots.values.sumOf { it.length() }
        while (profiledSlots.size > 2 && bytes() > MAX_PROFILED_BYTES) {
            val eldest = profiledSlots.entries.first()
            RawSrgb16Photo.markForEviction(
                eldest.value, File(profiledDirectory, "${eldest.key}.json"))
            profiledSlots.remove(eldest.key)
        }
        Log.i("CXOPerf", "ProRAW-decode slots=${profiledSlots.size} bytes=${bytes()}")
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

    /**
     * Size-aware admission for large frames. The fixed 1GB floor above cannot
     * cover a 200MP decode (RGB16 cache alone is 1.2GB, plus the develop
     * workspace), so probe the staged file once and estimate from the pixel
     * count. Kept behind a flag so a device can disable it without a rebuild.
     *
     * Only large sources pay for the extra metadata open: a 200MP frame is
     * always far above the threshold, while a typical 24MP raw is already
     * bounded by the fixed floor. Probe failure degrades to the old check
     * rather than blocking a decode we previously accepted.
     */
    private fun checkCapacityForStagedRaw(probe: RawCancellationProbe) {
        if (!DebugFlags.flag("debug.cxo.raw.sizegate", true)) return
        val inputBytes = inputFile.length()
        if (inputBytes <= SIZE_GATE_MIN_INPUT_BYTES) return
        val pixels = try {
            if (sandbox.enabled) {
                try {
                    sandbox.probeDimensions(inputFile) { probe.isCancelled() }
                } catch (unavailable: RawSandboxClient.SandboxUnavailable) {
                logSandboxFallback(unavailable)
                    NativeRawBridge.probeRawDimensions(inputFile.absolutePath, probe)
                }
            } else {
                NativeRawBridge.probeRawDimensions(inputFile.absolutePath, probe)
            }
        } catch (failure: Throwable) {
            Log.w("CXOPerf", "RAW-size-gate probe failed ${failure.message}")
            return
        }
        if (pixels <= 0) return
        // Six bytes per pixel for the RGB16 cache, eight for LibRaw's develop
        // workspace, plus the staged source itself.
        val needed = maxOf(MIN_FREE_BYTES, pixels * 14L + inputBytes)
        val stat = android.os.StatFs(directory.absolutePath)
        require(stat.availableBytes >= needed) {
            "存储空间不足：${pixels / 1_000_000}MP RAW 解码约需 ${needed / (1024 * 1024)}MB"
        }
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(memory)
        require(memory.availMem >= needed) {
            "可用内存不足：${pixels / 1_000_000}MP RAW 解码约需 ${needed / (1024 * 1024)}MB"
        }
        Log.i("CXOPerf", "RAW-size-gate pixels=$pixels neededMB=${needed / (1024 * 1024)}")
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
        profiledSlots.clear()
        profiledDirectory.listFiles()?.forEach { it.delete() }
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
            profiledSlots.clear()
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
        /** Sources below this size are covered by the fixed 1GB floor; no probe. */
        private const val SIZE_GATE_MIN_INPUT_BYTES = 32L * 1024L * 1024L
        private const val CAMERA_SCHEMA = "raw-camera-v1"
        /** Pure byte budget, no slot cap: 12 MP (69 MB) → ~11 frames, 24 MP
         * (137 MB) → 5, 48 MP (275 MB) → 2, 60 MP (344 MB) → 2, 105 MP (602 MB)
         * → 2. The budget applies only while more than two frames are cached,
         * so any pair of frames is kept even when it exceeds 800 MiB (e.g.
         * two 105 MP frames ≈ 1.2 GB): over-budget single frames are bounded by
         * MAX_RGB_BYTES. */
        private const val MAX_BYTES = 800L * 1024L * 1024L
        /** ProRAW frames are larger (48-100 MP → 292-600 MB). Same rule as the
         * camera pool: pure byte budget with a two-frame floor, so A→B→A and
         * pairs of large sensors (e.g. 60 MP + 105 MP) coexist. */
        private const val MAX_PROFILED_BYTES = 800L * 1024L * 1024L
    }
}

/** The Indigo decoder stores scene-linear sRGB. Encode only at the SDR handoff. */
internal fun encodeIndigoLinearU16(linear: Float): Short {
    val value = linear.coerceIn(0f, 1f)
    val encoded = if (value <= 0.0031308f) 12.92 * value
    else 1.055 * Math.pow(value.toDouble(), 1.0 / 2.4) - 0.055
    return kotlin.math.round(encoded * 65535.0).toInt().toShort()
}
