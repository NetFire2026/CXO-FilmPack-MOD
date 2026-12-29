package dev.cxo.filmpack.app

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import android.view.View
import androidx.activity.ComponentActivity
import dev.cxo.filmpack.app.post.PostEditingSettings

/** Compile-time no-op implementation for `stable` (`1.1.0`) and non-depthLab builds. */
internal object ExperimentalFacadeImpl : ExperimentalFacade {
    override val isAvailable: Boolean = false

    override fun showModelManager(activity: ComponentActivity, onModelsChanged: () -> Unit): Dialog? = null

    override fun isModelInstalled(context: Context, modelId: String): Boolean = false

    override fun isSuperResAvailable(context: Context): Boolean = false

    override fun isDenoiseModelAvailable(context: Context, model: DenoiseModel): Boolean = false

    override fun availableLenses(): List<ExperimentalLensInfo> = emptyList()

    override fun isIndigoLinearDng(context: Context, uri: Uri): Boolean = false

    override fun dngDisplayDimensions(context: Context, uri: Uri): Pair<Int, Int>? = null

    override fun superResSummary(
        width: Int,
        height: Int,
        backend: SuperResBackend,
        trueLinearMp: Int,
    ): String = ""

    override fun lockPerspectiveToManual(config: PerspectiveConfig, pose: PerspectivePose?): PerspectiveConfig = config

    override fun analyzePerspective(
        context: Context,
        bitmap: Bitmap,
        focalLengthMm: Float,
    ): StageResult<PerspectivePose?> = StageResult(null)

    override fun applyPerspectivePreview(
        context: Context,
        bitmap: Bitmap,
        config: PerspectiveConfig,
        cachedPose: PerspectivePose?,
        cancelled: () -> Boolean,
    ): StageResult<PerspectiveOutput> = StageResult(PerspectiveOutput(bitmap, PerspectiveConfig(), cachedPose))

    override fun applyPortraitPreview(
        context: Context,
        bitmap: Bitmap,
        config: PortraitConfig,
        perspective: PerspectiveConfig,
        interactive: Boolean,
        cancelled: () -> Boolean,
    ): StageResult<Bitmap> = StageResult(bitmap)

    override fun applyWatermark(
        context: Context,
        bitmap: Bitmap,
        options: WatermarkOptions,
        filmName: String,
        filmCategory: String,
        strength: Int,
        frameNumber: Int,
    ): StageResult<Bitmap> = StageResult(bitmap)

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
    ): StageResult<Bitmap>? = null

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
    ): StageResult<ExportResult>? = null

    override fun exportContactSheet(
        context: Context,
        processor: PhotoProcessor,
        items: List<ContactSheetExportItem>,
        outputUri: Uri,
        settings: ExportSettings,
        progress: (Int) -> Unit,
        cancelled: () -> Boolean,
    ): StageResult<ExportResult> = StageResult(ExportResult(1, 1, 0L, false))

    override fun resolveCompositionCropBox(
        sourceWidth: Int,
        sourceHeight: Int,
        config: PerspectiveConfig,
        pose: PerspectivePose?,
    ): NormalizedRect = NormalizedRect(0f, 0f, 1f, 1f)

    override fun createCompositionOverlay(context: Context): View? = null

    override fun updateCompositionOverlay(
        overlay: View,
        sourceWidth: Int,
        sourceHeight: Int,
        imageBounds: RectF?,
        cropBox: NormalizedRect,
        aspectRatio: Float?,
        onCropChanged: (NormalizedRect, Boolean) -> Unit,
    ) = Unit

    override fun createCompositionControlSheet(
        context: Context,
        config: PerspectiveConfig,
        pose: PerspectivePose?,
        onConfigChanged: (PerspectiveConfig, Boolean) -> Unit,
        onAutoAnalyze: () -> Unit,
        onCancel: () -> Unit,
        onDone: () -> Unit,
    ): View? = null

    override fun updateCompositionControlSheet(sheet: View, config: PerspectiveConfig, pose: PerspectivePose?) = Unit

    override fun createWatermarkOptionsView(
        context: Context,
        initialWatermark: WatermarkOptions,
        initialSheet: ContactSheetOptions,
        initialContactSheetMode: Boolean,
        showContactSheetControls: Boolean,
        onWatermarkChanged: (WatermarkOptions) -> Unit,
        onContactSheetChanged: (ContactSheetOptions, Boolean) -> Unit,
    ): View? = null

    override fun createPerPhotoSheetCropView(
        context: Context,
        initialCrop: SheetCrop,
        initialVertical: Boolean,
        onChanged: (SheetCrop, Boolean) -> Unit,
    ): View? = null

    override fun takeRecentDiagnostics(): List<ExperimentalDiagnosticItem> = emptyList()
}
