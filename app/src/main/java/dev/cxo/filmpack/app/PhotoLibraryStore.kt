package dev.cxo.filmpack.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Size
import android.system.Os
import dev.cxo.filmpack.app.post.EdgeDefectSettings
import dev.cxo.filmpack.app.post.EdgeDefects
import dev.cxo.filmpack.app.post.EdgePosition
import dev.cxo.filmpack.app.post.PostEditingSettings
import dev.cxo.filmpack.core.NativeGrain8Geometry
import dev.cxo.filmpack.core.PostProcessSettings
import dev.cxo.filmpack.core.ToneCurvePreset
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

/** Non-destructive per-photo edit recipe persisted in the app's local catalog. */
data class PhotoRecipe(
    val filmToken: String = "",
    val intensity: Int = 100,
    val grain: GrainSettings = GrainSettings(),
    val post: PostEditingSettings = PostEditingSettings(),
) {
    fun summary(filmName: String?): String {
        val parts = mutableListOf<String>()
        val name = filmName?.takeIf { it.isNotBlank() } ?: filmToken.ifBlank { "默认胶片" }
        parts += "$name · $intensity%"
        post.lens?.takeIf { it.enabled }?.let { parts += "虚化 ƒ/${it.aperture}" }
        if (grain.enabled) parts += "颗粒 ${grain.intensity}"
        if (!post.development.isIdentity) parts += "调色"
        if (post.edge.id.isNotEmpty() && post.edge.intensity > 0) parts += "边框"
        if (ExperimentalLab.isAvailable) {
            val exp = post.experimental
            if (exp.denoise.enabled) parts += "降噪"
            if (exp.perspective.isActive) parts += "构图"
            if (exp.portrait.isActive) parts += "人像"
            if (exp.superRes.enabled) parts += if (exp.superRes.backend == SuperResBackend.TRUELINE) {
                "TrueLinear ${exp.superRes.trueLinearMp}MP"
            } else "超分"
        }
        return parts.joinToString(" · ")
    }
}

/** Selective mask for Lightroom-style Copy / Paste / Sync Settings. */
data class CopySettingsMask(
    val includeFilm: Boolean = true,
    val includeGrain: Boolean = true,
    val includePost: Boolean = true,
    val includeBokeh: Boolean = includePost,
    val includePortrait: Boolean = includePost,
    val includePerspective: Boolean = includePost,
    val includeDenoise: Boolean = includePost,
    val includeSuperRes: Boolean = includePost,
    val includeIndigoColorMode: Boolean = includePost,
    val includeSheetLayout: Boolean = includePost,
) {
    val anySelected: Boolean
        get() = includeFilm || includeGrain || includePost ||
            includeBokeh || includePortrait || includePerspective ||
            includeDenoise || includeSuperRes || includeIndigoColorMode || includeSheetLayout

    fun apply(source: PhotoRecipe, target: PhotoRecipe): PhotoRecipe = target.copy(
        filmToken = if (includeFilm) source.filmToken else target.filmToken,
        intensity = if (includeFilm) source.intensity else target.intensity,
        grain = if (includeGrain) source.grain else target.grain,
        post = target.post.copy(
            development = if (includePost) source.post.development else target.post.development,
            edge = if (includePost) source.post.edge else target.post.edge,
            lens = if (includeBokeh) source.post.lens else target.post.lens,
            experimental = target.post.experimental.copy(
                portrait = if (includePortrait) source.post.experimental.portrait else target.post.experimental.portrait,
                perspective = if (includePerspective) source.post.experimental.perspective else target.post.experimental.perspective,
                denoise = if (includeDenoise) source.post.experimental.denoise else target.post.experimental.denoise,
                superRes = if (includeSuperRes) source.post.experimental.superRes else target.post.experimental.superRes,
                watermark = if (includePost) source.post.experimental.watermark else target.post.experimental.watermark,
                contactSheet = if (includeSheetLayout) source.post.experimental.contactSheet else target.post.experimental.contactSheet,
                indigoColorMode = if (includeIndigoColorMode) source.post.experimental.indigoColorMode else target.post.experimental.indigoColorMode,
                sheetCrop = if (includeSheetLayout) source.post.experimental.sheetCrop else target.post.experimental.sheetCrop,
                sheetCropFraming = if (includeSheetLayout) source.post.experimental.sheetCropFraming else target.post.experimental.sheetCropFraming,
                sheetVertical = if (includeSheetLayout) source.post.experimental.sheetVertical else target.post.experimental.sheetVertical,
            ),
        ),
    )
}

/** One entry in the persistent Lightroom-style photo library. */
data class LibraryPhoto(
    val id: String,
    val uriString: String,
    val displayName: String,
    val isRaw: Boolean,
    val addedAt: Long,
    val edited: Boolean = false,
    val recipe: PhotoRecipe = PhotoRecipe(),
) {
    val uri: Uri get() = Uri.parse(uriString)
}

/** Private URI/recipe catalog. Originals are never copied or modified. */
internal class PhotoLibraryStore(
    context: Context,
    private val directory: File = context.applicationContext.filesDir,
) {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    // Attach before any property below can log: property initializers run in
    // declaration order, and the cache sweep is the first thing worth recording.
    private val diagAttached = DiagTrace.attach(appContext)
    private val catalogFile = File(directory, "photo-library-v1.json")
    private val lastGoodFile = File(directory, "photo-library-v1.json.last-good")
    private val thumbsDir = File(directory, "library-thumbs").apply {
        mkdirs()
        // Any cache written by an older pipeline generation is retired, including
        // entries committed while decoding was broken (a black JPEG is cached just
        // as happily as a good one). Retroactive trust in a stale cache is how a
        // whole grid can come back black with the decoder working fine.
        val before = runCatching { listFiles()?.size ?: 0 }.getOrDefault(0)
        runCatching {
            listFiles()?.forEach { stale -> if (stale.isFile && !stale.name.endsWith(THUMB_SUFFIX)) stale.delete() }
        }
        val after = runCatching { listFiles()?.size ?: 0 }.getOrDefault(0)
        DiagTrace.log(TAG, "THUMB_SWEEP dir=$absolutePath before=$before after=$after suffix=$THUMB_SUFFIX")
    }
    private var loaded = false
    private var blockedFailure: IOException? = null
    private var damagedCatalogArchived = false
    private var loadWarning: String? = null

    /** The catalog bytes this instance last loaded or wrote, with the file's
     *  length and time at that moment. A save that encodes to the same bytes
     *  while the file is untouched rewrites nothing: onPause, onSaveInstanceState
     *  and every photo switch save whether or not anything changed. */
    private var committed: ByteArray? = null
    private var committedLength = -1L
    private var committedTime = -1L

    private fun recordCommitted(bytes: ByteArray) {
        committed = bytes
        committedLength = catalogFile.length()
        committedTime = catalogFile.lastModified()
    }

    /** False once another writer or a failure has touched the catalog, which
     *  sends the next save through the full validation again. */
    private fun committedIsOnDisk(): Boolean = committedLength >= 0 &&
        catalogFile.length() == committedLength && catalogFile.lastModified() == committedTime

    /** A recovered catalog is usable, but the user must be told which data was restored. */
    @Synchronized
    fun takeLoadWarning(): String? = loadWarning.also { loadWarning = null }

    /** adb 的免授权打开钩子会把裸文件路径写进目录；应用没有存储权限，
     * 读不了的条目只会变成永远的黑格与误导性的颗粒报错。加载时丢弃并立即持久化，
     * 应用自身可读的路径（如外部 files 目录里的测试样本）不受影响。 */
    private fun pruneUnreadable(photos: List<LibraryPhoto>): List<LibraryPhoto> {
        val kept = photos.filter { photo ->
            val uri = photo.uri
            if (uri.scheme != null && uri.scheme != "file") return@filter true
            val path = uri.path ?: return@filter true
            val ok = File(path).canRead()
            if (!ok) DiagTrace.log(TAG, "CATALOG drop-unreadable id=${photo.id} uri=${photo.uriString}")
            ok
        }
        if (kept.size != photos.size) runCatching { save(kept) }
        return kept
    }

    @Synchronized
    @Throws(IOException::class)
    fun load(): List<LibraryPhoto> {
        val photos = loadCatalog()
        // A thumbnail outlives its photo when a build finishes after the photo
        // was removed, or when unreadable entries are dropped. filesDir is never
        // reclaimed by the system, so they are collected here, once per load.
        runCatching { pruneOrphanThumbnails(photos) }
            .onFailure { DiagTrace.log(TAG, "THUMB_SWEEP failed", it) }
        return photos
    }

    private fun loadCatalog(): List<LibraryPhoto> {
        loadWarning = null
        loaded = true
        blockedFailure = null
        damagedCatalogArchived = false
        committed = null; committedLength = -1
        try {
            if (!catalogFile.exists()) {
                if (!lastGoodFile.exists()) return emptyList()
                val bytes = readCatalog(lastGoodFile)
                val photos = decodeCatalog(bytes)
                atomicWrite(catalogFile, bytes)
                recordCommitted(bytes)
                loadWarning = "图库索引缺失，已从上次保存的备份恢复。"
                return photos
            }
            // Refused by length, the index is still kept: copied aside unread,
            // so that a new library can be started without clearing app data.
            val bytes = try {
                readCatalog(catalogFile)
            } catch (oversized: IOException) {
                val archived = copyAside(catalogFile)
                damagedCatalogArchived = true
                throw IOException("图库索引异常庞大，已保留为 ${archived.name}。", oversized)
            }
            try {
                val photos = pruneUnreadable(decodeCatalog(bytes))
                // pruneUnreadable saved and recorded by itself if it dropped entries.
                if (committed == null) recordCommitted(bytes)
                return photos
            } catch (unsupported: UnsupportedCatalogException) {
                // Never reinterpret a newer schema as an empty library and overwrite it.
                throw unsupported
            } catch (invalid: Throwable) {
                // Throwable: deeply nested JSON fails with StackOverflowError, and
                // an index that fails like that must still be archived and replaced.
                val archived = archiveDamagedCatalog(bytes)
                damagedCatalogArchived = true
                val backup = runCatching { readCatalog(lastGoodFile).let { it to decodeCatalog(it) } }.getOrNull()
                if (backup != null) {
                    atomicWrite(catalogFile, backup.first)
                    recordCommitted(backup.first)
                    loadWarning = "图库索引损坏，已恢复上次保存的备份；损坏文件已保留为 ${archived.name}。最近一次修改可能需要重新调整。"
                    return pruneUnreadable(backup.second)
                }
                throw IOException("图库索引损坏且没有可用备份，损坏文件已保留为 ${archived.name}。", invalid)
            }
        } catch (failure: Throwable) {
            val error = if (failure is IOException) failure else IOException("无法读取图库索引", failure)
            blockedFailure = error
            throw error
        }
    }

    /** The whole index, or an [IOException] when it is too large to be one.
     *  A corrupt file of hundreds of megabytes is refused by its length, before
     *  reading it whole runs out of memory. */
    private fun readCatalog(file: File): ByteArray {
        val length = file.length()
        if (length > MAX_CATALOG_BYTES) throw IOException(
            "图库索引异常庞大（${length / 1_048_576} MB，上限 ${MAX_CATALOG_BYTES / 1_048_576} MB），未读取")
        return file.readBytes()
    }

    @Synchronized
    fun canResetAfterLoadFailure(): Boolean = blockedFailure != null && damagedCatalogArchived

    /** Explicit recovery action after the UI has explained that the old index cannot be read.
     * The damaged bytes must already have been durably archived before starting an empty catalog. */
    @Synchronized
    @Throws(IOException::class)
    fun resetAfterLoadFailure() {
        check(blockedFailure != null && damagedCatalogArchived) { "当前图库不能重建，请先重试读取" }
        val empty = encodeCatalog(emptyList())
        atomicWrite(catalogFile, empty)
        recordCommitted(empty)
        blockedFailure = null
        damagedCatalogArchived = false
        loadWarning = null
        loaded = true
    }

    @Synchronized
    @Throws(IOException::class)
    fun save(photos: List<LibraryPhoto>) {
        if (!loaded) load()
        blockedFailure?.let { throw IOException("图库尚未恢复，未覆盖现有索引", it) }
        try {
            val bytes = encodeCatalog(photos)
            // Nothing to commit when the bytes are the ones already on disk. The
            // first save still runs so that the last-good backup comes to exist.
            val previous = committed
            if (previous != null && previous.size == bytes.size && previous.contentEquals(bytes) &&
                committedIsOnDisk() && lastGoodFile.isFile) return
            // Keep the last committed, valid catalog independently of the in-progress write.
            if (catalogFile.exists()) {
                val old = readCatalog(catalogFile)
                // The file still holds the exact bytes this instance loaded or wrote
                // and already decoded: re-parsing it on every save only burns main-thread
                // time. Any other content (or an externally modified file) still goes
                // through the full validation below.
                val knownGood = previous != null && committedIsOnDisk() &&
                    old.size == previous.size && old.contentEquals(previous)
                if (!knownGood) {
                    try {
                        decodeCatalog(old)
                    } catch (unsupported: UnsupportedCatalogException) {
                        blockedFailure = unsupported
                        throw unsupported
                    } catch (invalid: Throwable) {
                        val archived = archiveDamagedCatalog(old)
                        damagedCatalogArchived = true
                        val error = IOException("图库索引已损坏，未覆盖；原文件已保留为 ${archived.name}。请重新读取图库。", invalid)
                        blockedFailure = error
                        throw error
                    }
                }
                atomicWrite(lastGoodFile, old)
            }
            atomicWrite(catalogFile, bytes)
            recordCommitted(bytes)
        } catch (failure: Throwable) {
            throw if (failure is IOException) failure else IOException("无法保存图库，请检查可用存储空间后重试", failure)
        }
    }

    /** fsync the complete temporary file before an atomic same-directory rename.
     * A write/rename failure leaves the previous committed target intact and is reported. */
    private fun atomicWrite(target: File, bytes: ByteArray) {
        val temporary = File(target.parentFile, "${target.name}.tmp")
        var stream: FileOutputStream? = null
        try {
            stream = FileOutputStream(temporary)
            stream.write(bytes)
            stream.fd.sync()
            stream.close()
            stream = null
            Os.rename(temporary.absolutePath, target.absolutePath)
        } catch (failure: Exception) {
            throw IOException("无法写入图库文件 ${target.name}", failure)
        } finally {
            runCatching { stream?.close() }
            // A crash may leave a tmp file; it is never loaded as a committed catalog.
            if (temporary.isFile) temporary.delete()
        }
    }

    private fun archiveDamagedCatalog(bytes: ByteArray): File {
        val archive = File(directory, "photo-library-v1.corrupt-${System.currentTimeMillis()}-${UUID.randomUUID()}.json")
        atomicWrite(archive, bytes)
        return archive
    }

    /** The same evidence for an index that was never loaded into memory. */
    private fun copyAside(source: File): File {
        val archive = File(directory, "photo-library-v1.corrupt-${System.currentTimeMillis()}-${UUID.randomUUID()}.json")
        try {
            source.copyTo(archive)
        } catch (failure: Exception) {
            throw IOException("无法归档图库索引", failure)
        }
        return archive
    }

    private fun pruneOrphanThumbnails(photos: List<LibraryPhoto>) {
        val kept = photos.mapTo(HashSet()) { it.id }
        var removed = 0
        thumbsDir.listFiles()?.forEach { file ->
            val name = file.name
            val stale = when {
                name.endsWith(THUMB_SUFFIX) -> name.removeSuffix(THUMB_SUFFIX) !in kept
                // A thumbnail still being written has a recent .tmp next to it.
                name.endsWith(".tmp") -> System.currentTimeMillis() - file.lastModified() > THUMB_TMP_STALE_MS
                else -> true
            }
            if (file.isFile && stale && file.delete()) removed++
        }
        if (removed > 0) DiagTrace.log(TAG, "THUMB_SWEEP orphans=$removed kept=${kept.size}")
    }

    private fun encodeCatalog(photos: List<LibraryPhoto>): ByteArray {
        require(photos.map { it.id }.distinct().size == photos.size) { "图库照片ID重复" }
        val array = JSONArray()
        for (photo in photos) {
            require(isSafeId(photo.id) && photo.uriString.isNotBlank()) { "图库照片缺少ID或URI" }
            array.put(JSONObject().apply {
                put("id", photo.id)
                put("uri", photo.uriString)
                put("displayName", photo.displayName)
                put("isRaw", photo.isRaw)
                put("addedAt", photo.addedAt)
                put("edited", photo.edited)
                put("recipe", encodeRecipe(photo.recipe))
            })
        }
        return JSONObject().apply {
            put("version", 1)
            put("photos", array)
        }.toString().toByteArray(Charsets.UTF_8)
    }

    private fun decodeCatalog(bytes: ByteArray): List<LibraryPhoto> {
        val root = JSONObject(bytes.toString(Charsets.UTF_8))
        val version = root.getInt("version")
        if (version != 1) throw UnsupportedCatalogException("不支持图库格式版本 $version，未改写原索引。请使用兼容版本打开。")
        val items = root.getJSONArray("photos")
        val ids = mutableSetOf<String>()
        return List(items.length()) { i ->
            val obj = items.getJSONObject(i)
            // The id is also a thumbnail file name, so it may not carry a path.
            val id = obj.getString("id").also { require(isSafeId(it) && ids.add(it)) }
            val uri = obj.getString("uri").also { require(it.isNotBlank()) }
            val name = obj.optString("displayName").ifBlank { "照片" }
            LibraryPhoto(id, uri, name, obj.optBoolean("isRaw", isRawName(name)),
                obj.optLong("addedAt", 0L), obj.optBoolean("edited", false),
                decodeRecipe(obj.optJSONObject("recipe")))
        }
    }

    private class UnsupportedCatalogException(message: String) : IOException(message)

    fun createEntry(uri: Uri, defaultRecipe: PhotoRecipe, displayName: String? = null): LibraryPhoto {
        val name = displayName ?: queryDisplayName(uri)
        return LibraryPhoto(
            id = UUID.randomUUID().toString(),
            uriString = uri.toString(),
            displayName = name,
            isRaw = isRawName(name),
            addedAt = System.currentTimeMillis(),
            edited = false,
            recipe = defaultRecipe,
        )
    }

    /** P15: resolve display names for a batch of imported URIs in one pass
     * off the UI thread. Missing/failed entries are absent so createEntry()
     * falls back to its own query. */
    fun displayNames(uris: List<Uri>, cancelled: () -> Boolean): Map<Uri, String> {
        if (uris.isEmpty()) return emptyMap()
        val out = HashMap<Uri, String>(uris.size)
        for (uri in uris) {
            if (cancelled() || Thread.currentThread().isInterrupted) break
            out[uri] = queryDisplayName(uri)
        }
        return out
    }

    // v3: every earlier generation is retired. v1 could hold OS thumbnails with the
    // DNG EXIF orientation dropped; v2 trusted whatever the pipeline produced at the
    // time, so a single broken build poisoned the grid permanently (the cache is
    // never invalidated on read). THUMB_SUFFIX is the single source of truth for the
    // current generation: the directory sweep above deletes anything else.
    fun thumbnailFile(id: String): File = File(thumbsDir, "$id$THUMB_SUFFIX")

    fun loadCachedThumbnail(id: String): Bitmap? {
        val file = thumbnailFile(id)
        if (!file.isFile) return null
        val bitmap = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
        if (bitmap == null) {
            DiagTrace.log(TAG, "LIB_THUMB cache-decode-failed id=$id bytes=${file.length()}")
            return null
        }
        return bitmap
    }

    fun deleteThumbnail(id: String) {
        runCatching { thumbnailFile(id).delete() }
        // Legacy generations, possibly stored with the wrong orientation or content.
        runCatching { File(thumbsDir, "$id-v2.jpg").delete() }
        runCatching { File(thumbsDir, "$id.jpg").delete() }
    }

    /** Fast original thumbnail extraction: OS thumbnail first (instant for gallery & JPEG),
     * falling back to bounded decode. Cached to disk for instant library startup.
     *
     * RAW deliberately skips the OS thumbnail: MediaProvider returns the embedded
     * preview without applying the DNG's EXIF orientation, so portrait shots showed
     * up rotated in the grid. The project pipeline resolves orientation itself
     * (RawRenderPipeline.applyOrientation), so RAW always takes that path. */
    /** First-paint thumbnail: never runs the RAW pipeline.
     *
     * A cold RAW grid otherwise stays blank until the whole-file decode finishes
     * (0.7-3.6 s per photo, strictly serial). The provider's own thumbnail costs
     * milliseconds, so the grid fills in immediately and [loadOrBuildThumbnail]
     * replaces each cell with the project-pipeline version once it is ready.
     * Returns null whenever there is nothing cheap and trustworthy to show. */
    fun loadQuickThumbnail(photo: LibraryPhoto, cancelled: () -> Boolean = { false }): Bitmap? {
        if (cancelled()) return null
        loadCachedThumbnail(photo.id)?.let { return it }
        if (!photo.isRaw) return decodeFastThumbnail(photo.uri, false, cancelled)
        if (Build.VERSION.SDK_INT < 29 || photo.uri.scheme != "content") return null
        val started = SystemClock.elapsedRealtime()
        val thumb = try {
            resolver.loadThumbnail(photo.uri, Size(360, 360), null)
        } catch (failure: Throwable) {
            DiagTrace.log(TAG, "LIB_THUMB quick-threw id=${photo.id}", failure)
            return null
        }
        // Providers may answer with a generic icon; that is worse than blank.
        if (thumb.width < 64 || thumb.height < 64) {
            DiagTrace.log(TAG, "LIB_THUMB quick-icon id=${photo.id} ${thumb.width}x${thumb.height}")
            thumb.recycle()
            return null
        }
        DiagTrace.log(TAG, "LIB_THUMB quick id=${photo.id} ${thumb.width}x${thumb.height} " +
            "ms=${SystemClock.elapsedRealtime() - started}")
        return downscaleIfNeeded(thumb, 360)
    }

    fun loadOrBuildThumbnail(photo: LibraryPhoto, cancelled: () -> Boolean = { false }): Bitmap? {
        if (cancelled()) {
            DiagTrace.log(TAG, "LIB_THUMB skip-cancelled id=${photo.id}")
            return null
        }
        loadCachedThumbnail(photo.id)?.let {
            DiagTrace.log(TAG, "LIB_THUMB cache id=${photo.id} ${it.width}x${it.height}")
            return it
        }
        val started = SystemClock.elapsedRealtime()
        DiagTrace.log(TAG, "LIB_THUMB build id=${photo.id} raw=${photo.isRaw} uri=${photo.uriString}")
        val bitmap = decodeFastThumbnail(photo.uri, photo.isRaw, cancelled)
        if (bitmap == null) {
            DiagTrace.log(TAG, "LIB_THUMB build-failed id=${photo.id} raw=${photo.isRaw} ms=${SystemClock.elapsedRealtime() - started}")
            return null
        }
        if (cancelled()) {
            DiagTrace.log(TAG, "LIB_THUMB discard-cancelled id=${photo.id}")
            bitmap.recycle()
            return null
        }
        runCatching {
            val file = thumbnailFile(photo.id)
            val tmp = File(thumbsDir, "${photo.id}.tmp")
            tmp.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out) }
            if (!tmp.renameTo(file)) {
                file.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out) }
                tmp.delete()
            }
        }.onFailure { DiagTrace.log(TAG, "LIB_THUMB cache-write-failed id=${photo.id}", it) }
        DiagTrace.log(TAG, "LIB_THUMB built id=${photo.id} ${bitmap.width}x${bitmap.height} ms=${SystemClock.elapsedRealtime() - started}")
        return bitmap
    }

    private fun decodeFastThumbnail(uri: Uri, isRaw: Boolean, cancelled: () -> Boolean): Bitmap? {
        if (!isRaw) {
            val decoded = runCatching {
                if (Build.VERSION.SDK_INT >= 28) {
                    val source = if (uri.scheme == "file") ImageDecoder.createSource(File(requireNotNull(uri.path)))
                    else ImageDecoder.createSource(resolver, uri)
                    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val w = info.size.width
                        val h = info.size.height
                        val longest = maxOf(w, h)
                        if (longest > 360) {
                            val scale = 360f / longest
                            decoder.setTargetSize(maxOf(1, (w * scale).toInt()), maxOf(1, (h * scale).toInt()))
                        }
                    }
                } else {
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    openStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                    val longest = maxOf(opts.outWidth, opts.outHeight)
                    var sample = 1
                    while (longest / sample > 720) sample *= 2
                    val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                    openStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
                }
            }.getOrNull()
            if (decoded != null) return downscaleIfNeeded(decoded, 360)
            // Last resort for JPEG: the OS thumbnail may be square-cropped and can
            // skip EXIF, so it must never decide the flow layout's aspect ratio.
            if (Build.VERSION.SDK_INT >= 29 && uri.scheme == "content") {
                val osThumb = runCatching { resolver.loadThumbnail(uri, Size(360, 360), null) }.getOrNull()
                if (osThumb != null) return downscaleIfNeeded(osThumb, 360)
            }
            return null
        }
        if (cancelled()) return null
        // Keep grid first-paint cheap: the embedded JPEG preview is what the
        // camera already rendered and usually decodes in a fraction of the full
        // pipeline's time (0.2 s vs 0.8–5 s for medium format). Orientation
        // follows LibRaw's flip, so portrait shots still come out upright.
        // The calibrated pipeline stays as the fallback for files without a
        // usable embedded JPEG.
        val embeddedStarted = SystemClock.elapsedRealtime()
        val embedded = try {
            PhotoProcessor(appContext).use { engine ->
                engine.decodeRawEmbeddedPreview(uri, maxEdge = 360, cancelled = cancelled)
            }
        } catch (failure: Throwable) {
            if (cancelled()) return null
            DiagTrace.log(TAG, "LIB_THUMB embedded-miss uri=$uri ms=${SystemClock.elapsedRealtime() - embeddedStarted} ${failure.message}")
            null
        }
        if (embedded != null) {
            val thumb = downscaleIfNeeded(embedded, 360)
            DiagTrace.log(TAG, "LIB_THUMB embedded-ok uri=$uri ${thumb.width}x${thumb.height} ms=${SystemClock.elapsedRealtime() - embeddedStarted}")
            return thumb
        }
        if (cancelled()) return null
        // A fallback thumbnail owns its decoder and cache; never invalidate the editor's RAW store.
        val pipelineStarted = SystemClock.elapsedRealtime()
        val fromPipeline = try {
            PhotoProcessor(appContext).use { engine -> engine.decodePreview(uri, maxEdge = 360, cancelled = cancelled) }
        } catch (failure: Throwable) {
            DiagTrace.log(TAG, "LIB_THUMB pipeline-threw uri=$uri ms=${SystemClock.elapsedRealtime() - pipelineStarted}", failure)
            null
        }
        if (fromPipeline != null) {
            DiagTrace.log(TAG, "LIB_THUMB pipeline-ok uri=$uri ${fromPipeline.width}x${fromPipeline.height} ms=${SystemClock.elapsedRealtime() - pipelineStarted}")
            return fromPipeline
        }
        if (cancelled()) return null
        // The pipeline rejects RAW without a camera profile; the OS thumbnail is
        // then the only way to show something. Orientation may be wrong there,
        // so it is strictly a last resort rather than the primary path.
        if (Build.VERSION.SDK_INT >= 29 && uri.scheme == "content") {
            val osThumb = try {
                resolver.loadThumbnail(uri, Size(360, 360), null)
            } catch (failure: Throwable) {
                DiagTrace.log(TAG, "LIB_THUMB os-thumb-threw uri=$uri", failure)
                null
            }
            if (osThumb != null) {
                DiagTrace.log(TAG, "LIB_THUMB os-thumb uri=$uri ${osThumb.width}x${osThumb.height}")
                return downscaleIfNeeded(osThumb, 360)
            }
            DiagTrace.log(TAG, "LIB_THUMB os-thumb-empty uri=$uri")
        }
        return null
    }

    private fun openStream(uri: Uri) =
        if (uri.scheme == "file") File(requireNotNull(uri.path)).inputStream()
        else resolver.openInputStream(uri)

    private fun downscaleIfNeeded(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= maxEdge) return bitmap
        val scale = maxEdge.toFloat() / longest
        val scaled = Bitmap.createScaledBitmap(
            bitmap,
            maxOf(1, (bitmap.width * scale).toInt()),
            maxOf(1, (bitmap.height * scale).toInt()),
            true
        )
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }

    fun queryDisplayName(uri: Uri): String = runCatching {
        if (uri.scheme == "file") File(requireNotNull(uri.path)).name
        else resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "照片"

    internal fun encodeRecipe(recipe: PhotoRecipe): JSONObject = JSONObject().apply {
        put("filmToken", recipe.filmToken)
        put("intensity", recipe.intensity)
        put("grain", JSONObject().apply {
            val g = recipe.grain
            put("enabled", g.enabled)
            put("identifier", g.identifier)
            put("intensity", g.intensity)
            put("format", g.format.name)
            put("manualSize", g.manualSize.toDouble())
            put("seed", g.seed)
        })
        put("post", JSONObject().apply {
            recipe.post.lens?.let { lens ->
                put("lens", ExperimentalRecipeCodec.encodeLens(lens))
            }
            if (ExperimentalLab.isAvailable && !recipe.post.experimental.isIdentity) {
                put("experimental", ExperimentalRecipeCodec.encodeExperimental(recipe.post.experimental))
            }
            val d = recipe.post.development
            put("ev", d.exposureEv.toDouble())
            put("brightness", d.brightness)
            put("contrast", d.contrast)
            put("temperature", d.temperature)
            put("tint", d.tint)
            put("hue", d.hue)
            put("saturation", d.saturation)
            put("vibrance", d.vibrance)
            put("highlights", d.highlights)
            put("shadows", d.shadows)
            put("whites", d.whites)
            put("blacks", d.blacks)
            put("curve", d.curve.name)
            val e = recipe.post.edge
            put("edgeId", e.id)
            put("edgeIntensity", e.intensity)
            put("edgePosition", e.position.name)
            put("edgeSeed", e.seed)
        })
    }

    private fun decodeRecipe(obj: JSONObject?): PhotoRecipe {
        if (obj == null) return PhotoRecipe()
        val gObj = obj.optJSONObject("grain")
        val grain = if (gObj != null) GrainSettings(
            enabled = gObj.optBoolean("enabled", false),
            identifier = gObj.optString("identifier", ""),
            intensity = gObj.optInt("intensity", 100).coerceIn(0, 200),
            format = NativeGrain8Geometry.Format.entries.firstOrNull { it.name == gObj.optString("format", "") }
                ?: NativeGrain8Geometry.Format.SMALL,
            manualSize = gObj.optDouble("manualSize", 1.0).toFloat().takeIf { it.isFinite() }?.coerceIn(0.5f, 5f) ?: 1f,
            seed = gObj.optLong("seed", 17L).coerceIn(0L, 0xFFFFFFFFL),
        ) else GrainSettings()

        val pObj = obj.optJSONObject("post")
        val post = if (pObj != null) {
            fun v(k: String) = pObj.optInt(k, 0).coerceIn(-100, 100)
            PostEditingSettings(
                lens = ExperimentalRecipeCodec.decodeLens(pObj.optJSONObject("lens")),
                experimental = if (ExperimentalLab.isAvailable) {
                    ExperimentalRecipeCodec.decodeExperimental(pObj.optJSONObject("experimental"))
                } else ExperimentalSettings(),
                development = PostProcessSettings(
                    exposureEv = pObj.optDouble("ev", 0.0).toFloat().takeIf { it.isFinite() }?.coerceIn(-3f, 3f) ?: 0f,
                    brightness = v("brightness"),
                    contrast = v("contrast"),
                    temperature = v("temperature"),
                    tint = v("tint"),
                    hue = pObj.optInt("hue", 0).coerceIn(-180, 180),
                    saturation = v("saturation"),
                    vibrance = v("vibrance"),
                    highlights = v("highlights"),
                    shadows = v("shadows"),
                    whites = v("whites"),
                    blacks = v("blacks"),
                    curve = ToneCurvePreset.entries.firstOrNull { it.name == pObj.optString("curve", "") }
                        ?: ToneCurvePreset.LINEAR,
                ),
                edge = decodeEdge(pObj),
            )
        } else PostEditingSettings()

        return PhotoRecipe(
            filmToken = obj.optString("filmToken", ""),
            intensity = obj.optInt("intensity", 100).coerceIn(0, 200),
            grain = grain,
            post = post,
        )
    }

    /** An edge effect this build no longer ships would fail every preview of the
     *  photo, so it comes back switched off. An unreadable catalog keeps the
     *  setting: a failed read must not erase it. */
    private fun decodeEdge(obj: JSONObject): EdgeDefectSettings {
        val edge = EdgeDefectSettings(
            id = obj.optString("edgeId", ""),
            intensity = obj.optInt("edgeIntensity", 50).coerceIn(0, 100),
            position = EdgePosition.entries.firstOrNull { it.name == obj.optString("edgePosition", "") }
                ?: EdgePosition.ALL,
            seed = obj.optLong("edgeSeed", 0L),
        )
        if (edge.id.isEmpty()) return edge
        val known = runCatching { EdgeDefects.catalog(appContext).any { it.id == edge.id } }.getOrDefault(true)
        if (known) return edge
        DiagTrace.log(TAG, "CATALOG drop-unknown-edge id=${edge.id}")
        return edge.copy(id = "")
    }

    companion object {
        private const val TAG = "CXOPerf"
        /** Current thumbnail cache generation written by [thumbnailFile]. */
        private const val THUMB_SUFFIX = "-v3.jpg"
        /** An entry is well under a kilobyte; this is a library of tens of
         *  thousands of photos, and anything past it is not a catalog. */
        private const val MAX_CATALOG_BYTES = 16L * 1024L * 1024L
        private const val THUMB_TMP_STALE_MS = 60L * 60L * 1000L
        /** Entries are UUIDs. Anything else is tolerated only while it stays a
         *  single, ordinary file name. */
        private fun isSafeId(id: String): Boolean =
            id.length in 1..128 && id.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }
        private val RAW_EXTENSIONS = setOf(
            "dng", "rw2", "arw", "cr2", "cr3", "nef", "nrw", "orf", "raf", "pef", "srw", "raw", "iiq", "3fr", "gpr"
        )
        fun isRawName(name: String): Boolean =
            name.substringAfterLast('.', "").lowercase() in RAW_EXTENSIONS
    }
}
