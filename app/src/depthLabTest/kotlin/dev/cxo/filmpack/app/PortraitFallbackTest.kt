package dev.cxo.filmpack.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.models.ResolvedModel
import dev.cxo.filmpack.app.portrait.PortraitAnalyzer
import dev.cxo.filmpack.app.portrait.PortraitDetectionHooks
import dev.cxo.filmpack.app.portrait.PortraitFaceGeometry
import dev.cxo.filmpack.app.portrait.PortraitGpuEngine
import java.util.concurrent.CancellationException
import kotlin.math.abs

@Suppress("DEPRECATION")
class PortraitFallbackTest : InstrumentationTestCase() {

    private fun makeSceneryBitmap(w: Int = 256, h: Int = 192): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val skyPaint = Paint().apply {
            shader = LinearGradient(0f, 0f, 0f, h * 0.6f, Color.rgb(70, 130, 210), Color.rgb(180, 215, 245), Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h * 0.6f, skyPaint)
        val grassPaint = Paint().apply {
            shader = LinearGradient(0f, h * 0.6f, 0f, h.toFloat(), Color.rgb(65, 115, 55), Color.rgb(40, 80, 35), Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, h * 0.6f, w.toFloat(), h.toFloat(), grassPaint)
        return bmp
    }

    private fun makePortraitBitmap(w: Int = 256, h: Int = 320): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(45, 55, 65))
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        // Soft shaded head oval + realistic eye sockets / nose / mouth contrast for AOSP FaceDetector
        p.shader = RadialGradient(w * 0.5f, h * 0.40f, w * 0.30f, Color.rgb(228, 178, 146), Color.rgb(175, 128, 98), Shader.TileMode.CLAMP)
        canvas.drawOval(RectF(w * 0.25f, h * 0.16f, w * 0.75f, h * 0.66f), p)
        p.shader = null
        // Eyebrows
        p.color = Color.rgb(55, 40, 32)
        p.strokeWidth = w * 0.025f
        canvas.drawLine(w * 0.34f, h * 0.31f, w * 0.44f, h * 0.30f, p)
        canvas.drawLine(w * 0.56f, h * 0.30f, w * 0.66f, h * 0.31f, p)
        // Eye whites + dark pupils
        p.color = Color.rgb(235, 232, 226)
        canvas.drawOval(RectF(w * 0.35f, h * 0.34f, w * 0.44f, h * 0.37f), p)
        canvas.drawOval(RectF(w * 0.56f, h * 0.34f, w * 0.65f, h * 0.37f), p)
        p.color = Color.rgb(30, 22, 18)
        canvas.drawCircle(w * 0.395f, h * 0.355f, w * 0.022f, p)
        canvas.drawCircle(w * 0.605f, h * 0.355f, w * 0.022f, p)
        // Nose shadow + lips
        p.color = Color.rgb(150, 102, 76)
        canvas.drawOval(RectF(w * 0.47f, h * 0.44f, w * 0.53f, h * 0.47f), p)
        p.color = Color.rgb(172, 78, 76)
        canvas.drawOval(RectF(w * 0.42f, h * 0.52f, w * 0.58f, h * 0.56f), p)
        return bmp
    }

    fun testAospFaceFallbackDepthProxySegAndBodyModelRequiredAndCaching() {
        val context = instrumentation.targetContext
        PortraitAnalyzer.clearCache()
        val bmp = makePortraitBitmap()
        try {
            // Hooks ensure ONNX optional models resolve as null while REAL DepthFrame.infer (proxy.onnx)
            // and AOSP FaceDetector (falling back to canonical face if synthetic face contrast isn't matched) run.
            val hooks = object : PortraitDetectionHooks {
                override fun resolveModel(context: Context, modelId: String): ResolvedModel? = null
                override fun inferDepth(context: Context, previewBitmap: Bitmap, cancelled: () -> Boolean) =
                    DepthFrame.infer(context, previewBitmap, cancelled)
                override fun detectFacesAosp(previewBitmap: Bitmap, maxFaces: Int): List<PortraitFaceGeometry> {
                    val real = PortraitAnalyzer.detectFacesWithAosp(previewBitmap, maxFaces)
                    return if (real.isNotEmpty()) real else listOf(
                        PortraitAnalyzer.synthesizeCanonicalFace(
                            midX = 0.50f,
                            midY = 0.355f,
                            iodNormX = 0.21f,
                            aspect = previewBitmap.width.toFloat() / previewBitmap.height.toFloat(),
                        )
                    )
                }
            }

            // 1. Body slimming active without body_pose.onnx -> AOSP face fallback + Depth proxy seg + PORTRAIT_BODY_MODEL_REQUIRED
            val bodyConfig = PortraitConfig(enabled = true, smooth = 40, bodySlim = 70, headShrink = 50)
            val key1 = bodyConfig.geometryKey(bmp.width, bmp.height, PerspectiveConfig())
            val res1 = PortraitAnalyzer.analyze(context, bmp, bodyConfig, key1, interactive = false, hooks = hooks)

            check(res1.value.faces.isNotEmpty()) { "Expected face detected via AOSP fallback" }
            check(res1.value.personMask != null) { "Expected depth-proxy personMask from proxy.onnx" }
            check(res1.diagnostics.any { it.code == DiagnosticCodes.PORTRAIT_FACE_AOSP_FALLBACK }) {
                "Expected PORTRAIT_FACE_AOSP_FALLBACK, got ${res1.diagnostics}"
            }
            check(res1.diagnostics.any { it.code == DiagnosticCodes.PORTRAIT_SEG_DEPTH_FALLBACK }) {
                "Expected PORTRAIT_SEG_DEPTH_FALLBACK, got ${res1.diagnostics}"
            }
            check(res1.diagnostics.any { it.code == DiagnosticCodes.PORTRAIT_BODY_MODEL_REQUIRED }) {
                "Expected PORTRAIT_BODY_MODEL_REQUIRED, got ${res1.diagnostics}"
            }

            // 2. Geometry cache hit on pixel-only slider edits
            val missesBefore = PortraitAnalyzer.cacheMissCount
            val hitsBefore = PortraitAnalyzer.cacheHitCount
            val pixelOnlyConfig = PortraitConfig(enabled = true, smooth = 90, skinTone = 25, headShrink = 60)
            val key2 = pixelOnlyConfig.geometryKey(bmp.width, bmp.height, PerspectiveConfig())
            check(key1 == key2)
            val res2 = PortraitAnalyzer.analyze(context, bmp, pixelOnlyConfig, key2, interactive = false, hooks = hooks)
            check(PortraitAnalyzer.cacheHitCount == hitsBefore + 1) { "Expected geometry cache hit on pixel-only slider edit" }
            check(PortraitAnalyzer.cacheMissCount == missesBefore) { "Must not re-run detection on pixel-only slider edit" }
            // headShrink-only (no torso/limb warp) must NOT emit PORTRAIT_BODY_MODEL_REQUIRED
            check(res2.diagnostics.none { it.code == DiagnosticCodes.PORTRAIT_BODY_MODEL_REQUIRED }) {
                "Face-anchored headShrink alone must not require body_pose.onnx"
            }

            // 3. Perspective change invalidates geometry cache
            val perspKey = pixelOnlyConfig.geometryKey(bmp.width, bmp.height, PerspectiveConfig(zoom = 1.4f))
            check(perspKey != key1)
            PortraitAnalyzer.analyze(context, bmp, pixelOnlyConfig, perspKey, interactive = false, hooks = hooks)
            check(PortraitAnalyzer.cacheMissCount == missesBefore + 1) { "Perspective change must invalidate geometry cache" }

            // 4. Full GPU render with face-anchored headShrink + simulated skin inference failure -> PORTRAIT_SKIN_MODEL_FALLBACK
            val acneConfig = PortraitConfig(enabled = true, acne = 80, headShrink = 60)
            val renderRes = PortraitGpuEngine.processBitmap(
                context, bmp, acneConfig, interactive = false, hooks = hooks,
                options = PortraitGpuEngine.ExecutionOptions(
                    skinRetouchOverride = { _, _ -> error("Simulated skin inference failure") },
                ),
            )
            try {
                check(renderRes.diagnostics.any { it.code == DiagnosticCodes.PORTRAIT_SKIN_MODEL_FALLBACK }) {
                    "Expected PORTRAIT_SKIN_MODEL_FALLBACK when skin inference fails"
                }
                check(renderRes.value.width == bmp.width && renderRes.value.height == bmp.height)
            } finally {
                if (renderRes.value !== bmp && !renderRes.value.isRecycled) renderRes.value.recycle()
            }
        } finally {
            bmp.recycle()
        }
    }

    fun testNoSubjectDetectedPassthroughAndManualBlemishSpots() {
        val context = instrumentation.targetContext
        PortraitAnalyzer.clearCache()
        val scenery = makeSceneryBitmap()
        try {
            val hooks = object : PortraitDetectionHooks {
                override fun resolveModel(context: Context, modelId: String): ResolvedModel? = null
            }

            // 1. Portrait sliders active on scenery -> passthrough + PORTRAIT_NO_SUBJECT_DETECTED
            val autoOnly = PortraitConfig(enabled = true, smooth = 80, faceSlim = 70, skinTone = 30)
            val resPass = PortraitGpuEngine.processBitmap(context, scenery, autoOnly, hooks = hooks)
            check(resPass.diagnostics.any { it.code == DiagnosticCodes.PORTRAIT_NO_SUBJECT_DETECTED }) {
                "Expected PORTRAIT_NO_SUBJECT_DETECTED on scenery photo"
            }
            check(resPass.value === scenery || resPass.value.sameAs(scenery)) {
                "Scenery photo with zero faces/bodies must pass through unmodified"
            }
            if (resPass.value !== scenery && !resPass.value.isRecycled) resPass.value.recycle()

            // 2. Manual blemishSpot still applies locally even when no face/body detected
            val spotX = 0.5f
            val spotY = 0.3f
            val px = (spotX * scenery.width).toInt()
            val py = (spotY * scenery.height).toInt()
            val sceneryWithDot = scenery.copy(Bitmap.Config.ARGB_8888, true)
            for (dy in -2..2) for (dx in -2..2) {
                sceneryWithDot.setPixel(px + dx, py + dy, Color.rgb(250, 20, 20))
            }
            val spotConfig = PortraitConfig(
                enabled = true,
                blemishSpots = listOf(BlemishSpot(spotX, spotY, 0.03f)),
            )
            val resSpot = PortraitGpuEngine.processBitmap(context, sceneryWithDot, spotConfig, hooks = hooks)
            try {
                check(resSpot.diagnostics.any { it.code == DiagnosticCodes.PORTRAIT_NO_SUBJECT_DETECTED })
                val healed = resSpot.value.getPixel(px, py)
                check(Color.red(healed) < 180) {
                    "Manual blemishSpot must still heal locally even without detected subject, red=${Color.red(healed)}"
                }
                val farCornerOrig = sceneryWithDot.getPixel(4, 4)
                val farCornerOut = resSpot.value.getPixel(4, 4)
                check(abs(Color.red(farCornerOrig) - Color.red(farCornerOut)) <= 1)
            } finally {
                if (resSpot.value !== sceneryWithDot && !resSpot.value.isRecycled) resSpot.value.recycle()
                sceneryWithDot.recycle()
            }
        } finally {
            scenery.recycle()
        }
    }

    fun testGpuFailureSafeCpuFallbackAndCancellationRethrow() {
        val context = instrumentation.targetContext
        PortraitAnalyzer.clearCache()
        val bmp = makePortraitBitmap()
        try {
            val hooks = object : PortraitDetectionHooks {
                override fun resolveModel(context: Context, modelId: String): ResolvedModel? = null
                override fun detectFacesAosp(previewBitmap: Bitmap, maxFaces: Int): List<PortraitFaceGeometry> = listOf(
                    PortraitAnalyzer.synthesizeCanonicalFace(0.50f, 0.355f, 0.21f, previewBitmap.width.toFloat() / previewBitmap.height.toFloat())
                )
            }

            // 1. Forced GPU failure triggers GPU_COMPUTE_FAILED + safe CPU fallback
            val config = PortraitConfig(enabled = true, skinTone = 50, faceSlim = 40)
            val cpuRes = PortraitGpuEngine.processBitmap(
                context = context,
                bitmap = bmp,
                config = config,
                hooks = hooks,
                options = PortraitGpuEngine.ExecutionOptions(forceGpuFailure = true),
            )
            try {
                check(cpuRes.diagnostics.any { it.code == DiagnosticCodes.GPU_COMPUTE_FAILED }) {
                    "Expected GPU_COMPUTE_FAILED diagnostic when EGL/GLES fails"
                }
                check(cpuRes.value.width == bmp.width && cpuRes.value.height == bmp.height)
                check(!cpuRes.value.sameAs(bmp)) { "CPU fallback should still apply portrait adjustments" }
            } finally {
                if (cpuRes.value !== bmp && !cpuRes.value.isRecycled) cpuRes.value.recycle()
            }

            // 2. CancellationException must be rethrown immediately
            var cancelledThrown = false
            try {
                PortraitGpuEngine.processBitmap(
                    context = context,
                    bitmap = bmp,
                    config = config,
                    hooks = hooks,
                    cancelled = { true },
                )
            } catch (_: CancellationException) {
                cancelledThrown = true
            }
            check(cancelledThrown) { "CancellationException must always be rethrown" }
        } finally {
            bmp.recycle()
        }
    }
}
