package dev.cxo.filmpack.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import android.util.Log
import dev.cxo.filmpack.android.BitmapFilmAdapter
import dev.cxo.filmpack.android.ExifOrientation
import dev.cxo.filmpack.android.Srgb16TileTransform
import dev.cxo.filmpack.core.*
import org.json.JSONArray
import dev.cxo.filmpack.app.post.*
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class FilmChoice(
    val id: String, val token: String, val name: String, val category: String,
    val experimental: Boolean, val model: String, val asset: String,
    val baseRed: Float, val baseGreen: Float, val baseBlue: Float,
) {
    override fun toString(): String = name + if (experimental) " · 实验" else ""
}

data class ExportResult(
    val width: Int,
    val height: Int,
    val elapsedMillis: Long,
    val resized: Boolean,
    val diagnostics: List<ExperimentalDiagnosticItem> = emptyList(),
)

/** Snapdragon-class phones have 8 cores while the export only used 4, leaving
 * half the machine idle on a compute-bound loop. `debug.cxo.workers` overrides
 * for A/B without a rebuild; CxoThreads owns the shared default (C-9). */
private fun defaultExportWorkers(): Int = DebugFlags.integer(
    "debug.cxo.workers",
    CxoThreads.exportDefault(),
    1..CxoThreads.HARD_CAP,
)

/** Rows each export worker receives per batch. Eight is the measured value: at
 * a 6000-wide frame one fan-out is then amortised over ~49k pixels while the
 * two batch arrays stay near 7 MB. Expressing the batch per worker instead of
 * per batch keeps that fan-out-to-work ratio constant, so a four-core phone
 * keeps the 32 rows it always had and an eight-core one gets 64. */
private const val ROWS_PER_WORKER = 8

/** Hard floor on batch rows. The old expression produced 32 rows for every
 * realistic width on any core count up to eight, so nothing below that can be
 * a regression; the floor is what makes that guarantee explicit. */
private const val BATCH_ROWS_FLOOR = 32

/** Pixel ceiling for one batch, 0.5 MPix. Only wide frames reach it; it exists
 * so a 12000-wide panorama cannot turn the row count into a memory spike, and
 * it is also what stops the row count from running away once worker counts go
 * past eight. */
private const val BATCH_PIXELS = 512 * 1024

/** Rows per source strip. Every writer (TIFF, native or streaming JPEG, and the
 * area reducer behind ExportImageWriter) pulls eight rows from the source
 * callback at a time, and the row pipeline drops the rest of a batch once a
 * strip no longer fits in it. A batch length that is not a whole number of
 * strips therefore renders the overlap twice: with 55 rows the last seven are
 * read and rendered in both of the batches they touch. */
private const val WRITER_ROWS = 8

/** How long the film render may wait for the grid decimation of its own decode
 * (measured 25–125 ms). Catching it turns the first film render's full-resolution
 * scene sample — 214–736 ms on camera RAW — into a ~20 ms grid read. The build
 * is queued milliseconds before the render asks, so any pending build counts;
 * the cap bounds the stall, and a timed-out wait falls through to the old
 * full-decode path. */
private const val AWAIT_GRID_MS = 400L

/** Batch geometry for the row pipeline. Rows are always whole slices of the
 * frame, so every worker stays row-aligned and the x mod 4 lanes of sampling0
 * survive whatever [workers] turns out to be. `debug.cxo.batch` overrides the
 * result for a device A/B without a rebuild.
 *
 * The pixel ceiling divides by the frame width, so for a wide sensor it lands
 * between two strips (55 for 9504 px) unless the result is rounded down to a
 * whole number of [WRITER_ROWS]. The rounding covers the override too. Left
 * unrounded, 55 rows made every full-size export from such a sensor fail on an
 * eight-core device: the strip for rows 48..55 was read past the packed pixels. */
internal fun batchRowsFor(width: Int, workers: Int): Int =
    DebugFlags.integer("debug.cxo.batch", maxOf(BATCH_ROWS_FLOOR, ROWS_PER_WORKER * workers), 4..128)
        .coerceAtMost((BATCH_PIXELS / width).coerceAtLeast(WRITER_ROWS))
        .coerceAtLeast(WRITER_ROWS) / WRITER_ROWS * WRITER_ROWS

/** Slices per worker for the row pipeline. Managed code cannot pin a thread to
 * a prime core, so the only available lever is granularity: with twice as many
 * slices as threads, a core that finishes early pulls another slice instead of
 * parking while the little cores drain theirs, which is exactly the straggler
 * that costs ~half the parallel efficiency on a 2+6 phone. A homogeneous phone
 * only splits the same batch a little finer, and `invokeAll` still pays one
 * fan-out, so the regression risk there is a few extra Futures. */
private fun defaultChunkFactor(): Int = DebugFlags.integer("debug.cxo.chunks", 2, 1..4)

/** Opens one fallback tier of the RAW chain. Only a failure that means "this
 *  tier cannot read the file" yields null, and the chain drops to the next
 *  tier. Cancellation and memory exhaustion are not that, and propagate, exactly
 *  as in the explicit catch blocks around every tier; runCatching swallowed
 *  both and let a cancelled or exhausted open fall through to the embedded JPEG. */
private inline fun <T> tierOrNull(block: () -> T): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (exhausted: OutOfMemoryError) {
    throw exhausted
}

/** Frozen colour core, with managed Android import and cancellable tiled processing.
 * Call decoding/render/export from a worker thread. This product path supports
 * a prepared full-resolution grain layer before output ICC conversion.
 * Grain is optional; source orientation is applied exactly once.
 */
class PhotoProcessor(context: Context,
                     private val exportWorkers: Int = defaultExportWorkers(),
                     private val useNativeEntry: Boolean = true, internal val useNativeJpeg: Boolean = true,
                     private val useNativeFilm: Boolean = true,
                     private val useNativeOutput: Boolean = true, private val useGpuOutput: Boolean = BuildConfig.EXPERIMENTAL_GPU_OUTPUT,
                     private val nativeSensor: Boolean = true) : java.io.Closeable {
    private val context = context.applicationContext
    private val resolver = this.context.contentResolver
    // Diagnostics target: the thumbnail store usually owns it, but the detail
    // path can be the first thing that runs on a cold editor open.
    init { DiagTrace.attach(this.context) }
    private val rawStoreDelegate = lazy { RawPhotoStore(this.context) }
    internal val rawStore by rawStoreDelegate
    private val heifStoreDelegate = lazy { HeifJpegStore(this.context) }
    private val heifStore by heifStoreDelegate
    private val packedOutputDelegate = lazy { OutputColorTransform.read(this.context, useNativeOutput, useGpuOutput) }
    internal val packedOutput by packedOutputDelegate
    internal val previewDevelopment = PreviewDevelopment()
    internal val rawPipeline by lazy { RawRenderPipeline(this.context, previewDevelopment) }
    // Worker-owned, bounded to a small and a settled lens frame before film.
    internal val lensPreviewRows = arrayOfNulls<Pair<Any, ShortArray>>(2)
    internal var importToken = Any()
        private set
    private val preview16Delegate = lazy { RawPreview16Cache(this.context) }
    private val preview16 by preview16Delegate
    /** Where the most recently decoded preview's pixels came from.
     *
     * Replaces the old one-shot `rawFallbackNotice` string. That notice was set
     * inside the decode and consumed by a single render callback, so any cached
     * base (which never enters the decode lambda) reopened in silence. The
     * caller now persists this value next to the cached base and renders it as a
     * persistent badge; see [PixelSource]. */
    @Volatile internal var lastPixelSource: PixelSource? = null
        private set

    /** RAW pixels the calibrated pipeline cannot serve: the camera has no body
     * profile, or the format sits outside the Bayer pipeline (monochrome/
     * linear DNG, JPEG XL ProRAW, over-budget pixels). Decoding itself may
     * still work — the callers then fall back tier by tier. */
    fun isUnusableRaw(failure: Throwable): Boolean {
        val message = failure.message ?: return false
        return listOf("缺少机身标定", "Linear or monochrome DNG", "Linear (non-Bayer) DNG",
            "RAW exceeds supported Bayer", "Apple ProRAW exceeds the",
            "JPEG XL Apple ProRAW", "Unsupported developed RAW format",
            "Unsupported file format or not RAW", "FlashRaw decode failed",
            // A linear DNG that passed admission but failed mid-render (a tile
            // the SDK cannot read, an over-budget frame) still has its embedded
            // preview: the fallback chain owns that case, not an error dialog.
            "Indigo DNG",
            // H3: Apple ProRAW routes that fail part-way (triple-illuminant
            // profiles, missing embedded profile, HueSat/Look tables, DNG
            // render errors) used to bypass the fallback chain entirely while
            // Indigo already had its entry. They fall through to the generic
            // sRGB bridge / embedded JPEG exactly like any other unusable RAW.
            "Triple-illuminant Apple ProRAW", "Apple ProRAW embedded color profile unavailable",
            "Apple ProRAW profile HueSat/Look", "Apple ProRAW embedded-profile rendering failed",
            "Apple ProRAW original color matrix unavailable", "Apple ProRAW white point unavailable",
            "Apple ProRAW linear stage unavailable",
            // H3: a sandbox that crashed twice or lost its transport is not a
            // reason to refuse the photo; the fallback tiers can still read it.
            "RAW sandbox crashed twice", "RAW sandbox transport failed").any(message::contains)
    }
    val films: List<FilmChoice> = loadFilms()
    private val entry by lazy {
        this.context.assets.open("films/srgb-entry-pix65.cxoentry").buffered().use { FixedSrgbEntryLutIO.read(it) }
    }
    private val nativeEntry by lazy {
        if (useNativeEntry && NativeEntryTransform.isSupported) NativeEntryTransform.create(entry.copyGrid()) else null
    }
    internal val nativeEntryEnabled: Boolean get() = nativeEntry != null
    // Diagnostics only: accumulate the pipeline (entry+film) and film-kernel
    // portions of the row transform so the export log can attribute cost.
    private val debugPipelineNanos = java.util.concurrent.atomic.LongAdder()
    private val debugFilmNanos = java.util.concurrent.atomic.LongAdder()
    private val outputCmm by lazy {
        FixedWideGamutToSrgb.read(this.context.assets.open("films/output-cmm/widegamut-to-srgb.lcmsbin").use { it.readBytes() })
    }
    private val grainContexts by lazy {
        NativeGrain8RenderingContext.read(this.context.assets.open("films/no-toning-context.cxoctx").use { it.readBytes() })
    }
    private var cachedId: String? = null
    private var cachedLut: Any? = null
    private var cachedIntensity = -1
    private var cachedTransform: ((ShortArray, FloatArray, Int, Int) -> Unit)? = null

    private fun loadFilms(): List<FilmChoice> {
        val rows = JSONArray(context.assets.open("films.json").bufferedReader().use { it.readText() })
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            FilmChoice(row.getString("id"),row.getString("token"),row.getString("name"),
                row.getString("category"),row.getBoolean("experimental"),row.getString("model"),
                row.getString("asset"),row.getDouble("baseRed").toFloat(),
                row.getDouble("baseGreen").toFloat(),row.getDouble("baseBlue").toFloat())
        }.also { rows -> require(rows.isNotEmpty() && rows.map { it.id }.toSet().size == rows.size) }
    }

    /** Worker-only: invalidate cached input when the user chooses a photograph anew. */
    internal fun beginImport() {
        importToken = Any()
        lensPreviewRows.fill(null)
        if (heifStoreDelegate.isInitialized()) heifStore.invalidate()
    }

    fun decodePreview(uri: Uri, maxEdge: Int = 1280, cancelled: () -> Boolean = { false }): Bitmap {
        checkCancelled(cancelled)
        // MP7: HEIC is decoded straight at the requested preview size by the
        // platform decoder (already display-oriented); no full-size JPEG bridge.
        heifStore.decodeTarget(uri, maxEdge, 2_000_000L, cancelled)?.let { bitmap ->
            lastPixelSource = PixelSource(PixelSource.Kind.PlainImage)
            return bitmap
        }
        // A previously decoded grid skips the whole native decode: 6.5 MB read
        // instead of 144 MB, and no LibRaw pass at all. Any request up to the
        // grid's own edge is served from it — the 360 px library thumbnail used
        // to keep an "exact" full-decode path here, which made every cold cell
        // pay the whole 2–7 s decode again. A grid→thumb resample differs from
        // the full-frame one by a handful of nearest-sample picks, invisible at
        // thumbnail size. Exports never enter here. Checked before the
        // Apple/Linear-DNG probe so a hit also skips staging the whole file.
        try {
            if (maxEdge <= RawPreview16Cache.PREVIEW_EDGE) preview16.open(uri)?.use { raw ->
                rawPipeline.requireSupported(raw, null)
                lastPixelSource = PixelSource.fromRawMetadata(raw.metadata, genericBridge = false)
                return rawPipeline.renderPreview(raw, null, maxEdge, 2_000_000L, cancelled)
            }
            rawStore.openAppleProRaw(uri, cancelled)?.use {
                // Apple ProRAW reports nothing beyond its shape, so this stays
                // the normal path with no badge. A lossy LinearRaw DNG arrives
                // through the same native entry and reports its compression, so
                // it explains itself as a lossy source instead.
                lastPixelSource = PixelSource.fromRawMetadata(it.metadata, genericBridge = false)
                return decodeDngPreview(it, maxEdge, 2_000_000L, cancelled)
            }
            if (ExperimentalLab.isAvailable) {
                rawStore.openIndigoLinearDng(uri, cancelled)?.use { return decodeDngPreview(it, maxEdge, 2_000_000L, cancelled, indigo = true) }
            }
            rawStore.openCameraIfRaw(uri,cancelled)?.use { raw ->
                rawPipeline.requireSupported(raw, null)
                lastPixelSource = PixelSource.fromRawMetadata(raw.metadata, genericBridge = false)
                val bitmap = rawPipeline.renderPreview(raw, null, maxEdge, 2_000_000L, cancelled)
                // Any cold decode builds the grid, whatever the caller's edge:
                // the library's 360 px build used to skip this, so browsing a
                // folder left the editor's first open nothing to read.
                preview16.storeAsync(uri, raw)
                return bitmap
            }
        } catch (failure: Throwable) {
            if (failure is CancellationException || cancelled() || !isUnusableRaw(failure)) throw failure
            DiagTrace.log("CXOPerf", "RAW_FALLBACK uri=$uri ${failure.message}")
            // Tier 1: the decoders can still read the file — develop the real
            // pixels through the generic sRGB bridge and let the JPEG-style
            // film pipeline run on them.
            // M9: a Tier-1 failure (a tile the bridge cannot read, an
            // over-budget frame) must fall through to Tier 2 instead of
            // escaping the fallback chain.
            val srgb = tierOrNull { rawStore.openIfRaw(uri, cancelled) }
            val tier1 = srgb?.use { photo ->
                try {
                    // A lossy DNG can reach this tier too (LibRaw refuses it, the
                    // sRGB bridge develops what it can), so ask the metadata first
                    // and only fall back to "generic RAW" when the file is ordinary.
                    lastPixelSource = PixelSource.fromRawMetadata(photo.metadata, genericBridge = true)
                    photo.preview(maxEdge, 2_000_000L, cancelled)
                } catch (failure: Throwable) {
                    if (failure is CancellationException || cancelled()) throw failure
                    DiagTrace.log("CXOPerf", "RAW_TIER1_FAILED uri=$uri ${failure.message}")
                    null
                }
            }
            if (tier1 != null) return tier1
            // Tier 2: not decodable at all — the embedded preview is what is left.
            lastPixelSource = PixelSource(PixelSource.Kind.EmbeddedJpeg)
            return runCatching { decodeRawEmbeddedPreview(uri, maxEdge, cancelled) }
                .getOrElse { throw failure }
        }
        checkCancelled(cancelled)
        lastPixelSource = PixelSource(PixelSource.Kind.PlainImage)
        return decode(uri,maxEdge,2_000_000L).bitmap
    }

    /** Shared level selection for grain preview geometry: levels 0..2 only, so
     * the native grain grid never invents an unsupported level3. */
    private fun grainLevel(sourceWidth: Int, sourceHeight: Int, maxEdge: Int, maxPixels: Long): Int =
        (0..2).firstOrNull { scale ->
            val w = sourceWidth shr scale; val h = sourceHeight shr scale
            w > 0 && h > 0 && maxOf(w, h) <= maxEdge && w.toLong() * h <= maxPixels
        } ?: throw IllegalArgumentException("照片需要尚未支持的颗粒预览级别")

    /** Grain metadata for a RAW whose only usable pixels are the embedded JPEG
     * preview: same bounded inSampleSize decode the Tier-2 preview uses, forced
     * to the exact level dims the grain geometry requires, then EXIF-turned. */
    private fun grainPreviewFromEmbeddedJpeg(uri: Uri, maxEdge: Int, maxPixels: Long,
                                             cancelled: () -> Boolean): PhotoGrainPreview {
        val (flip, jpeg) = rawStore.openEmbeddedJpeg(uri, cancelled)
            ?: throw IOException("RAW 内无内嵌 JPEG 预览")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        check(bounds.outWidth > 0 && bounds.outHeight > 0) { "RAW 内嵌 JPEG 解码失败" }
        val level = grainLevel(bounds.outWidth, bounds.outHeight, maxEdge, maxPixels)
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1 shl level
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        }
        var bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
            ?: throw IOException("RAW 内嵌 JPEG 解码失败")
        val expectWidth = bounds.outWidth shr level
        val expectHeight = bounds.outHeight shr level
        if (bitmap.width != expectWidth || bitmap.height != expectHeight) {
            val scaled = Bitmap.createScaledBitmap(bitmap, expectWidth, expectHeight, true)
            if (scaled !== bitmap) bitmap.recycle()
            bitmap = scaled
        }
        val orientation = if (flip in 0..7) intArrayOf(1, 2, 4, 3, 5, 8, 6, 7)[flip] else 1
        if (orientation != 1) {
            val matrix = Matrix().apply {
                when (orientation) {
                    2 -> setScale(-1f, 1f)
                    3 -> setRotate(180f)
                    4 -> setScale(1f, -1f)
                    5 -> { setRotate(90f); postScale(-1f, 1f) }
                    6 -> setRotate(90f)
                    7 -> { setRotate(-90f); postScale(-1f, 1f) }
                    8 -> setRotate(-90f)
                }
            }
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, false)
            if (rotated !== bitmap) bitmap.recycle()
            bitmap = rotated
        }
        checkCancelled(cancelled)
        return PhotoGrainPreview(bitmap, bounds.outWidth, bounds.outHeight, level, orientation)
    }

    /** Extract and decode the file's embedded JPEG preview with the same
     * bounded sampling the ordinary photo path uses. Used as a fallback base
     * for RAW types the calibrated pipeline cannot render, and (at a larger
     * edge) as the instant editor placeholder for any RAW on a preview-cache
     * miss. Does not touch lastPixelSource. The native side reports LibRaw's
     * flip so the EXIF transform the RAW would have received is applied here. */
    internal fun decodeRawEmbeddedPreview(uri: Uri, maxEdge: Int, cancelled: () -> Boolean): Bitmap {
        val (flip, jpeg) = rawStore.openEmbeddedJpeg(uri, cancelled)
            ?: throw IOException("RAW 内无内嵌 JPEG 预览")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        check(bounds.outWidth > 0 && bounds.outHeight > 0) { "RAW 内嵌 JPEG 解码失败" }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxOf(maxEdge, 1)) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        }
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
            ?: throw IOException("RAW 内嵌 JPEG 解码失败")
        checkCancelled(cancelled)
        // Same flip→EXIF table the native bridge uses for calibrated RAWs.
        val orientation = if (flip in 0..7) intArrayOf(1, 2, 4, 3, 5, 8, 6, 7)[flip] else 1
        if (orientation == 1) return bitmap
        val matrix = Matrix().apply {
            when (orientation) {
                2 -> setScale(-1f, 1f)
                3 -> setRotate(180f)
                4 -> setScale(1f, -1f)
                5 -> { setRotate(90f); postScale(-1f, 1f) }
                6 -> setRotate(90f)
                7 -> { setRotate(-90f); postScale(-1f, 1f) }
                8 -> setRotate(-90f)
            }
        }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, false)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }

    /** Geometry-only descriptor of a photograph for grain preparation (MP1):
     * the four fields PhotoGrainRequest actually consumes. A prepared layer
     * never reads the preview bitmap, so batch export no longer needs to
     * decode one just to learn the size of the photo. */
    internal data class GrainGeometry(
        val sourceWidth: Int, val sourceHeight: Int,
        val sourceExifOrientation: Int, val invocationScale: Int,
    )

    /** Resolve flags from the active film rendering type, independently of the
     * explicit grain source. The photo app has no toning stage enabled. */
    fun grainRequest(preview: PhotoGrainPreview, film: FilmChoice, grainIdentifier: String,
                     format: NativeGrain8Geometry.Format, manualSize: Float, intensity: Int, seed: Long,
                     fullResolution: Boolean = false): PhotoGrainRequest =
        grainRequest(GrainGeometry(preview.sourceWidth, preview.sourceHeight,
            preview.sourceExifOrientation, preview.invocationScale),
            film, grainIdentifier, format, manualSize, intensity, seed, fullResolution)

    /** MP1: same request built from geometry alone — no bitmap. */
    internal fun grainRequest(geometry: GrainGeometry, film: FilmChoice, grainIdentifier: String,
                              format: NativeGrain8Geometry.Format, manualSize: Float, intensity: Int, seed: Long,
                              fullResolution: Boolean = false): PhotoGrainRequest {
        val flags = grainContexts.resolve(film.token)
        val request = PhotoGrainRequest(geometry.sourceWidth, geometry.sourceHeight,
            geometry.sourceExifOrientation, grainIdentifier, format, manualSize, intensity, seed,
            flags.color, flags.neutralizeRedBlue, geometry.invocationScale)
        return if (fullResolution) request.copy(invocationScale=0) else request
    }

    /** MP2: warm the engine caches for [uri] without producing output. The
     * batch exporter calls this on its lookahead thread while the previous
     * photo is being encoded, so the next photo's expensive RAW decode (or
     * HEIC header probe) overlaps that encode. Failures are non-fatal: the real
     * export repeats the call and reports its own error. */
    internal fun prefetchSource(uri: Uri, cancelled: () -> Boolean = { false }) {
        checkCancelled(cancelled)
        // MP7: HEIC no longer has a cache to warm (export reads the source
        // directly); a header probe keeps the ftyp admission check and stops
        // the RAW probes on a renamed camera RAW.
        if (heifStore.probe(uri, cancelled) != null) return
        if (isRenderedJpegOrPng(uri)) return
        try {
            rawStore.openAppleProRaw(uri, cancelled)?.use { return }
            rawStore.openCameraIfRaw(uri, cancelled)?.use { raw ->
                rawPipeline.requireSupported(raw, null)
            }
        } catch (failure: Throwable) {
            if (failure is CancellationException || cancelled() || Thread.currentThread().isInterrupted) {
                throw CancellationException("RAW 预取已取消")
            }
            DiagTrace.log("CXOPerf", "BATCH_PREFETCH_FAILED uri=$uri ${failure.message}")
        }
    }

    private fun isRenderedJpegOrPng(uri: Uri): Boolean = runCatching {
        resolver.openInputStream(uri)?.use { input ->
            val head = ByteArray(4)
            var read = 0
            while (read < 4) {
                val count = input.read(head, read, 4 - read)
                if (count <= 0) break
                read += count
            }
            read == 4 && ((head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte()) ||
                (head[0] == 0x89.toByte() && head[1] == 0x50.toByte() &&
                    head[2] == 0x4E.toByte() && head[3] == 0x47.toByte()))
        } ?: false
    }.getOrDefault(false)

    /** MP1: metadata-only twin of [decodeGrainPreview]. Resolves the same
     * (width, height, orientation, level) the preview path would report, but
     * renders no bitmap: JPEG/PNG read only bounds/EXIF; RAW uses the decode
     * metadata (the decode itself warms the camera/profiled cache the export
     * immediately reuses, so the single remaining decode is not wasted).
     * Returns null when the calibrated RAW routes fail with an unusable-RAW
     * condition, so the caller keeps the established decodeGrainPreview
     * fallback chain for those rare tiers. */
    internal fun grainGeometry(uri: Uri, maxEdge: Int = 4096, maxPixels: Long = 4_000_000L,
                               cancelled: () -> Boolean = { false }): GrainGeometry? {
        require(maxEdge > 0 && maxPixels in 1..4_000_000L) { "颗粒预览尺寸超出支持范围" }
        checkCancelled(cancelled)
        // MP7: platform HEIC output is already display-oriented, so EXIF
        // orientation is 1 and the reported size is the display size.
        heifStore.probe(uri, cancelled)?.let { header ->
            val level = grainLevel(header.width, header.height, maxEdge, maxPixels)
            return GrainGeometry(header.width, header.height, 1, level)
        }
        RegionSrgbPhoto.open(context, uri)?.use { source ->
            val level = grainLevel(source.width, source.height, maxEdge, maxPixels)
            return GrainGeometry(source.width, source.height, source.orientation, level)
        }
        try {
            rawStore.openAppleProRaw(uri, cancelled)?.use { raw ->
                val level = grainLevel(raw.width, raw.height, maxEdge, maxPixels)
                return GrainGeometry(raw.width, raw.height, raw.orientation, level)
            }
            if (ExperimentalLab.isAvailable) {
                rawStore.openIndigoLinearDng(uri, cancelled)?.use { raw ->
                    val level = grainLevel(raw.width, raw.height, maxEdge, maxPixels)
                    return GrainGeometry(raw.width, raw.height, raw.orientation, level)
                }
            }
            rawStore.openCameraIfRaw(uri, cancelled)?.use { raw ->
                rawPipeline.requireSupported(raw, null)
                val level = grainLevel(raw.width, raw.height, maxEdge, maxPixels)
                return GrainGeometry(raw.width, raw.height, raw.orientation, level)
            }
        } catch (failure: Throwable) {
            if (failure is CancellationException || cancelled()) throw failure
            if (isUnusableRaw(failure)) return null
            throw failure
        }
        return null
    }

    /** Bounded grain-aware preview: preserve original geometry and use an
     * explicit native level, rather than infer grain size from a resized bitmap.
     * Standard EXIF display transform; levels0..2 without crop/zoom. Four million
     * pixels bound each ARGB buffer to 16MB and admit 51MP sources at level2,
     * without inventing an unsupported native level3. */
    internal fun grainPreviewForCurrentSource(uri: Uri, cancelled: () -> Boolean): PhotoGrainPreview =
        decodeGrainPreview(uri, cancelled = cancelled)

    fun decodeGrainPreview(uri: Uri, maxEdge: Int = 4096, maxPixels: Long = 4_000_000L,
                           cancelled: () -> Boolean = { false }): PhotoGrainPreview {
        require(maxEdge > 0 && maxPixels in 1..4_000_000L) { "颗粒预览尺寸超出支持范围" }
        checkCancelled(cancelled)
        heifStore.decodeLevel(uri, maxEdge, maxPixels, cancelled)?.let { decoded ->
            lastPixelSource = PixelSource(PixelSource.Kind.PlainImage)
            return PhotoGrainPreview(decoded.bitmap, decoded.sourceWidth, decoded.sourceHeight,
                decoded.level, 1)
        }
        try {
            rawStore.openAppleProRaw(uri, cancelled)?.use { raw ->
                lastPixelSource = PixelSource.fromRawMetadata(raw.metadata, genericBridge = false)
                val level = (0..2).firstOrNull { scale ->
                    val w = raw.width shr scale; val h = raw.height shr scale
                    w > 0 && h > 0 && max(w, h) <= maxEdge && w.toLong() * h <= maxPixels
                } ?: throw IllegalArgumentException("照片需要尚未支持的颗粒预览级别")
                return PhotoGrainPreview(decodeDngPreview(raw, maxEdge, maxPixels, cancelled, level),
                    raw.width, raw.height, level, raw.orientation)
            }
            if (ExperimentalLab.isAvailable) {
                rawStore.openIndigoLinearDng(uri, cancelled)?.use { raw ->
                    val level = (0..2).firstOrNull { scale ->
                        val w = raw.width shr scale; val h = raw.height shr scale
                        w > 0 && h > 0 && max(w, h) <= maxEdge && w.toLong() * h <= maxPixels
                    } ?: throw IllegalArgumentException("照片需要尚未支持的颗粒预览级别")
                    lastPixelSource = PixelSource.fromRawMetadata(raw.metadata, genericBridge = false)
                    return PhotoGrainPreview(decodeDngPreview(raw, maxEdge, maxPixels, cancelled, level, indigo = true),
                        raw.width, raw.height, level, raw.orientation)
                }
            }
            rawStore.openCameraIfRaw(uri, cancelled)?.use { raw ->
                rawPipeline.requireSupported(raw, null)
                lastPixelSource = PixelSource.fromRawMetadata(raw.metadata, genericBridge = false)
                val level = (0..2).firstOrNull { scale ->
                    val w = raw.width shr scale; val h = raw.height shr scale
                    w > 0 && h > 0 && max(w, h) <= maxEdge && w.toLong() * h <= maxPixels
                } ?: throw IllegalArgumentException("照片需要尚未支持的颗粒预览级别")
                val width = raw.width shr level; val height = raw.height shr level
                val bitmap = rawPipeline.renderPreview(raw, null, max(width, height),
                    width.toLong() * height, cancelled,
                    targetDisplaySize = if (raw.orientation >= 5) height to width else width to height)
                return PhotoGrainPreview(bitmap, raw.width, raw.height, level, raw.orientation)
            }
        } catch (failure: Throwable) {
            if (failure is CancellationException || cancelled() || !isUnusableRaw(failure)) throw failure
            DiagTrace.log("CXOPerf", "RAW_GRAIN_FALLBACK uri=$uri ${failure.message}")
            // The film grain is defined by the film, not by the camera: the
            // per-photo metadata only fixes the resolution level, the source
            // geometry and the orientation. A fallback photo therefore takes
            // the same generic grain from its own pixels.
            val srgb = tierOrNull { rawStore.openIfRaw(uri, cancelled) }
            val tier1 = srgb?.use { photo ->
                try {
                    lastPixelSource = PixelSource.fromRawMetadata(photo.metadata, genericBridge = true)
                    val level = grainLevel(photo.width, photo.height, maxEdge, maxPixels)
                    PhotoGrainPreview(photo.preview(maxEdge, maxPixels, cancelled, level),
                        photo.width, photo.height, level, photo.orientation)
                } catch (failure: Throwable) {
                    if (failure is CancellationException || cancelled()) throw failure
                    DiagTrace.log("CXOPerf", "RAW_GRAIN_TIER1_FAILED uri=$uri ${failure.message}")
                    null
                }
            }
            if (tier1 != null) return tier1
            lastPixelSource = PixelSource(PixelSource.Kind.EmbeddedJpeg)
            return grainPreviewFromEmbeddedJpeg(uri, maxEdge, maxPixels, cancelled)
        }
        lastPixelSource = PixelSource(PixelSource.Kind.PlainImage)
        val metadata = requireNotNull(RegionSrgbPhoto.open(context,uri)) {
            "颗粒预览暂只支持JPEG或PNG照片"
        }.use { source ->
            Triple(source.width,source.height,source.orientation)
        }
        val (sourceWidth,sourceHeight,orientation) = metadata
        val level = (0..2).firstOrNull { scale ->
            val w = sourceWidth shr scale; val h = sourceHeight shr scale
            w > 0 && h > 0 && max(w,h) <= maxEdge && w.toLong()*h <= maxPixels
        } ?: throw IllegalArgumentException("照片需要尚未支持的颗粒预览级别")
        val rawWidth = sourceWidth shr level; val rawHeight = sourceHeight shr level
        val width = if (orientation >= 5) rawHeight else rawWidth
        val height = if (orientation >= 5) rawWidth else rawHeight
        val displayWidth = if (orientation >= 5) sourceHeight else sourceWidth
        val displayHeight = if (orientation >= 5) sourceWidth else sourceHeight
        var bitmap = if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver,uri)) { decoder,info,_ ->
                require(info.size.width == displayWidth && info.size.height == displayHeight) { "读取期间照片尺寸已改变" }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                decoder.setTargetSize(width,height)
            }
        } else {
            val options = BitmapFactory.Options().apply {
                inSampleSize = 1 shl level
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
            }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it,null,options) }
                ?: throw IOException("无法读取颗粒预览照片")
        }
        try {
            if (Build.VERSION.SDK_INT < 28) {
                if (bitmap.width != rawWidth || bitmap.height != rawHeight) {
                    val scaled = Bitmap.createScaledBitmap(bitmap,rawWidth,rawHeight,true)
                    if (scaled !== bitmap) bitmap.recycle()
                    bitmap = scaled
                }
                val matrix = Matrix().apply {
                    when (orientation) {
                        2 -> setScale(-1f,1f)
                        3 -> setRotate(180f)
                        4 -> setScale(1f,-1f)
                        5 -> { setRotate(90f); postScale(-1f,1f) }
                        6 -> setRotate(90f)
                        7 -> { setRotate(-90f); postScale(-1f,1f) }
                        8 -> setRotate(-90f)
                    }
                }
                if (!matrix.isIdentity) {
                    val oriented = Bitmap.createBitmap(bitmap,0,0,bitmap.width,bitmap.height,matrix,false)
                    if (oriented !== bitmap) bitmap.recycle()
                    bitmap = oriented
                }
            }
            // Older BitmapFactory decoders can round sampled odd extents up.
            // Explicitly enforce the observed native grid; interpolation remains Android's.
            if (bitmap.width != width || bitmap.height != height) {
                val scaled = Bitmap.createScaledBitmap(bitmap,width,height,true)
                if (scaled !== bitmap) bitmap.recycle()
                bitmap = scaled
            }
            if (bitmap.config != Bitmap.Config.ARGB_8888) {
                val converted = bitmap.copy(Bitmap.Config.ARGB_8888,false) ?: throw IOException("无法创建颗粒预览缓冲区")
                bitmap.recycle(); bitmap = converted
            }
            return PhotoGrainPreview(bitmap,sourceWidth,sourceHeight,level,orientation)
        } catch (failure: Throwable) {
            bitmap.recycle(); throw failure
        }
    }

    internal data class Decoded(val bitmap: Bitmap, val resized: Boolean)

    private fun dimensions(width: Int, height: Int, maxEdge: Int, maxPixels: Long): Pair<Int,Int> {
        require(width > 0 && height > 0) { "无法读取照片尺寸" }
        val scale = minOf(1.0,maxEdge.toDouble()/max(width,height),
            sqrt(maxPixels.toDouble()/(width.toLong()*height)))
        return maxOf(1,(width*scale).roundToInt()) to maxOf(1,(height*scale).roundToInt())
    }

    internal fun decode(uri: Uri, maxEdge: Int, maxPixels: Long): Decoded {
        if (Build.VERSION.SDK_INT >= 28) {
            var resized = false
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver,uri)) { decoder,info,_ ->
                val (width,height) = dimensions(info.size.width,info.size.height,maxEdge,maxPixels)
                resized = width != info.size.width || height != info.size.height
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                decoder.setTargetSize(width,height)
            }
            // Keep a predictable 8-bit photo working buffer. The managed decoder
            // already converts the embedded profile and applies EXIF orientation.
            if (bitmap.config == Bitmap.Config.ARGB_8888) return Decoded(bitmap,resized)
            val copy = bitmap.copy(Bitmap.Config.ARGB_8888,false)
                ?: throw IOException("无法创建照片工作缓冲区")
            bitmap.recycle()
            return Decoded(copy,resized)
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        (resolver.openInputStream(uri) ?: throw IOException("无法打开照片")).use {
            BitmapFactory.decodeStream(it,null,bounds)
        }
        val (width,height) = dimensions(bounds.outWidth,bounds.outHeight,maxEdge,maxPixels)
        var sample = 1
        while (bounds.outWidth/(sample*2) >= width && bounds.outHeight/(sample*2) >= height) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        }
        var bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it,null,options) }
            ?: throw IOException("不支持此照片格式或文件已损坏")
        if (bitmap.width != width || bitmap.height != height) {
            val scaled = Bitmap.createScaledBitmap(bitmap,width,height,true)
            if (scaled !== bitmap) bitmap.recycle()
            bitmap = scaled
        }
        val orientation = resolver.openInputStream(uri)?.use { ExifOrientation.read(it) } ?: 1
        val matrix = Matrix().apply {
            when (orientation) {
                2 -> setScale(-1f,1f)
                3 -> setRotate(180f)
                4 -> setScale(1f,-1f)
                5 -> { setRotate(90f); postScale(-1f,1f) }
                6 -> setRotate(90f)
                7 -> { setRotate(-90f); postScale(-1f,1f) }
                8 -> setRotate(-90f)
            }
        }
        if (!matrix.isIdentity) {
            val oriented = Bitmap.createBitmap(bitmap,0,0,bitmap.width,bitmap.height,matrix,true)
            if (oriented !== bitmap) bitmap.recycle()
            bitmap = oriented
        }
        return Decoded(bitmap,width != bounds.outWidth || height != bounds.outHeight)
    }

    @Synchronized
    internal fun transform(film: FilmChoice, intensity: Int): (ShortArray,FloatArray,Int,Int) -> Unit {
        require(intensity in 0..200) { "强度必须在 0 到 200 之间" }
        if (film.id == cachedId && intensity == cachedIntensity) return requireNotNull(cachedTransform)
        val lut = if (film.id == cachedId) requireNotNull(cachedLut) else when (film.model) {
            "rgb" -> context.assets.open(film.asset).buffered().use { RgbFilmLutIO.read(it) }
            "hsv", "direct", "provider-bw" -> context.assets.open(film.asset).buffered().use {
                HsvFilmLutIO.read(it,allowEndpoint32768 = film.model == "direct")
            }
            else -> throw IOException("该胶片暂不可用")
        }
        // Same operation order as NativeWhiteBalanceRgb.create and the two
        // withWideGamutIntensity factories. WB continues above100; film blend caps at1.
        val t = intensity.toFloat()/100f
        val gains = NativeWhiteBalanceRgb.fromGains(
            (1f-t)+t*film.baseRed, (1f-t)+t*film.baseGreen, (1f-t)+t*film.baseBlue)
        val acceleratedEntry: ((ShortArray,FloatArray,Int,Int) -> Unit)? = nativeEntry?.let { accelerator ->
            { src,dst,width,x -> accelerator.render(src,dst,width,x) }
        }
        val render: (ShortArray,FloatArray,Int,Int) -> Unit = when (lut) {
            is RgbFilmLut -> {
                val pipeline = FixedSrgbRgbFilmPipeline(entry,lut,gains,minOf(t,1f),acceleratedEntry)
                val function: (ShortArray,FloatArray,Int,Int) -> Unit =
                    { src,dst,width,x ->
                        pipeline.renderRgb16ExactSampling0(src,dst,width,x)
                    }
                function
            }
            is HsvFilmLut -> {
                // debug.cxo.film=kotlin forces the Kotlin reference for A/B and rollback.
                val filmMode = NativeRgbFilm.abMode()
                val filmNative = useNativeFilm && !"kotlin".equals(filmMode, ignoreCase = true)
                val nativeFilm = NativeRgbFilm.create(lut, filmNative)
                val exactFilm: (FloatArray,FloatArray,Float) -> Unit = { src,dst,strength ->
                    val filmStart = System.nanoTime()
                    if (nativeFilm != null) nativeFilm.render(src,dst,strength)
                    else lut.renderRgb(src,dst,strength)
                    debugFilmNanos.add(System.nanoTime() - filmStart)
                }
                val pipeline = FixedSrgbFilmPipeline(entry,lut,gains,minOf(t,1f),acceleratedEntry,exactFilm)
                val function: (ShortArray,FloatArray,Int,Int) -> Unit =
                    { src,dst,width,x ->
                        val pipeStart = System.nanoTime()
                        pipeline.renderRgb16ExactSampling0(src,dst,width,x)
                        debugPipelineNanos.add(System.nanoTime() - pipeStart)
                    }
                function
            }
            else -> throw IOException("该胶片暂不可用")
        }
        cachedId = film.id; cachedLut = lut; cachedIntensity = intensity; cachedTransform = render
        return render
    }

    /** Input arrays belong to a tile/row worker, never to a retained source. */
    internal fun developedRgbTransform(film: FilmChoice, intensity: Int,
                                       settings: PostProcessSettings): (ShortArray, FloatArray, Int, Int) -> Unit {
        val filmTransform: (ShortArray, FloatArray, Int, Int) -> Unit = if (intensity == 0) {
            { input, output, _, _ ->
                for (i in input.indices) output[i] = (input[i].toInt() and 65535) / 65535f
            }
        } else transform(film, intensity)
        if (settings.isIdentity) return filmTransform
        val development = PostProcessTransform.cached(settings)
        return { input, output, width, x ->
            val postStart = System.nanoTime()
            development.applyRgb16InPlace(input)
            PostProcessProbe.rgb16.add(System.nanoTime() - postStart)
            filmTransform(input, output, width, x)
        }
    }

    /** Zero bypasses the film/CMM roundtrip. Grain still runs in its calibrated
     * working space; add only its sRGB delta so a zero grain delta cannot tint the base. */
    internal fun finishRgbOutput(values: FloatArray, width: Int, x: Int, intensity: Int,
                                 hasGrain: Boolean, applyGrain: (FloatArray) -> Unit) {
        if (intensity != 0) {
            applyGrain(values)
            outputCmm.render(values, values)
            return
        }
        if (!hasGrain) return
        val codes = ShortArray(values.size) { (values[it] * 65535f).roundToInt().coerceIn(0,65535).toShort() }
        val baseline = FloatArray(values.size)
        entry.renderRgb16ExactSampling0(codes, baseline, width, x)
        val grained = baseline.copyOf()
        applyGrain(grained)
        outputCmm.render(baseline, baseline)
        outputCmm.render(grained, grained)
        for (i in values.indices) values[i] = (values[i] + grained[i] - baseline[i]).coerceIn(0f,1f)
    }

    fun render(source: Bitmap, film: FilmChoice, progress: (Int) -> Unit, cancelled: () -> Boolean,
               intensity: Int = 100, grain: PhotoGrainLayer? = null, rawUri: Uri? = null,
               post: PostEditingSettings = PostEditingSettings(), interactive: Boolean = false): Bitmap {
        checkCancelled(cancelled)
        require(intensity in 0..200) { "强度必须在 0 到 200 之间" }
        if (ExperimentalLab.isAvailable) {
            ExperimentalLab.facade.renderExperimentalPreview(
                context = context,
                processor = this,
                source = source,
                film = film,
                progress = progress,
                cancelled = cancelled,
                intensity = intensity,
                grain = grain,
                rawUri = rawUri,
                post = post,
                interactive = interactive,
            )?.let { stage ->
                progress(100)
                return stage.value
            }
        }
        if (rawUri != null && post.lens?.isActive == true && DepthLab.enabled) {
            val snapshot = LensInput(java.util.concurrent.Executor { it.run() }, this, rawUri, film, intensity, post) { grain }
            return requireNotNull(DepthLab.bridge).preview(context, source, snapshot, post.lens, interactive, false, cancelled)
        }
        if (rawUri != null) {
            try {
                // Grain's native preview builds on a power-of-two level grid, so a
                // precise grained render cannot use the 1280 decimated preview
                // grid. Interactive grained frames are the exception: their grain
                // layer is prepared for the decimated target grid, so they reuse it
                // like the grain-free renders do. awaitOpen catches the grid build
                // racing this first film render; the plain open() below would miss
                // it and pay the full decode.
                if (grain == null || interactive) preview16.awaitOpen(rawUri, AWAIT_GRID_MS, cancelled)?.use { raw ->
                    // The caller's grid is whatever preview it already displays, and
                    // a grained one is a level grid — twice the base edge. Asking a
                    // smaller grid for that size would upscale it, so this request
                    // falls through to the real decode instead.
                    if (source.width <= raw.displayWidth && source.height <= raw.displayHeight &&
                        (grain == null || (grain.width == source.width && grain.height == source.height))) {
                        return renderCameraPreview(raw, source, film, intensity, grain, post, cancelled, interactive, progress)
                    }
                }
                rawStore.openAppleProRaw(rawUri, cancelled)?.use { raw ->
                    grain?.requireDimensions(source.width, source.height)
                    val result = renderProfiledDngPreview(raw, source.width, source.height,
                        dngTransform(raw, film, intensity, cancelled, post.development, interactive), grain, cancelled)
                    progress(100)
                    return applyPostEditing(context, result, post, cancelled)
                }
                rawStore.openCameraIfRaw(rawUri, cancelled)?.use { raw ->
                    // The base cache may have answered the open, in which case this is
                    // the first full decode of the photo and the only chance to build
                    // the decimated grid for the next one.
                    if (grain == null) preview16.storeAsync(rawUri, raw)
                    // A grained render needs the full frame for the grain phase, but
                    // its scene statistics do not: the grid sample is the same one
                    // every grain-free render of this photo uses. awaitOpen also
                    // catches the first-open race where the grid is still building.
                    val statistics = preview16.awaitOpen(rawUri, AWAIT_GRID_MS, cancelled)
                    try {
                        return renderCameraPreview(raw, source, film, intensity, grain, post,
                            cancelled, interactive, progress, statistics)
                    } finally {
                        statistics?.close()
                    }
                }
            } catch (failure: Throwable) {
                if (failure is CancellationException || cancelled() || !isUnusableRaw(failure)) throw failure
                DiagTrace.log("CXOPerf", "RAW_RENDER_FALLBACK uri=$rawUri ${failure.message}")
                // The displayed pixels already are the fallback develop (generic
                // sRGB RAW bridge or the embedded JPEG). For the film stage they
                // are an ordinary photo: fall through to the sRGB path below so
                // the film, its intensity and post processing all apply.
            }
        }
        grain?.requireDimensions(source.width,source.height)
        val apply = developedRgbTransform(film,intensity,post.development)
        val total = source.width.toLong()*source.height
        var completed = 0L; var last = -1
        // Interactive previews of ordinary images use the same independent row
        // transforms on the export pool, as the RAW preview workers do. Only
        // grain-free frames take this path: a grain layer is prepared for the
        // tile grid and stays on the serial adapter.
        val parallel = if (interactive && total >= 65536 && grain == null)
            ParallelFilmTransform(apply, cancelled, after = { values, width, x, _ ->
                finishRgbOutput(values, width, x, intensity, false) {}
            }, workers = minOf(4, exportWorkers)) else null
        val result = parallel.use {
            val adapter = if (parallel != null) BitmapFilmAdapter(minOf(source.width, 1024), 64)
                else BitmapFilmAdapter(256,16)
            adapter.renderSrgb16(source,transform = Srgb16TileTransform { input,output,count,x,y,width ->
                checkCancelled(cancelled)
                val src = if (input.size == count*3) input else input.copyOf(count*3)
                val dst = if (output.size == count*3) output else FloatArray(count*3)
                if (parallel != null) parallel.render(src,dst,width,x,y) else {
                    apply(src,dst,width,x)
                    finishRgbOutput(dst, width, x, intensity, grain != null) { values ->
                        grain?.kernel?.renderNormalizedRgb(values,values,width,x,y)
                    }
                }
                if (dst !== output) dst.copyInto(output)
                completed += count
                val percent = (completed*100/total).toInt()
                if (percent != last) { last = percent; progress(percent) }
                checkCancelled(cancelled)
            })
        }
        return applyPostEditing(context,result,post,cancelled)
    }

    /** One camera-linear frame → film preview at the caller's grid. Shared by the
     * full decode and by the decimated grid cache, so both paths produce the same
     * pixels for the same target: the cache was built with the renderer's own
     * nearest-neighbour law, and a 1:1 read resamples nothing. [statistics] may
     * hand the decimated grid in while [raw] is the full decode — the grained
     * preview then samples the scene from the grid instead of the 8842-row frame. */
    private fun renderCameraPreview(raw: RawCameraLinear16Photo, source: Bitmap, film: FilmChoice,
                                    intensity: Int, grain: PhotoGrainLayer?, post: PostEditingSettings,
                                    cancelled: () -> Boolean, interactive: Boolean,
                                    progress: (Int) -> Unit,
                                    statistics: RawCameraLinear16Photo? = null): Bitmap {
        rawPipeline.requireSupported(raw, if (intensity == 0) null else film)
        progress(10)
        grain?.requireDimensions(source.width, source.height)
        val result = rawPipeline.renderPreview(raw, film,
            max(source.width, source.height).coerceAtLeast(1),
            source.width.toLong() * source.height, cancelled, intensity,
            targetDisplaySize = source.width to source.height, development = post.development,
            interactive = interactive, statistics = statistics) { row, width, y ->
            grain?.renderPreviewSourceLayout(row, row, width, 0, y)
        }
        val edited = applyPostEditing(context, result, post, cancelled)
        progress(100)
        return edited
    }

    /**
     * 1:1 sensor tile for a zoomed viewport.
     *
     * Full resolution only exists in the RAW store's decoded frame, and the
     * store may have dropped it while the preview was served from the 1280 grid,
     * so the first call after an open can pay that decode (measured 671–710 ms)
     * and later ones are cache hits. Nothing here is on the import path.
     *
     * Statistics are taken from [RawPreview16Cache]'s grid — the same sample the
     * 1280 preview was developed with — because a full-frame sample would give
     * the tile a slightly different exposure and make detail zoom visibly shift
     * the picture. Grain is applied at native coordinates by the caller.
     */
    fun renderDetail(uri: Uri, film: FilmChoice, intensity: Int, grain: PhotoGrainLayer?,
                     post: PostEditingSettings, window: DetailWindow,
                     cancelled: () -> Boolean = { false }): DetailTile? {
        checkCancelled(cancelled)
        // Profiled linear DNGs (Apple ProRAW) are three-channel LinearRaw: they
        // carry no CFA, so the calibrated Bayer decoder rejects them -- and the
        // FlashRaw compatibility library used for that decoder crashes in its
        // destructor when it rejects one. They have their own domain and their
        // own preview renderer, so zoom must use it too.
        if (rawStore.isAppleProRaw(uri)) {
            return rawStore.openAppleProRaw(uri, cancelled)?.use { dng ->
                renderDngDetail(dng, film, intensity, grain, post, window, cancelled)
            }
        }
        // MP7: HEIC 1:1 tiles come from the same direct platform decode as the
        // streaming export. Output is already display-oriented, so orientation
        // is 1; previously this path returned null (RegionSrgbPhoto is JPEG/PNG).
        heifStore.openRows(uri, cancelled)?.let { source ->
            return source.use { renderSrgbDetail(it, uri, film, intensity, grain, post, window, cancelled) }
        }
        val cameraTile = try {
            rawStore.openCameraIfRaw(uri, cancelled)?.use { raw ->
                checkCancelled(cancelled)
                rawPipeline.requireSupported(raw, if (intensity == 0) null else film)
            val grid = DetailGrid.resolve(window, raw.width, raw.height, raw.orientation)
            if (grid == null) {
                DiagTrace.log("CXOPerf", "RAW_DETAIL skipped window=${window.left},${window.top}," +
                    "${window.right},${window.bottom} scale=${window.scale} drawable=${window.drawableWidth}x${window.drawableHeight} " +
                    "sensor=${raw.width}x${raw.height} orientation=${raw.orientation}")
                return null
            }
            val started = SystemClock.elapsedRealtime()
            // A level-grid grain layer cannot follow a decimated tile: its phase
            // is the level's, not the sensor's. Only the native layer is passed.
            val native = grain?.takeIf { it.invocationScale == 0 }
            // Scene statistics come from the 1280 grid whenever it exists: the
            // population every preview of this photo samples, grain-free and
            // grained alike (a grained preview reads the full frame for its
            // grain phase but still takes its statistics from the grid, see
            // render()). A native-grain tile used to sample the full frame here,
            // which put its exposure slightly beside the preview it zooms into.
            // Picking any other population also makes the pipeline recompute
            // the sample on every zoom.
            val statistics = preview16.open(uri)
            try {
                val sensor = rawPipeline.renderWindow(raw, statistics, film, intensity, post.development,
                    columns = grid.columns, rows = grid.rows,
                    cancelled = cancelled,
                    grainRow = native?.let { layer -> { row, left, span, y ->
                        layer.renderSourceLayout(row, row, span, left, y)
                    } })
                val oriented = rawPipeline.applyOrientation(sensor, raw.orientation)
                val tile = applyPostRegion(context, oriented, post,
                    grid.displayLeft, grid.displayTop, raw.displayWidth, raw.displayHeight, cancelled)
                DiagTrace.log("CXOPerf", "RAW_DETAIL ${grid.logLabel()} grain=${native != null} " +
                    "statistics=${statistics != null} elapsedMs=${SystemClock.elapsedRealtime() - started}")
                if (DebugFlags.flag("debug.cxo.detailcheck", false)) {
                    checkTileAgainstFrame(raw, film, intensity, post, grid, tile, cancelled)
                }
                DetailTile(tile, grid.placeLeft, grid.placeTop, grid.placeRight, grid.placeBottom,
                    window.drawableWidth, window.drawableHeight, window.scale)
            } finally {
                statistics?.close()
            }
        }
        } catch (failure: Throwable) {
            if (failure is CancellationException || cancelled() || !isUnusableRaw(failure)) throw failure
            // A fallback RAW has no calibrated window renderer; zoom degrades
            // to the preview upscale, exactly as for an ordinary bitmap.
            DiagTrace.log("CXOPerf", "RAW_DETAIL_FALLBACK ${failure.message}")
            null
        }
        if (cameraTile != null) return cameraTile
        // A fallback RAW the calibrated pipeline cannot serve: its preview pixels
        // are the generic sRGB bridge. Zoom must stay on that same source — on
        // some OEM ROMs the platform happily decodes a DNG as its embedded JPEG,
        // which would put the tile on a different (brighter) colour chain.
        val bridge = tierOrNull { rawStore.openIfRaw(uri, cancelled) }
        if (bridge != null) return bridge.use { srgb ->
            renderDngDetail(srgb, film, intensity, grain, post, window, cancelled,
                rowTransform = developedRgbTransform(film, intensity, post.development), domain = "srgb")
        }
        // JPEG/PNG have no Bayer source, so only the strip decoder can supply
        // 1:1 pixels. It is the same source the preview and export develop from,
        // which keeps the tile on the identical colour chain.
        val srgb = RegionSrgbPhoto.open(context, uri) ?: return null
        return renderSrgbDetail(srgb, uri, film, intensity, grain, post, window, cancelled)
    }

    /**
     * 1:1 tile for an sRGB row source (JPEG/PNG strips or a direct HEIC decode).
     *
     * [SrgbRowSource] yields raw-layout rows (sensor space) of the original;
     * the development chain is the preview's own ([developedRgbTransform] →
     * [finishRgbOutput]), so no second colour path can drift away from it.
     * Orientation mirrors the RAW tile: render in sensor space, then apply the
     * EXIF turn, then the edge decoration at the tile's real position.
     * For HEIC [SrgbRowSource.orientation] is 1 (already display-oriented).
     */
    private fun renderSrgbDetail(source: SrgbRowSource, uri: Uri, film: FilmChoice, intensity: Int,
                                 grain: PhotoGrainLayer?, post: PostEditingSettings,
                                 window: DetailWindow, cancelled: () -> Boolean): DetailTile? {
        checkCancelled(cancelled)
        return source.use {
            val grid = DetailGrid.resolve(window, source.width, source.height, source.orientation)
            if (grid == null) {
                DiagTrace.log("CXOPerf", "SRGB_DETAIL skipped window=${window.left},${window.top}," +
                    "${window.right},${window.bottom} scale=${window.scale} " +
                    "drawable=${window.drawableWidth}x${window.drawableHeight} " +
                    "source=${source.width}x${source.height} orientation=${source.orientation}")
                return null
            }
            if (cancelled()) return null
            val started = SystemClock.elapsedRealtime()
            // Same rule as the RAW tile: a level-grid layer cannot follow a 1:1
            // tile, because its phase belongs to that level's pixel grid.
            val native = grain?.takeIf { it.invocationScale == 0 }
            val apply = developedRgbTransform(film, intensity, post.development)
            val width = grid.columns.size
            val height = grid.rows.size
            val leftmost = grid.columns.min()
            val span = grid.columns.max() - leftmost + 1
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val sourceRow = IntArray(source.width)
            val offsets = IntArray(width) { grid.columns[it] }
            val relative = IntArray(width) { (grid.columns[it] - leftmost) * 3 }
            val input = ShortArray(width * 3)
            val floats = FloatArray(width * 3)
            val alphaRow = IntArray(width)
            val spanRow = native?.let { FloatArray(span * 3) }
            val argb = IntArray(width)
            try {
                for (dy in 0 until height) {
                    checkCancelled(cancelled)
                    // One strip read per tile row: the strip decoder keeps its
                    // decoded band, so consecutive rows do not re-decode.
                    source.readRows(grid.rows[dy], 1, sourceRow)
                    for (dx in 0 until width) {
                        val pixel = sourceRow[offsets[dx]]
                        val to = dx * 3
                        input[to] = (Color.red(pixel) * 257).toShort()
                        input[to + 1] = (Color.green(pixel) * 257).toShort()
                        input[to + 2] = (Color.blue(pixel) * 257).toShort()
                        alphaRow[dx] = Color.alpha(pixel)
                    }
                    // Grain runs in source phase at the tile's global columns;
                    // the film/entry sampling0 lane must use the same origin or
                    // the tile drifts from a 1:1 render when leftmost % 4 != 0.
                    apply(input, floats, width, leftmost)
                    // Grain runs in source phase on a sparse row at the tile's
                    // global columns, so the film/entry sampling0 lane shares the
                    // same origin (apply above) and the tile does not drift from
                    // a 1:1 render when leftmost % 4 != 0. finishRgbOutput owns
                    // everything around the grain, so the tile follows the preview
                    // at every intensity. At zero the base stays untouched sRGB
                    // and the preview adds only the delta of entry -> grain in the
                    // working space -> output CMM; grain used to be added straight
                    // to the sRGB values here, skipping both colour stages, which
                    // left the zoomed tile beside its preview.
                    finishRgbOutput(floats, width, leftmost, intensity, spanRow != null) { values ->
                        // hasGrain only steers the intensity-0 branch; at other
                        // intensities the callback runs regardless, so a tile
                        // without a layer leaves the values alone here.
                        val sparse = spanRow ?: return@finishRgbOutput
                        // Filler between real samples is never read back as a value:
                        // grain is a pointwise function of the pixel coordinate.
                        java.util.Arrays.fill(sparse, 0.5f)
                        for (dx in 0 until width) {
                            val to = relative[dx]
                            sparse[to] = values[dx * 3]
                            sparse[to + 1] = values[dx * 3 + 1]
                            sparse[to + 2] = values[dx * 3 + 2]
                        }
                        requireNotNull(native).renderSourceLayout(sparse, sparse, span, leftmost, grid.rows[dy])
                        for (dx in 0 until width) {
                            val from = relative[dx]
                            values[dx * 3] = sparse[from]
                            values[dx * 3 + 1] = sparse[from + 1]
                            values[dx * 3 + 2] = sparse[from + 2]
                        }
                    }
                    for (dx in 0 until width) {
                        val i = dx * 3
                        fun channel(value: Float): Int {
                            require(value.isFinite()) { "胶片计算产生无效色彩" }
                            return (value.coerceIn(0f, 1f) * 255f).roundToInt()
                        }
                        argb[dx] = Color.argb(alphaRow[dx],
                            channel(floats[i]), channel(floats[i + 1]), channel(floats[i + 2]))
                    }
                    bitmap.setPixels(argb, 0, width, 0, dy, width, 1)
                }
                val oriented = rawPipeline.applyOrientation(bitmap, source.orientation)
                val tile = applyPostRegion(context, oriented, post,
                    grid.displayLeft, grid.displayTop, source.displayWidth, source.displayHeight, cancelled)
                DiagTrace.log("CXOPerf", "SRGB_DETAIL ${grid.logLabel()} grain=${native != null} " +
                    "elapsedMs=${SystemClock.elapsedRealtime() - started} source=${source.width}x${source.height}")
                if (DebugFlags.flag("debug.cxo.detailcheck", false)) {
                    checkSrgbTileAgainstFrame(uri, film, intensity, post, grid, tile,
                        source.displayWidth, source.displayHeight, cancelled)
                }
                DetailTile(tile, grid.placeLeft, grid.placeTop, grid.placeRight, grid.placeBottom,
                    window.drawableWidth, window.drawableHeight, window.scale)
            } catch (failure: Throwable) {
                bitmap.recycle()
                throw failure
            }
        }
    }

    /** Same self-check as the RAW tile: the tile must equal the preview's own
     * development of that rectangle. Grain is off in the reference because the
     * preview's grain sits on the preview grid, not on the source grid. */
    private fun checkSrgbTileAgainstFrame(uri: Uri, film: FilmChoice, intensity: Int,
                                          post: PostEditingSettings, grid: DetailGrid, tile: Bitmap,
                                          displayWidth: Int, displayHeight: Int,
                                          cancelled: () -> Boolean) {
        val reference = runCatching {
            val frame = decode(uri, 1280, 2_000_000L).bitmap
            try {
                render(frame, film, {}, cancelled, intensity, grain = null, post = post)
            } finally {
                frame.recycle()
            }
        }.getOrNull() ?: return
        var crop: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            val x = reference.width.toDouble() / displayWidth
            val y = reference.height.toDouble() / displayHeight
            val left = (grid.displayLeft * x).toInt().coerceIn(0, reference.width - 1)
            val top = (grid.displayTop * y).toInt().coerceIn(0, reference.height - 1)
            val width = kotlin.math.round(grid.displayWidth * x).toInt().coerceIn(1, reference.width - left)
            val height = kotlin.math.round(grid.displayHeight * y).toInt().coerceIn(1, reference.height - top)
            crop = Bitmap.createBitmap(reference, left, top, width, height)
            scaled = Bitmap.createScaledBitmap(tile, width, height, true)
            val a = IntArray(width)
            val b = IntArray(width)
            var sum = 0L
            for (row in 0 until height) {
                if (cancelled()) return
                scaled.getPixels(a, 0, width, 0, row, width, 1)
                crop.getPixels(b, 0, width, 0, row, width, 1)
                for (i in a.indices) {
                    sum += kotlin.math.abs((a[i] shr 16 and 255) - (b[i] shr 16 and 255))
                    sum += kotlin.math.abs((a[i] shr 8 and 255) - (b[i] shr 8 and 255))
                    sum += kotlin.math.abs((a[i] and 255) - (b[i] and 255))
                }
            }
            val hits = width.toLong() * height * 3
            DiagTrace.log("CXOPerf", "SRGB_DETAIL_CHECK mad=${sum.toFloat() / hits} " +
                "window=${grid.displayLeft},${grid.displayTop},${grid.displayRight},${grid.displayBottom} " +
                "reference=${reference.width}x${reference.height}")
        } finally {
            if (scaled !== null && scaled !== crop) scaled.recycle()
            if (crop !== null && crop !== reference) crop.recycle()
            reference.recycle()
        }
    }

    /**
     * 1:1 tile for a profiled linear DNG (Apple ProRAW). Window geometry is the
     * same [DetailGrid] the Bayer path uses -- it only needs the sensor size and
     * the EXIF orientation -- and the colour chain is the ProRAW preview's own
     * ([dngTransform], then native grain, then the output CMM). Only the source
     * side differs: instead of a decimated whole frame, each tile row is read
     * straight from the RGB16 cache at the window's absolute sensor row.
     */
    private fun renderDngDetail(dng: RawSrgb16Photo, film: FilmChoice, intensity: Int,
                                grain: PhotoGrainLayer?, post: PostEditingSettings,
                                window: DetailWindow, cancelled: () -> Boolean,
                                rowTransform: ((ShortArray, FloatArray, Int, Int) -> Unit)? = null,
                                domain: String = "ProRAW"): DetailTile? {
        checkCancelled(cancelled)
        val grid = DetailGrid.resolve(window, dng.width, dng.height, dng.orientation) ?: run {
            DiagTrace.log("CXOPerf", "RAW_DETAIL skipped domain=$domain window=${window.left},${window.top}," +
                "${window.right},${window.bottom} scale=${window.scale} " +
                "drawable=${window.drawableWidth}x${window.drawableHeight} " +
                "sensor=${dng.width}x${dng.height} orientation=${dng.orientation}")
            return null
        }
        val started = SystemClock.elapsedRealtime()
        // A level-grid grain layer cannot follow a 1:1 tile: its phase belongs to
        // the level, not the sensor. Only the native layer is passed, exactly as
        // in the Bayer path.
        val native = grain?.takeIf { it.invocationScale == 0 }
        val transform = rowTransform ?: dngTransform(dng, if (intensity == 0) null else film, intensity,
            cancelled, post.development)
        val width = grid.columns.size
        val height = grid.rows.size
        val leftmost = grid.columns.min()
        val rightmost = grid.columns.max()
        val span = rightmost - leftmost + 1
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        // P10: read only the window [leftmost, rightmost] of each sensor row.
        // A detail tile spans a few hundred pixels of a 6000 px frame, so whole
        // rows used to pull ~8x the bytes in 16-bit RGB. The offset indices are
        // relative to leftmost; the sparse grain row keeps sensor x via leftmost.
        val offsets = IntArray(width) { (grid.columns[it] - leftmost) * 3 }
        val relative = IntArray(width) { (grid.columns[it] - leftmost) * 3 }
        val workers = rawPipeline.detailWorkerCount(height)
        // One row's buffers are private to a worker. The DNG transform owns its
        // own ThreadLocal scratch and the grain/CMM kernels are immutable, so
        // the only per-worker resources here are the cache handle and arrays.
        fun buffers() = DetailRowBuffers(width, span, span, native != null)
        fun renderRow(source: RawSrgb16Photo, sensorY: Int, b: DetailRowBuffers,
                      out: IntArray, outOffset: Int, stopped: () -> Boolean) {
            checkCancelled(cancelled)
            if (stopped()) return
            source.readRowWindow(sensorY, leftmost, span, b.source)
            for (dx in 0 until width) {
                val from = offsets[dx]
                val to = dx * 3
                b.sampled[to] = b.source[from]
                b.sampled[to + 1] = b.source[from + 1]
                b.sampled[to + 2] = b.source[from + 2]
            }
            // The row transform gets the tile's global column origin: the
            // bridge-sRGB route (developedRgbTransform) keeps the entry's
            // sampling0 lanes on it, so x=0 drifted the tile from a 1:1 render
            // whenever leftmost % 4 != 0. The ProRAW transform ignores x.
            transform(b.sampled, b.floats, width, leftmost)
            // Grain runs on a sparse row at true sensor offsets: it is a pointwise
            // function of the pixel's own coordinate, so the gaps are harmless
            // filler while the tile keeps the sensor's native phase.
            fun addGrain(values: FloatArray) {
                // finishRgbOutput calls its callback at every intensity, with or
                // without a layer (hasGrain only steers the intensity-0 branch);
                // nothing to add when the tile has none.
                val sparse = b.span ?: return
                java.util.Arrays.fill(sparse, 0.5f)
                for (dx in 0 until width) {
                    val to = relative[dx]
                    sparse[to] = values[dx * 3]
                    sparse[to + 1] = values[dx * 3 + 1]
                    sparse[to + 2] = values[dx * 3 + 2]
                }
                requireNotNull(native).renderSourceLayout(sparse, sparse, span, leftmost, sensorY)
                for (dx in 0 until width) {
                    val from = relative[dx]
                    values[dx * 3] = sparse[from]
                    values[dx * 3 + 1] = sparse[from + 1]
                    values[dx * 3 + 2] = sparse[from + 2]
                }
            }
            val row: FloatArray
            if (rowTransform == null) {
                // ProRAW / Indigo: grain in the working space, then the output
                // CMM, in the order of the tile's own preview
                // (renderProfiledDngPreview).
                row = if (b.span != null) {
                    b.floats.copyInto(b.cmm)
                    addGrain(b.cmm)
                    b.cmm
                } else b.floats
                outputCmm.render(row, row)
            } else {
                // Bridge sRGB: the preview is the sRGB render() path, so the tile
                // ends through the same finishRgbOutput. At intensity 0 that is the
                // delta method (entry -> grain in the working space -> output CMM,
                // add the sRGB delta); grain used to be added straight to the sRGB
                // values and pushed through the CMM, which left the zoomed tile
                // beside its preview exactly as in renderSrgbDetail.
                finishRgbOutput(b.floats, width, leftmost, intensity, native != null, ::addGrain)
                row = b.floats
            }
            for (dx in 0 until width) {
                val i = dx * 3
                out[outOffset + dx] = Color.rgb((row[i].coerceIn(0f, 1f) * 255f).roundToInt(),
                    (row[i + 1].coerceIn(0f, 1f) * 255f).roundToInt(),
                    (row[i + 2].coerceIn(0f, 1f) * 255f).roundToInt())
            }
        }
        try {
            if (workers <= 1) {
                val b = buffers()
                val argb = IntArray(width)
                for (dy in 0 until height) {
                    renderRow(dng, grid.rows[dy], b, argb, 0) { false }
                    bitmap.setPixels(argb, 0, width, 0, dy, width, 1)
                }
            } else {
                // The caller owns `dng` and closes it after this method returns;
                // only the extra sibling handles belong to this render.
                val chunks = rawPipeline.detailChunkCount(height, workers)
                val handles = ArrayList<RawSrgb16Photo>(chunks)
                handles.add(dng)
                repeat(chunks - 1) { handles.add(dng.openSibling()) }
                try {
                    val pixels = IntArray(width * height)
                    rawPipeline.runDetailChunks(height, workers, cancelled) { index, start, end, stopped ->
                        val handle = handles[minOf(index, handles.lastIndex)]
                        val b = buffers()
                        for (dy in start until end) renderRow(handle, grid.rows[dy], b, pixels, dy * width, stopped)
                    }
                    // One bulk write on the caller's thread: concurrent
                    // setPixels() calls on the same Bitmap are never required.
                    bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
                } finally {
                    for (i in 1 until handles.size) handles[i].close()
                }
            }
        } catch (failure: Throwable) {
            bitmap.recycle(); throw failure
        }
        val oriented = rawPipeline.applyOrientation(bitmap, dng.orientation)
        val tile = applyPostRegion(context, oriented, post,
            grid.displayLeft, grid.displayTop, dng.displayWidth, dng.displayHeight, cancelled)
        DiagTrace.log("CXOPerf", "RAW_DETAIL domain=$domain ${grid.logLabel()} grain=${native != null} " +
            "workers=$workers elapsedMs=${SystemClock.elapsedRealtime() - started}")
        if (DebugFlags.flag("debug.cxo.detailcheck", false)) {
            checkDngTileAgainstFrame(dng, film, intensity, post, grid, tile, cancelled)
        }
        return DetailTile(tile, grid.placeLeft, grid.placeTop, grid.placeRight, grid.placeBottom,
                    window.drawableWidth, window.drawableHeight, window.scale)
    }

    /** ProRAW counterpart of [checkTileAgainstFrame]: the reference comes from the
     * profiled-linear whole-frame renderer, at half the frame's long edge. */
    private fun checkDngTileAgainstFrame(dng: RawSrgb16Photo, film: FilmChoice, intensity: Int,
                                         post: PostEditingSettings, grid: DetailGrid, tile: Bitmap,
                                         cancelled: () -> Boolean) {
        val half = maxOf(dng.displayWidth, dng.displayHeight) / 2
        val scale = half.toDouble() / maxOf(dng.displayWidth, dng.displayHeight)
        val full = renderProfiledDngPreview(dng,
            max(1, (dng.displayWidth * scale).toInt()), max(1, (dng.displayHeight * scale).toInt()),
            dngTransform(dng, if (intensity == 0) null else film, intensity, cancelled, post.development),
            null, cancelled)
        var crop: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            val factor = full.width.toDouble() / dng.displayWidth
            val left = (grid.displayLeft * factor).toInt().coerceIn(0, full.width - 1)
            val top = (grid.displayTop * factor).toInt().coerceIn(0, full.height - 1)
            val width = kotlin.math.round(grid.displayWidth * factor).toInt().coerceIn(1, full.width - left)
            val height = kotlin.math.round(grid.displayHeight * factor).toInt().coerceIn(1, full.height - top)
            crop = Bitmap.createBitmap(full, left, top, width, height)
            scaled = Bitmap.createScaledBitmap(tile, width, height, true)
            val a = IntArray(width)
            val b = IntArray(width)
            var sum = 0L
            for (y in 0 until height) {
                if (cancelled()) return
                scaled.getPixels(a, 0, width, 0, y, width, 1)
                crop.getPixels(b, 0, width, 0, y, width, 1)
                for (x in a.indices) {
                    sum += kotlin.math.abs((a[x] shr 16 and 255) - (b[x] shr 16 and 255))
                    sum += kotlin.math.abs((a[x] shr 8 and 255) - (b[x] shr 8 and 255))
                    sum += kotlin.math.abs((a[x] and 255) - (b[x] and 255))
                }
            }
            val hits = width.toLong() * height * 3
            // Grain is a pointwise native-phase layer on the tile only, so the
            // raw difference is dominated by noise. Decimate both sides to ~1/8
            // before the structural comparison: single-pixel grain averages out,
            // a mirrored or displaced table does not.
            val smallWidth = max(24, width / 8)
            val smallHeight = max(24, height / 8)
            val scaledSmall = Bitmap.createScaledBitmap(scaled, smallWidth, smallHeight, true)
            val cropSmall = Bitmap.createScaledBitmap(crop, smallWidth, smallHeight, true)
            try {
                val c = IntArray(smallWidth)
                val d = IntArray(smallWidth)
                var low = 0L
                for (y in 0 until smallHeight) {
                    scaledSmall.getPixels(c, 0, smallWidth, 0, y, smallWidth, 1)
                    cropSmall.getPixels(d, 0, smallWidth, 0, y, smallWidth, 1)
                    for (x in c.indices) {
                        low += kotlin.math.abs((c[x] shr 16 and 255) - (d[x] shr 16 and 255))
                        low += kotlin.math.abs((c[x] shr 8 and 255) - (d[x] shr 8 and 255))
                        low += kotlin.math.abs((c[x] and 255) - (d[x] and 255))
                    }
                }
                val lowHits = smallWidth.toLong() * smallHeight * 3
                // A mirrored table is the failure mode this check exists for, so
                // report the flip hypothesis alongside the identity one.
                val flipped = Bitmap.createBitmap(scaledSmall, 0, 0, smallWidth, smallHeight,
                    Matrix().apply { setScale(-1f, 1f); postTranslate(smallWidth.toFloat(), 0f) }, false)
                var mirror = 0L
                val e = IntArray(smallWidth)
                for (y in 0 until smallHeight) {
                    flipped.getPixels(e, 0, smallWidth, 0, y, smallWidth, 1)
                    cropSmall.getPixels(d, 0, smallWidth, 0, y, smallWidth, 1)
                    for (x in e.indices) {
                        mirror += kotlin.math.abs((e[x] shr 16 and 255) - (d[x] shr 16 and 255))
                        mirror += kotlin.math.abs((e[x] shr 8 and 255) - (d[x] shr 8 and 255))
                        mirror += kotlin.math.abs((e[x] and 255) - (d[x] and 255))
                    }
                }
                flipped.recycle()
                DiagTrace.log("CXOPerf", "RAW_DETAIL_CHECK domain=ProRAW mad=${sum.toFloat() / hits} " +
                    "madLow=${low.toFloat() / lowHits} madMirror=${mirror.toFloat() / lowHits} " +
                    "window=" +
                    "${grid.displayLeft},${grid.displayTop},${grid.displayRight},${grid.displayBottom} " +
                    "reference=${full.width}x${full.height}")
            } finally {
                if (scaledSmall !== scaled) scaledSmall.recycle()
                if (cropSmall !== crop) cropSmall.recycle()
            }
        } finally {
            if (scaled !== null && scaled !== crop) scaled.recycle()
            if (crop !== null && crop !== full) crop.recycle()
            full.recycle()
        }
    }

    /**
     * Debug oracle for the tile geometry: renders the whole frame through the
     * ordinary preview path and crops the window the tile claims to cover. The
     * tile has to match that crop, whatever the EXIF orientation is — a mirrored
     * or rotated table would not. (The comparison is not circular: the crop comes
     * from the window's own display rectangle, not from the tile's index tables.)
     *
     * The reference is rendered at half the frame's long edge: a 1:1 reference
     * plus the crop plus the decoded frame would exceed the heap on a 24 MP
     * sensor, and geometry errors are whole pixels, not sub-pixels.
     */
    private fun checkTileAgainstFrame(raw: RawCameraLinear16Photo, film: FilmChoice, intensity: Int,
                                      post: PostEditingSettings, grid: DetailGrid, tile: Bitmap,
                                      cancelled: () -> Boolean) {
        val full = rawPipeline.renderPreview(raw, film,
            maxOf(raw.displayWidth, raw.displayHeight) / 2, 1L shl 40, cancelled, intensity,
            development = post.development)
        var crop: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            val factor = full.width.toDouble() / raw.displayWidth
            val left = (grid.displayLeft * factor).toInt().coerceIn(0, full.width - 1)
            val top = (grid.displayTop * factor).toInt().coerceIn(0, full.height - 1)
            val width = kotlin.math.round(grid.displayWidth * factor).toInt().coerceIn(1, full.width - left)
            val height = kotlin.math.round(grid.displayHeight * factor).toInt().coerceIn(1, full.height - top)
            crop = Bitmap.createBitmap(full, left, top, width, height)
            scaled = Bitmap.createScaledBitmap(tile, width, height, true)
            val a = IntArray(width)
            val b = IntArray(width)
            var sum = 0L
            for (y in 0 until height) {
                if (cancelled()) return
                scaled.getPixels(a, 0, width, 0, y, width, 1)
                crop.getPixels(b, 0, width, 0, y, width, 1)
                for (x in a.indices) {
                    sum += kotlin.math.abs((a[x] shr 16 and 255) - (b[x] shr 16 and 255))
                    sum += kotlin.math.abs((a[x] shr 8 and 255) - (b[x] shr 8 and 255))
                    sum += kotlin.math.abs((a[x] and 255) - (b[x] and 255))
                }
            }
            val hits = width.toLong() * height * 3
            DiagTrace.log("CXOPerf", "RAW_DETAIL_CHECK mad=${sum.toFloat() / hits} " +
                "window=${grid.displayLeft},${grid.displayTop},${grid.displayRight},${grid.displayBottom} " +
                "reference=${full.width}x${full.height}")
        } finally {
            // createScaledBitmap returns its source when the size already
            // matches; recycling both would free one buffer twice.
            if (scaled !== null && scaled !== crop) scaled.recycle()
            if (crop !== null && crop !== full) crop.recycle()
            full.recycle()
        }
    }

    /** Edge decoration over a tile: same texture and same normalized placement
     * as [applyPostEditing], evaluated at the tile's real position in the frame
     * so the decoration does not restart at every tile edge. */
    private fun applyPostRegion(context: Context, bitmap: Bitmap, settings: PostEditingSettings,
                                left: Int, top: Int, imageWidth: Int, imageHeight: Int,
                                cancelled: () -> Boolean): Bitmap {
        if (settings.edge.id.isEmpty() || settings.edge.intensity <= 0) return bitmap
        val edge = EdgeDefects.prepare(context, settings.edge, imageWidth, imageHeight, 1) ?: return bitmap
        val target = if (bitmap.isMutable) bitmap
        else bitmap.copy(Bitmap.Config.ARGB_8888, true).also { bitmap.recycle() }
        val row = IntArray(target.width)
        try {
            for (y in 0 until target.height) {
                if (cancelled()) throw CancellationException("细节渲染已取消")
                target.getPixels(row, 0, target.width, 0, y, target.width, 1)
                edge.applyRow(row, top + y, left, target.width, 0)
                target.setPixels(row, 0, target.width, 0, y, target.width, 1)
            }
            return target
        } catch (failure: Throwable) {
            target.recycle(); throw failure
        }
    }

    /** True when the source and the destination are the same physical file. The
     *  URI comparison misses that: on Android 13 the photo picker and the
     *  create-document dialog return different URIs for the user's own original,
     *  and the export truncates its output before it has read a single row.
     *  Identity comes from the open descriptors rather than from paths or
     *  document ids, which depend on the provider. The device is left out on
     *  purpose: one file shows a FUSE device through a documents provider and
     *  the lower filesystem's through MediaStore, while inode, size and
     *  modification time are the file's own. Also consulted by the caller's
     *  failure path, which must not delete the refused destination either. */
    internal fun overwritesSource(source: Uri, output: Uri): Boolean = try {
        resolver.openFileDescriptor(output, "r")?.use { target ->
            val t = Os.fstat(target.fileDescriptor)
            // A fresh document is empty; that alone rules the source out, and
            // spares a cloud source an open that would start a download.
            OsConstants.S_ISREG(t.st_mode) && t.st_size > 0 &&
                resolver.openFileDescriptor(source, "r")?.use { origin ->
                    val s = Os.fstat(origin.fileDescriptor)
                    OsConstants.S_ISREG(s.st_mode) && s.st_ino == t.st_ino && s.st_size == t.st_size &&
                        s.st_mtim.tv_sec == t.st_mtim.tv_sec && s.st_mtim.tv_nsec == t.st_mtim.tv_nsec
                } == true
        } == true
    } catch (_: Exception) { false }

    /** [onSourceReady] fires once the photograph's source has been opened and
     * no longer depends on the engine's single-slot caches; batch export uses
     * it to start preparing the next photograph without racing the current
     * one (MP2). */
    fun export(sourceUri: Uri, film: FilmChoice, outputUri: Uri,
               progress: (Int) -> Unit, cancelled: () -> Boolean, intensity: Int = 100,
               grain: PhotoGrainLayer? = null, post: PostEditingSettings = PostEditingSettings(), settings: ExportSettings = ExportSettings(),
               onSourceReady: (() -> Unit)? = null, frameNumber: Int = 1): ExportResult {
        // Exactly once per export, even when a tier recurses into another one
        // (embedded-JPEG Tier 2).
        val ready: (() -> Unit)? = if (onSourceReady == null) null else {
            val fired = java.util.concurrent.atomic.AtomicBoolean(false)
            val once = { if (fired.compareAndSet(false, true)) onSourceReady.invoke() }
            once
        }
        return exportInternal(sourceUri, film, outputUri, progress, cancelled, intensity, grain, post, settings,
            ExportExif.read(context, sourceUri, cancelled), ready, frameNumber)
    }

    private fun exportInternal(sourceUri: Uri, film: FilmChoice, outputUri: Uri,
               progress: (Int) -> Unit, cancelled: () -> Boolean, intensity: Int,
               grain: PhotoGrainLayer?, post: PostEditingSettings, settings: ExportSettings,
               attributes: Map<String, String>, onSourceReady: (() -> Unit)? = null,
               frameNumber: Int = 1): ExportResult {
        require(sourceUri != outputUri && !overwritesSource(sourceUri, outputUri)) { "请选择新的保存位置，以保留原照片" }
        require(intensity in 0..200) { "强度必须在 0 到 200 之间" }
        val start = SystemClock.elapsedRealtime()
        var lens: LensRows? = null
        var depthInput: Bitmap? = null
        fun reader(w:Int,h:Int,exif:Int,rgb:Boolean,read:(Int,Int,ShortArray)->Unit): (Int,Int,ShortArray)->Unit {
            val setting = post.lens ?: return read
            val port = DepthLab.bridge ?: error("当前版本不支持虚化导出")
            val rows = port.rows(context,requireNotNull(depthInput),setting,w,h,exif,rgb,read,cancelled,sourceUri = sourceUri)
            lens = rows
            return rows::read
        }
        var decoded: Bitmap? = null; var rendered: Bitmap? = null
        var readyFired = false
        fun fireReady() {
            if (!readyFired) { readyFired = true; onSourceReady?.invoke() }
        }
        try {
            checkCancelled(cancelled); progress(0)
            if (ExperimentalLab.isAvailable) {
                ExperimentalLab.facade.exportExperimental(
                    context = context,
                    processor = this,
                    sourceUri = sourceUri,
                    film = film,
                    outputUri = outputUri,
                    progress = progress,
                    cancelled = cancelled,
                    intensity = intensity,
                    grain = grain,
                    post = post,
                    settings = settings,
                    filmName = film.name,
                    filmCategory = film.category,
                    frameNumber = frameNumber,
                    metadataUri = sourceUri,
                )?.let { stage ->
                    return stage.value.copy(
                        elapsedMillis = SystemClock.elapsedRealtime() - start,
                        diagnostics = stage.diagnostics,
                    )
                }
            }
            if (post.lens != null) depthInput = decodePreview(sourceUri,1280,cancelled)
            // MP7: HEIC is decoded once, full size, already display-oriented, and
            // fed straight into the streaming row pipeline. The pre-MP7 q100 JPEG
            // bridge (full-size encode + re-decode + disk round trip) is gone, and
            // the EXIF attributes read from the original URI are applied unchanged.
            heifStore.openRows(sourceUri, cancelled)?.let { source ->
                source.use {
                    fireReady()
                    return exportStreamingRows(source, film, outputUri, progress, cancelled,
                        intensity, grain, post, settings, start, attributes, sourceUri, depthInput)
                }
            }
            try {
                rawStore.openAppleProRaw(sourceUri, cancelled)?.use { source ->
                    fireReady()
                    return exportRgb16Rows(source.width, source.height, source.orientation,
                        reader(source.width,source.height,source.orientation,false,source::readRows), dngTransform(source, film, intensity, cancelled, post.development), "Apple-ProRAW", film, outputUri,
                        progress, cancelled, intensity, grain, start, post, settings, attributes)
                }
                rawStore.openCameraIfRaw(sourceUri, cancelled)?.use { source ->
                    rawPipeline.requireSupported(source, if (intensity == 0) null else film)
                    fireReady()
                    return exportRawCamera(source, reader(source.width,source.height,source.orientation,false,source::readRows), film, outputUri, progress, cancelled, intensity, grain, start, post, settings, attributes)
                }
            } catch (failure: Throwable) {
                if (failure is CancellationException || cancelled() || !isUnusableRaw(failure)) throw failure
                DiagTrace.log("CXOPerf", "RAW_EXPORT_FALLBACK uri=$sourceUri ${failure.message}")
                // Tier 1: the decoders can read the file — full-resolution
                // generic-sRGB development through the ordinary RGB export.
                // M9: a Tier-1 failure must fall through to Tier 2, not escape
                // the fallback chain. An EXIF copy-back failure (H2) is not a
                // decode problem and must never be retried on another tier.
                val srgb = tierOrNull { rawStore.openIfRaw(sourceUri, cancelled) }
                val tier1 = srgb?.use { source ->
                    try {
                        exportRgb16Rows(source.width, source.height, source.orientation,
                            source::readRows, developedRgbTransform(film, intensity, post.development),
                            "RAW-srgb", film, outputUri, progress, cancelled, intensity, grain, start, post, settings, attributes)
                    } catch (failure: Throwable) {
                        if (failure is CancellationException || cancelled() || failure is ExportExif.MetadataCopyBackException) throw failure
                        DiagTrace.log("CXOPerf", "RAW_EXPORT_TIER1_FAILED uri=$sourceUri ${failure.message}")
                        // The destination is reused by Tier 2 (it truncates and
                        // rewrites) or deleted by the outer failure handler.
                        null
                    }
                }
                if (tier1 != null) { fireReady(); return tier1 }
                // Tier 2: not decodable at all — export the embedded preview
                // through the ordinary JPEG path.
                val embedded = exportRawEmbeddedPreview(sourceUri, film, outputUri, progress, cancelled,
                    intensity, grain, post, settings, start, attributes, frameNumber)
                fireReady()
                return embedded
            }
            // JPEG/PNG can be decoded in bounded strips and encoded MCU-by-MCU.
            // Preserve EXIF orientation in the output rather than repeatedly
            // decoding full-height narrow columns for rotated source JPEGs.
            RegionSrgbPhoto.open(context,sourceUri)?.use { source ->
                fireReady()
                return exportStreamingRows(source, film, outputUri, progress, cancelled,
                    intensity, grain, post, settings, start, attributes, sourceUri, depthInput)
            }
            // Reserve room for source + destination + decode/codec transients and
            // the retained small previews. Large photos are explicitly reported resized.
            fireReady()
            require(grain == null) { "颗粒保存需要支持原尺寸分区读取的照片" }
            require(post.lens == null) { "此格式不支持分区虚化导出" }
            val pixels = minOf(32_000_000L,maxOf(1_000_000L,Runtime.getRuntime().maxMemory()*35/100/12))
            val photo = decode(sourceUri,Int.MAX_VALUE,pixels)
            decoded = photo.bitmap
            checkCancelled(cancelled); progress(5)
            val processed = render(photo.bitmap,film,{ progress(5+it*90/100) },cancelled,intensity,post=post)
            rendered = processed
            // JPEG has no alpha: composite transparency over white in place.
            if (processed.hasAlpha()) flattenOverWhite(processed,cancelled)
            checkCancelled(cancelled); progress(97)
            writeExport(outputUri, settings, attributes, 1, cancelled) { stream ->
                ExportImageWriter.write(stream,processed.width,processed.height,1,settings,nativeJpegEnabled=useNativeJpeg,cancelled=cancelled) { top,count,argb ->
                    checkCancelled(cancelled)
                    processed.getPixels(argb,0,processed.width,0,top,processed.width,count)
                }
                stream.flush()
            }
            checkCancelled(cancelled); progress(100)
            val dimensions = settings.dimensions(processed.width,processed.height)
            return ExportResult(dimensions.first,dimensions.second,SystemClock.elapsedRealtime()-start,photo.resized)
        } catch (failure: Throwable) {
            deleteOutput(outputUri)
            throw failure
        } finally {
            lens?.close(); depthInput?.recycle()
            rendered?.recycle(); decoded?.recycle()
        }
    }

    internal fun dngTransform(source: RawSrgb16Photo, film: FilmChoice?, intensity: Int,
                             cancelled: () -> Boolean, development: PostProcessSettings = PostProcessSettings(),
                             interactive: Boolean = false): (ShortArray, FloatArray, Int, Int) -> Unit =
        rawPipeline.prepareDngRows(source, film, intensity,
            dev.cxo.filmpack.core.DngRenderingProfile.sensorToWorking(),
            dev.cxo.filmpack.core.DngRenderingProfile.filmExtraMatrix(),
            dev.cxo.filmpack.core.DngRenderingProfile.originalRenderer(), cancelled, development, interactive)

    private fun decodeDngPreview(source: RawSrgb16Photo, maxEdge: Int, maxPixels: Long,
                                 cancelled: () -> Boolean, level: Int? = null, indigo: Boolean = false): Bitmap {
        val scale = minOf(1.0, maxEdge.toDouble() / max(source.width, source.height),
            kotlin.math.sqrt(maxPixels.toDouble() / (source.width.toLong() * source.height)))
        val width = level?.let { source.width shr it } ?: max(1, (source.width * scale).toInt())
        val height = level?.let { source.height shr it } ?: max(1, (source.height * scale).toInt())
        val apply: (ShortArray, FloatArray, Int, Int) -> Unit = if (indigo) {
            val linearOne = source.metadata.optDouble("linearOne", 16384.0).toFloat().coerceAtLeast(1f)
            val encode: (ShortArray, FloatArray, Int, Int) -> Unit = { input, output, _, _ ->
                for (i in input.indices) {
                    output[i] = (encodeIndigoLinearU16((input[i].toInt() and 65535) / linearOne)
                        .toInt() and 65535) / 65535f
                }
            }
            encode
        } else {
            dngTransform(source, null, 100, cancelled)
        }
        return renderProfiledDngPreview(source,
            if (source.orientation >= 5) height else width,
            if (source.orientation >= 5) width else height,
            apply, null, cancelled, displayRgb = indigo)
    }

    private fun renderProfiledDngPreview(source: RawSrgb16Photo, displayWidth: Int, displayHeight: Int,
                                         apply: (ShortArray, FloatArray, Int, Int) -> Unit,
                                         grain: PhotoGrainLayer?, cancelled: () -> Boolean,
                                         displayRgb: Boolean = false): Bitmap {
        val frameStarted = SystemClock.elapsedRealtime()
        val width = if (source.orientation >= 5) displayHeight else displayWidth
        val height = if (source.orientation >= 5) displayWidth else displayHeight
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val workers = rawPipeline.detailWorkerCount(height)
        // P10: the profiled-DNG preview used to render every row on the calling
        // thread (a 60MP ProRAW preview is ~4000 rows of matrix + HSV + CMM).
        // Rows are independent (grain phase is the absolute row y, CMM and the
        // DNG transform are immutable/ThreadLocal), so split them across the
        // same preview pool the detail tiles use. Each worker gets its own
        // cache handle and row buffers.
        val packNative = NativeArgbPacker.supported
        // Bands of up to 32 rows: the output CMM + ARGB pack runs once per band
        // instead of once per row, and setPixels writes a whole band at a time.
        val bandRows = minOf(32, maxOf(1, 65536 / width))
        fun rowBuffers() = ProfiledRowBuffers(source.width, width, bandRows)
        // Fill one band of up to [rows] rows into b.band (working RGB floats;
        // grain already applied in the absolute row y).
        fun fillBand(handle: RawSrgb16Photo, top: Int, rows: Int, b: ProfiledRowBuffers) {
            for (y in top until top + rows) {
                checkCancelled(cancelled)
                handle.readRows((y.toLong() * source.height / height).toInt(), 1, b.row)
                for (x in 0 until width) {
                    val from = (x.toLong() * source.width / width).toInt() * 3
                    b.row.copyInto(b.sampled, x * 3, from, from + 3)
                }
                apply(b.sampled, b.working, width, 0)
                grain?.renderPreviewSourceLayout(b.working, b.working, width, 0, y)
                b.working.copyInto(b.band, (y - top) * width * 3)
            }
        }
        // Pack b.band into b.bandPixels: one fused native CMM + ARGB pass per
        // band, else the reference CMM followed by the packer.
        fun packBand(rows: Int, b: ProfiledRowBuffers) {
            val pixels = width * rows
            if (displayRgb) {
                for (i in 0 until pixels) {
                    val o = i * 3
                    b.bandPixels[i] = Color.rgb(
                        kotlin.math.round(b.band[o].coerceIn(0f, 1f) * 255f).toInt(),
                        kotlin.math.round(b.band[o + 1].coerceIn(0f, 1f) * 255f).toInt(),
                        kotlin.math.round(b.band[o + 2].coerceIn(0f, 1f) * 255f).toInt())
                }
                return
            }
            if (!outputCmm.renderArgb(b.band, b.bandPixels, pixels)) {
                outputCmm.render(b.band, b.band)
                if (packNative) {
                    NativeArgbPacker.quantize(b.band, b.bandPixels, pixels)
                } else {
                    for (x in 0 until pixels) {
                        val o = x * 3
                        b.bandPixels[x] = Color.rgb(
                            (b.band[o].coerceIn(0f, 1f) * 255f).roundToInt(),
                            (b.band[o + 1].coerceIn(0f, 1f) * 255f).roundToInt(),
                            (b.band[o + 2].coerceIn(0f, 1f) * 255f).roundToInt())
                    }
                }
            }
        }
        try {
            if (workers <= 1) {
                val b = rowBuffers()
                var top = 0
                while (top < height) {
                    val rows = minOf(bandRows, height - top)
                    fillBand(source, top, rows, b)
                    packBand(rows, b)
                    bitmap.setPixels(b.bandPixels, 0, width, 0, top, width, rows)
                    top += rows
                }
            } else {
                val chunks = rawPipeline.detailChunkCount(height, workers)
                val handles = ArrayList<RawSrgb16Photo>(chunks)
                handles.add(source)
                repeat(chunks - 1) { handles.add(source.openSibling()) }
                try {
                    val pixels = IntArray(width * height)
                    rawPipeline.runDetailChunks(height, workers, cancelled) { index, start, end, stopped ->
                        val handle = handles[minOf(index, handles.lastIndex)]
                        val b = rowBuffers()
                        var top = start
                        while (top < end) {
                            if (stopped()) return@runDetailChunks
                            val rows = minOf(bandRows, end - top)
                            fillBand(handle, top, rows, b)
                            if (stopped()) return@runDetailChunks
                            packBand(rows, b)
                            b.bandPixels.copyInto(pixels, top * width, 0, width * rows)
                            top += rows
                        }
                    }
                    bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
                } finally {
                    for (i in 1 until handles.size) handles[i].close()
                }
            }
            checkCancelled(cancelled)
            val result = source.applyOrientation(bitmap)
            DiagTrace.log("CXOPerf", "RAW_PREVIEW domain=${if (displayRgb) "Indigo" else "ProRAW"} output=${result.width}x${result.height} workers=$workers frameMs=${SystemClock.elapsedRealtime() - frameStarted}")
            return result
        } catch (failure: Throwable) { bitmap.recycle(); throw failure }
    }

    /** Per-worker row scratch for the profiled-DNG preview. */
    private class ProfiledRowBuffers(sourceWidth: Int, width: Int, bandRows: Int) {
        val row = ShortArray(sourceWidth * 3)
        val sampled = ShortArray(width * 3)
        val working = FloatArray(width * 3)
        val band = FloatArray(width * bandRows * 3)
        val bandPixels = IntArray(width * bandRows)
    }

    private class RawExportScratch(size: Int) {
        val normalized = ShortArray(size)
        val working = ShortArray(size)
        val encoded = ShortArray(size)
    }

    /** Worker-private scratch for one detail-tile row. P10: the source buffer
     * now holds only the [leftmost, rightmost] column window read by
     * readRowWindow, so its width is the tile span, not the sensor width. */
    private class DetailRowBuffers(width: Int, sourceWidth: Int, grainSpan: Int, hasGrain: Boolean) {
        val source = ShortArray(sourceWidth * 3)
        val sampled = ShortArray(width * 3)
        val floats = FloatArray(width * 3)
        val span: FloatArray? = if (hasGrain) FloatArray(grainSpan * 3) else null
        val cmm = FloatArray(width * 3)
    }

    /** Prepare one immutable RAW plan and give each row worker private scratch. */
    private fun exportRawCamera(source: RawCameraLinear16Photo, read: (Int,Int,ShortArray)->Unit, film: FilmChoice, outputUri: Uri,
                                progress: (Int) -> Unit, cancelled: () -> Boolean, intensity: Int,
                                grain: PhotoGrainLayer?, start: Long, post: PostEditingSettings, settings: ExportSettings,
                                attributes: Map<String, String>): ExportResult {
        val apply = rawPipeline.prepareRows(source, film, intensity, post.development, cancelled)
        val scratch = ThreadLocal<RawExportScratch>()
        return exportRgb16Rows(source.width, source.height, source.orientation, read,
            { rawInput, output, _, _ ->
                val local = scratch.get()?.takeIf { it.encoded.size == rawInput.size }
                    ?: RawExportScratch(rawInput.size).also { scratch.set(it) }
                apply(rawInput, local.normalized, local.working, local.encoded)
                val convertStart = System.nanoTime()
                val encoded = local.encoded
                for (i in output.indices) {
                    // Encoded values are unsigned Q15; a negative Short is a
                    // wrapped large code, not black.
                    val code = encoded[i].toInt() and 0xFFFF
                    output[i] = Q15_TO_FLOAT[minOf(code, 32767)]
                }
                RawStageProbe.convert.add(System.nanoTime() - convertStart)
            }, "RAW-camera", film, outputUri, progress, cancelled, intensity, grain, start, post, settings, attributes)
    }

    /** Tier 2 RAW export: stage the embedded JPEG into a cache file tagged with
     * the RAW's EXIF orientation, then reuse the ordinary JPEG export path
     * (strip decode, film, grain, post, encode) unchanged. Resolution is the
     * embedded preview's, which is why this is the last tier. */
    private fun exportRawEmbeddedPreview(sourceUri: Uri, film: FilmChoice, outputUri: Uri,
                                         progress: (Int) -> Unit, cancelled: () -> Boolean,
                                         intensity: Int, grain: PhotoGrainLayer?, post: PostEditingSettings,
                                         settings: ExportSettings, start: Long,
                                         attributes: Map<String, String>, frameNumber: Int = 1): ExportResult {
        val (flip, jpeg) = rawStore.openEmbeddedJpeg(sourceUri, cancelled)
            ?: throw IOException("该 RAW 没有内嵌 JPEG 预览，无法导出")
        val temp = File(context.cacheDir, "raw-embedded-${UUID.randomUUID()}.jpg")
        try {
            temp.writeBytes(jpeg)
            val orientation = if (flip in 0..7) intArrayOf(1, 2, 4, 3, 5, 8, 6, 7)[flip] else 1
            if (orientation != 1) {
                android.media.ExifInterface(temp.absolutePath).apply {
                    setAttribute(android.media.ExifInterface.TAG_ORIENTATION, orientation.toString())
                    saveAttributes()
                }
            }
            return exportInternal(Uri.fromFile(temp), film, outputUri, progress, cancelled,
                intensity, grain, post, settings, attributes, frameNumber = frameNumber)
                .copy(elapsedMillis = SystemClock.elapsedRealtime() - start)
        } finally {
            temp.delete()
        }
    }

    /** P9: one output pass for every export route. When metadata is carried
     * and the format is JPEG, the encoder writes into a private cache file,
     * [ExportExif.commit] adds the tags there, and the finished file is copied
     * to [outputUri] once. Previously the encoder wrote the destination and
     * ExportExif.apply read the whole file back into cache to rewrite it, then
     * copied it over the destination again — two full extra passes per export.
     * With no metadata (or TIFF, whose EXIF is the writer's own tag 274) the
     * stream goes straight to the destination as before. */
    private fun <T> writeExport(outputUri: Uri, settings: ExportSettings,
                                       attributes: Map<String, String>, orientation: Int,
                                       cancelled: () -> Boolean, block: (java.io.OutputStream) -> T): T {
        if (attributes.isEmpty() || settings.format == ExportFormat.TIFF) {
            return resolver.openOutputStream(outputUri, "wt")?.use { stream -> block(stream) }
                ?: throw IOException("无法写入所选位置")
        }
        val staged = ExportExif.stage(context.cacheDir, cancelled)
        try {
            val result = try {
                java.io.FileOutputStream(staged.file).use { stream -> block(stream) }
            } catch (failure: Throwable) {
                staged.file.delete()
                throw failure
            }
            ExportExif.commit(context, outputUri, staged, attributes, orientation, cancelled)
            return result
        } finally {
            staged.file.delete()
        }
    }

    /** MP7: streaming export shared by JPEG/PNG ([RegionSrgbPhoto]) and HEIC
     * ([HeifJpegStore.openRows]). The row source is already in sensor layout;
     * [SrgbRowSource.orientation] is the EXIF orientation the encoder writes
     * once (1 for HEIC, whose container rotation the platform decoder applied). */
    private fun exportStreamingRows(source: SrgbRowSource, film: FilmChoice, outputUri: Uri,
               progress: (Int) -> Unit, cancelled: () -> Boolean, intensity: Int,
               grain: PhotoGrainLayer?, post: PostEditingSettings, settings: ExportSettings,
               start: Long, attributes: Map<String, String>, sourceUri: Uri? = null,
               depthInput: Bitmap? = null): ExportResult {
        if (grain != null) {
            grain.requireSource(source.width, source.height, source.orientation)
        }
        val apply = developedRgbTransform(film, intensity, post.development)
        val sourceLock = Any()
        val guardedRead: (Int, Int, IntArray) -> Unit = { y, n, dst -> synchronized(sourceLock) { source.readRows(y, n, dst) } }
        var lensRows: LensRows? = null
        val lensReader: LensRows? = if (post.lens?.isActive == true) {
            val port = DepthLab.bridge ?: error("当前版本不支持虚化导出")
            port.rows(context, requireNotNull(depthInput), post.lens, source.width, source.height, source.orientation, true,
                { y, n, dst ->
                    val colors = IntArray(source.width * n)
                    synchronized(sourceLock) { source.readRows(y, n, colors) }
                    for (i in colors.indices) for (c in 0..2)
                        dst[i * 3 + c] = (((colors[i] ushr (16 - c * 8)) and 255) * 257).toShort()
                }, cancelled, sourceUri = sourceUri).also { lensRows = it }
        } else null
        val postBase = PostProcessProbe.snapshot()
        val postNativeBase = postTransformNativePixels
        val width = source.width
        val postRenderer = if (post.isIdentity) null else PostEditingRenderer(context, post, width, source.height, source.orientation)
        var readWaitNanos = 0L; var computeNanos = 0L; var quantizeNanos = 0L
        val streamingStart = System.nanoTime()
        val areaNativeBase = areaResampleNativePixels
        val jpegSrcBase = jpegSourceNativePixels
        val grainNativeBase = nativeGrainPixels
        // Four tasks each receive up to eight complete rows. The bounded
        // batch avoids waking and parking workers for every JPEG MCU row.
        // This path keeps its own fixed 32 rows on purpose: here the batch
        // is coupled to the strip reader behind ExportImageWriter, so it is
        // only unified with [batchRowsFor] after the RAW side is measured.
        val batchRows = (524_288 / width / 8 * 8).coerceIn(8, 32)
        val chunkFactor = defaultChunkFactor()
        var output = FloatArray(width * batchRows * 3)
        var batchTop = -1
        var batchRowsDecoded = 0
        var current: JpegBatchPrefetcher.Batch? = null
        // Reads and packs the next source batch while this thread renders,
        // quantizes and feeds the current batch to the encoder. The batch
        // partition and readRows call sequence match the serial loop, so the
        // exported bytes are unchanged; only wall-clock waiting is hidden.
        val prefetcher = JpegBatchPrefetcher(width, source.height, batchRows, cancelled, guardedRead)
        try {
            ParallelFilmTransform(apply, cancelled, after = { tile, w, x, y ->
                finishRgbOutput(tile, w, x, intensity, grain != null) { values ->
                    grain?.renderSourceLayout(values, values, w, x, y)
                }
            }, workers = exportWorkers, chunksPerWorker = chunkFactor).use { parallel ->
                writeExport(outputUri, settings, attributes, source.orientation, cancelled) { stream ->
                    ExportImageWriter.write(stream, width, source.height, source.orientation, settings, nativeJpegEnabled = useNativeJpeg, cancelled = cancelled) { top, count, argb ->
                        checkCancelled(cancelled)
                        if (batchTop < 0 || top < batchTop || top + count > batchTop + batchRowsDecoded) {
                            current?.let { prefetcher.release(it); current = null }
                            val waitStart = System.nanoTime()
                            val batch = prefetcher.next()
                            readWaitNanos += System.nanoTime() - waitStart
                            require(batch.top == top) { "RegionSrgbPhoto batch start mismatch" }
                            batchTop = batch.top
                            batchRowsDecoded = batch.rows
                            current = batch
                            lensReader?.read(batch.top, batchRowsDecoded, batch.input)
                            // Tail batches decode fewer than batchRows rows; validate the
                            // writer request against what will actually be decoded before
                            // touching pixels, for both native and BitmapRegionDecoder.
                            require(top + count <= batchTop + batchRowsDecoded && count <= batchRows) {
                                "RegionSrgbPhoto tail rows out of batch"
                            }
                            val size = width * batchRowsDecoded * 3
                            if (output.size != size) output = FloatArray(size)
                            var tick = System.nanoTime()
                            parallel.render(batch.input, output, width, 0, top)
                            computeNanos += System.nanoTime() - tick
                            tick = System.nanoTime()
                            val batchPixels = batch.pixels
                            for (i in 0 until width * batchRowsDecoded) {
                                val offset = i * 3; val alpha = Color.alpha(batchPixels[i])
                                fun channel(index: Int): Int {
                                    val value = output[offset + index]
                                    require(value.isFinite()) { "胶片计算产生无效色彩" }
                                    val encoded = (value.coerceIn(0f, 1f) * 255f).roundToInt()
                                    return SrgbAlpha.overWhite(encoded, alpha)
                                }
                                batchPixels[i] = Color.rgb(channel(0), channel(1), channel(2))
                            }
                            postRenderer?.apply(batchPixels, top, width * batchRowsDecoded)
                            quantizeNanos += System.nanoTime() - tick
                        }
                        val pixels = requireNotNull(current).pixels
                        require(top >= batchTop && top + count <= batchTop + batchRowsDecoded &&
                            count <= batchRows && argb.size >= width * count) {
                            "RegionSrgbPhoto row batch out of bounds"
                        }
                        pixels.copyInto(argb, 0, (top - batchTop) * width, (top - batchTop + count) * width)
                        progress(((top + count).toLong() * 98 / source.height).toInt())
                        checkCancelled(cancelled)
                    }
                }
            }
        } finally {
            runCatching { lensRows?.close() }
            current?.let { prefetcher.release(it) }
            prefetcher.close()
        }
        val streamingNanos = System.nanoTime() - streamingStart
        val postStage = PostProcessProbe.snapshot()
        val postMs = (postStage[0] - postBase[0]) / exportWorkers.coerceAtLeast(1) / 1_000_000
        DiagTrace.log("CXOPerf", "${film.token} ${width}x${source.height} " +
            "readMs=${prefetcher.readNanos / 1_000_000} packMs=${prefetcher.packNanos / 1_000_000} " +
            "readWaitMs=${readWaitNanos / 1_000_000} " +
            "filmGrainCmmMs=${computeNanos / 1_000_000} quantizeMs=${quantizeNanos / 1_000_000} postMs=$postMs postNative=${postTransformNativePixels - postNativeBase} postPath=${PostTransformNativeStatus.reason} " +
            "areaNative=${areaResampleNativePixels - areaNativeBase} areaPath=${AreaResampleNativeStatus.reason} " +
            "jpegSrcNative=${jpegSourceNativePixels - jpegSrcBase} jpegSrcPath=${JpegSourceNativeStatus.reason} " +
            "grainNative=${nativeGrainPixels - grainNativeBase} grainPath=${NativeGrainNativeStatus.reason} " +
            "encodeIoOtherMs=${(streamingNanos - readWaitNanos - computeNanos - quantizeNanos) / 1_000_000} " +
            "totalMs=${SystemClock.elapsedRealtime() - start}")
        checkCancelled(cancelled); progress(100)
        val dimensions = settings.dimensions(source.displayWidth, source.displayHeight)
        return ExportResult(dimensions.first, dimensions.second, SystemClock.elapsedRealtime() - start, false)
    }

    /** Both decoded RGB16 sources share the source-size grain/CMM/post/export stages. */
    private fun exportRgb16Rows(width: Int, height: Int, orientation: Int,
                               readRows: (Int, Int, ShortArray) -> Unit,
                               apply: (ShortArray, FloatArray, Int, Int) -> Unit, route: String,
                               film: FilmChoice, outputUri: Uri, progress: (Int) -> Unit,
                               cancelled: () -> Boolean, intensity: Int, grain: PhotoGrainLayer?, start: Long,
                               post: PostEditingSettings, settings: ExportSettings,
                               attributes: Map<String, String>): ExportResult {
        grain?.requireSource(width, height, orientation)
        var readNanos = 0L; var computeNanos = 0L; var packNanos = 0L
        val grainNanos = java.util.concurrent.atomic.LongAdder()
        val cmmNanos = java.util.concurrent.atomic.LongAdder()
        val afterNanos = java.util.concurrent.atomic.LongAdder()
        val streamStart = System.nanoTime()
        val pipeBase = debugPipelineNanos.sum(); val filmBase = debugFilmNanos.sum()
        val rawBase = RawStageProbe.snapshot()
        val postBase = PostProcessProbe.snapshot()
        val postNativeBase = postTransformNativePixels
        val hsvNativeBase = rawHsvFilmNativePixels
        val rgbNativeBase = rawRgbFilmNativePixels
        val grainNativeBase = nativeGrainPixels
        val cmmNativeBase = outputCmmNativePixels
        val areaNativeBase = areaResampleNativePixels
        val postRenderer = if (post.isIdentity) null else PostEditingRenderer(context, post, width, height, orientation)
        val packNative = NativeArgbPacker.supported
        // At least eight rows per worker: a batch that splits into one row each
        // pays a full fan-out/fan-in per 8 rows, and on a 48MP export that was
        // 753 wake-ups for a 1ms slice of work apiece.
        val batchRows = batchRowsFor(width, exportWorkers)
        val chunkFactor = defaultChunkFactor()
        var input = ShortArray(width * batchRows * 3)
        // With the native packer the workers emit ARGB directly (renderPacked),
        // so the aggregate float buffer is not needed at all.
        var floats = if (packNative) FloatArray(0) else FloatArray(input.size)
        val pixels = IntArray(width * batchRows)
        var batchTop = -1
        // The sRGB bridge route is the JPEG pipeline's colour stage: its preview
        // goes through finishRgbOutput, where intensity 0 adds grain as an sRGB
        // delta (entry -> grain in the working space -> output CMM). The export
        // of that route ends the same way; the camera-linear routes keep grain in
        // the working space ahead of the output CMM, as their previews do.
        val bridgeRoute = route == "RAW-srgb"
        val grainLayer = grain
        ParallelFilmTransform(apply = apply, cancelled = cancelled, after = { tile, w, x, y ->
            val afterStart = System.nanoTime()
            // finishRgbOutput invokes its callback at every intensity, with or
            // without a layer (hasGrain only steers the intensity-0 branch), so
            // a no-layer call must be a no-op here.
            var grainSpent = 0L
            fun addGrain(values: FloatArray) {
                val layer = grainLayer ?: return
                val grainStart = System.nanoTime()
                layer.renderSourceLayout(values, values, w, x, y)
                grainSpent = System.nanoTime() - grainStart
                grainNanos.add(grainSpent)
            }
            if (bridgeRoute) {
                finishRgbOutput(tile, w, x, intensity, grainLayer != null, ::addGrain)
                // cmmNanos then covers the entry pass and the output CMM around the grain.
                cmmNanos.add(System.nanoTime() - afterStart - grainSpent)
            } else {
                // Grain stays in source coordinates, before the output ICC stage.
                if (grainLayer != null) addGrain(tile)
                val cmmStart = System.nanoTime()
                outputCmm.render(tile, tile)
                cmmNanos.add(System.nanoTime() - cmmStart)
            }
            afterNanos.add(System.nanoTime() - afterStart)
        }, workers = exportWorkers, chunksPerWorker = chunkFactor).use { parallel ->
            writeExport(outputUri, settings, attributes, orientation, cancelled) { stream ->
                ExportImageWriter.write(stream, width, height, orientation, settings,
                    nativeJpegEnabled = useNativeJpeg, cancelled = cancelled) { top, count, argb ->
                    checkCancelled(cancelled)
                    // A strip that would cross the batch end starts the next batch.
                    if (batchTop < 0 || top + count > batchTop + batchRows) {
                        batchTop = top
                        val rows = minOf(batchRows, height - top)
                        val size = width * rows * 3
                        if (input.size != size) {
                            input = ShortArray(size)
                            if (!packNative) floats = FloatArray(size)
                        }
                        var tick = System.nanoTime()
                        readRows(top, rows, input)
                        readNanos += System.nanoTime() - tick
                        tick = System.nanoTime()
                        if (packNative) {
                            // Film, grain, output CMM and ARGB packing all run on
                            // the workers; the owner only applies post decorations.
                            parallel.renderPacked(input, pixels, width, 0, top) { values, dest, count ->
                                NativeArgbPacker.quantize(values, dest, count)
                            }
                        } else {
                            parallel.render(input, floats, width, 0, top)
                        }
                        computeNanos += System.nanoTime() - tick
                        tick = System.nanoTime()
                        val packed = width * rows
                        if (!packNative) {
                            for (i in 0 until packed) {
                                val o = i * 3
                                val r = floats[o]; val g = floats[o + 1]; val b = floats[o + 2]
                                require(r.isFinite() && g.isFinite() && b.isFinite()) { "胶片计算产生无效色彩" }
                                pixels[i] = Color.rgb((r.coerceIn(0f, 1f) * 255f).roundToInt(),
                                    (g.coerceIn(0f, 1f) * 255f).roundToInt(),
                                    (b.coerceIn(0f, 1f) * 255f).roundToInt())
                            }
                        }
                        postRenderer?.apply(pixels,top,packed)
                        packNanos += System.nanoTime() - tick
                    }
                    pixels.copyInto(argb, 0, (top - batchTop) * width, (top - batchTop + count) * width)
                    progress(((top + count).toLong() * 98 / height).toInt())
                }
            }
        }
        checkCancelled(cancelled); progress(100)
        val streamNanos = System.nanoTime() - streamStart
        val w = exportWorkers.coerceAtLeast(1)
        val afterMs = afterNanos.sum() / w / 1_000_000
        val cmmMs = cmmNanos.sum() / w / 1_000_000
        val grainMs = grainNanos.sum() / w / 1_000_000
        val filmMs = computeNanos / 1_000_000 - afterMs
        val pipeMs = (debugPipelineNanos.sum() - pipeBase) / w / 1_000_000 - afterMs
        val filmKernelMs = (debugFilmNanos.sum() - filmBase) / w / 1_000_000
        val entryMs = pipeMs - filmKernelMs
        val sensorMs = computeNanos / 1_000_000 - pipeMs
        val rawStage = RawStageProbe.snapshot()
        val rawPrepareMs = (rawStage[0] - rawBase[0]) / w / 1_000_000
        val rawSensorMs = (rawStage[1] - rawBase[1]) / w / 1_000_000
        val rawRenderMs = (rawStage[2] - rawBase[2]) / w / 1_000_000
        val rawToneMs = (rawStage[3] - rawBase[3]) / w / 1_000_000
        val rawConvertMs = (rawStage[4] - rawBase[4]) / w / 1_000_000
        val rawCopyMs = (rawStage[5] - rawBase[5]) / w / 1_000_000
        val rawCopyInMs = (rawStage[6] - rawBase[6]) / 1_000_000
        val rawSyncMs = (rawStage[7] - rawBase[7]) / 1_000_000
        val postStage = PostProcessProbe.snapshot()
        val postRgbMs = (postStage[0] - postBase[0]) / w / 1_000_000
        val postLinearMs = (postStage[1] - postBase[1]) / w / 1_000_000
        val filmMode = NativeRgbFilm.abMode()
        val filmNative = NativeRgbFilm.isSupported && !"kotlin".equals(filmMode, ignoreCase = true)
        DiagTrace.log("CXOPerf", "$route ${film.token} ${width}x${height} workers=$exportWorkers chunks=$chunkFactor " +
            "readMs=${readNanos/1_000_000} filmGrainCmmMs=${computeNanos/1_000_000} " +
            "filmNative=$filmNative entryNative=$nativeEntryEnabled packNative=$packNative packInWorkers=$packNative filmMs=$filmMs " +
            "rawPrepMs=$rawPrepareMs rawSensorMs=$rawSensorMs rawRenderMs=$rawRenderMs rawToneMs=$rawToneMs rawConvertMs=$rawConvertMs rawCopyMs=$rawCopyMs rawCopyInMs=$rawCopyInMs rawSyncMs=$rawSyncMs postRgbMs=$postRgbMs postLinearMs=$postLinearMs postNative=${postTransformNativePixels - postNativeBase} postPath=${PostTransformNativeStatus.reason} rawHsvNative=${rawHsvFilmNativePixels - hsvNativeBase} rawHsv=${RawHsvFilmStatus.reason} rawRgbNative=${rawRgbFilmNativePixels - rgbNativeBase} rawRgb=${RawRgbFilmStatus.reason} " +
            "sensorMs=$sensorMs entryMs=$entryMs filmKernelMs=$filmKernelMs " +
            "grainMs=$grainMs grainNative=${nativeGrainPixels - grainNativeBase} grainPath=${NativeGrainNativeStatus.reason} " +
            "cmmMs=$cmmMs cmmNative=${outputCmmNativePixels - cmmNativeBase} cmmPath=${OutputCmmNativeStatus.reason} " +
            "areaNative=${areaResampleNativePixels - areaNativeBase} areaPath=${AreaResampleNativeStatus.reason} " +
            "packMs=${packNanos/1_000_000} " +
            "encodeIoOtherMs=${(streamNanos-readNanos-computeNanos-packNanos)/1_000_000} totalMs=${SystemClock.elapsedRealtime() - start}")
        val dimensions = settings.dimensions(if (orientation >= 5) height else width, if (orientation >= 5) width else height)
        return ExportResult(dimensions.first,dimensions.second,SystemClock.elapsedRealtime() - start,false)
    }

    internal fun flattenOverWhite(bitmap: Bitmap, cancelled: () -> Boolean) {
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            checkCancelled(cancelled)
            bitmap.getPixels(row,0,row.size,0,y,row.size,1)
            for (i in row.indices) {
                val pixel = row[i]; val alpha = Color.alpha(pixel)
                if (alpha != 255) {
                    // Composite in linear light: gamma-space blending darkens
                    // semi-transparent edges (see report 19.5 gamma-alpha).
                    row[i] = Color.rgb(
                        SrgbAlpha.overWhite(Color.red(pixel), alpha),
                        SrgbAlpha.overWhite(Color.green(pixel), alpha),
                        SrgbAlpha.overWhite(Color.blue(pixel), alpha))
                }
            }
            bitmap.setPixels(row,0,row.size,0,y,row.size,1)
        }
        bitmap.setHasAlpha(false)
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("已取消")
    }

    companion object {
        /** P32: delete a destination created by a cancelled export without
         * constructing a whole PhotoProcessor (films.json, catalogs, native
         * stores). Same contract as the instance method below. */
        internal fun deleteOutputUri(context: Context, uri: Uri) {
            val resolver = context.applicationContext.contentResolver
            runCatching {
                when {
                    uri.scheme == "file" -> File(requireNotNull(uri.path)).delete()
                    DocumentsContract.isDocumentUri(context, uri) -> DocumentsContract.deleteDocument(resolver, uri)
                    else -> resolver.delete(uri, null, null)
                }
            }
        }
    }

    internal fun deleteOutput(uri: Uri) = deleteOutputUri(context, uri)

    /** Call on the processing worker after queued work has observed cancellation. */
    @Synchronized
    override fun close() {
        lensPreviewRows.fill(null)
        previewDevelopment.close()
        if (packedOutputDelegate.isInitialized()) packedOutput.close()
        if (heifStoreDelegate.isInitialized()) heifStore.close()
        if (rawStoreDelegate.isInitialized()) rawStore.close()
        if (preview16Delegate.isInitialized()) preview16.close()
        // The last film's LUT (up to ~1 MB) and its transform are plain managed
        // objects; drop them now rather than when the processor itself is
        // collected, in case the caller keeps the closed instance around.
        // nativeEntry holds only a direct ByteBuffer and needs no release.
        cachedId = null; cachedLut = null; cachedIntensity = -1; cachedTransform = null
    }
}
