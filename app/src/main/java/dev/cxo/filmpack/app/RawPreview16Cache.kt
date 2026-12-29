package dev.cxo.filmpack.app

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Camera-linear RGB16 preview grid persisted across opens.
 *
 * The decode-stage cache in [PreviewDiskCache] only spares the *rendered* base.
 * The RAW render still needs camera-linear samples, and until now the only
 * place they existed was the full-resolution decode inside [RawPhotoStore]:
 * ~144 MB for a 24 MP frame, single slot, wiped on every photo switch. So a
 * reopen still paid the whole native decode (measured 671–710 ms) just to
 * compute a 1280 px preview.
 *
 * This cache keeps the decimated camera-linear grid instead — 6.5 MB for that
 * same frame — keyed by the provider identity. On a hit the renderer reads
 * 1280 rows out of a 6.5 MB file instead of 4000 rows out of 144 MB.
 *
 * Deliberately built by the *same* nearest-neighbour law as
 * [RawRenderPipeline.renderPreview] (one source sample per output sample), so a
 * 1:1 render from this grid is pixel-for-pixel what the full decode produced.
 * What changes is the scene statistics sample: they are computed over the 1280
 * grid instead of the full frame, which the owner accepted explicitly.
 *
 * Nothing here touches the export path. Exports keep reading the full decode,
 * so their output stays bit-identical.
 */
internal class RawPreview16Cache(context: Context) {
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    // One directory per install: a grid is only a 1:1 render for the law that
    // built it, so another build's entries are never read.
    private val root = File(app.cacheDir, "$DIRECTORY-${DecoderGeneration.read(app)}")
    private val writer = Executors.newSingleThreadExecutor { task ->
        Thread(task, "cxo-raw-preview16").apply { isDaemon = true }
    }
    private val building = ConcurrentHashMap.newKeySet<String>()
    /** P25: one latch per key being built, so awaitOpen() sleeps on the build
     * instead of polling every 10 ms, and wakes immediately when the build
     * finishes (or fails). */
    private val buildSignals = ConcurrentHashMap<String, java.util.concurrent.CountDownLatch>()
    /** M11: two PhotoProcessor instances (editor + library thumbnail store)
     * may build the same key at once; fixed temp names let their writes
     * interleave and still rename as a valid-looking entry. */
    private val instanceTag = Integer.toHexString(System.identityHashCode(this))

    init {
        // A new install orphans the previous directory; drop it once in the
        // background instead of letting stale cache linger.
        writer.execute { DecoderGeneration.retireOthers(app.cacheDir, DIRECTORY_PREFIX, root) }
    }

    /** Queued builds still land; the thread ends after the last of them. */
    fun close() = writer.shutdown()

    fun sizeBytes(): Long = PreviewCacheBudget.sizeBytes(root)

    fun entryCount(): Int = PreviewCacheBudget.entryCount(root)

    /** Null on a miss, or when this build is disabled for an A/B run. */
    fun open(uri: Uri): RawCameraLinear16Photo? {
        if (!enabled) return null
        val key = keyFor(uri) ?: return null
        val image = File(root, "$key.rgb16le")
        val sidecar = File(root, "$key.json")
        if (!image.isFile || !sidecar.isFile) {
            // An orphan sidecar would make storeAsync() skip this key forever.
            // L9: the raster is published first and the sidecar is the commit
            // marker, so an image without its sidecar is normally a build in
            // progress, not garbage. Only delete the orphan sidecar here; a
            // raster orphan is cleaned by trim() once it is old enough.
            if (sidecar.isFile) sidecar.delete()
            Log.i(TAG, "rawPreview16=miss=${key.take(8)}")
            return null
        }
        val started = SystemClock.elapsedRealtime()
        return try {
            val metadata = JSONObject(sidecar.readText())
            val photo = RawCameraLinear16Photo.open(image, metadata)
            // Access time feeds the same least-recently-used trim the base
            // cache uses; cacheDir has no real atime on Android.
            val now = System.currentTimeMillis()
            image.setLastModified(now); sidecar.setLastModified(now)
            Log.i(TAG, "rawPreview16=hit=${key.take(8)} grid=${photo.width}x${photo.height} " +
                "readMs=${SystemClock.elapsedRealtime() - started}")
            photo
        } catch (failure: Throwable) {
            // A truncated entry must degrade to a decode, never to a crash.
            Log.w(TAG, "rawPreview16=broken ${failure.message}")
            image.delete(); sidecar.delete()
            null
        }
    }

    /** Builds the entry off the open path. The decoded file is only read, never
     * borrowed: the store keeps several full decodes alive now, so this task can
     * re-open it by path and survives the caller closing its handle. */
    fun storeAsync(uri: Uri, source: RawCameraLinear16Photo) {
        if (!enabled) return
        val key = keyFor(uri) ?: return
        // A sidecar without its raster is a broken pair, not a completed entry.
        if (File(root, "$key.json").isFile && File(root, "$key.rgb16le").isFile) return
        if (!building.add(key)) return
        buildSignals[key] = java.util.concurrent.CountDownLatch(1)
        val sourceFile = source.cacheFile
        val metadata = JSONObject(source.metadata.toString())
        try {
            writer.execute {
                try {
                    build(key, sourceFile, metadata)
                } catch (failure: Throwable) {
                    Log.w(TAG, "rawPreview16=store-failed ${failure.message}")
                } finally {
                    building.remove(key)
                    buildSignals.remove(key)?.countDown()
                }
            }
        } catch (closed: RejectedExecutionException) {
            // The owner is gone; the caller still got its decode.
            building.remove(key)
            Log.w(TAG, "rawPreview16=store-skipped reason=closed")
        }
    }

    /** [open] with a short wait for a build that is queued or running.
     *
     * The first film render races the decimation of its own decode: the build
     * is queued a few milliseconds before the render asks, and missing it costs
     * the full-resolution scene sample — 214–736 ms measured — plus a render
     * out of the 144 MB frame instead of the 6.5 MB grid. So any pending build
     * counts, not only one already executing (the writer picks a queued task up
     * a few ms late; that gap is exactly the race being closed). A build that
     * never runs still bounds the wait at [timeoutMs], after which the caller
     * falls through to the full decode as before. */
    fun awaitOpen(uri: Uri, timeoutMs: Long, cancelled: () -> Boolean = { false }): RawCameraLinear16Photo? {
        open(uri)?.let { return it }
        if (!enabled) return null
        val key = keyFor(uri) ?: return null
        if (key !in building) return null
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        // P25: wait on the build's latch (the build counts it down in its
        // finally block) instead of polling with Thread.sleep(10). Cancellation
        // is checked between bounded waits so a cancelled render stops waiting
        // instead of burning the full timeout.
        while (key in building && !cancelled() && !Thread.currentThread().isInterrupted) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) break
            val latch = buildSignals[key]
            try {
                // 20 ms slices keep the cancellation probe responsive while
                // still sleeping instead of busy-waiting.
                if (latch != null) latch.await(minOf(remaining, 20L), java.util.concurrent.TimeUnit.MILLISECONDS)
                else Thread.sleep(minOf(remaining, 20L))
            } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
        }
        if (cancelled()) return null
        return open(uri)
    }

    private fun build(key: String, sourceFile: File, metadata: JSONObject) {
        val started = SystemClock.elapsedRealtime()
        val source = RawCameraLinear16Photo.open(sourceFile, metadata)
        source.use { photo ->
            val inWidth = photo.width
            val inHeight = photo.height
            val scale = minOf(1.0, PREVIEW_EDGE.toDouble() / max(inWidth, inHeight),
                sqrt(PREVIEW_PIXELS.toDouble() / (inWidth.toLong() * inHeight)))
            val outWidth = max(1, (inWidth * scale).toInt())
            val outHeight = max(1, (inHeight * scale).toInt())
            if (outWidth >= inWidth && outHeight >= inHeight) {
                Log.i(TAG, "rawPreview16=skip reason=no-gain grid=${inWidth}x$inHeight")
                return
            }
            synchronized(lock) { root.mkdirs() }
            val image = File(root, "$key.rgb16le")
            val sidecar = File(root, "$key.json")
            val tempImage = File(root, "$key.rgb16le.$instanceTag.tmp")
            val tempSidecar = File(root, "$key.json.$instanceTag.tmp")
            try {
                val offsets = IntArray(outWidth) { dx ->
                    (dx.toLong() * inWidth / outWidth).toInt().coerceIn(0, inWidth - 1) * 3
                }
                val sourceRow = ShortArray(inWidth * 3)
                val bytes = ByteArray(outWidth * 6)
                BufferedOutputStream(FileOutputStream(tempImage), 256 * 1024).use { out ->
                    for (dy in 0 until outHeight) {
                        if (Thread.currentThread().isInterrupted) throw IOException("构建已取消")
                        val sourceY = (dy.toLong() * inHeight / outHeight).toInt().coerceIn(0, inHeight - 1)
                        photo.readRows(sourceY, 1, sourceRow)
                        var b = 0
                        for (dx in 0 until outWidth) {
                            val from = offsets[dx]
                            for (channel in 0 until 3) {
                                val value = sourceRow[from + channel].toInt() and 0xffff
                                bytes[b++] = (value and 255).toByte()
                                bytes[b++] = (value ushr 8).toByte()
                            }
                        }
                        out.write(bytes)
                    }
                }
                val meta = JSONObject(metadata.toString())
                    .put("width", outWidth)
                    .put("height", outHeight)
                    // Distinct from the full decode's id: scene statistics taken
                    // over this grid must not be handed to a full-resolution
                    // render through the pipeline's per-decode sample cache.
                    .put("decodeId", "p16:$key")
                    .put("previewSourceGrid", "${inWidth}x$inHeight")
                FileOutputStream(tempSidecar).use { it.write(meta.toString().toByteArray()) }
                // Publish the raster first; the sidecar is the commit marker.
                // A crash in between can therefore only leave a raster without
                // its sidecar: open() reports a miss for it (the same state as a
                // build still in progress) and trim() drops it once it is stale.
                if (!tempImage.renameTo(image)) throw IOException("栅格落盘失败")
                if (!tempSidecar.renameTo(sidecar)) {
                    image.delete()
                    throw IOException("索引落盘失败")
                }
                Log.i(TAG, "rawPreview16=wrote=${key.take(8)} grid=${outWidth}x$outHeight " +
                    "from=${inWidth}x$inHeight bytes=${image.length()} ms=${SystemClock.elapsedRealtime() - started}")
                trim()
            } finally {
                tempImage.delete(); tempSidecar.delete()
            }
        }
    }

    /** cacheDir is a sandbox the system may clear at any time, so the cap here
     * only bounds what this app would otherwise grow without limit. */
    private fun trim() {
        val files = root.listFiles() ?: return
        val entries = files.filterNot { it.name.endsWith(".tmp") }
            .groupBy { it.name.substringBeforeLast('.') }
        // L9: a raster whose sidecar never landed (crash between the two
        // renames) has no JSON partner; drop it once it is clearly stale.
        val now = System.currentTimeMillis()
        for ((_, group) in entries) {
            if (group.none { it.name.endsWith(".json") } && group.all { now - it.lastModified() > 600_000L }) {
                group.forEach { it.delete() }
            }
        }
        PreviewCacheBudget.trimDir(root, PreviewCacheBudget.limitBytes(app))
    }

    private fun keyFor(uri: Uri): String? = try {
        PhotoIdentity.digest(resolver, uri, SCHEMA)
    } catch (failure: Throwable) {
        Log.w(TAG, "rawPreview16=key-failed ${failure.message}"); null
    }

    /** Honours both the A/B `debug.cxo.p16` flag and the live shared cache
     * budget, so selecting "关闭并清空" takes effect without a restart. */
    private val enabled: Boolean get() =
        DebugFlags.flag("debug.cxo.p16", true) && PreviewCacheBudget.limitBytes(app) > 0L

    internal companion object {
        const val TAG = "CXOPerf"
        /** Directories are named `<prefix>-<schema>-<DecoderGeneration>`. */
        const val DIRECTORY_PREFIX = "raw-preview16"
        const val DIRECTORY = "raw-preview16-v1"
        const val SCHEMA = "raw-preview16-v1"
        /** The preview decode bounds; the grid must match them exactly or the
         * renderer would resample this cache instead of using it 1:1. Internal:
         * decodePreview also serves smaller grid-backed requests (360 px
         * library thumbnails) from the same file. */
        internal const val PREVIEW_EDGE = 1280
        const val PREVIEW_PIXELS = 2_000_000L
        val lock = Any()

        /** Apply the shared budget from the settings dialog without holding an
         * instance of the cache (it is owned by PhotoProcessor / GrainPackStore). */
        fun applyBudget(context: Context) {
            val app = context.applicationContext
            val dir = File(app.cacheDir, "$DIRECTORY-${DecoderGeneration.read(app)}")
            PreviewCacheBudget.trimDir(dir, PreviewCacheBudget.limitBytes(app))
        }

        fun clear(context: Context) {
            val app = context.applicationContext
            val dir = File(app.cacheDir, "$DIRECTORY-${DecoderGeneration.read(app)}")
            PreviewCacheBudget.trimDir(dir, 0L)
        }
    }
}
