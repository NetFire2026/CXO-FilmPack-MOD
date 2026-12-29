package dev.cxo.filmpack.app

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.net.Uri
import android.os.SystemClock
import android.view.View
import androidx.activity.ComponentActivity
import dev.cxo.filmpack.app.denoise.DenoiseEngine
import dev.cxo.filmpack.app.denoise.DenoiseMath
import dev.cxo.filmpack.app.export.ContactSheetFrame
import dev.cxo.filmpack.app.export.ContactSheetRenderer
import dev.cxo.filmpack.app.export.PerPhotoSheetCropView
import dev.cxo.filmpack.app.export.WatermarkInfo
import dev.cxo.filmpack.app.export.WatermarkOptionsPanel
import dev.cxo.filmpack.app.export.WatermarkRenderer
import dev.cxo.filmpack.app.indigo.DngProfile
import dev.cxo.filmpack.app.indigo.DngTagParser
import dev.cxo.filmpack.app.indigo.IndigoDngRenderer
import dev.cxo.filmpack.app.models.ModelManagerDialog
import dev.cxo.filmpack.app.models.ModelStore
import dev.cxo.filmpack.app.perspective.CompositionControlSheet
import dev.cxo.filmpack.app.perspective.CompositionOverlayView
import dev.cxo.filmpack.app.perspective.CropBoundsSolver
import dev.cxo.filmpack.app.perspective.PerspectiveEngine
import dev.cxo.filmpack.app.perspective.PoseEstimator
import dev.cxo.filmpack.app.portrait.PortraitGpuEngine
import dev.cxo.filmpack.app.post.PostEditingSettings
import dev.cxo.filmpack.app.post.applyPostEditing
import dev.cxo.filmpack.app.superres.SuperResEngine
import dev.cxo.filmpack.app.superres.SuperResPlan
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Time-weighted export progress. Fixed per-stage percentages made a 126-tile
 * DRUNet pass (80% of wall time) crawl through 40 points while a 2 ms stage
 * consumed 15, and a 103 s super-res pass squeezed into 12. Stage weights are
 * estimated milliseconds; they are refined as soon as the real AI workload is
 * known, and each stage advances linearly inside its own slice.
 */
private class ExportProgressBalance(private val emit: (Int) -> Unit) {
    private val weights = linkedMapOf(
        "decode" to 3_000.0,
        "perspective" to 0.0,
        "portrait" to 0.0,
        "superres" to 0.0,
        "output" to 12_000.0,
    )
    private var current = "decode"
    private var fraction = 0.0
    private var startPct = 0.0
    private var endPct = 100.0
    private var last = 0
    private var phaseStartMs = 0L
    private var ticker: java.util.concurrent.ScheduledExecutorService? = null

    init { recalc() }

    fun setWeight(name: String, ms: Double) {
        if (!weights.containsKey(name)) return
        weights[name] = ms.coerceAtLeast(0.0)
        recalc()
        publish()
    }

    /** [timeDriven] ticks an elapsed-time estimate for stages without their own
     * progress callback (final bitmap conversion / file write). */
    fun begin(name: String, timeDriven: Boolean = false) {
        stop()
        current = name
        fraction = 0.0
        phaseStartMs = SystemClock.elapsedRealtime()
        recalc()
        publish()
        if (timeDriven) {
            val executor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "cxo-export-progress").apply { isDaemon = true }
            }
            ticker = executor
            executor.scheduleAtFixedRate({
                val ms = weights[current] ?: 0.0
                if (ms > 0.0) advance((SystemClock.elapsedRealtime() - phaseStartMs) / ms)
            }, 200L, 200L, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    fun advance(frac: Double) {
        fraction = frac.coerceIn(0.0, 1.0)
        publish()
    }

    fun stop() {
        ticker?.shutdownNow()
        ticker = null
    }

    fun finish() {
        stop()
        if (last < 100) {
            last = 100
            emit(100)
        }
    }

    private fun recalc() {
        val total = weights.values.sum().coerceAtLeast(1.0)
        var acc = 0.0
        for ((name, w) in weights) {
            val s = acc / total * 100.0
            acc += w
            val e = acc / total * 100.0
            if (name == current) {
                startPct = s
                endPct = e
            }
        }
    }

    private fun publish() {
        val pct = (startPct + (endPct - startPct) * fraction).roundToInt().coerceIn(0, 99)
        if (pct > last) {
            last = pct
            emit(pct)
        }
    }
}

/**
 * `depthLab` (1.2.0 `performance` build) implementation of [ExperimentalFacade].
 * Wires M1-M5 engines behind the 8-stage pipeline while keeping `stable` (`noDepth`) isolated.
 */
object ExperimentalFacadeImpl : ExperimentalFacade {
    override val isAvailable: Boolean = true

    @Volatile
    var perspectiveAnalyzer: ((Context, Bitmap, Float) -> StageResult<PerspectivePose?>)? = { ctx, bmp, focal ->
        PerspectiveEngine.analyze(ctx, bmp, focal)
    }

    @Volatile
    var watermarkRenderer: ((Context, Bitmap, WatermarkOptions, String, String, Int, Int) -> StageResult<Bitmap>)? =
        { ctx, bmp, opts, filmName, filmCategory, strength, frameNumber ->
            val info = WatermarkInfo.from(opts, filmName, filmCategory, strength, frameNumber)
            WatermarkRenderer.applyWithMetadata(ctx, bmp, opts, info)
        }

    private fun <T> recordStage(result: StageResult<T>): StageResult<T> {
        if (result.diagnostics.isNotEmpty()) {
            ExperimentalDiagnostic.collector.recordAll(result.diagnostics)
        }
        return result
    }

    override fun showModelManager(activity: ComponentActivity, onModelsChanged: () -> Unit): Dialog =
        ModelManagerDialog(activity, onModelsChanged = onModelsChanged).apply { show() }

    override fun isModelInstalled(context: Context, modelId: String): Boolean =
        ModelStore.isInstalled(context, modelId)

    override fun isSuperResAvailable(context: Context): Boolean =
        ModelStore.isInstalled(context, "purephoto_span_x4") || ModelStore.isInstalled(context, "sr_x2_512")

    override fun isDenoiseModelAvailable(context: Context, model: DenoiseModel): Boolean =
        ModelStore.isInstalled(context, model.id)

    override fun availableLenses(): List<ExperimentalLensInfo> =
        Lens.entries.map {
            ExperimentalLensInfo(
                id = it.name,
                title = it.title,
                defaultCatEye = it.cat,
                defaultSwirl = it.swirl,
                defaultHighlightBoost = it.boost,
                defaultChromatic = it.chromatic,
            )
        }

    override fun isIndigoLinearDng(context: Context, uri: Uri): Boolean {
        // Lightweight TIFF tag probe only. A full native decode here used to
        // crash on non-DNG RAW files (LibRaw makernote parsing) while the UI
        // merely wanted to know whether to show Indigo-specific controls.
        return runCatching { DngTagParser.parse(context, uri)?.isIndigo == true }.getOrDefault(false)
    }

    override fun dngDisplayDimensions(context: Context, uri: Uri): Pair<Int, Int>? =
        DngTagParser.probeDisplaySize(context, uri)

    override fun superResSummary(
        width: Int,
        height: Int,
        backend: SuperResBackend,
        trueLinearMp: Int,
    ): String {
        if (backend == SuperResBackend.TRUELINE) {
            val pixels = width.toLong() * height
            if (pixels > SuperResConfig.TRUE_LINEAR_MAX_SOURCE_PIXELS) {
                return String.format(
                    java.util.Locale.US,
                    "TrueLinearDNG 仅支持 ≤20MP 源（当前 %.1fMP），将回退标准 AI 超分",
                    pixels / 1_000_000.0,
                )
            }
            val mp = if (trueLinearMp >= 48) 48 else 24
            fun side(n: Int): Int = if (mp == 48) n * 2 else 2 * Math.round(n * 0.707f)
            return String.format(
                java.util.Locale.US,
                "TrueLinearDNG %dMP 输出 %d×%d（仅 ProRAW / Indigo DNG 生效）",
                mp,
                side(width),
                side(height),
            )
        }
        val plan = SuperResPlan.plan(width, height)
        return if (plan.bypassedBecauseAlreadyHighRes) {
            "原图已达 50MP+，将自动跳过超分"
        } else {
            "超分 ${plan.passes * 2}× 输出 ${plan.outputWidth}×${plan.outputHeight}" +
                if (plan.needsDownscaleCap) "（已按50MP上限收敛）" else ""
        }
    }

    override fun lockPerspectiveToManual(config: PerspectiveConfig, pose: PerspectivePose?): PerspectiveConfig =
        PoseEstimator.lockCurrentPoseToManual(config, pose)

    override fun analyzePerspective(
        context: Context,
        bitmap: Bitmap,
        focalLengthMm: Float,
    ): StageResult<PerspectivePose?> {
        val analyzer = perspectiveAnalyzer
        return if (analyzer != null) {
            recordStage(analyzer(context, bitmap, focalLengthMm))
        } else {
            recordStage(PerspectiveEngine.analyze(context, bitmap, focalLengthMm))
        }
    }

    override fun applyPerspectivePreview(
        context: Context,
        bitmap: Bitmap,
        config: PerspectiveConfig,
        cachedPose: PerspectivePose?,
        cancelled: () -> Boolean,
    ): StageResult<PerspectiveOutput> {
        checkExperimentalCancellation(cancelled)
        return recordStage(PerspectiveEngine.applyPreview(context, bitmap, config, cachedPose, cancelled = cancelled))
    }

    override fun applyPortraitPreview(
        context: Context,
        bitmap: Bitmap,
        config: PortraitConfig,
        perspective: PerspectiveConfig,
        interactive: Boolean,
        cancelled: () -> Boolean,
    ): StageResult<Bitmap> {
        checkExperimentalCancellation(cancelled)
        return recordStage(
            PortraitGpuEngine.processBitmap(context, bitmap, config, perspective, interactive, cancelled = cancelled),
        )
    }

    override fun applyWatermark(
        context: Context,
        bitmap: Bitmap,
        options: WatermarkOptions,
        filmName: String,
        filmCategory: String,
        strength: Int,
        frameNumber: Int,
    ): StageResult<Bitmap> {
        val renderer = watermarkRenderer
        val result = if (renderer != null) {
            renderer(context, bitmap, options, filmName, filmCategory, strength, frameNumber)
        } else {
            val info = WatermarkInfo.from(options, filmName, filmCategory, strength, frameNumber)
            WatermarkRenderer.applyWithMetadata(context, bitmap, options, info)
        }
        return recordStage(result)
    }

    override fun renderExperimentalPreview(
        context: Context,
        processor: PhotoProcessor,
        source: Bitmap,
        film: FilmChoice,
        progress: (Int) -> Unit,
        cancelled: () -> Boolean,
        intensity: Int,
        grain: PhotoGrainLayer?,
        rawUri: Uri?,
        post: PostEditingSettings,
        interactive: Boolean,
    ): StageResult<Bitmap>? = ExperimentalPipeline.renderPreview(
        context = context,
        processor = processor,
        source = source,
        film = film,
        progress = progress,
        cancelled = cancelled,
        intensity = intensity,
        grain = grain,
        rawUri = rawUri,
        post = post,
        interactive = interactive,
    )?.also { recordStage(it) }

    override fun exportExperimental(
        context: Context,
        processor: PhotoProcessor,
        sourceUri: Uri,
        film: FilmChoice,
        outputUri: Uri,
        progress: (Int) -> Unit,
        cancelled: () -> Boolean,
        intensity: Int,
        grain: PhotoGrainLayer?,
        post: PostEditingSettings,
        settings: ExportSettings,
        filmName: String,
        filmCategory: String,
        frameNumber: Int,
        metadataUri: Uri,
    ): StageResult<ExportResult>? = ExperimentalPipeline.export(
        context = context,
        processor = processor,
        sourceUri = sourceUri,
        film = film,
        outputUri = outputUri,
        progress = progress,
        cancelled = cancelled,
        intensity = intensity,
        grain = grain,
        post = post,
        settings = settings,
        filmName = filmName,
        filmCategory = filmCategory,
        frameNumber = frameNumber,
        metadataUri = metadataUri,
    )?.also { recordStage(it) }

    override fun exportContactSheet(
        context: Context,
        processor: PhotoProcessor,
        items: List<ContactSheetExportItem>,
        outputUri: Uri,
        settings: ExportSettings,
        progress: (Int) -> Unit,
        cancelled: () -> Boolean,
    ): StageResult<ExportResult> = recordStage(
        ExperimentalPipeline.exportContactSheet(
            context = context,
            processor = processor,
            items = items,
            outputUri = outputUri,
            settings = settings,
            progress = progress,
            cancelled = cancelled,
        ),
    )

    override fun resolveCompositionCropBox(
        sourceWidth: Int,
        sourceHeight: Int,
        config: PerspectiveConfig,
        pose: PerspectivePose?,
    ): NormalizedRect {
        config.cropBox?.let { return it.clamped() }
        if (sourceWidth < 2 || sourceHeight < 2) return NormalizedRect(0f, 0f, 1f, 1f)
        return CropBoundsSolver.cropBoxInUncroppedFrame(
            sourceWidth = sourceWidth.toDouble(),
            sourceHeight = sourceHeight.toDouble(),
            pose = pose,
            config = config,
        )
    }

    override fun createCompositionOverlay(context: Context): View = CompositionOverlayView(context)

    override fun updateCompositionOverlay(
        overlay: View,
        sourceWidth: Int,
        sourceHeight: Int,
        imageBounds: RectF?,
        cropBox: NormalizedRect,
        aspectRatio: Float?,
        onCropChanged: (NormalizedRect, Boolean) -> Unit,
    ) {
        val view = overlay as? CompositionOverlayView ?: return
        view.lockedAspectRatio = aspectRatio
        view.cropBox = cropBox
        view.onCropBoxChanged = onCropChanged
        if (sourceWidth > 0 && sourceHeight > 0) {
            view.setSourceDimensions(sourceWidth, sourceHeight)
        }
        view.setImageDisplayBounds(imageBounds)
    }

    override fun createCompositionControlSheet(
        context: Context,
        config: PerspectiveConfig,
        pose: PerspectivePose?,
        onConfigChanged: (PerspectiveConfig, Boolean) -> Unit,
        onAutoAnalyze: () -> Unit,
        onCancel: () -> Unit,
        onDone: () -> Unit,
    ): View = CompositionControlSheet(context).apply {
        bind(config, pose)
        this.onConfigChanged = onConfigChanged
        this.onAutoAnalyzeRequested = onAutoAnalyze
        this.onCancel = onCancel
        this.onDone = onDone
    }

    override fun updateCompositionControlSheet(
        sheet: View,
        config: PerspectiveConfig,
        pose: PerspectivePose?,
    ) {
        val controlSheet = sheet as? CompositionControlSheet ?: return
        controlSheet.bind(config, pose)
    }

    override fun createWatermarkOptionsView(
        context: Context,
        initialWatermark: WatermarkOptions,
        initialSheet: ContactSheetOptions,
        initialContactSheetMode: Boolean,
        showContactSheetControls: Boolean,
        onWatermarkChanged: (WatermarkOptions) -> Unit,
        onContactSheetChanged: (ContactSheetOptions, Boolean) -> Unit,
    ): View = WatermarkOptionsPanel(
        context = context,
        initialWatermark = initialWatermark,
        initialSheet = initialSheet,
        initialContactSheetMode = initialContactSheetMode,
        showContactSheetControls = showContactSheetControls,
        onWatermarkChanged = onWatermarkChanged,
        onContactSheetChanged = onContactSheetChanged,
    )

    override fun createPerPhotoSheetCropView(
        context: Context,
        initialCrop: SheetCrop,
        initialVertical: Boolean,
        onChanged: (SheetCrop, Boolean) -> Unit,
    ): View = PerPhotoSheetCropView(
        context = context,
        initialCrop = initialCrop,
        initialVertical = initialVertical,
        onChanged = onChanged,
    )

    override fun takeRecentDiagnostics(): List<ExperimentalDiagnosticItem> =
        ExperimentalDiagnostic.collector.drain()
}

/**
 * Unified 8-stage Experimental 1.2.0 processing pipeline matching iOS `PhotoBackend.swift`:
 * 0. Decode (Bayer RAW / ProRAW / Indigo Linear DNG / RGB sRGB16)
 * 1. AI Denoise (Camera Bayer RAW only, non-interactive)
 * 2. LensBokeh (`LensPort` / `DepthFrame` with custom optical overrides & fallback)
 * 3. Film + Post Tone/Curves
 * 4. Perspective & Composition Warp (+ `applyTransferInPlace` around warp for RAW)
 * 5. PortraitRetouch (BEFORE Grain, using Stage 4 `effectivePerspective`)
 * 6. SuperRes (EXPORT ONLY, after Portrait, BEFORE Grain)
 * 7. Film Grain + EdgeDefects (at post-Stage-6 display coordinates)
 * 8. Output CMM + Watermark / ContactSheet + JPEG/TIFF Encode
 */
private fun checkExperimentalCancellation(cancelled: () -> Boolean) {
    if (cancelled() || Thread.currentThread().isInterrupted) {
        throw CancellationException("实验渲染已取消")
    }
}

internal object ExperimentalPipeline {
    fun renderPreview(
        context: Context,
        processor: PhotoProcessor,
        source: Bitmap,
        film: FilmChoice,
        progress: (Int) -> Unit,
        cancelled: () -> Boolean,
        intensity: Int,
        grain: PhotoGrainLayer?,
        rawUri: Uri?,
        post: PostEditingSettings,
        interactive: Boolean,
    ): StageResult<Bitmap>? {
        checkExperimentalCancellation(cancelled)
        val exp = post.experimental
        val lens = post.lens?.takeIf { it.isActive }
        val isIndigo = rawUri != null && runCatching {
            processor.rawStore.openIndigoLinearDng(rawUri, cancelled)?.use { true } ?: false
        }.onFailure(ExperimentalDiagnostic::rethrowIfCancellation).getOrDefault(false)

        val anyExperimental = isIndigo ||
            lens != null ||
            exp.denoise.enabled ||
            exp.perspective.isActive ||
            exp.portrait.isActive
        if (!anyExperimental) return null

        if (rawUri != null && lens != null && !isIndigo &&
            !exp.denoise.enabled && !exp.perspective.isActive && !exp.portrait.isActive
        ) {
            val port = DepthLab.bridge
            if (port != null) {
                val snapshot = LensInput(
                    java.util.concurrent.Executor { it.run() },
                    processor,
                    rawUri,
                    film,
                    intensity,
                    post,
                ) { grain }
                return StageResult(port.preview(context, source, snapshot, lens, quick = interactive, skipGrain = false, cancelled = cancelled))
            }
        }

        val diagnostics = mutableListOf<ExperimentalDiagnosticItem>()
        val cacheDir = context.cacheDir
        val frameCancelled = { cancelled() || Thread.currentThread().isInterrupted }
        val profile = rawUri?.let { runCatching { DngTagParser.parse(context, it) }.getOrNull() }
        val focalMm by lazy { rawUri?.let { readFocalLength35mm(context, it) } ?: 35f }

        progress(5)
        var workingFrame: ExperimentalLinearFrame? = null
        var rawWorkingDomain = false
        try {
            if (rawUri != null) {
                processor.rawStore.openIndigoLinearDng(rawUri, frameCancelled)?.use { indigo ->
                    if (exp.denoise.enabled) {
                        diagnostics += nonRawDenoiseSkippedDiagnostic()
                    }
                    workingFrame = runIndigoThroughFilm(
                        preview = true,
                        context = context,
                        processor = processor,
                        photo = indigo,
                        profile = profile,
                        targetWidth = source.width,
                        targetHeight = source.height,
                        film = film,
                        intensity = intensity,
                        post = post,
                        lens = lens,
                        depthSource = source,
                        sourceUri = rawUri,
                        cacheDir = cacheDir,
                        cancelled = frameCancelled,
                        diagnostics = diagnostics,
                    )
                }
                if (workingFrame == null) {
                    processor.rawStore.openAppleProRaw(rawUri, frameCancelled)?.use { proRaw ->
                        rawWorkingDomain = true
                        if (exp.denoise.enabled) {
                            diagnostics += nonRawDenoiseSkippedDiagnostic()
                        }
                        workingFrame = runDngThroughFilm(
                            preview = true,
                            context = context,
                            processor = processor,
                            photo = proRaw,
                            targetWidth = source.width,
                            targetHeight = source.height,
                            film = film,
                            intensity = intensity,
                            post = post,
                            lens = lens,
                            depthSource = source,
                            sourceUri = rawUri,
                            interactive = interactive,
                            cacheDir = cacheDir,
                            cancelled = frameCancelled,
                            diagnostics = diagnostics,
                        )
                    }
                }
                if (workingFrame == null) {
                    processor.rawStore.openCameraIfRaw(rawUri, frameCancelled)?.use { camRaw ->
                        rawWorkingDomain = true
                        processor.rawPipeline.requireSupported(camRaw, if (intensity == 0) null else film)
                        val iso = readIsoSpeed(context, rawUri)
                        workingFrame = runCameraRawThroughFilm(
                            preview = true,
                            context = context,
                            processor = processor,
                            raw = camRaw,
                            targetDisplayWidth = source.width,
                            targetDisplayHeight = source.height,
                            film = film,
                            intensity = intensity,
                            post = post,
                            lens = lens,
                            depthSource = source,
                            sourceUri = rawUri,
                            iso = iso,
                            interactive = interactive,
                            cacheDir = cacheDir,
                            cancelled = frameCancelled,
                            diagnostics = diagnostics,
                        )
                    }
                }
            }

            if (workingFrame == null) {
                if (exp.denoise.enabled) {
                    diagnostics += nonRawDenoiseSkippedDiagnostic()
                }
                workingFrame = runRgbBitmapThroughFilm(
                    context = context,
                    processor = processor,
                    source = source,
                    film = film,
                    intensity = intensity,
                    post = post,
                    lens = lens,
                    sourceUri = rawUri,
                    cacheDir = cacheDir,
                    cancelled = frameCancelled,
                    diagnostics = diagnostics,
                )
            }

            var frame = requireNotNull(workingFrame)
            progress(50)

            var effectivePerspective = exp.perspective
            if (exp.perspective.isActive) {
                val pose = if (exp.perspective.needsPoseAnalysis) {
                    val poseRes = PerspectiveEngine.analyze(context, source, focalMm)
                    diagnostics += poseRes.diagnostics
                    poseRes.value
                } else null
                val perspRes = PerspectiveEngine.applyLinearFrame(
                    frame = frame,
                    config = exp.perspective,
                    cachedPose = pose,
                    focalLengthMm = focalMm,
                    isRaw = rawWorkingDomain,
                    cacheDir = cacheDir,
                    cancelled = frameCancelled,
                )
                diagnostics += perspRes.diagnostics
                if (perspRes.value.frame !== frame) frame.close()
                frame = perspRes.value.frame
                workingFrame = frame
                effectivePerspective = perspRes.value.effectivePerspective
            }
            progress(68)

            if (exp.portrait.isActive) {
                val portraitRes = PortraitGpuEngine.processFrame(
                    context = context,
                    frame = frame,
                    config = exp.portrait,
                    perspective = effectivePerspective,
                    // Geometry is keyed separately by PortraitAnalyzer. Film and exposure
                    // do not move landmarks. Never share an analysis across imports.
                    cacheTag = listOf(processor.importToken, rawUri, source.generationId,
                        lens, exp.denoise, exp.indigoColorMode,
                        File(context.filesDir, "Models").lastModified(),
                        context.getExternalFilesDir(null)?.let { File(it, "Models").lastModified() }),
                    interactive = interactive,
                    cancelled = frameCancelled,
                )
                diagnostics += portraitRes.diagnostics
                if (portraitRes.value !== frame) frame.close()
                frame = portraitRes.value
                workingFrame = frame
            }
            progress(85)

            val outputBitmap = frameToDisplayBitmap(
                processor = processor,
                frame = frame,
                intensity = intensity,
                grain = grain,
                rawWorkingDomain = rawWorkingDomain,
                cancelled = frameCancelled,
            )
            frame.close()
            workingFrame = null
            val finalBitmap = applyPostEditing(context, outputBitmap, post, frameCancelled)
            progress(100)
            return StageResult(finalBitmap, diagnostics.distinct())
        } catch (t: Throwable) {
            runCatching { workingFrame?.close() }
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            throw t
        }
    }

    fun export(
        context: Context,
        processor: PhotoProcessor,
        sourceUri: Uri,
        film: FilmChoice,
        outputUri: Uri,
        progress: (Int) -> Unit,
        cancelled: () -> Boolean,
        intensity: Int,
        grain: PhotoGrainLayer?,
        post: PostEditingSettings,
        settings: ExportSettings,
        filmName: String,
        filmCategory: String,
        frameNumber: Int,
        metadataUri: Uri = sourceUri,
    ): StageResult<ExportResult>? {
        checkExperimentalCancellation(cancelled)
        val exp = post.experimental
        val lens = post.lens?.takeIf { it.enabled }
        val isIndigo = runCatching {
            processor.rawStore.openIndigoLinearDng(sourceUri, cancelled)?.use { true } ?: false
        }.onFailure(ExperimentalDiagnostic::rethrowIfCancellation).getOrDefault(false)

        val wmExportActive = settings.watermark.style != WatermarkStyle.NONE
        val wmExpActive = exp.watermark.style != WatermarkStyle.NONE
        val anyExperimental = isIndigo ||
            lens != null ||
            exp.denoise.enabled ||
            exp.perspective.isActive ||
            exp.portrait.isActive ||
            exp.superRes.enabled ||
            wmExportActive ||
            wmExpActive
        if (!anyExperimental) return null

        val activeWatermark = if (wmExportActive) settings.watermark else exp.watermark
        val start = SystemClock.elapsedRealtime()
        val rendered = renderFullFrameAndWatermark(
            context = context,
            processor = processor,
            sourceUri = sourceUri,
            film = film,
            progress = { pct -> progress((pct * 88 / 100).coerceIn(0, 88)) },
            cancelled = cancelled,
            intensity = intensity,
            grain = grain,
            post = post,
            watermark = activeWatermark,
            filmName = filmName,
            filmCategory = filmCategory,
            frameNumber = frameNumber,
            includeSuperRes = true,
            maxExportEdge = if (settings.maxLongEdge > 0) settings.maxLongEdge else Int.MAX_VALUE,
            metadataUri = metadataUri,
        )
        val bitmap = rendered.value.bitmap
        val diagnostics = rendered.diagnostics
        try {
            val frameCancelled = { cancelled() || Thread.currentThread().isInterrupted }
            if (bitmap.hasAlpha()) processor.flattenOverWhite(bitmap, frameCancelled)
            val stream = context.contentResolver.openOutputStream(outputUri, "wt")
                ?: throw IOException("无法写入所选位置")
            stream.use { out ->
                ExportImageWriter.write(
                    output = out,
                    width = bitmap.width,
                    height = bitmap.height,
                    exifOrientation = 1,
                    settings = settings,
                    nativeJpegEnabled = processor.useNativeJpeg,
                    cancelled = frameCancelled,
                ) { top, count, argb ->
                    if (frameCancelled()) throw CancellationException("已取消")
                    bitmap.getPixels(argb, 0, bitmap.width, 0, top, bitmap.width, count)
                    progress(88 + ((top + count) * 12 / max(1, bitmap.height)).coerceIn(0, 12))
                }
                out.flush()
            }
            val dims = settings.dimensions(bitmap.width, bitmap.height)
            progress(100)
            return StageResult(
                value = ExportResult(
                    width = dims.first,
                    height = dims.second,
                    elapsedMillis = SystemClock.elapsedRealtime() - start,
                    resized = rendered.value.resized,
                    diagnostics = diagnostics,
                ),
                diagnostics = diagnostics,
            )
        } catch (t: Throwable) {
            processor.deleteOutput(outputUri)
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            throw t
        } finally {
            bitmap.recycle()
        }
    }

    fun exportContactSheet(
        context: Context,
        processor: PhotoProcessor,
        items: List<ContactSheetExportItem>,
        outputUri: Uri,
        settings: ExportSettings,
        progress: (Int) -> Unit,
        cancelled: () -> Boolean,
    ): StageResult<ExportResult> {
        require(items.isNotEmpty()) { "联系表至少需要 1 张照片" }
        val start = SystemClock.elapsedRealtime()
        val sheetOptions = settings.contactSheet
        val diagnostics = mutableListOf<ExperimentalDiagnosticItem>()
        val frameCancelled = { cancelled() || Thread.currentThread().isInterrupted }
        val cellEdge = if (items.size <= 12) 1024 else 768
        val sheetResult = ContactSheetRenderer.renderStreaming(
            context = context,
            frameCount = items.size,
            options = sheetOptions,
            cellEdge = cellEdge,
            maxEdgeLimit = ContactSheetRenderer.MAX_SHEET_EDGE,
            cancelled = frameCancelled,
        ) { idx ->
            if (frameCancelled()) throw CancellationException("已取消")
            val item = items[idx]
            val exp = item.post.experimental
            val rendered = renderFullFrameAndWatermark(
                context = context,
                processor = processor,
                sourceUri = item.uri,
                film = item.film,
                progress = {},
                cancelled = frameCancelled,
                intensity = item.intensity,
                grain = item.grain,
                post = item.post,
                watermark = WatermarkOptions(),
                filmName = item.film.name,
                filmCategory = item.film.category,
                frameNumber = idx + 1,
                includeSuperRes = false,
                maxExportEdge = cellEdge,
            )
            diagnostics += rendered.diagnostics
            progress(((idx + 1) * 80 / items.size).coerceIn(1, 80))
            val framing = if (exp.sheetCropFraming.mode != SheetCropMode.FREE ||
                exp.sheetCropFraming.x != 0f || exp.sheetCropFraming.y != 0f || exp.sheetCropFraming.zoom != 1f
            ) exp.sheetCropFraming else SheetCrop(mode = exp.sheetCrop)
            ContactSheetFrame(
                bitmap = rendered.value.bitmap,
                name = item.film.name,
                category = item.film.category,
                params = "${item.intensity}%",
                vertical = exp.sheetVertical,
                crop = framing,
                recycleAfterDraw = true,
            )
        }
        diagnostics += sheetResult.diagnostics
        val sheetBitmap = sheetResult.value ?: throw IOException("联系表渲染结果为空")
        try {
            if (sheetBitmap.hasAlpha()) processor.flattenOverWhite(sheetBitmap, frameCancelled)
            val stream = context.contentResolver.openOutputStream(outputUri, "wt")
                ?: throw IOException("无法写入所选位置")
            stream.use { out ->
                ExportImageWriter.write(
                    output = out,
                    width = sheetBitmap.width,
                    height = sheetBitmap.height,
                    exifOrientation = 1,
                    settings = settings,
                    nativeJpegEnabled = processor.useNativeJpeg,
                    cancelled = frameCancelled,
                ) { top, count, argb ->
                    if (frameCancelled()) throw CancellationException("已取消")
                    sheetBitmap.getPixels(argb, 0, sheetBitmap.width, 0, top, sheetBitmap.width, count)
                    progress(80 + ((top + count) * 20 / max(1, sheetBitmap.height)).coerceIn(0, 20))
                }
                out.flush()
            }
            val dims = settings.dimensions(sheetBitmap.width, sheetBitmap.height)
            progress(100)
            return StageResult(
                value = ExportResult(
                    width = dims.first,
                    height = dims.second,
                    elapsedMillis = SystemClock.elapsedRealtime() - start,
                    resized = false,
                    diagnostics = diagnostics.distinct(),
                ),
                diagnostics = diagnostics.distinct(),
            )
        } catch (t: Throwable) {
            processor.deleteOutput(outputUri)
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            throw t
        } finally {
            sheetBitmap.recycle()
        }
    }

    private data class RenderedBitmapResult(val bitmap: Bitmap, val resized: Boolean)

    private class TrueLinearOutcome(val photo: RawSrgb16Photo, val file: File)

    /**
     * TrueLinearDNG export path (AI 超分 -> TrueLinearDNG): only profiled DNG
     * caches (Apple ProRAW / Indigo) at or below 20MP qualify. Returns the
     * reopened 24MP/48MP cache; the caller must close [TrueLinearOutcome.photo]
     * and delete [TrueLinearOutcome.file] after the film transform has read it.
     * Null means the caller keeps the original photo (and stage 6 falls back to
     * the standard AI super-resolution path unless skipped for the size limit).
     */
    private fun runTrueLinearOnDng(
        photo: RawSrgb16Photo,
        config: SuperResConfig,
        cacheDir: File,
        maxExportEdge: Int,
        wantTrueLinear: Boolean,
        cancelled: () -> Boolean,
        diagnostics: MutableList<ExperimentalDiagnosticItem>,
        onApplied: () -> Unit,
        onSkippedForSize: () -> Unit,
        onFallbackNoted: () -> Unit,
    ): TrueLinearOutcome? {
        if (!wantTrueLinear) return null
        val pixels = photo.width.toLong() * photo.height
        if (pixels > SuperResConfig.TRUE_LINEAR_MAX_SOURCE_PIXELS) {
            diagnostics += ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.TRUE_LINEAR_FALLBACK,
                    stage = SuperResEngine.STAGE_NAME,
                    severity = DiagnosticSeverity.INFO,
                    userMessage = String.format(
                        java.util.Locale.US,
                        "TrueLinearDNG 仅支持 ≤20MP 的 DNG 源（当前 %.1fMP），已回退标准 AI 超分",
                        pixels / 1_000_000.0,
                    ),
                    detail = "${photo.width}x${photo.height}",
                ),
            )
            onFallbackNoted()
            return null
        }
        val mp = if (config.trueLinearMp >= 48) 48 else 24
        val outLongEdge = if (mp == 48) {
            max(photo.width, photo.height) * 2
        } else {
            max(2 * Math.round(photo.width * 0.707f), 2 * Math.round(photo.height * 0.707f))
        }
        if (maxExportEdge < Int.MAX_VALUE && maxExportEdge < outLongEdge) {
            onSkippedForSize()
            return null
        }
        val outFile = File(cacheDir, "truelinear-${System.nanoTime()}.rgb16le")
        return try {
            val result = TrueLinearEngine.render(
                source = photo,
                outputFile = outFile,
                mp = mp,
                stage = TrueLinearEngine.STAGE_SCENE,
                backend = TrueLinearEngine.BACKEND_AUTO,
                cancelled = cancelled,
            )
            val reopened = TrueLinearEngine.openResult(photo, outFile, result)
            onApplied()
            TrueLinearOutcome(reopened, outFile)
        } catch (t: Throwable) {
            runCatching { outFile.delete() }
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            diagnostics += ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.TRUE_LINEAR_FAILED,
                    stage = SuperResEngine.STAGE_NAME,
                    severity = DiagnosticSeverity.WARNING,
                    userMessage = "TrueLinearDNG 处理失败，已回退标准 AI 超分",
                    detail = ExperimentalDiagnostic.describeError(t),
                ),
                cause = t,
            )
            onFallbackNoted()
            null
        }
    }

    private fun renderFullFrameAndWatermark(
        context: Context,
        processor: PhotoProcessor,
        sourceUri: Uri,
        film: FilmChoice,
        progress: (Int) -> Unit,
        cancelled: () -> Boolean,
        intensity: Int,
        grain: PhotoGrainLayer?,
        post: PostEditingSettings,
        watermark: WatermarkOptions,
        filmName: String,
        filmCategory: String,
        frameNumber: Int,
        includeSuperRes: Boolean,
        maxExportEdge: Int,
        metadataUri: Uri = sourceUri,
    ): StageResult<RenderedBitmapResult> {
        checkExperimentalCancellation(cancelled)
        val exportStartNs = System.nanoTime()
        var checkpointNs = exportStartNs
        val stageTimes = PerformanceTiming.Accumulator()
        val exp = post.experimental
        val lens = post.lens?.takeIf { it.enabled }
        val cacheDir = context.cacheDir
        val frameCancelled = { cancelled() || Thread.currentThread().isInterrupted }
        val diagnostics = mutableListOf<ExperimentalDiagnosticItem>()
        val balance = ExportProgressBalance(progress)
        if (exp.perspective.isActive) balance.setWeight("perspective", 3_000.0)
        if (exp.portrait.isActive) balance.setWeight("portrait", 4_000.0)
        val wantTrueLinear = includeSuperRes && exp.superRes.enabled &&
            exp.superRes.backend == SuperResBackend.TRUELINE
        if (includeSuperRes && exp.superRes.enabled && exp.superRes.backend == SuperResBackend.STANDARD) {
            balance.setWeight("superres", 60_000.0)
        }
        var trueLinearApplied = false
        var trueLinearSkippedForSize = false
        var trueLinearFallbackNoted = false
        val profile = runCatching { DngTagParser.parse(context, metadataUri) }.getOrNull()
        val focalMm by lazy { readFocalLength35mm(context, metadataUri) }

        var workingFrame: ExperimentalLinearFrame? = null
        var depthInput: Bitmap? = null
        var rawWorkingDomain = false
        var resized = false
        try {
            if (lens != null) {
                depthInput = processor.decodePreview(sourceUri, 1280, frameCancelled)
            }
            balance.begin("decode")

            processor.rawStore.openIndigoLinearDng(sourceUri, frameCancelled)?.use { indigo ->
                if (exp.denoise.enabled) diagnostics += nonRawDenoiseSkippedDiagnostic()
                val tl = runTrueLinearOnDng(
                    photo = indigo,
                    config = exp.superRes,
                    cacheDir = cacheDir,
                    maxExportEdge = maxExportEdge,
                    wantTrueLinear = wantTrueLinear,
                    cancelled = frameCancelled,
                    diagnostics = diagnostics,
                    onApplied = { trueLinearApplied = true },
                    onSkippedForSize = { trueLinearSkippedForSize = true },
                    onFallbackNoted = { trueLinearFallbackNoted = true },
                )
                try {
                    val sourcePhoto = tl?.photo ?: indigo
                    val (tw, th) = if (tl != null) {
                        tl.photo.width to tl.photo.height
                    } else {
                        scaledTarget(indigo.width, indigo.height, indigo.orientation, maxExportEdge)
                    }
                    workingFrame = runIndigoThroughFilm(
                        context = context,
                        processor = processor,
                        photo = sourcePhoto,
                        profile = profile,
                        targetWidth = tw,
                        targetHeight = th,
                        film = film,
                        intensity = intensity,
                        post = post,
                        lens = lens,
                        depthSource = depthInput,
                        sourceUri = metadataUri,
                        cacheDir = cacheDir,
                        cancelled = frameCancelled,
                        diagnostics = diagnostics,
                    )
                } finally {
                    tl?.let { runCatching { it.photo.close() }; runCatching { it.file.delete() } }
                }
            }
            if (workingFrame == null) {
                processor.rawStore.openAppleProRaw(sourceUri, frameCancelled)?.use { proRaw ->
                    rawWorkingDomain = true
                    if (exp.denoise.enabled) diagnostics += nonRawDenoiseSkippedDiagnostic()
                    val tl = runTrueLinearOnDng(
                        photo = proRaw,
                        config = exp.superRes,
                        cacheDir = cacheDir,
                        maxExportEdge = maxExportEdge,
                        wantTrueLinear = wantTrueLinear,
                        cancelled = frameCancelled,
                        diagnostics = diagnostics,
                        onApplied = { trueLinearApplied = true },
                        onSkippedForSize = { trueLinearSkippedForSize = true },
                        onFallbackNoted = { trueLinearFallbackNoted = true },
                    )
                    try {
                        val sourcePhoto = tl?.photo ?: proRaw
                        val (tw, th) = if (tl != null) {
                            tl.photo.width to tl.photo.height
                        } else {
                            scaledTarget(proRaw.width, proRaw.height, proRaw.orientation, maxExportEdge)
                        }
                        workingFrame = runDngThroughFilm(
                            context = context,
                            processor = processor,
                            photo = sourcePhoto,
                            targetWidth = tw,
                            targetHeight = th,
                            film = film,
                            intensity = intensity,
                            post = post,
                            lens = lens,
                            depthSource = depthInput,
                            sourceUri = metadataUri,
                            interactive = false,
                            cacheDir = cacheDir,
                            cancelled = frameCancelled,
                            diagnostics = diagnostics,
                        )
                    } finally {
                        tl?.let { runCatching { it.photo.close() }; runCatching { it.file.delete() } }
                    }
                }
            }
            if (workingFrame == null) {
                processor.rawStore.openCameraIfRaw(sourceUri, frameCancelled)?.use { camRaw ->
                    rawWorkingDomain = true
                    processor.rawPipeline.requireSupported(camRaw, if (intensity == 0) null else film)
                    val iso = readIsoSpeed(context, metadataUri)
                    val (tw, th) = scaledTarget(camRaw.width, camRaw.height, camRaw.orientation, maxExportEdge)
                    workingFrame = runCameraRawThroughFilm(
                        context = context,
                        processor = processor,
                        raw = camRaw,
                        targetDisplayWidth = tw,
                        targetDisplayHeight = th,
                        film = film,
                        intensity = intensity,
                        post = post,
                        lens = lens,
                        depthSource = depthInput,
                        sourceUri = metadataUri,
                        iso = iso,
                        interactive = false,
                        cacheDir = cacheDir,
                        cancelled = frameCancelled,
                        diagnostics = diagnostics,
                        denoiseProgress = { p -> balance.advance((p / 0.90).coerceIn(0.0, 1.0)) },
                        onDenoiseTiles = { tiles ->
                            balance.setWeight("decode", tiles * 1_090.0 + 1_000.0)
                        },
                    )
                }
            }
            if (workingFrame == null) {
                if (exp.denoise.enabled) diagnostics += nonRawDenoiseSkippedDiagnostic()
                val decoded = RegionSrgbPhoto.open(context, sourceUri)?.use { region ->
                    val maxPixels = if (maxExportEdge < Int.MAX_VALUE) maxExportEdge.toLong() * maxExportEdge else 48_000_000L
                    if (maxExportEdge < Int.MAX_VALUE && max(region.width, region.height) > maxExportEdge) {
                        val d = processor.decode(sourceUri, maxExportEdge, maxPixels)
                        resized = d.resized
                        d.bitmap
                    } else {
                        val bmp = Bitmap.createBitmap(region.width, region.height, Bitmap.Config.ARGB_8888)
                        val rows = IntArray(region.width * 32)
                        for (top in 0 until region.height step 32) {
                            if (frameCancelled()) throw CancellationException("已取消")
                            val count = min(32, region.height - top)
                            region.readRows(top, count, rows)
                            bmp.setPixels(rows, 0, region.width, 0, top, region.width, count)
                        }
                        if (region.orientation != 1) {
                            val oriented = applyBitmapOrientation(bmp, region.orientation)
                            if (oriented !== bmp) bmp.recycle()
                            oriented
                        } else bmp
                    }
                } ?: processor.decode(
                    sourceUri,
                    maxExportEdge,
                    minOf(32_000_000L, maxOf(1_000_000L, Runtime.getRuntime().maxMemory() * 35 / 100 / 12)),
                ).also { resized = it.resized }.bitmap

                try {
                    workingFrame = runRgbBitmapThroughFilm(
                        context = context,
                        processor = processor,
                        source = decoded,
                        film = film,
                        intensity = intensity,
                        post = post,
                        lens = lens,
                        sourceUri = metadataUri,
                        cacheDir = cacheDir,
                        cancelled = frameCancelled,
                        diagnostics = diagnostics,
                    )
                } finally {
                    if (decoded !== depthInput) decoded.recycle()
                }
            }

            if (wantTrueLinear) {
                if (trueLinearSkippedForSize) {
                    diagnostics += ExperimentalDiagnostic.emit(
                        ExperimentalDiagnosticItem(
                            code = DiagnosticCodes.SUPERRES_EXPORT_DOWNSCALE_SKIPPED,
                            stage = SuperResEngine.STAGE_NAME,
                            severity = DiagnosticSeverity.INFO,
                            userMessage = "限尺寸导出已跳过 TrueLinearDNG 超分",
                            detail = "maxExportEdge=$maxExportEdge",
                        ),
                    )
                } else if (!trueLinearApplied && !trueLinearFallbackNoted) {
                    diagnostics += ExperimentalDiagnostic.emit(
                        ExperimentalDiagnosticItem(
                            code = DiagnosticCodes.TRUE_LINEAR_FALLBACK,
                            stage = SuperResEngine.STAGE_NAME,
                            severity = DiagnosticSeverity.INFO,
                            userMessage = "当前源不支持 TrueLinearDNG（仅 ProRAW / Indigo DNG 且 ≤20MP），已回退标准 AI 超分",
                            detail = "maxExportEdge=$maxExportEdge",
                        ),
                    )
                }
            }

            depthInput?.recycle()
            depthInput = null

            var frame = requireNotNull(workingFrame)
            stageTimes.add("decode_film", System.nanoTime() - checkpointNs)
            checkpointNs = System.nanoTime()
            balance.begin("perspective")

            var effectivePerspective = exp.perspective
            if (exp.perspective.isActive) {
                val pose = if (exp.perspective.needsPoseAnalysis) {
                    val poseBmp = linearFrameToQuickSrgbBitmap(frame, maxEdge = 1024)
                    try {
                        val poseRes = PerspectiveEngine.analyze(context, poseBmp, focalMm)
                        diagnostics += poseRes.diagnostics
                        poseRes.value
                    } finally {
                        poseBmp.recycle()
                    }
                } else null
                val perspRes = PerspectiveEngine.applyLinearFrame(
                    frame = frame,
                    config = exp.perspective,
                    cachedPose = pose,
                    focalLengthMm = focalMm,
                    isRaw = rawWorkingDomain,
                    cacheDir = cacheDir,
                    cancelled = frameCancelled,
                )
                diagnostics += perspRes.diagnostics
                if (perspRes.value.frame !== frame) frame.close()
                frame = perspRes.value.frame
                workingFrame = frame
                effectivePerspective = perspRes.value.effectivePerspective
            }
            stageTimes.add("perspective", System.nanoTime() - checkpointNs)
            checkpointNs = System.nanoTime()
            balance.begin("portrait")

            if (exp.portrait.isActive) {
                val portraitRes = PortraitGpuEngine.processFrame(
                    context = context,
                    frame = frame,
                    config = exp.portrait,
                    perspective = effectivePerspective,
                    interactive = false,
                    cancelled = frameCancelled,
                )
                diagnostics += portraitRes.diagnostics
                if (portraitRes.value !== frame) frame.close()
                frame = portraitRes.value
                workingFrame = frame
            }
            stageTimes.add("portrait", System.nanoTime() - checkpointNs)
            checkpointNs = System.nanoTime()
            balance.begin("superres")

            if (includeSuperRes && exp.superRes.enabled && !trueLinearApplied && !trueLinearSkippedForSize) {
                val srStartMs = SystemClock.elapsedRealtime()
                val srConfig = if (exp.superRes.backend == SuperResBackend.TRUELINE) {
                    balance.setWeight("superres", 60_000.0)
                    exp.superRes.copy(backend = SuperResBackend.STANDARD)
                } else exp.superRes
                val srRes = SuperResEngine.apply(
                    context = context,
                    frame = frame,
                    config = srConfig,
                    interactive = false,
                    cacheDir = cacheDir,
                    cancelled = frameCancelled,
                    progress = { p ->
                        if (p > 0.05) {
                            balance.setWeight("superres", (SystemClock.elapsedRealtime() - srStartMs) / p)
                        }
                        balance.advance(p)
                    },
                    exportMaxEdge = maxExportEdge,
                )
                diagnostics += srRes.diagnostics
                if (srRes.value !== frame) frame.close()
                frame = srRes.value
                workingFrame = frame
            }
            stageTimes.add("super_res", System.nanoTime() - checkpointNs)
            checkpointNs = System.nanoTime()
            balance.begin("output", timeDriven = true)

            val outputBitmap = frameToDisplayBitmap(
                processor = processor,
                frame = frame,
                intensity = intensity,
                grain = grain,
                rawWorkingDomain = rawWorkingDomain,
                cancelled = frameCancelled,
            )
            stageTimes.add("output_bitmap", System.nanoTime() - checkpointNs)
            checkpointNs = System.nanoTime()
            frame.close()
            workingFrame = null
            var finalBitmap = applyPostEditing(context, outputBitmap, post, frameCancelled)

            if (watermark.style != WatermarkStyle.NONE) {
                val info = WatermarkInfo.from(context, metadataUri, watermark, filmName, filmCategory, intensity, frameNumber)
                val wmRes = WatermarkRenderer.applyWithMetadata(context, finalBitmap, watermark, info, frameCancelled)
                diagnostics += wmRes.diagnostics
                if (wmRes.value !== finalBitmap) finalBitmap.recycle()
                finalBitmap = wmRes.value
            }
            stageTimes.add("watermark_encode", System.nanoTime() - checkpointNs)
            PerformanceTiming.log(
                "EXPORT_TIMING ${finalBitmap.width}x${finalBitmap.height} " +
                    "sizeLimited=${maxExportEdge != Int.MAX_VALUE} ${stageTimes.format()}",
            )
            balance.finish()
            return StageResult(RenderedBitmapResult(finalBitmap, resized), diagnostics.distinct())
        } catch (t: Throwable) {
            balance.stop()
            runCatching { workingFrame?.close() }
            runCatching { depthInput?.recycle() }
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            throw t
        }
    }

    private fun runCameraRawThroughFilm(
        context: Context,
        preview: Boolean = false,
        processor: PhotoProcessor,
        raw: RawCameraLinear16Photo,
        targetDisplayWidth: Int,
        targetDisplayHeight: Int,
        film: FilmChoice,
        intensity: Int,
        post: PostEditingSettings,
        lens: LensRecipe?,
        depthSource: Bitmap?,
        sourceUri: Uri? = null,
        iso: Float,
        interactive: Boolean,
        cacheDir: File,
        cancelled: () -> Boolean,
        diagnostics: MutableList<ExperimentalDiagnosticItem>,
        denoiseProgress: (Double) -> Unit = {},
        onDenoiseTiles: (Int) -> Unit = {},
    ): ExperimentalLinearFrame {
        val sensorW = if (raw.orientation >= 5) targetDisplayHeight else targetDisplayWidth
        val sensorH = if (raw.orientation >= 5) targetDisplayWidth else targetDisplayHeight
        // Exports (including size-limited exports) keep full sensor-space bokeh.
        val proxyLens = preview && lens != null && depthSource != null &&
            (sensorW != raw.width || sensorH != raw.height)
        // Scaled-grid denoise runs on the target sensor grid instead of the full sensor
        // frame: preview (~1 MP) needs only a handful of tiles, and size-limited exports
        // likewise avoid denoising pixels that will be discarded. Full-size exports keep
        // full sensor resolution.
        val previewDenoiseGrid = preview &&
            post.experimental.denoise.isActive(isCameraBayerRaw = true, interactive = interactive) &&
            (sensorW != raw.width || sensorH != raw.height)
        val scaledExportDenoiseGrid = !preview &&
            DebugFlags.flag("debug.cxo.denoise.scaled_export_grid", true) &&
            post.experimental.denoise.isActive(isCameraBayerRaw = true, interactive = interactive) &&
            (sensorW != raw.width || sensorH != raw.height)
        val scaledDenoiseGrid = previewDenoiseGrid || scaledExportDenoiseGrid
        val rowWidth = if (proxyLens || scaledDenoiseGrid) sensorW else raw.width
        val rowHeight = if (proxyLens || scaledDenoiseGrid) sensorH else raw.height
        val directRows = sensorW == rowWidth && sensorH == rowHeight

        var sensorLinear: ExperimentalLinearFrame? = null
        var lensRows: LensRows? = null
        try {
            val denoisedSourceFrame = if (post.experimental.denoise.isActive(isCameraBayerRaw = true, interactive = interactive)) {
                val dW = if (scaledDenoiseGrid) sensorW else raw.width
                val dH = if (scaledDenoiseGrid) sensorH else raw.height
                val rawLinear = ExperimentalLinearFrame(dW, dH, 3, cacheDir = cacheDir)
                if (dW == raw.width && dH == raw.height) {
                    val sRow = ShortArray(raw.width * 3)
                    val fRow = FloatArray(raw.width * 3)
                    for (y in 0 until raw.height) {
                        if (cancelled()) throw CancellationException("已取消")
                        raw.readRows(y, 1, sRow)
                        for (i in sRow.indices) fRow[i] = (sRow[i].toInt() and 0xFFFF) / 65535f
                        rawLinear.writeRow(y, fRow)
                    }
                } else {
                    val sRow = ShortArray(raw.width * 3)
                    val fRow = FloatArray(dW * 3)
                    val offsets = IntArray(dW) { (it.toLong() * raw.width / dW).toInt().coerceIn(0, raw.width - 1) * 3 }
                    for (y in 0 until dH) {
                        if (cancelled()) throw CancellationException("已取消")
                        raw.readRows((y.toLong() * raw.height / dH).toInt().coerceIn(0, raw.height - 1), 1, sRow)
                        for (x in 0 until dW) {
                            val from = offsets[x]
                            val to = x * 3
                            fRow[to] = (sRow[from].toInt() and 0xFFFF) / 65535f
                            fRow[to + 1] = (sRow[from + 1].toInt() and 0xFFFF) / 65535f
                            fRow[to + 2] = (sRow[from + 2].toInt() and 0xFFFF) / 65535f
                        }
                        rawLinear.writeRow(y, fRow)
                    }
                }
                onDenoiseTiles(DenoiseMath.axis(dW).starts.size * DenoiseMath.axis(dH).starts.size)
                val res = DenoiseEngine.apply(
                    context = context,
                    frame = rawLinear,
                    config = post.experimental.denoise,
                    isCameraBayerRaw = true,
                    interactive = interactive,
                    iso = iso,
                    cacheDir = cacheDir,
                    cancelled = cancelled,
                    progress = denoiseProgress,
                )
                diagnostics += res.diagnostics
                if (res.value !== rawLinear) rawLinear.close()
                res.value
            } else null
            sensorLinear = denoisedSourceFrame

            val baseRowReader: (Int, Int, ShortArray) -> Unit = if (denoisedSourceFrame != null) {
                buildLinearToShortReader(denoisedSourceFrame, if (scaledDenoiseGrid) sensorW else raw.width, 65535f)
            } else {
                raw::readRows
            }

            val sampledOrFullReader = if (lens != null && depthSource != null) {
                val key = if (proxyLens && denoisedSourceFrame == null && !post.experimental.denoise.enabled &&
                    sensorW.toLong() * sensorH <= 1_500_000L) {
                    listOf(raw.decodeId, sourceUri, sensorW, sensorH, raw.orientation, lens,
                        File(context.filesDir, "Models").lastModified(),
                        context.getExternalFilesDir(null)?.let { File(it, "Models").lastModified() })
                } else null
                cachedLensReader(processor, key, sensorW, sensorH, diagnostics, cancelled) {
                    wrapSafeBokehReader(
                        context = context,
                        depthSource = depthSource,
                        lens = lens,
                        width = rowWidth,
                        height = rowHeight,
                        orientation = raw.orientation,
                        rgb = false,
                        baseReader = if (proxyLens && !scaledDenoiseGrid) previewSensorRows(
                            raw.width, raw.height, sensorW, sensorH, baseRowReader, cancelled,
                        ) else baseRowReader,
                        cancelled = cancelled,
                        diagnostics = diagnostics,
                        holdLensRows = { lensRows = it },
                        sourceUri = sourceUri,
                    )
                }
            } else {
                baseRowReader
            }

            val grid = if (interactive && !directRows && lens == null && denoisedSourceFrame == null)
                processor.rawPipeline.interactiveRows(raw, sensorW, sensorH, cancelled, post.development) else null
            val applyFilm = processor.rawPipeline.prepareRows(raw, film, intensity, post.development, cancelled,
                interactive, developed = grid?.developed == true)
            val sensorFrame = ExperimentalLinearFrame(sensorW, sensorH, 3, cacheDir = cacheDir)
            try {
                val fullRow = ShortArray(rowWidth * 3)
                val sampled = if (directRows) fullRow else ShortArray(sensorW * 3)
                val norm = ShortArray(sensorW * 3)
                val work = ShortArray(sensorW * 3)
                val enc = ShortArray(sensorW * 3)
                val outF = FloatArray(sensorW * 3)
                for (y in 0 until sensorH) {
                    if (cancelled()) throw CancellationException("已取消")
                    if (grid != null) grid(y, sampled) else {
                        val srcY = if (directRows) y else ((y.toLong() * raw.height) / sensorH).toInt().coerceIn(0, raw.height - 1)
                        sampledOrFullReader(srcY, 1, fullRow)
                        if (!directRows) {
                            for (x in 0 until sensorW) {
                                val from = ((x.toLong() * raw.width) / sensorW).toInt().coerceIn(0, raw.width - 1) * 3
                                fullRow.copyInto(sampled, x * 3, from, from + 3)
                            }
                        }
                    }
                    applyFilm(sampled, norm, work, enc)
                    for (i in outF.indices) outF[i] = enc[i].toInt().coerceIn(0, 32767) / 32767f
                    sensorFrame.writeRow(y, outF)
                }
                return orientLinearFrameIfNeeded(sensorFrame, raw.orientation, cacheDir, cancelled)
            } catch (t: Throwable) {
                runCatching { sensorFrame.close() }
                throw t
            }
        } finally {
            runCatching { lensRows?.close() }
            runCatching { sensorLinear?.close() }
        }
    }

    private fun buildLinearToShortReader(
        frame: ExperimentalLinearFrame,
        width: Int,
        scale: Float,
    ): (Int, Int, ShortArray) -> Unit {
        val tmp = FloatArray(width * 3)
        return { y, n, dst ->
            for (row in 0 until n) {
                frame.readRow(y + row, tmp)
                val offset = row * width * 3
                for (i in tmp.indices) {
                    dst[offset + i] = (tmp[i].coerceIn(0f, 1f) * scale).roundToInt().coerceIn(0, 65535).toShort()
                }
            }
        }
    }

    // Colour and portrait edits are downstream of bokeh. Do not recompute
    // the depth map or shade unchanged sensor pixels for each slider value.
    internal fun cachedLensReader(
        processor: PhotoProcessor, key: Any?, width: Int, height: Int,
        diagnostics: List<ExperimentalDiagnosticItem>, cancelled: () -> Boolean,
        create: () -> (Int, Int, ShortArray) -> Unit,
    ): (Int, Int, ShortArray) -> Unit {
        if (key == null) return create()
        val slot = if (max(width, height) <= 640) 0 else 1
        val stride = width * 3
        val data = processor.lensPreviewRows[slot]?.takeIf { it.first == key }?.second ?: run {
            processor.lensPreviewRows[slot] = null
            val read = create()
            val pixels = ShortArray(stride * height)
            val row = ShortArray(stride)
            for (y in 0 until height) {
                if (cancelled()) throw CancellationException()
                read(y, 1, row)
                row.copyInto(pixels, y * stride)
            }
            if (!cancelled() && diagnostics.isEmpty() && ExperimentalDiagnostic.collector.snapshot().isEmpty()) {
                processor.lensPreviewRows[slot] = key to pixels
            }
            pixels
        }
        return { top, count, dst ->
            if (cancelled()) throw CancellationException()
            data.copyInto(dst, 0, top * stride, (top + count) * stride)
        }
    }

    /** Keep the linear 16-bit sensor domain and EXIF axes until after the film transform.
     * Sampling after StripeReader.fill would shade every pixel of the original for a tiny preview. */
    internal fun previewSensorRows(
        width: Int, height: Int, targetWidth: Int, targetHeight: Int,
        source: (Int, Int, ShortArray) -> Unit, cancelled: () -> Boolean,
    ): (Int, Int, ShortArray) -> Unit {
        val row = ShortArray(width * 3)
        val offsets = IntArray(targetWidth) { (it.toLong() * width / targetWidth).toInt() * 3 }
        return { top, count, dst ->
            require(top >= 0 && count >= 0 && top + count <= targetHeight)
            var to = 0
            for (y in top until top + count) {
                if (cancelled()) throw CancellationException()
                source((y.toLong() * height / targetHeight).toInt(), 1, row)
                for (from in offsets) {
                    dst[to++] = row[from]
                    dst[to++] = row[from + 1]
                    dst[to++] = row[from + 2]
                }
            }
        }
    }

    private fun wrapSafeBokehReader(
        context: Context,
        depthSource: Bitmap,
        lens: LensRecipe,
        width: Int,
        height: Int,
        orientation: Int,
        rgb: Boolean,
        baseReader: (Int, Int, ShortArray) -> Unit,
        cancelled: () -> Boolean,
        diagnostics: MutableList<ExperimentalDiagnosticItem>,
        holdLensRows: (LensRows) -> Unit,
        sourceUri: Uri? = null,
    ): (Int, Int, ShortArray) -> Unit {
        val bridge = DepthLab.bridge ?: return baseReader
        val rows = try {
            bridge.rows(context, depthSource, lens, width, height, orientation, rgb, baseReader, cancelled, sourceUri = sourceUri)
                .also(holdLensRows)
        } catch (t: Throwable) {
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            diagnostics += gpuBokehFallbackDiagnostic(t)
            return baseReader
        }
        var gpuFailed = false
        var hasRenderedRows = false
        return { top, count, dst ->
            if (gpuFailed) {
                baseReader(top, count, dst)
            } else {
                try {
                    rows.read(top, count, dst)
                    hasRenderedRows = true
                } catch (t: Throwable) {
                    ExperimentalDiagnostic.rethrowIfCancellation(t)
                    if (hasRenderedRows) {
                        throw IllegalStateException("虚化处理中断，请关闭虚化后重试或重新导出", t)
                    }
                    gpuFailed = true
                    diagnostics += gpuBokehFallbackDiagnostic(t)
                    baseReader(top, count, dst)
                }
            }
        }
    }

    private fun gpuBokehFallbackDiagnostic(error: Throwable): ExperimentalDiagnosticItem =
        ExperimentalDiagnostic.emit(
            ExperimentalDiagnosticItem(
                code = DiagnosticCodes.GPU_COMPUTE_FAILED,
                stage = "bokeh",
                severity = DiagnosticSeverity.WARNING,
                userMessage = "OpenGL ES 3.1 计算不可用，虚化已安全回退",
                detail = ExperimentalDiagnostic.describeError(error),
            ),
            cause = error,
        )

    private fun runDngThroughFilm(
        context: Context,
        preview: Boolean = false,
        processor: PhotoProcessor,
        photo: RawSrgb16Photo,
        targetWidth: Int,
        targetHeight: Int,
        film: FilmChoice,
        intensity: Int,
        post: PostEditingSettings,
        lens: LensRecipe?,
        depthSource: Bitmap?,
        sourceUri: Uri? = null,
        interactive: Boolean,
        cacheDir: File,
        cancelled: () -> Boolean,
        diagnostics: MutableList<ExperimentalDiagnosticItem>,
    ): ExperimentalLinearFrame {
        val sensorW = if (photo.orientation >= 5) targetHeight else targetWidth
        val sensorH = if (photo.orientation >= 5) targetWidth else targetHeight
        // Exports (including size-limited exports) keep full sensor-space bokeh.
        val proxyLens = preview && lens != null && depthSource != null &&
            (sensorW != photo.width || sensorH != photo.height)
        val rowWidth = if (proxyLens) sensorW else photo.width
        val rowHeight = if (proxyLens) sensorH else photo.height
        val directRows = sensorW == rowWidth && sensorH == rowHeight
        var lensRows: LensRows? = null
        try {
            val reader: (Int, Int, ShortArray) -> Unit = if (lens != null && depthSource != null) {
                wrapSafeBokehReader(
                    context = context,
                    depthSource = depthSource,
                    lens = lens,
                    width = rowWidth,
                    height = rowHeight,
                    orientation = photo.orientation,
                    rgb = false,
                    baseReader = if (proxyLens) previewSensorRows(
                        photo.width, photo.height, sensorW, sensorH, photo::readRows, cancelled,
                    ) else photo::readRows,
                    cancelled = cancelled,
                    diagnostics = diagnostics,
                    holdLensRows = { lensRows = it },
                    sourceUri = sourceUri,
                )
            } else {
                photo::readRows
            }
            val applyDng = processor.dngTransform(photo, film, intensity, cancelled, post.development, interactive)
            val sensorFrame = ExperimentalLinearFrame(sensorW, sensorH, 3, cacheDir = cacheDir)
            try {
                val fullRow = ShortArray(rowWidth * 3)
                val sampled = if (directRows) fullRow else ShortArray(sensorW * 3)
                val outF = FloatArray(sensorW * 3)
                for (y in 0 until sensorH) {
                    if (cancelled()) throw CancellationException("已取消")
                    val srcY = if (directRows) y else ((y.toLong() * photo.height) / sensorH).toInt().coerceIn(0, photo.height - 1)
                    reader(srcY, 1, fullRow)
                    if (!directRows) {
                        for (x in 0 until sensorW) {
                            val from = ((x.toLong() * photo.width) / sensorW).toInt().coerceIn(0, photo.width - 1) * 3
                            fullRow.copyInto(sampled, x * 3, from, from + 3)
                        }
                    }
                    applyDng(sampled, outF, sensorW, 0)
                    sensorFrame.writeRow(y, outF)
                }
                return orientLinearFrameIfNeeded(sensorFrame, photo.orientation, cacheDir, cancelled)
            } catch (t: Throwable) {
                runCatching { sensorFrame.close() }
                throw t
            }
        } finally {
            runCatching { lensRows?.close() }
        }
    }

    private fun runIndigoThroughFilm(
        context: Context,
        preview: Boolean = false,
        processor: PhotoProcessor,
        photo: RawSrgb16Photo,
        profile: DngProfile?,
        targetWidth: Int,
        targetHeight: Int,
        film: FilmChoice,
        intensity: Int,
        post: PostEditingSettings,
        lens: LensRecipe?,
        depthSource: Bitmap?,
        sourceUri: Uri? = null,
        cacheDir: File,
        cancelled: () -> Boolean,
        diagnostics: MutableList<ExperimentalDiagnosticItem>,
    ): ExperimentalLinearFrame {
        val sensorW = if (photo.orientation >= 5) targetHeight else targetWidth
        val sensorH = if (photo.orientation >= 5) targetWidth else targetHeight
        // Exports (including size-limited exports) keep full sensor-space bokeh.
        val proxyLens = preview && lens != null && depthSource != null &&
            (sensorW != photo.width || sensorH != photo.height)
        val rowWidth = if (proxyLens) sensorW else photo.width
        val rowHeight = if (proxyLens) sensorH else photo.height
        val directRows = sensorW == rowWidth && sensorH == rowHeight

        var rawLinear = IndigoDngRenderer.decodeToLinearFrame(photo, cacheDir = cacheDir, cancelled = cancelled)
        try {
            val renderedRes = IndigoDngRenderer.render(
                frame = rawLinear,
                profile = profile,
                mode = post.experimental.indigoColorMode,
                applyBaselineExposure = true,
                applyToneCurve = post.experimental.indigoColorMode == IndigoColorMode.ADOBE_SDR,
                cacheDir = cacheDir,
                cancelled = cancelled,
            )
            diagnostics += renderedRes.diagnostics
            if (renderedRes.value !== rawLinear) rawLinear.close()
            rawLinear = renderedRes.value

            val linearRow = FloatArray(photo.width * 3)
            val readRenderedRows: (Int, Int, ShortArray) -> Unit = { top, count, dst ->
                for (row in 0 until count) {
                    rawLinear.readRow(top + row, linearRow)
                    val offset = row * linearRow.size
                    for (channel in linearRow.indices) {
                        dst[offset + channel] = encodeIndigoLinearU16(linearRow[channel])
                    }
                }
            }
            var lensRows: LensRows? = null
            try {
                val reader: (Int, Int, ShortArray) -> Unit = if (lens != null && depthSource != null) {
                    wrapSafeBokehReader(
                        context = context,
                        depthSource = depthSource,
                        lens = lens,
                        width = rowWidth,
                        height = rowHeight,
                        orientation = photo.orientation,
                        rgb = true,
                        baseReader = if (proxyLens) previewSensorRows(
                            photo.width, photo.height, sensorW, sensorH, readRenderedRows, cancelled,
                        ) else readRenderedRows,
                        cancelled = cancelled,
                        diagnostics = diagnostics,
                        holdLensRows = { lensRows = it },
                        sourceUri = sourceUri,
                    )
                } else {
                    readRenderedRows
                }
                val applyFilm = processor.developedRgbTransform(film, intensity, post.development)
                val sensorFrame = ExperimentalLinearFrame(sensorW, sensorH, 3, cacheDir = cacheDir)
                try {
                    val fullRow = ShortArray(rowWidth * 3)
                    val sampled = if (directRows) fullRow else ShortArray(sensorW * 3)
                    val outF = FloatArray(sensorW * 3)
                    for (y in 0 until sensorH) {
                        if (cancelled()) throw CancellationException("已取消")
                        val srcY = if (directRows) y else ((y.toLong() * photo.height) / sensorH).toInt().coerceIn(0, photo.height - 1)
                        reader(srcY, 1, fullRow)
                        if (!directRows) {
                            for (x in 0 until sensorW) {
                                val from = ((x.toLong() * photo.width) / sensorW).toInt().coerceIn(0, photo.width - 1) * 3
                                fullRow.copyInto(sampled, x * 3, from, from + 3)
                            }
                        }
                        applyFilm(sampled, outF, sensorW, 0)
                        sensorFrame.writeRow(y, outF)
                    }
                    return orientLinearFrameIfNeeded(sensorFrame, photo.orientation, cacheDir, cancelled)
                } catch (t: Throwable) {
                    runCatching { sensorFrame.close() }
                    throw t
                }
            } finally {
                runCatching { lensRows?.close() }
            }
        } finally {
            runCatching { rawLinear.close() }
        }
    }

    private fun runRgbBitmapThroughFilm(
        context: Context,
        processor: PhotoProcessor,
        source: Bitmap,
        film: FilmChoice,
        intensity: Int,
        post: PostEditingSettings,
        lens: LensRecipe?,
        sourceUri: Uri? = null,
        cacheDir: File,
        cancelled: () -> Boolean,
        diagnostics: MutableList<ExperimentalDiagnosticItem>,
    ): ExperimentalLinearFrame {
        val w = source.width
        val h = source.height
        val rowArgb = IntArray(w)
        val srcRow = ShortArray(w * 3)
        val dstRow = FloatArray(w * 3)
        val applyFilm = processor.developedRgbTransform(film, intensity, post.development)

        var lensRows: LensRows? = null
        try {
            val baseBitmapReader: (Int, Int, ShortArray) -> Unit = { top, count, dst ->
                val band = IntArray(w * count)
                source.getPixels(band, 0, w, 0, top, w, count)
                for (i in band.indices) {
                    val px = band[i]
                    val o = i * 3
                    dst[o] = (Color.red(px) * 257).toShort()
                    dst[o + 1] = (Color.green(px) * 257).toShort()
                    dst[o + 2] = (Color.blue(px) * 257).toShort()
                }
            }
            val rgbShortReader: (Int, ShortArray) -> Unit = if (lens != null) {
                val safeReader = wrapSafeBokehReader(
                    context = context,
                    depthSource = source,
                    lens = lens,
                    width = w,
                    height = h,
                    orientation = 1,
                    rgb = true,
                    baseReader = baseBitmapReader,
                    cancelled = cancelled,
                    diagnostics = diagnostics,
                    holdLensRows = { lensRows = it },
                    sourceUri = sourceUri,
                );
                { y, out -> safeReader(y, 1, out) }
            } else {
                { y, out ->
                    source.getPixels(rowArgb, 0, w, 0, y, w, 1)
                    for (x in 0 until w) {
                        val px = rowArgb[x]
                        val o = x * 3
                        out[o] = (Color.red(px) * 257).toShort()
                        out[o + 1] = (Color.green(px) * 257).toShort()
                        out[o + 2] = (Color.blue(px) * 257).toShort()
                    }
                }
            }

            val outFrame = ExperimentalLinearFrame(w, h, 3, cacheDir = cacheDir)
            try {
                for (y in 0 until h) {
                    if (cancelled()) throw CancellationException("已取消")
                    rgbShortReader(y, srcRow)
                    applyFilm(srcRow, dstRow, w, 0)
                    outFrame.writeRow(y, dstRow)
                }
                return outFrame
            } catch (t: Throwable) {
                runCatching { outFrame.close() }
                throw t
            }
        } finally {
            runCatching { lensRows?.close() }
        }
    }

    private fun frameToDisplayBitmap(
        processor: PhotoProcessor,
        frame: ExperimentalLinearFrame,
        intensity: Int,
        grain: PhotoGrainLayer?,
        rawWorkingDomain: Boolean,
        cancelled: () -> Boolean,
    ): Bitmap {
        val w = frame.width
        val h = frame.height
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            if (rawWorkingDomain) {
                val bandRows = minOf(32, OutputColorTransform.MAX_PIXELS / max(1, w)).coerceAtLeast(1)
                val rowF = FloatArray(w * 3)
                val band = FloatArray(w * bandRows * 3)
                val pixels = IntArray(w * bandRows)
                for (top in 0 until h step bandRows) {
                    val count = minOf(bandRows, h - top)
                    for (y in top until top + count) {
                        if (cancelled()) throw CancellationException("已取消")
                        frame.readRow(y, rowF)
                        grain?.kernel?.renderNormalizedRgb(rowF, rowF, w, 0, y)
                        rowF.copyInto(band, (y - top) * w * 3)
                    }
                    processor.packedOutput.pack(band, pixels, w * count, cancelled)
                    bitmap.setPixels(pixels, 0, w, 0, top, w, count)
                }
            } else {
                val rowF = FloatArray(w * 3)
                val pixels = IntArray(w)
                for (y in 0 until h) {
                    if (cancelled()) throw CancellationException("已取消")
                    frame.readRow(y, rowF)
                    processor.finishRgbOutput(rowF, w, 0, intensity, grain != null) { values ->
                        grain?.kernel?.renderNormalizedRgb(values, values, w, 0, y)
                    }
                    for (x in 0 until w) {
                        val o = x * 3
                        pixels[x] = Color.rgb(
                            (rowF[o].coerceIn(0f, 1f) * 255f).roundToInt(),
                            (rowF[o + 1].coerceIn(0f, 1f) * 255f).roundToInt(),
                            (rowF[o + 2].coerceIn(0f, 1f) * 255f).roundToInt(),
                        )
                    }
                    bitmap.setPixels(pixels, 0, w, 0, y, w, 1)
                }
            }
            return bitmap
        } catch (t: Throwable) {
            bitmap.recycle()
            throw t
        }
    }

    private fun orientLinearFrameIfNeeded(
        src: ExperimentalLinearFrame,
        orientation: Int,
        cacheDir: File,
        cancelled: () -> Boolean,
    ): ExperimentalLinearFrame {
        if (orientation <= 1 || orientation > 8) return src
        val w = src.width
        val h = src.height
        val dstW = if (orientation >= 5) h else w
        val dstH = if (orientation >= 5) w else h
        val dst = ExperimentalLinearFrame(dstW, dstH, src.channels, cacheDir = cacheDir)
        try {
            val ch = src.channels
            val srcRow = FloatArray(w * ch)
            val dstRow = FloatArray(dstW * ch)
            if (orientation < 5) {
                for (sy in 0 until h) {
                    if (cancelled()) throw CancellationException("已取消")
                    src.readRow(sy, srcRow)
                    for (sx in 0 until w) {
                        val dx = if (orientation == 4) sx else w - 1 - sx
                        for (c in 0 until ch) dstRow[dx * ch + c] = srcRow[sx * ch + c]
                    }
                    dst.writeRow(if (orientation == 2) sy else h - 1 - sy, dstRow)
                }
            } else {
                // A rotated destination column is a contiguous source row.
                // Transpose in bands instead of reading one mapped tile per pixel.
                val bandW = min(64, dstW)
                val dstBand = FloatArray(bandW * dstH * ch)
                for (dx0 in 0 until dstW step bandW) {
                    val curW = min(bandW, dstW - dx0)
                    for (local in 0 until curW) {
                        if (cancelled()) throw CancellationException("已取消")
                        val dx = dx0 + local
                        src.readRow(if (orientation == 6 || orientation == 7) h - 1 - dx else dx, srcRow)
                        for (sx in 0 until w) {
                            val dy = if (orientation >= 7) w - 1 - sx else sx
                            val to = (dy * curW + local) * ch
                            for (c in 0 until ch) dstBand[to + c] = srcRow[sx * ch + c]
                        }
                    }
                    dst.writeTile(dx0, 0, curW, dstH, dstBand)
                }
            }
            src.close()
            return dst
        } catch (t: Throwable) {
            runCatching { dst.close() }
            throw t
        }
    }

    private fun linearFrameToQuickSrgbBitmap(frame: ExperimentalLinearFrame, maxEdge: Int): Bitmap {
        val scale = minOf(1f, maxEdge.toFloat() / max(frame.width, frame.height))
        val outW = max(1, (frame.width * scale).roundToInt())
        val outH = max(1, (frame.height * scale).roundToInt())
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val row = FloatArray(frame.width * 3)
        val px = IntArray(outW)
        for (y in 0 until outH) {
            val sy = ((y.toLong() * frame.height) / outH).toInt().coerceIn(0, frame.height - 1)
            frame.readRow(sy, row)
            for (x in 0 until outW) {
                val sx = ((x.toLong() * frame.width) / outW).toInt().coerceIn(0, frame.width - 1) * 3
                val r = (row[sx].coerceIn(0f, 1f) * 255f).roundToInt()
                val g = (row[sx + 1].coerceIn(0f, 1f) * 255f).roundToInt()
                val b = (row[sx + 2].coerceIn(0f, 1f) * 255f).roundToInt()
                px[x] = Color.rgb(r, g, b)
            }
            bmp.setPixels(px, 0, outW, 0, y, outW, 1)
        }
        return bmp
    }

    private fun applyBitmapOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = android.graphics.Matrix().apply {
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
        return if (matrix.isIdentity) bitmap
        else Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun scaledTarget(width: Int, height: Int, orientation: Int, maxEdge: Int): Pair<Int, Int> {
        val dispW = if (orientation >= 5) height else width
        val dispH = if (orientation >= 5) width else height
        if (maxEdge == Int.MAX_VALUE || max(dispW, dispH) <= maxEdge) return dispW to dispH
        val scale = maxEdge.toDouble() / max(dispW, dispH)
        return max(2, (dispW * scale).roundToInt()) to max(2, (dispH * scale).roundToInt())
    }

    private fun readFocalLength35mm(context: Context, uri: Uri): Float = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val exif = android.media.ExifInterface(stream)
            exif.getAttributeInt(android.media.ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0)
                .takeIf { it > 0 }?.toFloat()
        }
    }.getOrNull() ?: 35f

    private fun readIsoSpeed(context: Context, uri: Uri): Float = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val exif = android.media.ExifInterface(stream)
            val iso = exif.getAttributeInt(android.media.ExifInterface.TAG_ISO_SPEED_RATINGS, 0)
            if (iso > 0) iso.toFloat() else null
        }
    }.getOrNull() ?: 100f

    private fun nonRawDenoiseSkippedDiagnostic(): ExperimentalDiagnosticItem =
        ExperimentalDiagnosticItem(
            code = DiagnosticCodes.DENOISE_NON_RAW_SKIPPED,
            stage = "denoise",
            severity = DiagnosticSeverity.INFO,
            userMessage = "AI 降噪仅适用于相机 Bayer RAW，当前非 RAW 照片已自动跳过",
        )
}
