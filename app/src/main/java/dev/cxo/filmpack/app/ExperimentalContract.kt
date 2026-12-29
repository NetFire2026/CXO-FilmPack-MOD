package dev.cxo.filmpack.app

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import android.view.View
import androidx.activity.ComponentActivity
import dev.cxo.filmpack.app.post.PostEditingSettings
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

internal var Context.faceParsingEvaluation: Boolean
    get() = getSharedPreferences("model_usage", Context.MODE_PRIVATE).getBoolean("segformer_eval", false)
    set(value) = getSharedPreferences("model_usage", Context.MODE_PRIVATE).edit()
        .putBoolean("segformer_eval", value).apply()

/** Skin smoothing algorithm mode for portrait retouching (mirrors iOS `PortraitSmoothMode`). */
enum class PortraitSmoothMode(val title: String) {
    NEUTRAL_GRAY("中性灰"),
    FREQUENCY_SEPARATION("高低频"),
}

/** 4-section PixelCake-style portrait workbench categories. */
enum class PortraitSectionTab(val title: String) {
    BLEMISH("祛瑕"),
    SKIN("磨皮肤色"),
    FACE("面部"),
    BODY("瘦身"),
}

/** Preset brush sizes for optional tap-to-remove blemish spots (normalized relative to width). */
enum class BlemishSpotBrushSize(val normalizedRadius: Float, val title: String) {
    SMALL(0.009f, "小"),
    MEDIUM(0.016f, "中"),
    LARGE(0.026f, "大"),
}

/** Manual tap-to-remove blemish spot in normalized [0, 1] top-left post-perspective coordinates. */
data class BlemishSpot(
    val x: Float,
    val y: Float,
    val radius: Float,
    val id: String = "",
) {
    internal val isFinite: Boolean get() = x.isFinite() && y.isFinite() && radius.isFinite()
}

/** Geometry fingerprint so face/body analysis stays valid across pixel-only slider edits. */
data class PortraitGeometryKey(
    val width: Int,
    val height: Int,
    val perspectiveHash: Int,
)

/** 4-section portrait & full-body retouching parameters matching iOS `PortraitConfig`. */
data class PortraitConfig(
    val enabled: Boolean = false,
    // ① 面部祛瑕疵 (Pass 1, before skin smoothing; 0..100)
    val acne: Int = 0,
    val freckles: Int = 0,
    val deShine: Int = 0,
    val wrinkles: Int = 0,
    val blemishSpots: List<BlemishSpot> = emptyList(),
    val darkCircles: Int = 0,
    val smileLines: Int = 0,
    // ② 皮肤磨皮与肤色 (Pass 2; texture default 65, skinTone -100..100, others 0..100)
    val smoothMode: PortraitSmoothMode = PortraitSmoothMode.NEUTRAL_GRAY,
    val smooth: Int = 0,
    val texture: Int = 65,
    val skinTone: Int = 0,
    val skinEven: Int = 0,
    val skinRosy: Int = 0,
    // ③ 面部自动重塑 & 眼牙气色 (Pass 3; 0..100)
    val faceSlim: Int = 0,
    val vFace: Int = 0,
    val cheekboneSlim: Int = 0,
    val eyeEnlarge: Int = 0,
    val eyeBrighten: Int = 0,
    val teethWhiten: Int = 0,
    val lipTint: Int = 0,
    // ④ 一键身材瘦身 / 全身美型 (Pass 4; 0..100)
    val bodySlim: Int = 0,
    val waistSlim: Int = 0,
    val legLengthen: Int = 0,
    val headShrink: Int = 0,
    val limbSlim: Int = 0,
) {
    val acneF: Float get() = acne.coerceIn(0, 100) / 100f
    val frecklesF: Float get() = freckles.coerceIn(0, 100) / 100f
    val deShineF: Float get() = deShine.coerceIn(0, 100) / 100f
    val wrinklesF: Float get() = wrinkles.coerceIn(0, 100) / 100f
    val darkCirclesF: Float get() = darkCircles.coerceIn(0, 100) / 100f
    val smileLinesF: Float get() = smileLines.coerceIn(0, 100) / 100f
    val smoothF: Float get() = smooth.coerceIn(0, 100) / 100f
    val textureF: Float get() = texture.coerceIn(0, 100) / 100f
    val skinToneF: Float get() = skinTone.coerceIn(-100, 100) / 100f
    val skinEvenF: Float get() = skinEven.coerceIn(0, 100) / 100f
    val skinRosyF: Float get() = skinRosy.coerceIn(0, 100) / 100f
    val faceSlimF: Float get() = faceSlim.coerceIn(0, 100) / 100f
    val vFaceF: Float get() = vFace.coerceIn(0, 100) / 100f
    val cheekboneSlimF: Float get() = cheekboneSlim.coerceIn(0, 100) / 100f
    val eyeEnlargeF: Float get() = eyeEnlarge.coerceIn(0, 100) / 100f
    val eyeBrightenF: Float get() = eyeBrighten.coerceIn(0, 100) / 100f
    val teethWhitenF: Float get() = teethWhiten.coerceIn(0, 100) / 100f
    val lipTintF: Float get() = lipTint.coerceIn(0, 100) / 100f
    val bodySlimF: Float get() = bodySlim.coerceIn(0, 100) / 100f
    val waistSlimF: Float get() = waistSlim.coerceIn(0, 100) / 100f
    val legLengthenF: Float get() = legLengthen.coerceIn(0, 100) / 100f
    val headShrinkF: Float get() = headShrink.coerceIn(0, 100) / 100f
    val limbSlimF: Float get() = limbSlim.coerceIn(0, 100) / 100f

    val hasBlemishWork: Boolean
        get() = acne > 0 || freckles > 0 || deShine > 0 || wrinkles > 0 ||
            blemishSpots.isNotEmpty() || darkCircles > 0 || smileLines > 0

    val hasSkinWork: Boolean
        get() = smooth > 0 || skinTone != 0 || skinEven > 0 || skinRosy > 0

    val hasFaceReshapeWork: Boolean
        get() = faceSlim > 0 || vFace > 0 || cheekboneSlim > 0 || eyeEnlarge > 0

    val hasFaceFeatureWork: Boolean
        get() = eyeBrighten > 0 || teethWhiten > 0 || lipTint > 0

    val hasBodyWork: Boolean
        get() = bodySlim > 0 || waistSlim > 0 || legLengthen > 0 || headShrink > 0 || limbSlim > 0

    val isActive: Boolean
        get() = enabled && (hasBlemishWork || hasSkinWork || hasFaceReshapeWork || hasFaceFeatureWork || hasBodyWork)

    val hasBlemishChanges: Boolean get() = hasBlemishWork
    val hasSkinChanges: Boolean get() = smoothMode != PortraitSmoothMode.NEUTRAL_GRAY || hasSkinWork || texture != 65
    val hasFaceChanges: Boolean get() = hasFaceReshapeWork || hasFaceFeatureWork
    val hasBodyChanges: Boolean get() = hasBodyWork

    fun hasChanges(): Boolean =
        enabled || hasBlemishChanges || hasSkinChanges || hasFaceChanges || hasBodyChanges

    fun resetBlemish(): PortraitConfig = copy(
        acne = 0,
        freckles = 0,
        deShine = 0,
        wrinkles = 0,
        blemishSpots = emptyList(),
        darkCircles = 0,
        smileLines = 0,
    )

    fun resetSkin(): PortraitConfig = copy(
        smoothMode = PortraitSmoothMode.NEUTRAL_GRAY,
        smooth = 0,
        texture = 65,
        skinTone = 0,
        skinEven = 0,
        skinRosy = 0,
    )

    fun resetFace(): PortraitConfig = copy(
        faceSlim = 0,
        vFace = 0,
        cheekboneSlim = 0,
        eyeEnlarge = 0,
        eyeBrighten = 0,
        teethWhiten = 0,
        lipTint = 0,
    )

    fun resetBody(): PortraitConfig = copy(
        bodySlim = 0,
        waistSlim = 0,
        legLengthen = 0,
        headShrink = 0,
        limbSlim = 0,
    )

    fun clamped(): PortraitConfig = copy(
        acne = acne.coerceIn(0, 100),
        freckles = freckles.coerceIn(0, 100),
        deShine = deShine.coerceIn(0, 100),
        wrinkles = wrinkles.coerceIn(0, 100),
        blemishSpots = blemishSpots.mapNotNull {
            if (!it.isFinite) return@mapNotNull null
            it.copy(
                x = it.x.coerceIn(0f, 1f),
                y = it.y.coerceIn(0f, 1f),
                radius = it.radius.coerceIn(0.003f, 0.1f),
            )
        },
        darkCircles = darkCircles.coerceIn(0, 100),
        smileLines = smileLines.coerceIn(0, 100),
        smooth = smooth.coerceIn(0, 100),
        texture = texture.coerceIn(0, 100),
        skinTone = skinTone.coerceIn(-100, 100),
        skinEven = skinEven.coerceIn(0, 100),
        skinRosy = skinRosy.coerceIn(0, 100),
        faceSlim = faceSlim.coerceIn(0, 100),
        vFace = vFace.coerceIn(0, 100),
        cheekboneSlim = cheekboneSlim.coerceIn(0, 100),
        eyeEnlarge = eyeEnlarge.coerceIn(0, 100),
        eyeBrighten = eyeBrighten.coerceIn(0, 100),
        teethWhiten = teethWhiten.coerceIn(0, 100),
        lipTint = lipTint.coerceIn(0, 100),
        bodySlim = bodySlim.coerceIn(0, 100),
        waistSlim = waistSlim.coerceIn(0, 100),
        legLengthen = legLengthen.coerceIn(0, 100),
        headShrink = headShrink.coerceIn(0, 100),
        limbSlim = limbSlim.coerceIn(0, 100),
    )

    fun geometryKey(
        width: Int = 0,
        height: Int = 0,
        perspective: PerspectiveConfig = PerspectiveConfig(),
    ): PortraitGeometryKey = PortraitGeometryKey(
        width = width,
        height = height,
        perspectiveHash = perspective.geometryHash(),
    )
}

/** Perspective correction modes matching iOS `PerspectiveConfig.Mode`. */
enum class PerspectiveMode {
    OFF,
    VERTICAL,
    HORIZONTAL,
    FULL,
    AUTO,
    MANUAL,
}

/** 12 aspect presets matching iOS composition & crop presets. */
enum class PerspectiveAspect(val ratio: Float?, val title: String) {
    FREE(null, "自由"),
    ORIGINAL(null, "原比例"),
    R_1_1(1f, "1:1"),
    R_4_3(4f / 3f, "4:3"),
    R_3_2(3f / 2f, "3:2"),
    R_16_9(16f / 9f, "16:9"),
    R_5_4(5f / 4f, "5:4"),
    R_6_7(6f / 7f, "6:7"),
    R_239_1(2.39f, "2.39:1"),
    R_65_24(65f / 24f, "XPan 65:24"),
    R_9_16(9f / 16f, "9:16"),
    R_3_4(3f / 4f, "3:4");

    fun flipped(): PerspectiveAspect = when (this) {
        R_4_3 -> R_3_4
        R_3_4 -> R_4_3
        R_16_9 -> R_9_16
        R_9_16 -> R_16_9
        else -> this
    }

    fun resolvedRatio(sourceWidth: Int = 0, sourceHeight: Int = 0, portraitFlip: Boolean = false): Float? {
        val base = when (this) {
            FREE -> return null
            ORIGINAL -> if (sourceWidth > 0 && sourceHeight > 0) sourceWidth.toFloat() / sourceHeight.toFloat() else null
            else -> ratio
        } ?: return null
        return if (portraitFlip && this != ORIGINAL && base > 0f) 1f / base else base
    }
}

/** Normalized [0, 1] crop rectangle inside the uncropped perspective canvas. */
data class NormalizedRect(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
) {
    fun clamped(): NormalizedRect {
        val w = width.coerceIn(0.05f, 1f)
        val h = height.coerceIn(0.05f, 1f)
        val cx = x.coerceIn(0f, 1f - w)
        val cy = y.coerceIn(0f, 1f - h)
        return NormalizedRect(cx, cy, w, h)
    }
}

/** Estimated 3D camera pose for perspective correction. */
data class PerspectivePose(
    val pitchDeg: Float = 0f,
    val rollDeg: Float = 0f,
    val yawDeg: Float = 0f,
    val focalLengthPx: Float = 0f,
    val confidence: Float = 0f,
    val verticalLineCount: Int = 0,
    val horizontalLineCount: Int = 0,
)

/** Geometric perspective correction & framing configuration matching iOS `PerspectiveConfig`. */
data class PerspectiveConfig(
    val mode: PerspectiveMode = PerspectiveMode.OFF,
    val pitch: Float = 0f,
    val yaw: Float = 0f,
    val roll: Float = 0f,
    val straighten: Float = 0f,
    val quarterTurns: Int = 0,
    val strength: Int = 85,
    val autoCrop: Boolean = true,
    val aspect: PerspectiveAspect = PerspectiveAspect.FREE,
    val zoom: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val cropBox: NormalizedRect? = null,
) {
    val normalizedQuarterTurns: Int
        get() = ((quarterTurns % 4) + 4) % 4

    val strengthFactor: Float
        get() = strength.coerceIn(0, 100) / 100f

    val hasManualAngles: Boolean
        get() = abs(pitch) > 1e-4f || abs(yaw) > 1e-4f || abs(roll) > 1e-4f

    val correctsPerspective: Boolean
        get() = when (mode) {
            PerspectiveMode.OFF -> false
            PerspectiveMode.MANUAL -> hasManualAngles
            PerspectiveMode.VERTICAL,
            PerspectiveMode.HORIZONTAL,
            PerspectiveMode.FULL,
            PerspectiveMode.AUTO -> strength > 0
        }

    val needsPoseAnalysis: Boolean
        get() {
            if (!correctsPerspective || mode == PerspectiveMode.MANUAL) return false
            val needsPitch = mode != PerspectiveMode.HORIZONTAL && abs(pitch) <= 1e-4f
            val needsYaw = mode != PerspectiveMode.VERTICAL && abs(yaw) <= 1e-4f
            val needsRoll = abs(roll) <= 1e-4f
            return needsPitch || needsYaw || needsRoll
        }

    val appliesGeometry: Boolean
        get() = correctsPerspective ||
            abs(straighten) > 1e-4f ||
            normalizedQuarterTurns != 0 ||
            aspect != PerspectiveAspect.FREE ||
            abs(zoom - 1f) > 1e-4f ||
            abs(panX) > 1e-4f ||
            abs(panY) > 1e-4f ||
            cropBox != null

    val isActive: Boolean
        get() = appliesGeometry

    fun clamped(): PerspectiveConfig = copy(
        pitch = pitch.coerceIn(-45f, 45f),
        yaw = yaw.coerceIn(-45f, 45f),
        roll = roll.coerceIn(-45f, 45f),
        straighten = straighten.coerceIn(-45f, 45f),
        quarterTurns = normalizedQuarterTurns,
        strength = strength.coerceIn(0, 100),
        zoom = zoom.coerceIn(1f, 50f),
        panX = panX.coerceIn(-1f, 1f),
        panY = panY.coerceIn(-1f, 1f),
        cropBox = cropBox?.clamped(),
    )

    fun geometryHash(): Int {
        var result = mode.ordinal
        result = 31 * result + strength
        result = 31 * result + (pitch * 100f).roundToInt()
        result = 31 * result + (roll * 100f).roundToInt()
        result = 31 * result + (yaw * 100f).roundToInt()
        result = 31 * result + (straighten * 100f).roundToInt()
        result = 31 * result + normalizedQuarterTurns
        result = 31 * result + if (autoCrop) 1 else 0
        result = 31 * result + aspect.ordinal
        result = 31 * result + (zoom * 1000f).roundToInt()
        result = 31 * result + (panX * 1000f).roundToInt()
        result = 31 * result + (panY * 1000f).roundToInt()
        result = 31 * result + (cropBox?.hashCode() ?: 0)
        return result
    }
}

/** Supported external AI RAW denoise models. */
enum class DenoiseModel(val id: String, val displayName: String) {
    DRUNET("drunet_rgb_512", "DRUNet RGB 512"),
    NAFNET("nafnet_rgb_512", "NAFNet RGB 512"),
}

/** Stage 1 AI RAW Denoise configuration (Camera Bayer RAW only, matching `Noise.swift`). */
data class DenoiseConfig(
    val enabled: Boolean = false,
    val model: DenoiseModel = DenoiseModel.DRUNET,
    val lumaStrength: Float = 0.35f,
    val chromaStrength: Float = 0.85f,
    val k: Float = 10f,
    val sigma: Float? = null,
    /**
     * NAFNet-only safety layer (off by default): tile sanity gate, DRUNet retry for
     * rejected tiles and the shadow correction fade. NAFNet diverges on dark tiles
     * without it (blank white full-size exports / mosaic previews), so turn it back
     * on whenever NAFNet is used for real output.
     */
    val safetyGate: Boolean = false,
) {
    fun isActive(isCameraBayerRaw: Boolean, interactive: Boolean): Boolean =
        enabled && isCameraBayerRaw && !interactive && (lumaStrength != 0f || chromaStrength != 0f)

    fun clamped(): DenoiseConfig = copy(
        lumaStrength = lumaStrength.coerceIn(0f, 1f),
        chromaStrength = chromaStrength.coerceIn(0f, 1f),
        k = if (k.isFinite() && k > 0f) k else 10f,
        sigma = sigma?.takeIf { it.isFinite() }?.coerceIn(0f, 1f),
    )
}

/** Backend used by the export-only Super-Resolution stage. */
enum class SuperResBackend(val id: String, val title: String) {
    /** Bundled ONNX tile model (PurePhoto-SPAN 4x / sr_x2_512). */
    STANDARD("standard", "标准 AI 超分"),
    /** Built-in TrueLinearDNG 12-tap reconstruction (profiled DNG sources only). */
    TRUELINE("trueline", "TrueLinearDNG"),
}

/** Export-only AI Super-Resolution configuration matching iOS `SuperResConfig` (no `scale` field). */
data class SuperResConfig(
    val enabled: Boolean = false,
    val detail: Float = 0.75f,
    val backend: SuperResBackend = SuperResBackend.STANDARD,
    /** TrueLinearDNG output canvas: 24 (1.414x side) or 48 (2x side), relative to the source. */
    val trueLinearMp: Int = 24,
) {
    companion object {
        /** TrueLinearDNG is only offered for sources at or below this pixel count. */
        const val TRUE_LINEAR_MAX_SOURCE_PIXELS: Long = 20_000_000L
    }

    val isActive: Boolean get() = enabled

    fun hasChanges(): Boolean =
        enabled || abs(detail - 0.75f) > 0.001f ||
            backend != SuperResBackend.STANDARD || trueLinearMp != 24

    fun clamped(): SuperResConfig = copy(
        detail = if (detail.isFinite()) detail.coerceIn(0f, 1f) else 0.75f,
        trueLinearMp = if (trueLinearMp >= 48) 48 else 24,
    )
}

/** Export watermark border/imprint styles (7 cases matching iOS `WatermarkStyle`). */
enum class WatermarkStyle(val title: String) {
    NONE("无"),
    FILM_135("胶片 135"),
    FILM_120("中画幅扫描"),
    INFO_BAR("参数信息条"),
    DATE_STAMP("日期戳"),
    PRINT("相纸白边"),
    CORNER_TAG("角标"),
}

/** Film-strip orientation for single-photo framed exports. */
enum class StripOrientation(val title: String) {
    AUTO("自动"),
    HORIZONTAL("横排"),
    VERTICAL("竖排"),
}

/** Contact sheet film format. */
enum class SheetFormat(val title: String) {
    F135("135"),
    F120("120"),
}

/** Contact sheet per-photo framing mode. */
enum class SheetCropMode(val title: String) {
    FREE("自由"),
    FIT("适应"),
    CENTER("居中"),
}

/** Contact-sheet pan/zoom framing within a film window. */
data class SheetCrop(
    val x: Float = 0f,
    val y: Float = 0f,
    val zoom: Float = 1f,
    val mode: SheetCropMode = SheetCropMode.FREE,
) {
    val isDefault: Boolean get() = x == 0f && y == 0f && zoom == 1f && mode == SheetCropMode.FREE
}

/** Watermark export options matching iOS `ExportOptions` + `WatermarkInfo`. */
data class WatermarkOptions(
    val style: WatermarkStyle = WatermarkStyle.NONE,
    val stripOrientation: StripOrientation = StripOrientation.AUTO,
    val caption: String = "",
    val dateText: String = "",
    val cameraText: String = "",
    val exposureText: String = "",
)

/** Contact sheet export options matching iOS `ExportOptions` defaults. */
data class ContactSheetOptions(
    val format: SheetFormat = SheetFormat.F135,
    val sheetColumns: Int = 4,
    val sheetVertical: Boolean = false,
)

/** Project Indigo Linear DNG color pipeline mode matching iOS `IndigoColorMode`. */
enum class IndigoColorMode(val id: String, val title: String) {
    LINEAR("linear", "线性直通（高宽容度）"),
    ADOBE_SDR("adobeSDR", "Adobe 原厂色彩（SDR）"),
}

/** Severity level for R3 non-silent diagnostics. */
enum class DiagnosticSeverity {
    INFO,
    WARNING,
    ERROR,
}

/** Structured diagnostic item surfaced by experimental stages on fallback or error. */
data class ExperimentalDiagnosticItem(
    val code: String,
    val stage: String,
    val severity: DiagnosticSeverity,
    val userMessage: String,
    val detail: String = "",
)

/** Stage execution output paired with any diagnostics emitted during execution. */
data class StageResult<T>(
    val value: T,
    val diagnostics: List<ExperimentalDiagnosticItem> = emptyList(),
)

/** Aggregated experimental 1.2.0 settings attached to a photo recipe/session. */
data class ExperimentalSettings(
    val portrait: PortraitConfig = PortraitConfig(),
    val perspective: PerspectiveConfig = PerspectiveConfig(),
    val denoise: DenoiseConfig = DenoiseConfig(),
    val superRes: SuperResConfig = SuperResConfig(),
    val watermark: WatermarkOptions = WatermarkOptions(),
    val contactSheet: ContactSheetOptions = ContactSheetOptions(),
    val indigoColorMode: IndigoColorMode = IndigoColorMode.LINEAR,
    val sheetCrop: SheetCropMode = SheetCropMode.FREE,
    val sheetCropFraming: SheetCrop = SheetCrop(),
    val sheetVertical: Boolean = false,
) {
    val isIdentity: Boolean
        get() = !portrait.hasChanges() &&
            !perspective.isActive &&
            !denoise.enabled &&
            !superRes.hasChanges() &&
            watermark.style == WatermarkStyle.NONE &&
            indigoColorMode == IndigoColorMode.LINEAR &&
            sheetCrop == SheetCropMode.FREE &&
            sheetCropFraming.isDefault &&
            !sheetVertical
}

/** Output of perspective preview/warp including the actual effective geometry propagated to Portrait. */
data class PerspectiveOutput(
    val bitmap: Bitmap,
    val effectivePerspective: PerspectiveConfig,
    val pose: PerspectivePose? = null,
)

/** Descriptor for an experimental bokeh lens preset. */
data class ExperimentalLensInfo(
    val id: String,
    val title: String,
    val defaultCatEye: Float,
    val defaultSwirl: Float,
    val defaultHighlightBoost: Float,
    val defaultChromatic: Float,
)

/** Item passed into Contact Sheet batch export. */
data class ContactSheetExportItem(
    val uri: Uri,
    val film: FilmChoice,
    val intensity: Int,
    val grain: PhotoGrainLayer?,
    val post: PostEditingSettings,
    val displayName: String,
)

/** Boundary contract between `main` (shared across `stable` and `performance`) and `depthLab`/`noDepth`. */
interface ExperimentalFacade {
    val isAvailable: Boolean

    fun showModelManager(activity: ComponentActivity, onModelsChanged: () -> Unit = {}): Dialog?

    fun isModelInstalled(context: Context, modelId: String): Boolean

    fun isSuperResAvailable(context: Context): Boolean

    fun isDenoiseModelAvailable(context: Context, model: DenoiseModel): Boolean

    fun availableLenses(): List<ExperimentalLensInfo>

    fun isIndigoLinearDng(context: Context, uri: Uri): Boolean

    /**
     * Display-orientation pixel size of a DNG's raw frame, read from TIFF tags
     * without decoding pixels. Null for non-DNG or unreadable sources.
     */
    fun dngDisplayDimensions(context: Context, uri: Uri): Pair<Int, Int>?

    fun superResSummary(
        width: Int,
        height: Int,
        backend: SuperResBackend = SuperResBackend.STANDARD,
        trueLinearMp: Int = 24,
    ): String

    fun lockPerspectiveToManual(config: PerspectiveConfig, pose: PerspectivePose?): PerspectiveConfig

    fun analyzePerspective(
        context: Context,
        bitmap: Bitmap,
        focalLengthMm: Float = 35f,
    ): StageResult<PerspectivePose?>

    fun applyPerspectivePreview(
        context: Context,
        bitmap: Bitmap,
        config: PerspectiveConfig,
        cachedPose: PerspectivePose? = null,
        cancelled: () -> Boolean = { false },
    ): StageResult<PerspectiveOutput>

    fun applyPortraitPreview(
        context: Context,
        bitmap: Bitmap,
        config: PortraitConfig,
        perspective: PerspectiveConfig = PerspectiveConfig(),
        interactive: Boolean = false,
        cancelled: () -> Boolean = { false },
    ): StageResult<Bitmap>

    fun applyWatermark(
        context: Context,
        bitmap: Bitmap,
        options: WatermarkOptions,
        filmName: String = "",
        filmCategory: String = "",
        strength: Int = 100,
        frameNumber: Int = 1,
    ): StageResult<Bitmap>

    fun renderExperimentalPreview(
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
    ): StageResult<Bitmap>?

    fun exportExperimental(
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
    ): StageResult<ExportResult>?

    fun exportContactSheet(
        context: Context,
        processor: PhotoProcessor,
        items: List<ContactSheetExportItem>,
        outputUri: Uri,
        settings: ExportSettings,
        progress: (Int) -> Unit,
        cancelled: () -> Boolean,
    ): StageResult<ExportResult>

    fun resolveCompositionCropBox(
        sourceWidth: Int,
        sourceHeight: Int,
        config: PerspectiveConfig,
        pose: PerspectivePose? = null,
    ): NormalizedRect

    fun createCompositionOverlay(context: Context): View?

    fun updateCompositionOverlay(
        overlay: View,
        sourceWidth: Int,
        sourceHeight: Int,
        imageBounds: RectF?,
        cropBox: NormalizedRect,
        aspectRatio: Float?,
        onCropChanged: (NormalizedRect, Boolean) -> Unit,
    )

    fun createCompositionControlSheet(
        context: Context,
        config: PerspectiveConfig,
        pose: PerspectivePose?,
        onConfigChanged: (PerspectiveConfig, Boolean) -> Unit,
        onAutoAnalyze: () -> Unit,
        onCancel: () -> Unit,
        onDone: () -> Unit,
    ): View?

    fun updateCompositionControlSheet(
        sheet: View,
        config: PerspectiveConfig,
        pose: PerspectivePose?,
    )

    fun createWatermarkOptionsView(
        context: Context,
        initialWatermark: WatermarkOptions,
        initialSheet: ContactSheetOptions,
        initialContactSheetMode: Boolean,
        showContactSheetControls: Boolean,
        onWatermarkChanged: (WatermarkOptions) -> Unit,
        onContactSheetChanged: (ContactSheetOptions, Boolean) -> Unit,
    ): View?

    fun createPerPhotoSheetCropView(
        context: Context,
        initialCrop: SheetCrop,
        initialVertical: Boolean,
        onChanged: (SheetCrop, Boolean) -> Unit,
    ): View?

    fun takeRecentDiagnostics(): List<ExperimentalDiagnosticItem>
}

/** Stable-safe entry point resolving to `ExperimentalFacadeImpl` in `noDepth` or `depthLab`. */
object ExperimentalLab {
    val facade: ExperimentalFacade get() = ExperimentalFacadeImpl
    val isAvailable: Boolean get() = facade.isAvailable
}

/** Shared backwards-compatible JSON codec for `LensRecipe` and `ExperimentalSettings` (used by `PhotoLibraryStore` and `PostEditingSettings`). */
internal object ExperimentalRecipeCodec {
    fun encodeLens(lens: LensRecipe): JSONObject = JSONObject().apply {
        put("profile", lens.profile)
        put("f", lens.aperture.toDouble())
        put("x", lens.x.toDouble())
        put("y", lens.y.toDouble())
        put("enabled", lens.enabled)
        put("dofWidth", lens.dofWidth.toDouble())
        lens.catEye?.let { put("catEye", it.toDouble()) }
        lens.swirl?.let { put("swirl", it.toDouble()) }
        lens.highlightBoost?.let { put("highlightBoost", it.toDouble()) }
        lens.chromatic?.let { put("chromatic", it.toDouble()) }
    }

    fun decodeLens(obj: JSONObject?): LensRecipe? {
        if (obj == null) return null
        return runCatching {
            fun optNullableFloat(key: String): Float? =
                if (obj.has(key) && !obj.isNull(key)) obj.getDouble(key).toFloat().takeIf { it.isFinite() } else null
            LensRecipe(
                profile = obj.getString("profile"),
                aperture = obj.getDouble("f").toFloat(),
                x = obj.getDouble("x").toFloat(),
                y = obj.getDouble("y").toFloat(),
                enabled = obj.optBoolean("enabled", true),
                dofWidth = obj.optDouble("dofWidth", 0.14).toFloat().takeIf { it.isFinite() } ?: 0.14f,
                catEye = optNullableFloat("catEye"),
                swirl = optNullableFloat("swirl"),
                highlightBoost = optNullableFloat("highlightBoost"),
                chromatic = optNullableFloat("chromatic"),
            ).clamped()
        }.getOrNull()
    }

    fun encodeExperimental(exp: ExperimentalSettings): JSONObject = JSONObject().apply {
        put("portrait", encodePortrait(exp.portrait))
        put("perspective", encodePerspective(exp.perspective))
        put("denoise", encodeDenoise(exp.denoise))
        put("superRes", encodeSuperRes(exp.superRes))
        put("watermark", encodeWatermark(exp.watermark))
        put("contactSheet", encodeContactSheet(exp.contactSheet))
        put("indigoColorMode", exp.indigoColorMode.name)
        put("sheetCrop", exp.sheetCrop.name)
        put("sheetCropFraming", JSONObject().apply {
            put("x", exp.sheetCropFraming.x.toDouble())
            put("y", exp.sheetCropFraming.y.toDouble())
            put("zoom", exp.sheetCropFraming.zoom.toDouble())
            put("mode", exp.sheetCropFraming.mode.name)
        })
        put("sheetVertical", exp.sheetVertical)
    }

    fun decodeExperimental(obj: JSONObject?): ExperimentalSettings {
        if (obj == null) return ExperimentalSettings()
        val sheetCropMode = SheetCropMode.entries.firstOrNull { it.name == obj.optString("sheetCrop", "") }
            ?: SheetCropMode.FREE
        val framingObj = obj.optJSONObject("sheetCropFraming")
        val framing = if (framingObj != null) {
            SheetCrop(
                x = framingObj.optDouble("x", 0.0).toFloat().takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f,
                y = framingObj.optDouble("y", 0.0).toFloat().takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f,
                zoom = framingObj.optDouble("zoom", 1.0).toFloat().takeIf { it.isFinite() }?.coerceIn(1f, 3f) ?: 1f,
                mode = SheetCropMode.entries.firstOrNull { it.name == framingObj.optString("mode", "") } ?: sheetCropMode,
            )
        } else {
            SheetCrop(mode = sheetCropMode)
        }
        return ExperimentalSettings(
            portrait = decodePortrait(obj.optJSONObject("portrait")),
            perspective = decodePerspective(obj.optJSONObject("perspective")),
            denoise = decodeDenoise(obj.optJSONObject("denoise")),
            superRes = decodeSuperRes(obj.optJSONObject("superRes")),
            watermark = decodeWatermark(obj.optJSONObject("watermark")),
            contactSheet = decodeContactSheet(obj.optJSONObject("contactSheet")),
            indigoColorMode = IndigoColorMode.entries.firstOrNull { it.name == obj.optString("indigoColorMode", "") }
                ?: IndigoColorMode.LINEAR,
            sheetCrop = sheetCropMode,
            sheetCropFraming = framing,
            sheetVertical = obj.optBoolean("sheetVertical", false),
        )
    }

    private fun encodePortrait(p: PortraitConfig): JSONObject = JSONObject().apply {
        put("enabled", p.enabled)
        put("acne", p.acne)
        put("freckles", p.freckles)
        put("deShine", p.deShine)
        put("wrinkles", p.wrinkles)
        put("darkCircles", p.darkCircles)
        put("smileLines", p.smileLines)
        put("blemishSpots", JSONArray().apply {
            for (spot in p.blemishSpots) {
                put(JSONObject().apply {
                    put("x", spot.x.toDouble())
                    put("y", spot.y.toDouble())
                    put("r", spot.radius.toDouble())
                    if (spot.id.isNotEmpty()) put("id", spot.id)
                })
            }
        })
        put("smoothMode", p.smoothMode.name)
        put("smooth", p.smooth)
        put("texture", p.texture)
        put("skinTone", p.skinTone)
        put("skinEven", p.skinEven)
        put("skinRosy", p.skinRosy)
        put("faceSlim", p.faceSlim)
        put("vFace", p.vFace)
        put("cheekboneSlim", p.cheekboneSlim)
        put("eyeEnlarge", p.eyeEnlarge)
        put("eyeBrighten", p.eyeBrighten)
        put("teethWhiten", p.teethWhiten)
        put("lipTint", p.lipTint)
        put("bodySlim", p.bodySlim)
        put("waistSlim", p.waistSlim)
        put("legLengthen", p.legLengthen)
        put("headShrink", p.headShrink)
        put("limbSlim", p.limbSlim)
    }

    private fun decodePortrait(obj: JSONObject?): PortraitConfig {
        if (obj == null) return PortraitConfig()
        val spotsArr = obj.optJSONArray("blemishSpots")
        val spots = if (spotsArr != null) {
            buildList {
                for (i in 0 until spotsArr.length()) {
                    val s = spotsArr.optJSONObject(i) ?: continue
                    val sx = s.optDouble("x", Double.NaN).toFloat()
                    val sy = s.optDouble("y", Double.NaN).toFloat()
                    val sr = s.optDouble("r", 0.016).toFloat()
                    if (sx.isFinite() && sy.isFinite() && sr.isFinite()) {
                        add(BlemishSpot(sx, sy, sr, s.optString("id", "")))
                    }
                }
            }
        } else emptyList()
        return PortraitConfig(
            enabled = obj.optBoolean("enabled", false),
            acne = obj.optInt("acne", 0),
            freckles = obj.optInt("freckles", 0),
            deShine = obj.optInt("deShine", 0),
            wrinkles = obj.optInt("wrinkles", 0),
            blemishSpots = spots,
            darkCircles = obj.optInt("darkCircles", 0),
            smileLines = obj.optInt("smileLines", 0),
            smoothMode = PortraitSmoothMode.entries.firstOrNull { it.name == obj.optString("smoothMode", "") }
                ?: PortraitSmoothMode.NEUTRAL_GRAY,
            smooth = obj.optInt("smooth", 0),
            texture = obj.optInt("texture", 65),
            skinTone = obj.optInt("skinTone", 0),
            skinEven = obj.optInt("skinEven", 0),
            skinRosy = obj.optInt("skinRosy", 0),
            faceSlim = obj.optInt("faceSlim", 0),
            vFace = obj.optInt("vFace", 0),
            cheekboneSlim = obj.optInt("cheekboneSlim", 0),
            eyeEnlarge = obj.optInt("eyeEnlarge", 0),
            eyeBrighten = obj.optInt("eyeBrighten", 0),
            teethWhiten = obj.optInt("teethWhiten", 0),
            lipTint = obj.optInt("lipTint", 0),
            bodySlim = obj.optInt("bodySlim", 0),
            waistSlim = obj.optInt("waistSlim", 0),
            legLengthen = obj.optInt("legLengthen", 0),
            headShrink = obj.optInt("headShrink", 0),
            limbSlim = obj.optInt("limbSlim", 0),
        ).clamped()
    }

    private fun encodePerspective(p: PerspectiveConfig): JSONObject = JSONObject().apply {
        put("mode", p.mode.name)
        put("pitch", p.pitch.toDouble())
        put("yaw", p.yaw.toDouble())
        put("roll", p.roll.toDouble())
        put("straighten", p.straighten.toDouble())
        put("quarterTurns", p.quarterTurns)
        put("strength", p.strength)
        put("autoCrop", p.autoCrop)
        put("aspect", p.aspect.name)
        put("zoom", p.zoom.toDouble())
        put("panX", p.panX.toDouble())
        put("panY", p.panY.toDouble())
        p.cropBox?.let { box ->
            put("cropBox", JSONObject().apply {
                put("x", box.x.toDouble())
                put("y", box.y.toDouble())
                put("width", box.width.toDouble())
                put("height", box.height.toDouble())
            })
        }
    }

    private fun decodePerspective(obj: JSONObject?): PerspectiveConfig {
        if (obj == null) return PerspectiveConfig()
        val boxObj = obj.optJSONObject("cropBox")
        val box = if (boxObj != null) {
            val bx = boxObj.optDouble("x", Double.NaN).toFloat()
            val by = boxObj.optDouble("y", Double.NaN).toFloat()
            val bw = boxObj.optDouble("width", Double.NaN).toFloat()
            val bh = boxObj.optDouble("height", Double.NaN).toFloat()
            if (bx.isFinite() && by.isFinite() && bw.isFinite() && bh.isFinite()) {
                NormalizedRect(bx, by, bw, bh).clamped()
            } else null
        } else null
        return PerspectiveConfig(
            mode = PerspectiveMode.entries.firstOrNull { it.name == obj.optString("mode", "") } ?: PerspectiveMode.OFF,
            pitch = obj.optDouble("pitch", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f,
            yaw = obj.optDouble("yaw", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f,
            roll = obj.optDouble("roll", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f,
            straighten = obj.optDouble("straighten", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f,
            quarterTurns = obj.optInt("quarterTurns", 0),
            strength = obj.optInt("strength", 85),
            autoCrop = obj.optBoolean("autoCrop", true),
            aspect = PerspectiveAspect.entries.firstOrNull { it.name == obj.optString("aspect", "") }
                ?: PerspectiveAspect.FREE,
            zoom = obj.optDouble("zoom", 1.0).toFloat().takeIf { it.isFinite() } ?: 1f,
            panX = obj.optDouble("panX", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f,
            panY = obj.optDouble("panY", 0.0).toFloat().takeIf { it.isFinite() } ?: 0f,
            cropBox = box,
        ).clamped()
    }

    private fun encodeDenoise(d: DenoiseConfig): JSONObject = JSONObject().apply {
        put("enabled", d.enabled)
        put("model", d.model.name)
        put("lumaStrength", d.lumaStrength.toDouble())
        put("chromaStrength", d.chromaStrength.toDouble())
        put("k", d.k.toDouble())
        d.sigma?.let { put("sigma", it.toDouble()) }
        put("safetyGate", d.safetyGate)
    }

    private fun decodeDenoise(obj: JSONObject?): DenoiseConfig {
        if (obj == null) return DenoiseConfig()
        val sigma = if (obj.has("sigma") && !obj.isNull("sigma")) {
            obj.getDouble("sigma").toFloat().takeIf { it.isFinite() }
        } else null
        return DenoiseConfig(
            enabled = obj.optBoolean("enabled", false),
            model = DenoiseModel.entries.firstOrNull { it.name == obj.optString("model", "") } ?: DenoiseModel.DRUNET,
            lumaStrength = obj.optDouble("lumaStrength", 0.35).toFloat().takeIf { it.isFinite() } ?: 0.35f,
            chromaStrength = obj.optDouble("chromaStrength", 0.85).toFloat().takeIf { it.isFinite() } ?: 0.85f,
            k = obj.optDouble("k", 10.0).toFloat().takeIf { it.isFinite() } ?: 10f,
            sigma = sigma,
            safetyGate = obj.optBoolean("safetyGate", false),
        ).clamped()
    }

    private fun encodeSuperRes(s: SuperResConfig): JSONObject = JSONObject().apply {
        put("enabled", s.enabled)
        put("detail", s.detail.toDouble())
        put("backend", s.backend.name)
        put("trueLinearMp", s.trueLinearMp)
    }

    private fun decodeSuperRes(obj: JSONObject?): SuperResConfig {
        if (obj == null) return SuperResConfig()
        return SuperResConfig(
            enabled = obj.optBoolean("enabled", false),
            detail = obj.optDouble("detail", 0.75).toFloat().takeIf { it.isFinite() } ?: 0.75f,
            backend = SuperResBackend.entries.firstOrNull { it.name == obj.optString("backend", "") }
                ?: SuperResBackend.STANDARD,
            trueLinearMp = obj.optInt("trueLinearMp", 24),
        ).clamped()
    }

    private fun encodeWatermark(w: WatermarkOptions): JSONObject = JSONObject().apply {
        put("style", w.style.name)
        put("stripOrientation", w.stripOrientation.name)
        put("caption", w.caption)
        put("dateText", w.dateText)
        put("cameraText", w.cameraText)
        put("exposureText", w.exposureText)
    }

    private fun decodeWatermark(obj: JSONObject?): WatermarkOptions {
        if (obj == null) return WatermarkOptions()
        return WatermarkOptions(
            style = WatermarkStyle.entries.firstOrNull { it.name == obj.optString("style", "") } ?: WatermarkStyle.NONE,
            stripOrientation = StripOrientation.entries.firstOrNull { it.name == obj.optString("stripOrientation", "") }
                ?: StripOrientation.AUTO,
            caption = obj.optString("caption", ""),
            dateText = obj.optString("dateText", ""),
            cameraText = obj.optString("cameraText", ""),
            exposureText = obj.optString("exposureText", ""),
        )
    }

    private fun encodeContactSheet(c: ContactSheetOptions): JSONObject = JSONObject().apply {
        put("format", c.format.name)
        put("sheetColumns", c.sheetColumns)
        put("sheetVertical", c.sheetVertical)
    }

    private fun decodeContactSheet(obj: JSONObject?): ContactSheetOptions {
        if (obj == null) return ContactSheetOptions()
        return ContactSheetOptions(
            format = SheetFormat.entries.firstOrNull { it.name == obj.optString("format", "") } ?: SheetFormat.F135,
            sheetColumns = obj.optInt("sheetColumns", 4).coerceIn(1, 8),
            sheetVertical = obj.optBoolean("sheetVertical", false),
        )
    }
}
