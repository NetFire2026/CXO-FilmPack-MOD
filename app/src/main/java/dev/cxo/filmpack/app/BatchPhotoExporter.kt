package dev.cxo.filmpack.app

import android.content.ContentValues
import android.content.ContentResolver
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import dev.cxo.filmpack.app.post.PostEditingSettings
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

/** One immutable edit captured for a photograph. */
internal data class BatchPhotoSettings(
    val film: FilmChoice,
    val intensity: Int,
    val grain: GrainSettings,
    val post: PostEditingSettings,
    val export: ExportSettings,
) {
    init { require(intensity in 0..200) }
}

/** One item in a batch export queue, carrying its own per-photo recipe. */
internal data class BatchPhotoItem(
    val uri: Uri,
    val settings: BatchPhotoSettings,
    val displayName: String? = null,
)

internal data class BatchPhotoProgress(
    val index: Int, val total: Int, val name: String, val itemPercent: Int,
    val succeeded: Int, val failed: Int, val elapsedMillis: Long,
    val uri: Uri? = null,
) {
    val percent: Int get() = (((index - 1L) * 100 + itemPercent) / total).toInt().coerceIn(0, 100)
}

internal data class BatchPhotoFailure(val name: String, val reason: String)
internal data class BatchPhotoResult(
    val total: Int, val succeeded: Int, val failures: List<BatchPhotoFailure>,
    val cancelled: Boolean, val elapsedMillis: Long,
) {
    val remaining: Int get() = total - succeeded - failures.size
}

/** A create operation always allocates a new file; it must never replace an input. */
internal fun interface BatchPhotoDestination {
    fun create(name: String, mimeType: String): Uri
    fun finalize(uri: Uri) {}
}

internal class DocumentBatchPhotoDestination(context: Context, tree: Uri) : BatchPhotoDestination {
    private val resolver = context.applicationContext.contentResolver
    private val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    override fun create(name: String, mimeType: String): Uri =
        DocumentsContract.createDocument(resolver, parent, mimeType, name)
            ?: throw IOException("无法在所选文件夹创建照片")
}

/** Saves directly into the system Gallery (Pictures/CXO FilmPack) on Android 10+ with zero extra permissions. */
internal class MediaStoreBatchPhotoDestination internal constructor(
    private val resolver: ContentResolver,
    private val relativePath: String = "${Environment.DIRECTORY_PICTURES}/CXO FilmPack",
) : BatchPhotoDestination {
    constructor(context: Context, relativePath: String = "${Environment.DIRECTORY_PICTURES}/CXO FilmPack") :
        this(context.applicationContext.contentResolver, relativePath)

    override fun create(name: String, mimeType: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val collection = if (Build.VERSION.SDK_INT >= 29) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        return resolver.insert(collection, values)
            ?: throw IOException("无法写入系统相册，请改用自定义文件夹")
    }

    override fun finalize(uri: Uri) {
        if (Build.VERSION.SDK_INT >= 29) {
            val updated = try {
                val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(uri, values, null, null)
            } catch (failure: Exception) {
                throw IOException("照片未能发布到系统相册", failure)
            }
            if (updated != 1) throw IOException("照片未能发布到系统相册，请重试或选择自定义文件夹")
        }
    }

    /** Exposes the MediaStore file path so the caller can run an explicit media
     * scan after publishing — gallery apps with their own index (MIUI Gallery)
     * do not always notice an externally-written row while backgrounded. */
    fun mediaPath(uri: Uri): String? =
        resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
            if (!c.moveToFirst()) return@use null
            val index = c.getColumnIndex(MediaStore.MediaColumns.DATA)
            if (index < 0) null else c.getString(index)
        }
}

/** Worker-only, one photograph at a time. Uses exactly the single-photo exporter,
 * including RAW/ProRAW routing, grain geometry, output decoration and resizing. */
internal class BatchPhotoExporter(
    context: Context,
    private val engine: PhotoProcessor,
    private val grainStore: GrainPackStore,
    private val grainIdentifiers: List<String>,
) {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver

    fun run(sources: List<Uri>, settings: BatchPhotoSettings, destination: BatchPhotoDestination,
            progress: (BatchPhotoProgress) -> Unit, cancelled: () -> Boolean): BatchPhotoResult {
        val items = sources.distinct().map { BatchPhotoItem(it, settings) }
        return runItems(items, destination, progress, cancelled)
    }

    fun runItems(items: List<BatchPhotoItem>, destination: BatchPhotoDestination,
                 progress: (BatchPhotoProgress) -> Unit, cancelled: () -> Boolean): BatchPhotoResult {
        val queue = items.distinctBy { it.uri }
        require(queue.isNotEmpty()) { "请先选择照片" }
        val started = SystemClock.elapsedRealtime()
        val failures = mutableListOf<BatchPhotoFailure>()
        var succeeded = 0
        var stopped = false
        for ((index, item) in queue.withIndex()) {
            if (cancelled() || Thread.currentThread().isInterrupted) { stopped = true; break }
            val source = item.uri
            val settings = item.settings
            val name = item.displayName?.takeIf { it.isNotBlank() } ?: sourceName(source)
            fun report(value: Int) = progress(BatchPhotoProgress(index + 1, queue.size, name,
                value.coerceIn(0, 100), succeeded, failures.size, SystemClock.elapsedRealtime() - started, source))
            var output: Uri? = null
            try {
                report(0)
                engine.beginImport()
                val grain = if (settings.grain.enabled) {
                    val g = settings.grain
                    val identifier = g.resolve(settings.film, grainIdentifiers)
                    val preview = engine.decodeGrainPreview(source, cancelled = cancelled)
                    try {
                        if (cancelled()) throw CancellationException()
                        grainStore.prepare(engine.grainRequest(preview, settings.film, identifier,
                            g.format, g.manualSize, g.intensity, g.seed, fullResolution = true))
                    } finally { preview.bitmap.recycle() }
                } else null
                if (cancelled()) throw CancellationException()
                val created = destination.create(outputName(name, settings, index), settings.export.format.mimeType)
                require(created != source) { "保存位置不能覆盖原照片" }
                output = created
                engine.export(source, settings.film, created, ::report, cancelled,
                    settings.intensity, grain, settings.post, settings.export)
                destination.finalize(created)
                // Gallery apps with their own media index (MIUI Gallery) may not
                // notice an externally-published MediaStore row while they are
                // backgrounded. Explicitly scan the file so it appears without
                // requiring a gallery restart. Non-MediaStore destinations ignore this.
                if (destination is MediaStoreBatchPhotoDestination) {
                    destination.mediaPath(created)?.let { path ->
                        runCatching {
                            MediaScannerConnection.scanFile(appContext, arrayOf(path), arrayOf("image/*"), null)
                        }
                    }
                }
                succeeded++
                report(100)
            } catch (failure: Throwable) {
                output?.let(engine::deleteOutput)
                if (cancelled() || failure is CancellationException || Thread.currentThread().isInterrupted) {
                    stopped = true
                    break
                }
                failures += BatchPhotoFailure(name, failureText(failure, "无法处理此照片"))
                report(100)
            }
        }
        return BatchPhotoResult(queue.size, succeeded, failures.toList(), stopped,
            SystemClock.elapsedRealtime() - started)
    }

    private fun sourceName(uri: Uri): String = runCatching {
        if (uri.scheme == "file") File(requireNotNull(uri.path)).name
        else resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "照片"

    private fun outputName(source: String, settings: BatchPhotoSettings, index: Int): String {
        fun safe(value: String) = value.replace(Regex("""[^\p{L}\p{N}._-]+"""), "-").trim('.', '-').take(70)
        val stem = safe(source.substringBeforeLast('.', source)).ifBlank { "photo" }
        val film = safe(settings.film.token).ifBlank { "film" }
        return "$stem-cxo-$film-${index + 1}.${settings.export.format.extension}"
    }
}
