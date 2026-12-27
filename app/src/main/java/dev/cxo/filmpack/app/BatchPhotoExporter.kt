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
    val diagnostics: List<ExperimentalDiagnosticItem> = emptyList(),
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

    /** MP1: the grain layer for one photograph without decoding a preview
     * bitmap. The layer is a pure function of the photograph's geometry
     * (width/height/EXIF orientation/level); the preview decode the old code
     * performed only to read those four numbers is gone. A RAW the calibrated
     * routes reject keeps the established decodeGrainPreview chain, whose
     * geometry comes from the fallback pixels. */
    private fun prepareGrain(item: BatchPhotoItem, cancelled: () -> Boolean): PhotoGrainLayer? {
        val settings = item.settings
        if (!settings.grain.enabled) return null
        val g = settings.grain
        val identifier = g.resolve(settings.film, grainIdentifiers)
        val source = item.uri
        val geometry = engine.grainGeometry(source, cancelled = cancelled)
        if (geometry != null) {
            if (cancelled()) throw CancellationException()
            return grainStore.prepare(engine.grainRequest(geometry, settings.film, identifier,
                g.format, g.manualSize, g.intensity, g.seed, fullResolution = true))
        }
        val preview = engine.decodeGrainPreview(source, cancelled = cancelled)
        try {
            if (cancelled()) throw CancellationException()
            return grainStore.prepare(engine.grainRequest(preview, settings.film, identifier,
                g.format, g.manualSize, g.intensity, g.seed, fullResolution = true))
        } finally { preview.bitmap.recycle() }
    }

    fun runItems(items: List<BatchPhotoItem>, destination: BatchPhotoDestination,
                 progress: (BatchPhotoProgress) -> Unit, cancelled: () -> Boolean): BatchPhotoResult {
        val queue = items.distinctBy { it.uri }
        require(queue.isNotEmpty()) { "请先选择照片" }
        val started = SystemClock.elapsedRealtime()
        val exportSettings = queue.first().settings.export
        if (ExperimentalLab.isAvailable && exportSettings.contactSheetMode) {
            return runContactSheet(queue, exportSettings, destination, progress, cancelled, started)
        }
        val failures = mutableListOf<BatchPhotoFailure>()
        val allDiagnostics = mutableListOf<ExperimentalDiagnosticItem>()
        var succeeded = 0
        var stopped = false
        // MP2: one-photo lookahead. While photo N is being encoded, a single
        // worker prepares photo N+1 (RAW decode / HEIC probe / grain layer).
        // It is started only once photo N's source has been opened, so the
        // engine's single-slot RAW caches are never rewritten under the running
        // export. Errors are not fatal here: the main thread re-runs the same
        // preparation synchronously and reports the real failure.
        val lookahead = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "cxo-batch-lookahead").apply { isDaemon = true }
        }
        var prefetch: java.util.concurrent.Future<PhotoGrainLayer?>? = null
        fun startLookahead(index: Int) {
            if (prefetch != null || index >= queue.size) return
            val next = queue[index]
            prefetch = lookahead.submit(java.util.concurrent.Callable {
                if (cancelled() || Thread.currentThread().isInterrupted) return@Callable null
                engine.prefetchSource(next.uri, cancelled)
                prepareGrain(next, cancelled)
            })
        }
        fun takeLookahead(): PhotoGrainLayer? {
            val future = prefetch ?: return null
            prefetch = null
            try {
                return future.get()
            } catch (failure: java.util.concurrent.ExecutionException) {
                throw failure.cause ?: failure
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException("批量导出已取消")
            }
        }
        try {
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
                    val grain = if (prefetch != null) {
                        // A prefetched photo already warmed the engine caches;
                        // beginImport() would discard that warm state.
                        try {
                            takeLookahead()
                        } catch (cancelledError: CancellationException) {
                            throw cancelledError
                        } catch (failure: Throwable) {
                            if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
                            DiagTrace.log("CXOPerf", "BATCH_LOOKAHEAD_RETRY uri=$source ${failure.message}")
                            engine.beginImport()
                            prepareGrain(item, cancelled)
                        }
                    } else {
                        engine.beginImport()
                        prepareGrain(item, cancelled)
                    }
                    if (cancelled()) throw CancellationException()
                    val created = destination.create(outputName(name, settings, index), settings.export.format.mimeType)
                    require(created != source) { "保存位置不能覆盖原照片" }
                    output = created
                    val result = engine.export(source, settings.film, created, ::report, cancelled,
                        settings.intensity, grain, settings.post, settings.export,
                        onSourceReady = { startLookahead(index + 1) }, frameNumber = index + 1)
                    allDiagnostics += result.diagnostics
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
                    // M4: never delete the destination when it aliases the source
                    // (same physical file behind a different URI, e.g. the Android
                    // 13 photo picker alias). Mirrors MainActivity's single-export
                    // guard and exportInternal's "must not delete the refused
                    // destination" contract.
                    output?.let { created ->
                        if (created != source && !engine.overwritesSource(source, created)) engine.deleteOutput(created)
                    }
                    if (cancelled() || failure is CancellationException || Thread.currentThread().isInterrupted) {
                        stopped = true
                        break
                    }
                    failures += BatchPhotoFailure(name, failureText(failure, "无法处理此照片"))
                    report(100)
                } finally {
                    // A failure before the source opened never fired onSourceReady;
                    // the next photo must still get its lookahead.
                    if (!stopped && !cancelled()) startLookahead(index + 1)
                }
            }
        } finally {
            lookahead.shutdownNow()
            runCatching { lookahead.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS) }
        }
        return BatchPhotoResult(queue.size, succeeded, failures.toList(), stopped,
            SystemClock.elapsedRealtime() - started, allDiagnostics.distinct())
    }

    private fun runContactSheet(
        queue: List<BatchPhotoItem>,
        exportSettings: ExportSettings,
        destination: BatchPhotoDestination,
        progress: (BatchPhotoProgress) -> Unit,
        cancelled: () -> Boolean,
        started: Long,
    ): BatchPhotoResult {
        val sheetName = "contact-sheet-${exportSettings.contactSheet.format.name.lowercase()}-${System.currentTimeMillis()}.${exportSettings.format.extension}"
        val created = destination.create(sheetName, exportSettings.format.mimeType)
        var stopped = false
        try {
            val exportItems = queue.mapIndexed { idx, item ->
                if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
                val s = item.settings
                val grain = prepareGrain(item, cancelled)
                ContactSheetExportItem(
                    uri = item.uri,
                    film = s.film,
                    intensity = s.intensity,
                    grain = grain,
                    post = s.post,
                    displayName = item.displayName?.takeIf { it.isNotBlank() } ?: sourceName(item.uri),
                )
            }
            val stage = ExperimentalLab.facade.exportContactSheet(
                context = appContext,
                processor = engine,
                items = exportItems,
                outputUri = created,
                settings = exportSettings,
                progress = { pct ->
                    val curIdx = ((pct * queue.size) / 100).coerceIn(0, queue.lastIndex)
                    val curName = queue[curIdx].displayName?.takeIf { it.isNotBlank() } ?: sourceName(queue[curIdx].uri)
                    progress(BatchPhotoProgress(curIdx + 1, queue.size, curName, pct, 0, 0, SystemClock.elapsedRealtime() - started, created))
                },
                cancelled = cancelled,
            )
            destination.finalize(created)
            progress(BatchPhotoProgress(queue.size, queue.size, sheetName, 100, queue.size, 0, SystemClock.elapsedRealtime() - started, created))
            return BatchPhotoResult(queue.size, queue.size, emptyList(), false,
                SystemClock.elapsedRealtime() - started, stage.diagnostics)
        } catch (failure: Exception) {
            outputCleanup(created, null)
            if (cancelled() || failure is CancellationException || Thread.currentThread().isInterrupted) {
                stopped = true
                return BatchPhotoResult(queue.size, 0, emptyList(), stopped, SystemClock.elapsedRealtime() - started)
            }
            val reason = failure.message?.takeIf { it.isNotBlank() } ?: "联系表导出失败"
            return BatchPhotoResult(queue.size, 0, listOf(BatchPhotoFailure(sheetName, reason)), false,
                SystemClock.elapsedRealtime() - started)
        }
    }

    private fun outputCleanup(created: Uri, source: Uri?) {
        if (source != null && (created == source || engine.overwritesSource(source, created))) return
        engine.deleteOutput(created)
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
