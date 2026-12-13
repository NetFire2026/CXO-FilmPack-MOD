package dev.cxo.filmpack.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.abs

/**
 * Decode-stage preview base persisted across gallery sessions.
 *
 * Opening a photo used to pay the whole decoder cost every time: the base was
 * decoded, shown, then dropped on the next selection. For a 24MP RAW that is
 * the ~2s "正在读取照片…" the user sees before every single open. The base is a
 * pure function of (file bytes, decode bounds), so it can be reused; only the
 * film look must be recomputed, because it depends on live settings.
 *
 * Lossless on purpose. The base feeds a colour-critical transform, so a lossy
 * cache would shift every rendered result. PNG keeps pixels bit-exact. Android's
 * PNG encoder does not persist the colour space or the density, so both travel
 * in a sidecar and are restored on load — otherwise a wide-gamut or
 * density-scaled base would come back subtly different.
 *
 * Writes happen on a separate thread against a copy, so a cache miss costs a
 * memcpy rather than an encode on the open path.
 */
internal class PreviewDiskCache(context: Context) {
    private val resolver = context.applicationContext.contentResolver
    // One directory per install: entries written by another build are never
    // read, and are deleted below instead of being aged out.
    private val root = File(context.applicationContext.cacheDir, "$DIRECTORY-${DecoderGeneration.read(context)}")
    private val lock = Any()
    private val writer = Executors.newSingleThreadExecutor { task ->
        Thread(task, "cxo-preview-cache").apply { isDaemon = true }
    }

    init {
        // A new install orphans the previous directory; drop it once in the
        // background instead of letting up to MAX_BYTES of stale cache linger.
        writer.execute { DecoderGeneration.retireOthers(context.applicationContext.cacheDir, DIRECTORY_PREFIX, root) }
    }

    /** Queued writes still land; the thread ends after the last of them. */
    fun close() = writer.shutdown()

    /** Returns the base for [uri] and its grain metadata when [grain] is set.
     * [decode] is only invoked on a miss; the returned bitmap is always fresh
     * and owned by the caller. The result is cached even when the caller moved
     * on meanwhile: it is a pure function of the file, so it stays valid, and
     * dropping it would waste the only expensive step. */
    fun load(uri: Uri, grain: Boolean,
             decode: () -> Pair<Bitmap, PhotoGrainPreview?>): Pair<Bitmap, PhotoGrainPreview?> {
        val started = SystemClock.elapsedRealtime()
        val key = keyFor(uri, grain)
        if (key != null) {
            read(key)?.let { entry ->
                Log.i(TAG, "previewCache=hit=${key.take(8)} grain=$grain readMs=${SystemClock.elapsedRealtime() - started}")
                return entry
            }
        }
        val entry = decode()
        val source = entry.first
        // Bitmaps minted by Skia name their space "sRGB IEC61966-2.1" while the
        // preset is "SRGB", so a name whitelist rejects everything. Compare by
        // value instead: a preset that equals the bitmap's space is the only one
        // that can be restored exactly on load.
        val space = source.colorSpace
        val preset = space?.let { namedLabel(it) }
        // Every branch that declines to cache says why: a silent skip is
        // indistinguishable from a broken cache on a device log.
        when {
            key == null -> Log.w(TAG, "previewCache=skip reason=key")
            space != null && preset == null ->
                Log.w(TAG, "previewCache=skip reason=colorspace name=${space.name}")
            else -> {
                val colorLabel = preset ?: ""
                // A copy of a hardware bitmap is already software ARGB_8888, so
                // the allocator does not matter here; only a failed copy does.
                val snapshot = source.copy(Bitmap.Config.ARGB_8888, false)
                if (snapshot == null) {
                    Log.w(TAG, "previewCache=skip reason=copy config=${source.config}")
                } else {
                    snapshot.density = source.density
                    val grainMeta = entry.second?.let {
                        JSONObject().put("sw", it.sourceWidth).put("sh", it.sourceHeight)
                            .put("scale", it.invocationScale).put("orient", it.sourceExifOrientation)
                    }
                    try {
                        writer.execute {
                            val wrote = try { write(key, snapshot, grainMeta, colorLabel) } catch (failure: Throwable) {
                                Log.w(TAG, "previewCache=write-failed ${failure.message}"); -1L
                            } finally { snapshot.recycle() }
                            if (wrote >= 0) {
                                Log.i(TAG, "previewCache=wrote=${key.take(8)} bytes=${File(root, "$key.png").length()} ms=$wrote grain=$grain")
                                trim()
                            }
                        }
                    } catch (closed: RejectedExecutionException) {
                        // The owner is gone; the caller still got its decode.
                        snapshot.recycle()
                        Log.w(TAG, "previewCache=skip reason=closed")
                    }
                }
            }
        }
        Log.i(TAG, "previewCache=miss=${key?.take(8)} grain=$grain decodeMs=${SystemClock.elapsedRealtime() - started} uri=$uri")
        return entry
    }

    /** Identity of the source plus the decode mode. Size and last-modified make
     * an edited file miss instead of serving a stale base. When the provider
     * reports neither, the key falls back to the URI alone: still correct for
     * the common append-only gallery, just not invalidating on in-place edits. */
    private fun keyFor(uri: Uri, grain: Boolean): String? = try {
        val mode = if (grain) "g" else "p"
        digest("$SCHEMA|$uri|${stamp(uri)}|$mode")
    } catch (failure: Throwable) {
        Log.w(TAG, "previewCache=key-failed ${failure.message}"); null
    }

    private fun stamp(uri: Uri): String = PhotoIdentity.stamp(resolver, uri)

    private fun read(key: String): Pair<Bitmap, PhotoGrainPreview?>? {
        val image = File(root, "$key.png")
        val sidecar = File(root, "$key.json")
        if (!image.isFile || !sidecar.isFile) return null
        var held: Bitmap? = null
        return try {
            val meta = JSONObject(sidecar.readText())
            val options = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                resolveColorSpace(meta.optString("cs"))?.let { inPreferredColorSpace = it }
            }
            val loaded = BitmapFactory.decodeFile(image.path, options) ?: return null
            held = loaded
            if (loaded.width != meta.getInt("w") || loaded.height != meta.getInt("h")) {
                loaded.recycle(); held = null; return null
            }
            loaded.density = meta.optInt("density", loaded.density)
            val grain = meta.optJSONObject("grain")?.let { row ->
                PhotoGrainPreview(loaded, row.getInt("sw"), row.getInt("sh"),
                    row.getInt("scale"), row.getInt("orient"))
            }
            val now = System.currentTimeMillis()
            image.setLastModified(now); sidecar.setLastModified(now)
            loaded to grain
        } catch (failure: Throwable) {
            // A truncated or stale entry must degrade to a decode, never to a crash.
            Log.w(TAG, "previewCache=read-failed ${failure.message}")
            held?.recycle()
            null
        }
    }

    /** Returns bytes written, or -1 when the entry could not be stored. */
    private fun write(key: String, bitmap: Bitmap, grain: JSONObject?, colorLabel: String): Long {
        synchronized(lock) { root.mkdirs() }
        val image = File(root, "$key.png")
        val sidecar = File(root, "$key.json")
        val tempImage = File(root, "$key.png.tmp")
        val tempSidecar = File(root, "$key.json.tmp")
        val started = SystemClock.elapsedRealtime()
        try {
            FileOutputStream(tempImage).use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("PNG 编码失败")
                out.flush()
            }
            val meta = JSONObject()
                .put("w", bitmap.width).put("h", bitmap.height)
                .put("density", bitmap.density)
                .put("cs", colorLabel)
            grain?.let { meta.put("grain", it) }
            FileOutputStream(tempSidecar).use { it.write(meta.toString().toByteArray()) }
            // Rename last for the image: a sidecar without its PNG is treated as
            // a miss, while a PNG without a sidecar is never read.
            if (!tempSidecar.renameTo(sidecar)) throw IOException("缓存索引落盘失败")
            if (!tempImage.renameTo(image)) throw IOException("缓存图像落盘失败")
            return SystemClock.elapsedRealtime() - started
        } finally {
            tempImage.delete(); tempSidecar.delete()
        }
    }

    /** Cache directory is a sandbox the system may clear at any time, so the cap
     * here only bounds what this app would otherwise grow without limit. */
    private fun trim() {
        val files = root.listFiles() ?: return
        val stale = files.filter { it.name.endsWith(".tmp") }
        stale.forEach { if (System.currentTimeMillis() - it.lastModified() > 600_000L) it.delete() }
        val entries = files.filterNot { it.name.endsWith(".tmp") }
            .groupBy { it.name.substringBeforeLast('.') }
        var total = entries.values.sumOf { group -> group.sumOf { it.length() } }
        if (total <= MAX_BYTES) return
        for ((_, group) in entries.entries.sortedBy { it.value.maxOf { file -> file.lastModified() } }) {
            if (total <= KEEP_BYTES) break
            val size = group.sumOf { it.length() }
            if (group.all { it.delete() }) total -= size
        }
    }

    /** Returns the preset name whose value matches [space]. Identity must come
     * from the numbers, not the label: Skia's default sRGB reports
     * "sRGB IEC61966-2.1" and would never match the enum spelling "SRGB", and
     * object equality is too strict for a space rebuilt from an ICC profile.
     * Primaries and white point with 1e-4 tolerance identify the gamut; the
     * transfer parameters separate sRGB from BT.709, which share a gamut. A
     * different gamut differs far above the tolerance (P3 red is 0.68 against
     * sRGB 0.64), so a wide space can never be mistaken for sRGB. */
    private fun namedLabel(space: ColorSpace): String? {
        val rgb = space as? ColorSpace.Rgb ?: return null
        val primaries = rgb.primaries
        val white = rgb.whitePoint
        val transfer = rgb.transferParameters ?: return null
        for (named in ColorSpace.Named.values()) {
            val preset = try { ColorSpace.get(named) } catch (failure: Throwable) { continue } as? ColorSpace.Rgb ?: continue
            if (preset.componentCount != rgb.componentCount) continue
            if (!near(preset.primaries, primaries) || !near(preset.whitePoint, white)) continue
            val other = preset.transferParameters ?: continue
            if (near(other.g, transfer.g) && near(other.a, transfer.a) && near(other.b, transfer.b) &&
                near(other.c, transfer.c) && near(other.d, transfer.d) && near(other.e, transfer.e) &&
                near(other.f, transfer.f)) return named.name
        }
        return null
    }

    private fun near(first: FloatArray, second: FloatArray): Boolean =
        first.size == second.size && first.indices.all { abs(first[it] - second[it]) <= 1e-4f }

    private fun near(first: Double, second: Double): Boolean = abs(first - second) <= 1e-4

    /** Restores the preset a sidecar recorded. Only enum names are stored, so a
     * space that could not be named was never written in the first place. */
    private fun resolveColorSpace(name: String?): ColorSpace? {
        if (name.isNullOrBlank()) return null
        val wanted = fold(name)
        val named = ColorSpace.Named.values().firstOrNull { fold(it.name) == wanted } ?: return null
        return try { ColorSpace.get(named) } catch (failure: Throwable) { null }
    }

    private fun fold(value: String): String =
        value.lowercase().filter { it.isLetterOrDigit() }

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(40)

    private companion object {
        const val TAG = "CXOPerf"
        /** Directories are named `<prefix>-<schema>-<DecoderGeneration>`. */
        const val DIRECTORY_PREFIX = "preview-base"
        const val DIRECTORY = "preview-base-v2"
        // v2: the grain fallback now mints grain metadata for previously
        // unsupported RAWs. Entries written before it cache grainMeta=null,
        // so a same-key hit would silently keep the "grain needs a
        // calibrated RAW" state forever. Bump to invalidate them.
        const val SCHEMA = "v2"
        const val MAX_BYTES = 192L * 1024 * 1024
        const val KEEP_BYTES = 128L * 1024 * 1024
    }
}
