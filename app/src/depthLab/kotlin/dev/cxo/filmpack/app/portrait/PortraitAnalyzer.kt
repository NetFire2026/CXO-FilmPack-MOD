package dev.cxo.filmpack.app.portrait

import dev.cxo.filmpack.app.OrtProviders
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import dev.cxo.filmpack.app.faceParsingEvaluation
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.media.FaceDetector
import dev.cxo.filmpack.app.DepthFrame
import dev.cxo.filmpack.app.DiagnosticCodes
import dev.cxo.filmpack.app.DiagnosticSeverity
import dev.cxo.filmpack.app.ExperimentalDiagnostic
import dev.cxo.filmpack.app.ExperimentalDiagnosticItem
import dev.cxo.filmpack.app.ExperimentalLinearFrame
import dev.cxo.filmpack.app.PortraitConfig
import dev.cxo.filmpack.app.PortraitGeometryKey
import dev.cxo.filmpack.app.PortraitMaskPlane
import dev.cxo.filmpack.app.PortraitMasks
import dev.cxo.filmpack.app.StageResult
import dev.cxo.filmpack.app.models.ModelSpec
import dev.cxo.filmpack.app.models.ModelStore
import dev.cxo.filmpack.app.models.ResolvedModel
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal data class Point2F(
    val x: Float,
    val y: Float,
) {
    operator fun plus(other: Point2F): Point2F = Point2F(x + other.x, y + other.y)
    operator fun minus(other: Point2F): Point2F = Point2F(x - other.x, y - other.y)
    operator fun times(scalar: Float): Point2F = Point2F(x * scalar, y * scalar)
    fun length(): Float = sqrt(x * x + y * y)
}

internal data class RectFNorm(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
) {
    val minX: Float get() = x
    val maxX: Float get() = x + width
    val minY: Float get() = y
    val maxY: Float get() = y + height
    val midX: Float get() = x + width * 0.5f
    val midY: Float get() = y + height * 0.5f
}

/** Normalized [0, 1] top-left facial landmark geometry for a single detected face. */
internal data class PortraitFaceGeometry(
    val bounds: RectFNorm,
    val faceContour: List<Point2F>,
    val leftEye: List<Point2F>,
    val rightEye: List<Point2F>,
    val leftPupil: Point2F?,
    val rightPupil: Point2F?,
    val leftEyebrow: List<Point2F>,
    val rightEyebrow: List<Point2F>,
    val outerLips: List<Point2F>,
    val innerLips: List<Point2F>,
    val nose: List<Point2F>,
    val noseCrest: List<Point2F>,
    val rollAngle: Float = 0f,
)

/** Normalized [0, 1] top-left body pose keypoints (COCO / Vision 17/19 joints). */
internal data class PortraitBodyGeometry(
    val nose: Point2F? = null,
    val neck: Point2F? = null,
    val leftShoulder: Point2F? = null,
    val rightShoulder: Point2F? = null,
    val leftElbow: Point2F? = null,
    val rightElbow: Point2F? = null,
    val leftWrist: Point2F? = null,
    val rightWrist: Point2F? = null,
    val root: Point2F? = null,
    val leftHip: Point2F? = null,
    val rightHip: Point2F? = null,
    val leftKnee: Point2F? = null,
    val rightKnee: Point2F? = null,
    val leftAnkle: Point2F? = null,
    val rightAnkle: Point2F? = null,
) {
    val hasUsableSkeleton: Boolean
        get() {
            val hasTorso = (leftShoulder != null || rightShoulder != null || neck != null) &&
                (leftHip != null || rightHip != null || root != null)
            val hasArm = (leftShoulder != null && leftElbow != null) ||
                (rightShoulder != null && rightElbow != null)
            val hasLeg = (leftHip != null && leftKnee != null) ||
                (rightHip != null && rightKnee != null)
            val hasHeadNeck = neck != null && (leftShoulder != null || rightShoulder != null)
            return hasTorso || hasArm || hasLeg || hasHeadNeck
        }
}

/** Cached face + body + segmentation + optional BiSeNet semantic parsing analysis. */
internal data class PortraitFaceAnalysis(
    val faces: List<PortraitFaceGeometry>,
    val bodies: List<PortraitBodyGeometry>,
    val personMask: PortraitMaskPlane?,
    val biSeNetSkinMask: PortraitMaskPlane?,
    val biSeNetLipMask: PortraitMaskPlane?,
    val geometryKey: PortraitGeometryKey,
    val usedAospFaceFallback: Boolean = false,
    val usedDepthSegFallback: Boolean = false,
) {
    val faceCount: Int get() = faces.count()
    val bodyCount: Int get() = bodies.count()
    val hasBodyPose: Boolean get() = bodies.isNotEmpty()
    val usedBiSeNet: Boolean get() = biSeNetSkinMask != null
}

/**
 * Pluggable inference backend hooks so production uses ORT + AOSP FaceDetector + DepthFrame
 * while automated fallback tests can exercise each degradation path deterministically.
 */
internal interface PortraitDetectionHooks {
    fun resolveModel(context: Context, modelId: String): ResolvedModel? =
        ModelStore.specForId(modelId)?.let { ModelStore.resolve(context, it) }

    fun inferDepth(context: Context, previewBitmap: Bitmap, cancelled: () -> Boolean): Triple<FloatArray, Int, Int> =
        DepthFrame.infer(context, previewBitmap, cancelled)

    fun detectFacesAosp(previewBitmap: Bitmap, maxFaces: Int): List<PortraitFaceGeometry> =
        PortraitAnalyzer.detectFacesWithAosp(previewBitmap, maxFaces)
}

internal object DefaultPortraitDetectionHooks : PortraitDetectionHooks

/**
 * Multi-tier face landmarks, BiSeNet face parsing, person segmentation, and body pose analyzer
 * with [PortraitGeometryKey] caching so pixel-only slider edits never re-run detection.
 */
internal object PortraitAnalyzer {
    private const val STAGE_DETECT = "portrait_detect"
    private const val MAX_ANALYSIS_EDGE = 1024
    private const val MAX_FACES = 6
    private const val CACHE_CAPACITY = 4

    private data class CacheEntryKey(
        val geometryKey: PortraitGeometryKey,
        val frameFingerprint: Long?,
        val cacheTag: Any?,
        val hooks: PortraitDetectionHooks,
        val includeBody: Boolean,
        val interactive: Boolean,
        val evaluateParsing: Boolean,
    )

    private val cacheLock = Any()
    private val analysisCache = object : LinkedHashMap<CacheEntryKey, PortraitFaceAnalysis>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheEntryKey, PortraitFaceAnalysis>?): Boolean =
            size > CACHE_CAPACITY
    }

    // A completed analysis is also suitable while dragging. Never let a fast
    // landmark-only preview supply the final skin/lip masks after release.
    private fun findAnalysis(key: CacheEntryKey): PortraitFaceAnalysis? = synchronized(cacheLock) {
        val exact = if (key.interactive) key.copy(interactive = false) else key
        analysisCache[exact] ?: if (key.interactive) analysisCache[key] else null
    }

    private val sessionLock = Any()
    private val sessionCache = HashMap<String, Pair<Long, OrtSession>>()

    @Volatile
    var cacheHitCount: Int = 0
        private set

    @Volatile
    var cacheMissCount: Int = 0
        private set

    fun clearCache() {
        synchronized(cacheLock) {
            analysisCache.clear()
        }
        PortraitMaskBuilder.clearCache()
        SkinRetouchOrt.clearInferenceCache()
        cacheHitCount = 0
        cacheMissCount = 0
    }

    fun closeSessions() {
        synchronized(sessionLock) {
            for ((_, pair) in sessionCache) {
                runCatching { pair.second.close() }
            }
            sessionCache.clear()
        }
    }

    fun analyze(
        context: Context,
        bitmap: Bitmap,
        config: PortraitConfig,
        geometryKey: PortraitGeometryKey,
        interactive: Boolean = false,
        cacheTag: Any? = null,
        hooks: PortraitDetectionHooks = DefaultPortraitDetectionHooks,
        includeBody: Boolean = true,
        cancelled: () -> Boolean = { false },
    ): StageResult<PortraitFaceAnalysis> {
        checkCancelled(cancelled)
        val fingerprint = if (cacheTag == null) computeFingerprint(bitmap) else null
        val cacheKey = CacheEntryKey(geometryKey, fingerprint, cacheTag, hooks, includeBody, interactive, context.faceParsingEvaluation)
        val cached = findAnalysis(cacheKey)
        if (cached != null) {
            cacheHitCount++
            return StageResult(cached, collectConfigDiagnostics(cached, config))
        }

        cacheMissCount++
        val preview = downscaleForAnalysis(bitmap, MAX_ANALYSIS_EDGE)
        try {
            return analyzePreviewBitmap(
                context = context,
                preview = preview,
                fullWidth = bitmap.width,
                fullHeight = bitmap.height,
                config = config,
                geometryKey = geometryKey,
                cacheKey = cacheKey,
                interactive = interactive,
                hooks = hooks,
                cancelled = cancelled,
            )
        } finally {
            if (preview !== bitmap && !preview.isRecycled) {
                preview.recycle()
            }
        }
    }

    fun analyze(
        context: Context,
        frame: ExperimentalLinearFrame,
        config: PortraitConfig,
        geometryKey: PortraitGeometryKey,
        interactive: Boolean = false,
        cacheTag: Any? = null,
        hooks: PortraitDetectionHooks = DefaultPortraitDetectionHooks,
        includeBody: Boolean = true,
        cancelled: () -> Boolean = { false },
    ): StageResult<PortraitFaceAnalysis> {
        checkCancelled(cancelled)
        val fingerprint = if (cacheTag == null) computeFingerprint(frame) else null
        val cacheKey = CacheEntryKey(geometryKey, fingerprint, cacheTag, hooks, includeBody, interactive, context.faceParsingEvaluation)
        val cached = findAnalysis(cacheKey)
        if (cached != null) {
            cacheHitCount++
            return StageResult(cached, collectConfigDiagnostics(cached, config))
        }

        cacheMissCount++
        val preview = frameToAnalysisBitmap(frame, MAX_ANALYSIS_EDGE, cancelled)
        try {
            return analyzePreviewBitmap(
                context = context,
                preview = preview,
                fullWidth = frame.width,
                fullHeight = frame.height,
                config = config,
                geometryKey = geometryKey,
                cacheKey = cacheKey,
                interactive = interactive,
                hooks = hooks,
                cancelled = cancelled,
            )
        } finally {
            if (!preview.isRecycled) {
                preview.recycle()
            }
        }
    }

    private fun analyzePreviewBitmap(
        context: Context,
        preview: Bitmap,
        fullWidth: Int,
        fullHeight: Int,
        config: PortraitConfig,
        geometryKey: PortraitGeometryKey,
        cacheKey: CacheEntryKey,
        interactive: Boolean,
        hooks: PortraitDetectionHooks,
        cancelled: () -> Boolean,
    ): StageResult<PortraitFaceAnalysis> {
        val diagnostics = mutableListOf<ExperimentalDiagnosticItem>()
        checkCancelled(cancelled)

        // 1. Face Landmarks: Tier 1 ORT `face_landmarks.onnx`, Tier 2 AOSP `FaceDetector`
        var usedAospFaceFallback = false
        val faces = run {
            val ortModel = hooks.resolveModel(context, "face_landmarks")
            val ortFaces = if (ortModel != null) {
                try {
                    detectFacesWithOrt(context, ortModel, preview, cancelled)
                } catch (t: Throwable) {
                    ExperimentalDiagnostic.rethrowIfCancellation(t)
                    null
                }
            } else {
                null
            }
            if (ortFaces != null) {
                ortFaces
            } else {
                usedAospFaceFallback = true
                val aospFaces = try {
                    hooks.detectFacesAosp(preview, MAX_FACES)
                } catch (t: Throwable) {
                    ExperimentalDiagnostic.rethrowIfCancellation(t)
                    emptyList()
                }
                if (aospFaces.isNotEmpty() || ortModel != null) {
                    diagnostics += ExperimentalDiagnostic.emit(
                        ExperimentalDiagnosticItem(
                            code = DiagnosticCodes.PORTRAIT_FACE_AOSP_FALLBACK,
                            stage = STAGE_DETECT,
                            severity = DiagnosticSeverity.INFO,
                            userMessage = "未加载人脸关键点模型，已启用内置 AOSP 人脸检测回退",
                            detail = "faces=${aospFaces.size}",
                        )
                    )
                }
                aospFaces
            }
        }

        checkCancelled(cancelled)

        // 2. Body Pose: Tier 1 ORT `body_pose.onnx` (17/19 joints), Tier 2 safe fallback
        val bodies = if (!cacheKey.includeBody) emptyList() else run {
            val bodyModel = hooks.resolveModel(context, "body_pose")
            if (bodyModel != null) {
                try {
                    detectBodiesWithOrt(context, bodyModel, preview, cancelled)
                } catch (t: Throwable) {
                    ExperimentalDiagnostic.rethrowIfCancellation(t)
                    emptyList()
                }
            } else {
                emptyList()
            }
        }

        checkCancelled(cancelled)

        val (mw, mh) = PortraitMasks.maskSize(fullWidth, fullHeight)

        // 3. Optional BiSeNet 19-class Face Parsing (`face_parsing_512.onnx`)
        var biSeNetSkin: PortraitMaskPlane? = null
        var biSeNetLips: PortraitMaskPlane? = null
        if (cacheKey.evaluateParsing && !interactive && faces.isNotEmpty()) {
            val parsingModel = hooks.resolveModel(context, "face_parsing_512")
            if (parsingModel != null) {
                try {
                    val parsed = runBiSeNetParsing(context, parsingModel, preview, faces, mw, mh, cancelled)
                    if (parsed != null) {
                        biSeNetSkin = parsed.first
                        biSeNetLips = parsed.second
                    }
                } catch (t: Throwable) {
                    ExperimentalDiagnostic.rethrowIfCancellation(t)
                }
            }
        }

        checkCancelled(cancelled)

        // 4. Person Segmentation: Tier 1 `person_seg.onnx`, Tier 2 DepthFrame (`proxy.onnx`) depth-band fallback
        var usedDepthSegFallback = false
        val personMask: PortraitMaskPlane? = if (!cacheKey.includeBody) null else run {
            val segModel = hooks.resolveModel(context, "person_seg")
            val segResult = if (segModel != null) {
                try {
                    runPersonSegOrt(context, segModel, preview, mw, mh, !interactive, cancelled)
                } catch (t: Throwable) {
                    ExperimentalDiagnostic.rethrowIfCancellation(t)
                    null
                }
            } else {
                null
            }
            if (segResult != null) {
                segResult
            } else if (faces.isNotEmpty() || bodies.isNotEmpty()) {
                val depthResult = try {
                    buildPersonMaskFromDepth(context, preview, faces, bodies, mw, mh, hooks, cancelled)
                } catch (t: Throwable) {
                    ExperimentalDiagnostic.rethrowIfCancellation(t)
                    null
                }
                if (depthResult != null) {
                    usedDepthSegFallback = true
                    diagnostics += ExperimentalDiagnostic.emit(
                        ExperimentalDiagnosticItem(
                            code = DiagnosticCodes.PORTRAIT_SEG_DEPTH_FALLBACK,
                            stage = STAGE_DETECT,
                            severity = DiagnosticSeverity.INFO,
                            userMessage = "未安装人像分割模型，已使用深度代理回退人像蒙版",
                            detail = "${mw}x$mh",
                        )
                    )
                }
                depthResult
            } else {
                null
            }
        }

        val analysis = PortraitFaceAnalysis(
            faces = faces,
            bodies = bodies,
            personMask = personMask,
            biSeNetSkinMask = biSeNetSkin,
            biSeNetLipMask = biSeNetLips,
            geometryKey = geometryKey,
            usedAospFaceFallback = usedAospFaceFallback,
            usedDepthSegFallback = usedDepthSegFallback,
        )

        synchronized(cacheLock) {
            analysisCache[cacheKey] = analysis
        }

        diagnostics += collectConfigDiagnostics(analysis, config)
        return StageResult(analysis, diagnostics)
    }

    private fun collectConfigDiagnostics(
        analysis: PortraitFaceAnalysis,
        config: PortraitConfig,
    ): List<ExperimentalDiagnosticItem> {
        val items = mutableListOf<ExperimentalDiagnosticItem>()
        if (analysis.faces.isEmpty() && analysis.bodies.isEmpty()) {
            items += ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.PORTRAIT_NO_SUBJECT_DETECTED,
                    stage = STAGE_DETECT,
                    severity = DiagnosticSeverity.INFO,
                    userMessage = "未检测到人脸或人体主体，已保留原图细节",
                    detail = "manualSpots=${config.blemishSpots.size}",
                )
            )
            return items
        }

        val needsSkeletonPose = config.bodySlim > 0 ||
            config.waistSlim > 0 ||
            config.legLengthen > 0 ||
            config.limbSlim > 0
        if (needsSkeletonPose && analysis.bodies.isEmpty()) {
            items += ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.PORTRAIT_BODY_MODEL_REQUIRED,
                    stage = STAGE_DETECT,
                    severity = DiagnosticSeverity.WARNING,
                    userMessage = "全身瘦身/瘦腰/长腿功能需安装 body_pose.onnx（请在模型管理中导入）",
                    detail = "headShrink=${config.headShrink}",
                )
            )
        }
        return items
    }

    // ========================================================================
    // Tier 2 AOSP FaceDetector -> Canonical Facial Landmarks
    // ========================================================================

    internal fun detectFacesWithAosp(previewBitmap: Bitmap, maxFaces: Int = MAX_FACES): List<PortraitFaceGeometry> {
        val w = previewBitmap.width
        val h = previewBitmap.height
        if (w < 16 || h < 16) return emptyList()

        // AOSP FaceDetector requires RGB_565 and even width on Android.
        val evenW = if ((w and 1) == 0) w else w - 1
        if (evenW < 16) return emptyList()

        val rgb565 = Bitmap.createBitmap(evenW, h, Bitmap.Config.RGB_565)
        try {
            val canvas = Canvas(rgb565)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(previewBitmap, 0f, 0f, paint)

            val detector = FaceDetector(evenW, h, maxFaces)
            val rawFaces = arrayOfNulls<FaceDetector.Face>(maxFaces)
            val count = detector.findFaces(rgb565, rawFaces)
            if (count <= 0) return emptyList()

            val out = ArrayList<PortraitFaceGeometry>(count)
            val mid = PointF()
            for (i in 0 until count) {
                val f = rawFaces[i] ?: continue
                if (f.confidence() < 0.3f) continue
                val iodPx = f.eyesDistance()
                if (!iodPx.isFinite() || iodPx < 2f) continue
                f.getMidPoint(mid)
                val rollDeg = runCatching { f.pose(FaceDetector.Face.EULER_Z) }.getOrDefault(0f)
                val rollRad = if (rollDeg.isFinite()) Math.toRadians(rollDeg.toDouble()).toFloat() else 0f
                val geom = synthesizeCanonicalFace(
                    midX = (mid.x / evenW.toFloat()).coerceIn(0.02f, 0.98f),
                    midY = (mid.y / h.toFloat()).coerceIn(0.02f, 0.98f),
                    iodNormX = (iodPx / evenW.toFloat()).coerceIn(0.02f, 0.85f),
                    aspect = evenW.toFloat() / h.toFloat(),
                    rollRad = rollRad,
                )
                out += geom
            }
            return out
        } finally {
            if (!rgb565.isRecycled) rgb565.recycle()
        }
    }

    /**
     * Synthesizes canonical [PortraitFaceGeometry] landmarks from eye midpoint, inter-ocular distance (IOD),
     * aspect ratio (`width / height`), and Euler Z roll angle.
     *
     * Matches iOS `PortraitRetouch.swift` conventions:
     * - `leftEye` is viewer-left (smaller X), `rightEye` is viewer-right (larger X).
     * - `faceContour` runs from viewer-left temple (`frac = 0.0`) -> chin (`0.5`) -> viewer-right temple (`1.0`).
     */
    internal fun synthesizeCanonicalFace(
        midX: Float,
        midY: Float,
        iodNormX: Float,
        aspect: Float,
        rollRad: Float = 0f,
    ): PortraitFaceGeometry {
        val cosR = cos(rollRad)
        val sinR = sin(rollRad)
        val safeAspect = max(0.25f, aspect)

        // Transform local face-space offset (in normalized X-width units, centered at eye midpoint) into image [0,1].
        fun toImg(dx: Float, dy: Float): Point2F {
            val rx = dx * cosR - dy * sinR
            val ry = dx * sinR + dy * cosR
            return Point2F(
                x = (midX + rx).coerceIn(0f, 1f),
                y = (midY + ry * safeAspect).coerceIn(0f, 1f),
            )
        }

        val leftPupil = toImg(-0.50f * iodNormX, 0f)
        val rightPupil = toImg(+0.50f * iodNormX, 0f)

        fun eyePolygon(cxLocal: Float): List<Point2F> {
            val ew = 0.21f * iodNormX
            val eh = 0.095f * iodNormX
            return List(8) { idx ->
                val a = idx * (2.0 * PI / 8.0)
                toImg(cxLocal + cos(a).toFloat() * ew, sin(a).toFloat() * eh)
            }
        }

        val leftEye = eyePolygon(-0.50f * iodNormX)
        val rightEye = eyePolygon(+0.50f * iodNormX)

        val leftEyebrow = List(5) { idx ->
            val t = idx / 4f
            val x = (-0.74f + 0.48f * t) * iodNormX
            val arch = -sin(t * PI).toFloat() * 0.06f * iodNormX
            toImg(x, -0.22f * iodNormX + arch)
        }
        val rightEyebrow = List(5) { idx ->
            val t = idx / 4f
            val x = (0.26f + 0.48f * t) * iodNormX
            val arch = -sin(t * PI).toFloat() * 0.06f * iodNormX
            toImg(x, -0.22f * iodNormX + arch)
        }

        val noseCrest = listOf(
            toImg(0f, 0.02f * iodNormX),
            toImg(0f, 0.25f * iodNormX),
            toImg(0f, 0.48f * iodNormX),
            toImg(0f, 0.62f * iodNormX),
        )
        val nose = listOf(
            toImg(-0.22f * iodNormX, 0.62f * iodNormX),
            toImg(-0.11f * iodNormX, 0.68f * iodNormX),
            toImg(0f, 0.70f * iodNormX),
            toImg(+0.11f * iodNormX, 0.68f * iodNormX),
            toImg(+0.22f * iodNormX, 0.62f * iodNormX),
        )

        val mouthCenterY = 1.04f * iodNormX
        val mouthW = 0.39f * iodNormX
        val mouthH = 0.14f * iodNormX
        val outerLips = List(12) { idx ->
            val a = idx * (2.0 * PI / 12.0)
            toImg(cos(a).toFloat() * mouthW, mouthCenterY + sin(a).toFloat() * mouthH)
        }
        val innerLips = List(8) { idx ->
            val a = idx * (2.0 * PI / 8.0)
            toImg(cos(a).toFloat() * mouthW * 0.72f, mouthCenterY + sin(a).toFloat() * mouthH * 0.40f)
        }

        // 17-point facial contour from viewer-left temple -> chin -> viewer-right temple
        val faceContour = listOf(
            toImg(-1.04f * iodNormX, -0.14f * iodNormX),
            toImg(-1.02f * iodNormX, +0.12f * iodNormX),
            toImg(-0.96f * iodNormX, +0.38f * iodNormX),
            toImg(-0.88f * iodNormX, +0.64f * iodNormX),
            toImg(-0.76f * iodNormX, +0.90f * iodNormX),
            toImg(-0.60f * iodNormX, +1.14f * iodNormX),
            toImg(-0.42f * iodNormX, +1.34f * iodNormX),
            toImg(-0.21f * iodNormX, +1.47f * iodNormX),
            toImg(0f, +1.52f * iodNormX),
            toImg(+0.21f * iodNormX, +1.47f * iodNormX),
            toImg(+0.42f * iodNormX, +1.34f * iodNormX),
            toImg(+0.60f * iodNormX, +1.14f * iodNormX),
            toImg(+0.76f * iodNormX, +0.90f * iodNormX),
            toImg(+0.88f * iodNormX, +0.64f * iodNormX),
            toImg(+0.96f * iodNormX, +0.38f * iodNormX),
            toImg(+1.02f * iodNormX, +0.12f * iodNormX),
            toImg(+1.04f * iodNormX, -0.14f * iodNormX),
        )

        val fw = (2.15f * iodNormX).coerceIn(0.03f, 0.95f)
        val fh = (2.35f * iodNormX * safeAspect).coerceIn(0.03f, 0.95f)
        val topLeft = toImg(-1.075f * iodNormX, -0.80f * iodNormX)
        val bx = min(1f - fw, max(0f, min(topLeft.x, midX - fw * 0.5f)))
        val by = min(1f - fh, max(0f, min(topLeft.y, midY - fh * 0.34f)))
        val bounds = RectFNorm(bx, by, fw, fh)

        return PortraitFaceGeometry(
            bounds = bounds,
            faceContour = faceContour,
            leftEye = leftEye,
            rightEye = rightEye,
            leftPupil = leftPupil,
            rightPupil = rightPupil,
            leftEyebrow = leftEyebrow,
            rightEyebrow = rightEyebrow,
            outerLips = outerLips,
            innerLips = innerLips,
            nose = nose,
            noseCrest = noseCrest,
            rollAngle = rollRad,
        )
    }

    // ========================================================================
    // Tier 1 ORT Face Landmarks (`face_landmarks.onnx`)
    // ========================================================================

    private fun detectFacesWithOrt(
        context: Context,
        resolved: ResolvedModel,
        preview: Bitmap,
        cancelled: () -> Boolean,
    ): List<PortraitFaceGeometry>? {
        val session = getOrLoadSession(context, resolved, "face_landmarks")
        val inputName = session.inputNames.firstOrNull() ?: return null
        val inputInfo = session.inputInfo[inputName]?.info as? ai.onnxruntime.TensorInfo ?: return null
        val shape = inputInfo.shape
        if (shape.size != 4) return null
        val isNchw = (shape[1] == 3L || shape[1] == -1L) && shape[3] != 3L
        val inH = (if (isNchw) shape[2] else shape[1]).let { if (it > 0L) it.toInt() else 192 }
        val inW = (if (isNchw) shape[3] else shape[2]).let { if (it > 0L) it.toInt() else 192 }

        // First locate face boxes via AOSP FaceDetector so ROI crop matches any landmark regressor (68/106/468-pt).
        val coarseFaces = detectFacesWithAosp(preview, MAX_FACES)
        if (coarseFaces.isEmpty()) return emptyList()

        val env = OrtEnvironment.getEnvironment()
        val aspect = preview.width.toFloat() / max(1, preview.height).toFloat()
        val refined = ArrayList<PortraitFaceGeometry>(coarseFaces.size)
        for (coarse in coarseFaces) {
            checkCancelled(cancelled)
            val side = max(coarse.bounds.width, coarse.bounds.height) * 1.25f
            val cx = coarse.bounds.midX
            val cy = coarse.bounds.midY
            val rx0 = (cx - side * 0.5f).coerceIn(0f, 0.98f)
            val ry0 = (cy - side * 0.5f).coerceIn(0f, 0.98f)
            val rw = min(1f - rx0, side).coerceAtLeast(0.04f)
            val rh = min(1f - ry0, side).coerceAtLeast(0.04f)

            val roi = cropAndScaleBitmap(preview, rx0, ry0, rw, rh, inW, inH)
            try {
                val inputBuf = bitmapToFloatInput(roi, inW, inH, isNchw = isNchw, imagenetNorm = false)
                val tensorShape = if (isNchw) longArrayOf(1, 3, inH.toLong(), inW.toLong()) else longArrayOf(1, inH.toLong(), inW.toLong(), 3)
                OnnxTensor.createTensor(env, FloatBuffer.wrap(inputBuf), tensorShape).use { tensor ->
                    session.run(mapOf(inputName to tensor)).use { output ->
                        val outTensor = output[0] as? OnnxTensor ?: return null
                        val buffer = outTensor.floatBuffer
                        val flat = FloatArray(buffer.remaining())
                        buffer.get(flat)
                        val mapped = parseLandmarkVector(flat, inW, inH, rx0, ry0, rw, rh, aspect)
                        refined += mapped ?: coarse
                    }
                }
            } finally {
                if (!roi.isRecycled) roi.recycle()
            }
        }
        return refined
    }

    private fun parseLandmarkVector(
        flat: FloatArray,
        inW: Int,
        inH: Int,
        rx0: Float,
        ry0: Float,
        rw: Float,
        rh: Float,
        aspect: Float,
    ): PortraitFaceGeometry? {
        val pts: List<Point2F> = when {
            flat.size == 136 -> {
                val maxAbs = flat.maxOfOrNull { kotlin.math.abs(it) } ?: 0f
                val normW = if (maxAbs > 2f) inW.toFloat() else 1f
                val normH = if (maxAbs > 2f) inH.toFloat() else 1f
                List(68) { i ->
                    Point2F(
                        x = (rx0 + (flat[i * 2] / normW) * rw).coerceIn(0f, 1f),
                        y = (ry0 + (flat[i * 2 + 1] / normH) * rh).coerceIn(0f, 1f),
                    )
                }
            }
            flat.size == 1404 || flat.size == 936 -> {
                // MediaPipe 468x3 or 468x2: derive eye centers + bounds and canonicalize cleanly
                val stride = flat.size / 468
                val maxAbs = flat.maxOfOrNull { kotlin.math.abs(it) } ?: 0f
                val normW = if (maxAbs > 2f) inW.toFloat() else 1f
                val normH = if (maxAbs > 2f) inH.toFloat() else 1f
                val lEye = Point2F(
                    x = (rx0 + (flat[33 * stride] / normW) * rw).coerceIn(0f, 1f),
                    y = (ry0 + (flat[33 * stride + 1] / normH) * rh).coerceIn(0f, 1f),
                )
                val rEye = Point2F(
                    x = (rx0 + (flat[263 * stride] / normW) * rw).coerceIn(0f, 1f),
                    y = (ry0 + (flat[263 * stride + 1] / normH) * rh).coerceIn(0f, 1f),
                )
                val iod = (rEye.x - lEye.x).coerceAtLeast(0.02f)
                return synthesizeCanonicalFace(
                    midX = (lEye.x + rEye.x) * 0.5f,
                    midY = (lEye.y + rEye.y) * 0.5f,
                    iodNormX = iod,
                    aspect = aspect,
                )
            }
            else -> return null
        }

        // Standard 68-point iBUG topology:
        // 0..16 contour, 17..21 leftBrow, 22..26 rightBrow, 27..30 noseCrest, 31..35 nose,
        // 36..41 leftEye, 42..47 rightEye, 48..59 outerLips, 60..67 innerLips
        val contour = pts.subList(0, 17)
        val leftBrow = pts.subList(17, 22)
        val rightBrow = pts.subList(22, 27)
        val noseCrest = pts.subList(27, 31)
        val nose = pts.subList(31, 36)
        val leftEye = pts.subList(36, 42)
        val rightEye = pts.subList(42, 48)
        val outerLips = pts.subList(48, 60)
        val innerLips = pts.subList(60, 68)
        val lPupil = Point2F(leftEye.map { it.x }.average().toFloat(), leftEye.map { it.y }.average().toFloat())
        val rPupil = Point2F(rightEye.map { it.x }.average().toFloat(), rightEye.map { it.y }.average().toFloat())
        val minX = pts.minOf { it.x }
        val maxX = pts.maxOf { it.x }
        val minY = pts.minOf { it.y }
        val maxY = pts.maxOf { it.y }
        return PortraitFaceGeometry(
            bounds = RectFNorm(minX, minY, (maxX - minX).coerceAtLeast(0.02f), (maxY - minY).coerceAtLeast(0.02f)),
            faceContour = contour,
            leftEye = leftEye,
            rightEye = rightEye,
            leftPupil = lPupil,
            rightPupil = rPupil,
            leftEyebrow = leftBrow,
            rightEyebrow = rightBrow,
            outerLips = outerLips,
            innerLips = innerLips,
            nose = nose,
            noseCrest = noseCrest,
            rollAngle = 0f,
        )
    }

    // ========================================================================
    // Tier 1 ORT Body Pose (`body_pose.onnx` - 17/19 COCO/MoveNet joints)
    // ========================================================================

    private fun detectBodiesWithOrt(
        context: Context,
        resolved: ResolvedModel,
        preview: Bitmap,
        cancelled: () -> Boolean,
    ): List<PortraitBodyGeometry> {
        checkCancelled(cancelled)
        val session = getOrLoadSession(context, resolved, "body_pose")
        val inputName = session.inputNames.firstOrNull() ?: return emptyList()
        val inputInfo = session.inputInfo[inputName]?.info as? ai.onnxruntime.TensorInfo ?: return emptyList()
        val shape = inputInfo.shape
        if (shape.size != 4) return emptyList()
        val isNchw = (shape[1] == 3L || shape[1] == -1L) && shape[3] != 3L
        val inH = (if (isNchw) shape[2] else shape[1]).let { if (it > 0L) it.toInt() else 256 }
        val inW = (if (isNchw) shape[3] else shape[2]).let { if (it > 0L) it.toInt() else 256 }

        val scaled = Bitmap.createScaledBitmap(preview, inW, inH, true)
        try {
            val env = OrtEnvironment.getEnvironment()
            val inputBuf = bitmapToFloatInput(scaled, inW, inH, isNchw = isNchw, imagenetNorm = false)
            val tensorShape = if (isNchw) longArrayOf(1, 3, inH.toLong(), inW.toLong()) else longArrayOf(1, inH.toLong(), inW.toLong(), 3)
            OnnxTensor.createTensor(env, FloatBuffer.wrap(inputBuf), tensorShape).use { tensor ->
                session.run(mapOf(inputName to tensor)).use { output ->
                    val outTensor = output[0] as? OnnxTensor ?: return emptyList()
                    val outShape = outTensor.info.shape
                    val buffer = outTensor.floatBuffer
                    val flat = FloatArray(buffer.remaining())
                    buffer.get(flat)
                    return parseCocoBodyKeypoints(flat, outShape, inW, inH)
                }
            }
        } finally {
            if (scaled !== preview && !scaled.isRecycled) scaled.recycle()
        }
    }

    private fun parseCocoBodyKeypoints(
        flat: FloatArray,
        shape: LongArray,
        inW: Int,
        inH: Int,
    ): List<PortraitBodyGeometry> {
        // Support MoveNet [1, 1, 17, 3] or [1, 17, 3] (y, x, score) or [1, 19, 3] (x, y, score)
        val jointCount = when {
            shape.size == 4 && shape[2] in 17L..19L && shape[3] == 3L -> shape[2].toInt()
            shape.size == 3 && shape[1] in 17L..19L && shape[2] == 3L -> shape[1].toInt()
            else -> return emptyList()
        }
        val minConf = 0.22f
        val maxCoord = flat.maxOrNull() ?: 0f
        val isPixelCoord = maxCoord > 2f

        fun joint(idx: Int, yFirst: Boolean): Point2F? {
            if (idx >= jointCount) return null
            val o = idx * 3
            val c0 = flat[o]
            val c1 = flat[o + 1]
            val conf = flat[o + 2]
            if (!conf.isFinite() || conf < minConf) return null
            val xRaw = if (yFirst) c1 else c0
            val yRaw = if (yFirst) c0 else c1
            val x = (if (isPixelCoord) xRaw / inW.toFloat() else xRaw).coerceIn(0f, 1f)
            val y = (if (isPixelCoord) yRaw / inH.toFloat() else yRaw).coerceIn(0f, 1f)
            return Point2F(x, y)
        }

        val yFirst = shape.size == 4 && shape[2] == 17L
        val lShoulder = joint(5, yFirst)
        val rShoulder = joint(6, yFirst)
        val lHip = joint(11, yFirst)
        val rHip = joint(12, yFirst)
        val neck = if (lShoulder != null && rShoulder != null) {
            Point2F((lShoulder.x + rShoulder.x) * 0.5f, (lShoulder.y + rShoulder.y) * 0.5f)
        } else {
            lShoulder ?: rShoulder
        }
        val root = if (lHip != null && rHip != null) {
            Point2F((lHip.x + rHip.x) * 0.5f, (lHip.y + rHip.y) * 0.5f)
        } else {
            lHip ?: rHip
        }
        val geom = PortraitBodyGeometry(
            nose = joint(0, yFirst),
            neck = neck,
            leftShoulder = lShoulder,
            rightShoulder = rShoulder,
            leftElbow = joint(7, yFirst),
            rightElbow = joint(8, yFirst),
            leftWrist = joint(9, yFirst),
            rightWrist = joint(10, yFirst),
            root = root,
            leftHip = lHip,
            rightHip = rHip,
            leftKnee = joint(13, yFirst),
            rightKnee = joint(14, yFirst),
            leftAnkle = joint(15, yFirst),
            rightAnkle = joint(16, yFirst),
        )
        return if (geom.hasUsableSkeleton) listOf(geom) else emptyList()
    }

    // ========================================================================
    // Optional External BiSeNet 19-Class Face Parsing (`face_parsing_512.onnx`)
    // ========================================================================

    private fun runBiSeNetParsing(
        context: Context,
        resolved: ResolvedModel,
        preview: Bitmap,
        faces: List<PortraitFaceGeometry>,
        maskW: Int,
        maskH: Int,
        cancelled: () -> Boolean,
    ): Pair<PortraitMaskPlane, PortraitMaskPlane>? {
        val session = getOrLoadSession(context, resolved, "face_parsing_512")
        val inputName = session.inputNames.firstOrNull() ?: return null
        val inputSize = 512
        val planeCount = inputSize * inputSize
        val skinPlane = ByteArray(maskW * maskH)
        val lipPlane = ByteArray(maskW * maskH)
        var parsedAny = false
        val env = OrtEnvironment.getEnvironment()

        for (face in faces.take(MAX_FACES)) {
            checkCancelled(cancelled)
            val cx = face.bounds.midX
            val cy = face.bounds.midY
            val side = max(face.bounds.width, face.bounds.height) * 1.8f
            val cropX = max(0f, cx - side * 0.5f)
            val cropY = max(0f, cy - side * 0.48f)
            val cropW = min(1f - cropX, side)
            val cropH = min(1f - cropY, side)
            if (cropW <= 0.02f || cropH <= 0.02f) continue

            val cropped = cropAndScaleBitmap(preview, cropX, cropY, cropW, cropH, inputSize, inputSize)
            try {
                val inputBuf = bitmapToFloatInput(cropped, inputSize, inputSize, isNchw = true, imagenetNorm = true)
                OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(inputBuf),
                    longArrayOf(1, 3, inputSize.toLong(), inputSize.toLong()),
                ).use { tensor ->
                    session.run(mapOf(inputName to tensor)).use { output ->
                        val outTensor = output[0] as? OnnxTensor ?: return@use
                        val shape = outTensor.info.shape
                        val outH: Int
                        val outW: Int
                        val classMap: ByteArray

                        if (shape.size == 4 && shape[1] >= 15L) {
                            val classes = shape[1].toInt()
                            outH = shape[2].toInt()
                            outW = shape[3].toInt()
                            val logits = FloatArray(classes * outH * outW)
                            outTensor.floatBuffer.get(logits)
                            classMap = ByteArray(outW * outH)
                            val planeStride = outH * outW
                            for (p in 0 until planeStride) {
                                var bestC = 0
                                var bestV = -Float.MAX_VALUE
                                for (c in 0 until classes) {
                                    val v = logits[c * planeStride + p]
                                    if (v > bestV) {
                                        bestV = v
                                        bestC = c
                                    }
                                }
                                classMap[p] = bestC.toByte()
                            }
                        } else if (shape.size >= 2) {
                            outH = shape[shape.size - 2].toInt()
                            outW = shape[shape.size - 1].toInt()
                            classMap = ByteArray(outW * outH)
                            val fb = outTensor.floatBuffer
                            for (i in classMap.indices) {
                                classMap[i] = fb.get(i).roundToInt().coerceIn(0, 255).toByte()
                            }
                        } else {
                            return@use
                        }

                        val x0 = max(0, floor(cropX * maskW).toInt())
                        val x1 = min(maskW - 1, ceil((cropX + cropW) * maskW).toInt())
                        val y0 = max(0, floor(cropY * maskH).toInt())
                        val y1 = min(maskH - 1, ceil((cropY + cropH) * maskH).toInt())
                        if (x1 <= x0 || y1 <= y0) return@use

                        for (my in y0..y1) {
                            val ny = (my + 0.5f) / maskH.toFloat()
                            val ly = (ny - cropY) / cropH
                            val py = min(outH - 1, max(0, floor(ly * outH).toInt()))
                            for (mx in x0..x1) {
                                val nx = (mx + 0.5f) / maskW.toFloat()
                                val lx = (nx - cropX) / cropW
                                val px = min(outW - 1, max(0, floor(lx * outW).toInt()))
                                val cls = classMap[py * outW + px].toInt() and 0xFF
                                // CelebAMask-HQ 19-class IDs:
                                // 1:skin, 7:l_ear, 8:r_ear, 10:nose, 14:neck -> skin
                                // 12:u_lip, 13:l_lip -> lips
                                // 2..3:brows, 4..5:eyes, 6:glasses, 11:mouth, 17:hair, 18:hat -> excluded
                                if (cls == 1 || cls == 7 || cls == 8 || cls == 10 || cls == 14) {
                                    skinPlane[my * maskW + mx] = 255.toByte()
                                } else if (cls == 12 || cls == 13) {
                                    lipPlane[my * maskW + mx] = 255.toByte()
                                }
                            }
                        }
                        parsedAny = true
                    }
                }
            } finally {
                if (!cropped.isRecycled) cropped.recycle()
            }
        }

        if (!parsedAny) return null
        val softSkin = PortraitMasks.blur(skinPlane, maskW, maskH, 2)
        val softLip = PortraitMasks.blur(lipPlane, maskW, maskH, 1)
        return PortraitMaskPlane(maskW, maskH, softSkin, isAccurate = true) to
            PortraitMaskPlane(maskW, maskH, softLip, isAccurate = true)
    }

    // ========================================================================
    // Person Segmentation: Tier 1 `person_seg.onnx`, Tier 2 Depth Proxy Fallback
    // ========================================================================

    private fun runPersonSegOrt(
        context: Context,
        resolved: ResolvedModel,
        preview: Bitmap,
        maskW: Int,
        maskH: Int,
        isAccurate: Boolean,
        cancelled: () -> Boolean,
    ): PortraitMaskPlane? {
        checkCancelled(cancelled)
        val session = getOrLoadSession(context, resolved, "person_seg")
        val inputName = session.inputNames.firstOrNull() ?: return null
        val inputInfo = session.inputInfo[inputName]?.info as? ai.onnxruntime.TensorInfo ?: return null
        val shape = inputInfo.shape
        if (shape.size != 4) return null
        val isNchw = (shape[1] == 3L || shape[1] == -1L) && shape[3] != 3L
        val inH = (if (isNchw) shape[2] else shape[1]).let { if (it > 0L) it.toInt() else 512 }
        val inW = (if (isNchw) shape[3] else shape[2]).let { if (it > 0L) it.toInt() else 512 }

        val scaled = Bitmap.createScaledBitmap(preview, inW, inH, true)
        try {
            val env = OrtEnvironment.getEnvironment()
            val inputBuf = bitmapToFloatInput(scaled, inW, inH, isNchw = isNchw, imagenetNorm = resolved !is ResolvedModel.BundledAsset)
            val tensorShape = if (isNchw) longArrayOf(1, 3, inH.toLong(), inW.toLong()) else longArrayOf(1, inH.toLong(), inW.toLong(), 3)
            OnnxTensor.createTensor(env, FloatBuffer.wrap(inputBuf), tensorShape).use { tensor ->
                session.run(mapOf(inputName to tensor)).use { output ->
                    val outTensor = output[0] as? OnnxTensor ?: return null
                    val outShape = outTensor.info.shape
                    val outH = outShape[outShape.size - 2].toInt()
                    val outW = outShape[outShape.size - 1].toInt()
                    val fb = outTensor.floatBuffer
                    val raw = ByteArray(outW * outH)
                    if (outShape.size == 4 && outShape[1] == 2L) {
                        val area = outW * outH
                        for (i in 0 until area) {
                            val bg = fb.get(i)
                            val fg = fb.get(area + i)
                            val prob = 1f / (1f + kotlin.math.exp(bg - fg))
                            raw[i] = (prob.coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                        }
                    } else {
                        for (i in raw.indices) {
                            val v = fb.get(i)
                            val prob = if (v in 0f..1f) v else 1f / (1f + kotlin.math.exp(-v))
                            raw[i] = (prob.coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                        }
                    }
                    val resampled = PortraitMasks.resample(raw, outW, outH, maskW, maskH)
                    val blurred = PortraitMasks.blur(resampled, maskW, maskH, 2)
                    return PortraitMaskPlane(maskW, maskH, blurred, isAccurate = isAccurate)
                }
            }
        } finally {
            if (scaled !== preview && !scaled.isRecycled) scaled.recycle()
        }
    }

    internal fun buildPersonMaskFromDepth(
        context: Context,
        preview: Bitmap,
        faces: List<PortraitFaceGeometry>,
        bodies: List<PortraitBodyGeometry>,
        maskW: Int,
        maskH: Int,
        hooks: PortraitDetectionHooks = DefaultPortraitDetectionHooks,
        cancelled: () -> Boolean = { false },
    ): PortraitMaskPlane? {
        val (z, dw, dh) = hooks.inferDepth(context, preview, cancelled)
        if (dw <= 1 || dh <= 1 || z.size != dw * dh) return null

        // Sample depth at face centers and torso/neck centers to locate the subject depth band.
        val sampleCoords = mutableListOf<Point2F>()
        for (face in faces.take(MAX_FACES)) {
            sampleCoords += Point2F(face.bounds.midX, face.bounds.midY)
            sampleCoords += Point2F(face.bounds.midX, (face.bounds.maxY + face.bounds.height * 0.25f).coerceIn(0f, 1f))
        }
        for (body in bodies.take(4)) {
            body.neck?.let { sampleCoords += it }
            body.root?.let { sampleCoords += it }
        }
        if (sampleCoords.isEmpty()) return null

        val subjectDepths = sampleCoords.map { pt ->
            val sx = (pt.x * (dw - 1)).roundToInt().coerceIn(0, dw - 1)
            val sy = (pt.y * (dh - 1)).roundToInt().coerceIn(0, dh - 1)
            var sum = 0f
            var cnt = 0
            for (dy in -1..1) {
                for (dx in -1..1) {
                    val xx = (sx + dx).coerceIn(0, dw - 1)
                    val yy = (sy + dy).coerceIn(0, dh - 1)
                    sum += z[yy * dw + xx]
                    cnt++
                }
            }
            sum / max(1, cnt)
        }.sorted()

        val subjectZ = subjectDepths[subjectDepths.size / 2]
        // DepthAnythingV2 proxy.onnx outputs normalized relative closeness where 1.0 = near, 0.0 = far.
        val bandLow = (subjectZ - 0.24f).coerceAtLeast(0.05f)
        val bandHigh = (subjectZ - 0.06f).coerceAtLeast(bandLow + 0.04f)

        val plane = ByteArray(dw * dh)
        for (i in z.indices) {
            val t = ((z[i] - bandLow) / (bandHigh - bandLow)).coerceIn(0f, 1f)
            val fg = t * t * (3f - 2f * t)
            plane[i] = (fg * 255f).roundToInt().coerceIn(0, 255).toByte()
        }

        val resampled = PortraitMasks.resample(plane, dw, dh, maskW, maskH)
        val blurred = PortraitMasks.blur(resampled, maskW, maskH, 2)
        return PortraitMaskPlane(maskW, maskH, blurred, isAccurate = false)
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    private fun getOrLoadSession(context: Context, resolved: ResolvedModel, modelId: String): OrtSession {
        val (key, stamp, path) = when (resolved) {
            is ResolvedModel.ExternalFile -> {
                val f: File = resolved.file
                Triple("ext:${f.absolutePath}", f.lastModified(), f.absolutePath)
            }
            is ResolvedModel.BundledAsset -> {
                Triple("asset:${resolved.assetName}", 0L,
                    ModelStore.modelFile(context, resolved).absolutePath)
            }
        }
        synchronized(sessionLock) {
            sessionCache[key]?.let { (cachedStamp, cachedSession) ->
                if (cachedStamp == stamp) return cachedSession
                runCatching { cachedSession.close() }
                sessionCache.remove(key)
            }
            val env = OrtEnvironment.getEnvironment()
            val session = OrtProviders.createSession(env, modelId, path, null, 2)
            sessionCache[key] = stamp to session
            return session
        }
    }

    private fun downscaleForAnalysis(source: Bitmap, maxEdge: Int): Bitmap {
        val longest = max(source.width, source.height)
        if (longest <= maxEdge) return source
        val scale = maxEdge.toFloat() / longest.toFloat()
        val tw = max(16, (source.width * scale).roundToInt())
        val th = max(16, (source.height * scale).roundToInt())
        return Bitmap.createScaledBitmap(source, tw, th, true)
    }

    private fun frameToAnalysisBitmap(frame: ExperimentalLinearFrame, maxEdge: Int, cancelled: () -> Boolean): Bitmap {
        val longest = max(frame.width, frame.height)
        val scale = min(1.0, maxEdge.toDouble() / max(1, longest).toDouble())
        val tw = max(16, (frame.width * scale).roundToInt())
        val th = max(16, (frame.height * scale).roundToInt())
        val argb = IntArray(tw * th)
        val row = FloatArray(frame.width * frame.channels)
        for (y in 0 until th) {
            checkCancelled(cancelled)
            val sy = min(frame.height - 1, ((y + 0.5) / scale).toInt())
            frame.readRow(sy, row)
            for (x in 0 until tw) {
                val sx = min(frame.width - 1, ((x + 0.5) / scale).toInt())
                val o = sx * frame.channels
                val r = (row[o].coerceIn(0f, 1f) * 255f).roundToInt()
                val g = (if (frame.channels > 1) row[o + 1] else row[o]).coerceIn(0f, 1f).let { (it * 255f).roundToInt() }
                val b = (if (frame.channels > 2) row[o + 2] else row[o]).coerceIn(0f, 1f).let { (it * 255f).roundToInt() }
                argb[y * tw + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(argb, tw, th, Bitmap.Config.ARGB_8888)
    }

    private fun cropAndScaleBitmap(
        src: Bitmap,
        rx: Float,
        ry: Float,
        rw: Float,
        rh: Float,
        dstW: Int,
        dstH: Int,
    ): Bitmap {
        val sx = max(0, floor(rx * src.width).toInt())
        val sy = max(0, floor(ry * src.height).toInt())
        val sw = max(4, min(src.width - sx, ceil(rw * src.width).toInt()))
        val sh = max(4, min(src.height - sy, ceil(rh * src.height).toInt()))
        val out = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val srcRect = android.graphics.Rect(sx, sy, sx + sw, sy + sh)
        val dstRect = android.graphics.Rect(0, 0, dstW, dstH)
        canvas.drawBitmap(src, srcRect, dstRect, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    private fun bitmapToFloatInput(
        bitmap: Bitmap,
        w: Int,
        h: Int,
        isNchw: Boolean,
        imagenetNorm: Boolean,
    ): FloatArray {
        val n = w * h
        val pixels = IntArray(n)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = FloatArray(n * 3)
        val meanR = if (imagenetNorm) 0.485f else 0f
        val meanG = if (imagenetNorm) 0.456f else 0f
        val meanB = if (imagenetNorm) 0.406f else 0f
        val stdR = if (imagenetNorm) 0.229f else 1f
        val stdG = if (imagenetNorm) 0.224f else 1f
        val stdB = if (imagenetNorm) 0.225f else 1f

        for (i in 0 until n) {
            val px = pixels[i]
            val r = (((px ushr 16) and 0xFF) / 255f - meanR) / stdR
            val g = (((px ushr 8) and 0xFF) / 255f - meanG) / stdG
            val b = ((px and 0xFF) / 255f - meanB) / stdB
            if (isNchw) {
                out[i] = r
                out[n + i] = g
                out[2 * n + i] = b
            } else {
                val o = i * 3
                out[o] = r
                out[o + 1] = g
                out[o + 2] = b
            }
        }
        return out
    }

    private fun computeFingerprint(bitmap: Bitmap): Long {
        var hash = bitmap.generationId.toLong() * -0x61C8864680B583EBL
        val w = bitmap.width
        val h = bitmap.height
        hash = hash * 31L + w.toLong()
        hash = hash * 31L + h.toLong()
        val steps = 6
        for (iy in 0 until steps) {
            val y = ((iy + 0.5f) / steps * h).toInt().coerceIn(0, h - 1)
            for (ix in 0 until steps) {
                val x = ((ix + 0.5f) / steps * w).toInt().coerceIn(0, w - 1)
                hash = hash * 31L + bitmap.getPixel(x, y).toLong()
            }
        }
        return hash
    }

    private fun computeFingerprint(frame: ExperimentalLinearFrame): Long {
        var hash = frame.width.toLong() * 1315423911L + frame.height.toLong()
        val px = FloatArray(frame.channels)
        val steps = 6
        for (iy in 0 until steps) {
            val y = ((iy + 0.5f) / steps * frame.height).toInt().coerceIn(0, frame.height - 1)
            for (ix in 0 until steps) {
                val x = ((ix + 0.5f) / steps * frame.width).toInt().coerceIn(0, frame.width - 1)
                frame.getPixel(x, y, px)
                for (c in 0 until min(3, frame.channels)) {
                    hash = hash * 31L + px[c].toRawBits().toLong()
                }
            }
        }
        return hash
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (Thread.currentThread().isInterrupted || cancelled()) {
            throw java.util.concurrent.CancellationException("已取消人像分析")
        }
    }
}
