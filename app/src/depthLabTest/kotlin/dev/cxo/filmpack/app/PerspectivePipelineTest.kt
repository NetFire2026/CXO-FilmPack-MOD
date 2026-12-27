package dev.cxo.filmpack.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.test.InstrumentationTestCase
import android.view.View
import dev.cxo.filmpack.app.perspective.CompositionControlSheet
import dev.cxo.filmpack.app.perspective.CompositionOverlayView
import dev.cxo.filmpack.app.perspective.CropBoundsSolver
import dev.cxo.filmpack.app.perspective.LineDetector
import dev.cxo.filmpack.app.perspective.Mat3
import dev.cxo.filmpack.app.perspective.PerspectiveEngine
import dev.cxo.filmpack.app.perspective.PerspectiveWarp
import dev.cxo.filmpack.app.perspective.PoseEstimator
import dev.cxo.filmpack.app.perspective.ProxyFrame
import dev.cxo.filmpack.app.perspective.Vec3
import java.io.File
import java.util.concurrent.CancellationException as JavaCancellationException
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlinx.coroutines.CancellationException as CoroutineCancellationException

@Suppress("DEPRECATION")
class PerspectivePipelineTest : InstrumentationTestCase() {

    private fun renderTiltedGridBitmap(
        width: Int,
        height: Int,
        pitchDeg: Double,
        rollDeg: Double,
        yawDeg: Double,
    ): Bitmap {
        val deg = PI / 180.0
        val focal = hypot(width.toDouble(), height.toDouble()) * 35.0 / hypot(36.0, 24.0)
        val k = Mat3.fromColumns(
            Vec3(focal, 0.0, 0.0),
            Vec3(0.0, focal, 0.0),
            Vec3((width - 1) / 2.0, (height - 1) / 2.0, 1.0),
        )
        val kInv = k.inverse()!!
        val r = Mat3.rotation(yawDeg * deg, pitchDeg * deg, rollDeg * deg)
        val hImgToCanon = k * r.transpose() * kInv
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val u = hImgToCanon * Vec3(x.toDouble(), y.toDouble(), 1.0)
                val cx = floor((u.x / u.z) / 56.0).toInt()
                val cy = floor((u.y / u.z) / 56.0).toInt()
                pixels[y * width + x] = if (((cx + cy) and 1) == 0) 0xFFE6E6E6.toInt() else 0xFF1A1A1A.toInt()
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    fun testLsdPoseEstimationAndFallbackRules() {
        val bmp = renderTiltedGridBitmap(512, 384, pitchDeg = 8.0, rollDeg = -4.0, yawDeg = 5.0)
        try {
            val proxy = ProxyFrame.fromBitmap(bmp, 35.0)
            val lines = LineDetector.detectSegments(proxy)
            check(lines.size >= 8) { "Expected >= 8 lines, got ${lines.size}" }

            val poseResult = PoseEstimator.estimatePose(proxy, bmp.width, bmp.height, 35.0, recordDiagnostic = false)
            check(poseResult.diagnostics.isEmpty()) { "Unexpected diagnostics: ${poseResult.diagnostics}" }
            val pose = poseResult.value
            check(pose.confidence > 0.2f) { "Low confidence on clear grid: ${pose.confidence}" }
            check(abs(pose.pitchDeg - 8.0f) < 1.8f) { "Pitch mismatch: ${pose.pitchDeg}" }
            check(abs(pose.rollDeg - (-4.0f)) < 1.8f) { "Roll mismatch: ${pose.rollDeg}" }
            check(abs(pose.yawDeg - 5.0f) < 1.8f) { "Yaw mismatch: ${pose.yawDeg}" }

            // Single-axis vertical-only lines (>= 4 total) must NOT fall back to identity
            val verticalOnly = lines.filter { abs(it.x) > 0.75 }.take(6)
            check(verticalOnly.size >= 4)
            val vOnlyResult = PoseEstimator.estimatePoseFromLines(verticalOnly, 512, 384, 35.0, recordDiagnostic = false)
            check(vOnlyResult.diagnostics.isEmpty()) { "Single-axis vertical solve must not emit fallback" }
            check(abs(vOnlyResult.value.pitchDeg - 8.0f) < 2.0f)
            check(abs(vOnlyResult.value.rollDeg - (-4.0f)) < 2.0f)

            // < 4 lines MUST fall back to identity and emit PERSPECTIVE_LOW_LINE_CONFIDENCE
            val tooFew = lines.take(3)
            val lowResult = PoseEstimator.estimatePoseFromLines(tooFew, 512, 384, 35.0, recordDiagnostic = false)
            check(lowResult.diagnostics.any { it.code == DiagnosticCodes.PERSPECTIVE_LOW_LINE_CONFIDENCE }) {
                "Expected PERSPECTIVE_LOW_LINE_CONFIDENCE for < 4 lines"
            }
            check(lowResult.value.confidence == 0f && lowResult.value.pitchDeg == 0f && lowResult.value.rollDeg == 0f && lowResult.value.yawDeg == 0f)
        } finally {
            bmp.recycle()
        }

        // Flat solid image (0 lines) -> fallback + diagnostic
        val flat = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF777777.toInt()) }
        try {
            val flatRes = PoseEstimator.analyzeBitmap(flat, 35f, recordDiagnostic = false)
            check(flatRes.diagnostics.any { it.code == DiagnosticCodes.PERSPECTIVE_LOW_LINE_CONFIDENCE })
            check(flatRes.value.confidence == 0f)
        } finally {
            flat.recycle()
        }
    }

    fun testLockCurrentPoseToManual() {
        val pose = PerspectivePose(pitchDeg = 10f, rollDeg = -5f, yawDeg = 8f, focalLengthPx = 1000f, confidence = 0.8f)

        val autoLocked = PoseEstimator.lockCurrentPoseToManual(
            PerspectiveConfig(mode = PerspectiveMode.AUTO, strength = 85),
            pose,
        )
        check(autoLocked.mode == PerspectiveMode.MANUAL)
        check(autoLocked.strength == 100)
        check(abs(autoLocked.pitch - 8.5f) < 1e-4f)
        check(abs(autoLocked.roll - (-4.25f)) < 1e-4f)
        check(abs(autoLocked.yaw - 6.8f) < 1e-4f)

        val verticalLocked = PoseEstimator.lockCurrentPoseToManual(
            PerspectiveConfig(mode = PerspectiveMode.VERTICAL, strength = 50),
            pose,
        )
        check(verticalLocked.mode == PerspectiveMode.MANUAL)
        check(abs(verticalLocked.pitch - 5f) < 1e-4f)
        check(abs(verticalLocked.roll - (-2.5f)) < 1e-4f)
        check(verticalLocked.yaw == 0f) { "VERTICAL mode must lock yaw to 0, got ${verticalLocked.yaw}" }

        val horizontalLocked = PoseEstimator.lockCurrentPoseToManual(
            PerspectiveConfig(mode = PerspectiveMode.HORIZONTAL, strength = 50),
            pose,
        )
        check(horizontalLocked.pitch == 0f) { "HORIZONTAL mode must lock pitch to 0" }
        check(abs(horizontalLocked.yaw - 4f) < 1e-4f)

        // Null pose keeps config unchanged
        val unchanged = PerspectiveConfig(mode = PerspectiveMode.AUTO, strength = 85)
        check(PoseEstimator.lockCurrentPoseToManual(unchanged, null) == unchanged)
    }

    fun testCropBoundsSolverAll12AspectsXPanAndQuarterTurns() {
        val srcW = 1200
        val srcH = 800
        val pose = PerspectivePose(
            pitchDeg = 7f,
            rollDeg = -3f,
            yawDeg = 5f,
            focalLengthPx = ProxyFrame.focalLengthForSize(srcW, srcH).toFloat(),
            confidence = 0.9f,
        )

        for (aspect in PerspectiveAspect.entries) {
            for (qt in 0..3) {
                val cfg = PerspectiveConfig(
                    mode = PerspectiveMode.AUTO,
                    strength = 85,
                    straighten = 2.5f,
                    quarterTurns = qt,
                    autoCrop = true,
                    aspect = aspect,
                    zoom = 1.4f,
                    panX = 0.35f,
                    panY = -0.4f,
                )
                val plan = CropBoundsSolver.buildWarpPlan(srcW, srcH, pose, cfg)
                check(plan.isSafeWarp) { "Expected safe warp for aspect=$aspect qt=$qt: ${plan.failureReason}" }
                check(plan.dstWidth >= 16 && plan.dstHeight >= 16)

                val expectedRatio = when (aspect) {
                    PerspectiveAspect.FREE, PerspectiveAspect.ORIGINAL ->
                        if (qt % 2 == 1) srcH.toDouble() / srcW else srcW.toDouble() / srcH
                    else -> aspect.ratio!!.toDouble()
                }
                val actualRatio = (plan.dstWidth - 1).toDouble() / (plan.dstHeight - 1).toDouble()
                check(abs(actualRatio - expectedRatio) < 0.03) {
                    "Aspect ratio mismatch for $aspect qt=$qt: $actualRatio vs $expectedRatio"
                }

                // Zero black border invariant: corners map inside source frame
                for (corner in arrayOf(
                    Vec3(0.0, 0.0, 1.0),
                    Vec3((plan.dstWidth - 1).toDouble(), 0.0, 1.0),
                    Vec3((plan.dstWidth - 1).toDouble(), (plan.dstHeight - 1).toDouble(), 1.0),
                    Vec3(0.0, (plan.dstHeight - 1).toDouble(), 1.0),
                )) {
                    val u = plan.back * corner
                    val sx = u.x / u.z
                    val sy = u.y / u.z
                    check(sx >= -1.5 && sx <= srcW + 0.5 && sy >= -1.5 && sy <= srcH + 0.5) {
                        "Corner out of bounds ($sx, $sy) for $aspect qt=$qt"
                    }
                }
            }
        }

        // XPan 65:24 + cropBoxInUncroppedFrame <-> solveCrop round-trip
        val xpanConfig = PerspectiveConfig(
            mode = PerspectiveMode.MANUAL,
            pitch = 4f,
            strength = 100,
            aspect = PerspectiveAspect.R_65_24,
            zoom = 1.6f,
            panX = -0.25f,
            panY = 0.3f,
        )
        val box = CropBoundsSolver.cropBoxInUncroppedFrame(srcW.toDouble(), srcH.toDouble(), pose, xpanConfig)
        val uncroppedBase = xpanConfig.copy(aspect = PerspectiveAspect.FREE, zoom = 1f, panX = 0f, panY = 0f)
        val solved = CropBoundsSolver.solveCrop(
            boxMidX = box.x + box.width * 0.5,
            boxMidY = box.y + box.height * 0.5,
            boxWidth = box.width.toDouble(),
            boxHeight = box.height.toDouble(),
            sourceWidth = srcW.toDouble(),
            sourceHeight = srcH.toDouble(),
            pose = pose,
            current = uncroppedBase,
            explicitAspect = PerspectiveAspect.R_65_24.ratio!!.toDouble(),
            isFreeAspect = false,
        )
        check(abs(solved.zoom - 1.6) < 0.05) { "solveCrop zoom mismatch: ${solved.zoom}" }
        check(abs(solved.panX - (-0.25)) < 0.05) { "solveCrop panX mismatch: ${solved.panX}" }
        check(abs(solved.panY - 0.3) < 0.05) { "solveCrop panY mismatch: ${solved.panY}" }
    }

    fun testBitmapGpuAndCpuParityAndFallbacks() {
        val context = instrumentation.targetContext
        val src = renderTiltedGridBitmap(320, 240, pitchDeg = 6.0, rollDeg = -2.0, yawDeg = 4.0)
        try {
            val cfg = PerspectiveConfig(
                mode = PerspectiveMode.AUTO,
                strength = 85,
                aspect = PerspectiveAspect.R_4_3,
                zoom = 1.15f,
            )
            val gpuResult = PerspectiveEngine.applyPreview(context, src, cfg, useGpu = true)
            val cpuResult = PerspectiveEngine.applyPreview(context, src, cfg, useGpu = false)
            try {
                check(gpuResult.diagnostics.none { it.code == DiagnosticCodes.GPU_COMPUTE_FAILED }) {
                    "Unexpected GPU failure on emulator: ${gpuResult.diagnostics}"
                }
                check(gpuResult.value.effectivePerspective == cfg)
                val gBmp = gpuResult.value.bitmap
                val cBmp = cpuResult.value.bitmap
                check(gBmp.width == cBmp.width && gBmp.height == cBmp.height)
                val gPx = IntArray(gBmp.width * gBmp.height)
                val cPx = IntArray(cBmp.width * cBmp.height)
                gBmp.getPixels(gPx, 0, gBmp.width, 0, 0, gBmp.width, gBmp.height)
                cBmp.getPixels(cPx, 0, cBmp.width, 0, 0, cBmp.width, cBmp.height)
                var maxDiff = 0
                for (i in gPx.indices) {
                    val dr = abs(((gPx[i] ushr 16) and 0xFF) - ((cPx[i] ushr 16) and 0xFF))
                    val dg = abs(((gPx[i] ushr 8) and 0xFF) - ((cPx[i] ushr 8) and 0xFF))
                    val db = abs((gPx[i] and 0xFF) - (cPx[i] and 0xFF))
                    val d = maxOf(dr, dg, db)
                    if (d > maxDiff) maxDiff = d
                }
                check(maxDiff <= 3) { "GPU vs CPU Catmull-Rom parity maxDiff=$maxDiff > 3" }
            } finally {
                if (gpuResult.value.bitmap !== src) gpuResult.value.bitmap.recycle()
                if (cpuResult.value.bitmap !== src) cpuResult.value.bitmap.recycle()
            }

            // Forced GPU failure -> GPU_COMPUTE_FAILED diagnostic + safe CPU fallback
            val gpuFallback = PerspectiveEngine.applyPreview(
                context,
                src,
                cfg,
                useGpu = true,
                forceGpuFailureForTest = true,
            )
            try {
                check(gpuFallback.diagnostics.any { it.code == DiagnosticCodes.GPU_COMPUTE_FAILED }) {
                    "Expected GPU_COMPUTE_FAILED diagnostic on GPU failure fallback"
                }
                check(gpuFallback.value.effectivePerspective == cfg)
                check(gpuFallback.value.bitmap !== src && gpuFallback.value.bitmap.width >= 16)
            } finally {
                if (gpuFallback.value.bitmap !== src) gpuFallback.value.bitmap.recycle()
            }

            // Degenerate warp (extreme zoom collapsing output < 16px) -> identity + PERSPECTIVE_DEGENERATE_WARP
            val degenerateCfg = PerspectiveConfig(
                mode = PerspectiveMode.MANUAL,
                pitch = 30f,
                zoom = 50f,
            )
            val degRes = PerspectiveEngine.applyPreview(context, src, degenerateCfg, useGpu = false)
            check(degRes.diagnostics.any { it.code == DiagnosticCodes.PERSPECTIVE_DEGENERATE_WARP }) {
                "Expected PERSPECTIVE_DEGENERATE_WARP diagnostic"
            }
            check(degRes.value.bitmap === src) { "Degenerate warp must return identity bitmap" }
            check(degRes.value.effectivePerspective == PerspectiveConfig()) {
                "Degenerate warp must propagate PerspectiveConfig() identity"
            }

            // CancellationException rethrow check (both Coroutine & Java)
            var caughtCoroutineCancel = false
            try {
                PerspectiveEngine.applyPreview(context, src, cfg, cancelled = {
                    throw CoroutineCancellationException("cancelled")
                })
            } catch (_: CoroutineCancellationException) {
                caughtCoroutineCancel = true
            }
            check(caughtCoroutineCancel) { "Coroutine CancellationException must be rethrown" }

            var caughtJavaCancel = false
            try {
                PerspectiveEngine.applyPreview(context, src, cfg, cancelled = {
                    throw JavaCancellationException("cancelled")
                })
            } catch (_: JavaCancellationException) {
                caughtJavaCancel = true
            }
            check(caughtJavaCancel) { "Java CancellationException must be rethrown" }
        } finally {
            src.recycle()
        }
    }

    fun testLinearFrameWarpAndRawRationalTransfer() {
        val context = instrumentation.targetContext
        val tempRoot = File(context.cacheDir, "persp-linear-${System.nanoTime()}").apply { mkdirs() }
        try {
            // 1. Exact RAW rational transfer round-trip < 1e-5f
            val tmp = FloatArray(3)
            val restored = FloatArray(3)
            for (rgb in listOf(
                floatArrayOf(0f, 0f, 0f),
                floatArrayOf(1f, 1f, 1f),
                floatArrayOf(0.08f, 0.45f, 0.92f),
                floatArrayOf(0.85f, 0.22f, 0.04f),
            )) {
                PerspectiveWarp.transferRgb(rgb[0], rgb[1], rgb[2], inverse = true, out = tmp)
                PerspectiveWarp.transferRgb(tmp[0], tmp[1], tmp[2], inverse = false, out = restored)
                for (c in 0 until 3) {
                    check(abs(restored[c] - rgb[c]) < 1e-5f) {
                        "Transfer round-trip error ${abs(restored[c] - rgb[c])} >= 1e-5f"
                    }
                }
            }

            // 2. ExperimentalLinearFrame Stage 4 warp with isRaw = true (transfer(inverse=true) -> Warp -> transfer(inverse=false))
            val w = 192
            val h = 144
            ExperimentalLinearFrame(w, h, channels = 3, cacheDir = tempRoot).use { srcFrame ->
                for (y in 0 until h) {
                    for (x in 0 until w) {
                        val r = x.toFloat() / (w - 1)
                        val g = y.toFloat() / (h - 1)
                        val b = 0.25f
                        srcFrame.setPixel(x, y, r, g, b)
                    }
                }
                val cfg = PerspectiveConfig(
                    mode = PerspectiveMode.MANUAL,
                    pitch = 5f,
                    straighten = 2f,
                    strength = 100,
                    aspect = PerspectiveAspect.R_1_1,
                    zoom = 1.2f,
                )
                val res = PerspectiveEngine.applyLinearFrame(
                    frame = srcFrame,
                    config = cfg,
                    isRaw = true,
                    cacheDir = tempRoot,
                )
                try {
                    check(res.value.ownsNewFrame)
                    check(res.value.effectivePerspective == cfg)
                    val out = res.value.frame
                    check(out.width >= 16 && out.height >= 16)
                    val px = FloatArray(3)
                    out.getPixel(out.width / 2, out.height / 2, px)
                    check(px.all { it.isFinite() && it in 0f..1f })
                } finally {
                    if (res.value.ownsNewFrame) res.value.frame.close()
                }
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    fun testCompositionUiComponentsInstantiateAndDraw() {
        val context = instrumentation.targetContext
        instrumentation.runOnMainSync {
            val overlay = CompositionOverlayView(context)
            overlay.setSourceDimensions(1200, 800)
            overlay.setImageDisplayBounds(RectF(0f, 100f, 1000f, 767f))
            overlay.cropBox = NormalizedRect(0.1f, 0.1f, 0.8f, 0.8f)
            overlay.measure(
                View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            )
            overlay.layout(0, 0, 1000, 1000)
            val canvasBmp = Bitmap.createBitmap(1000, 1000, Bitmap.Config.ARGB_8888)
            try {
                overlay.draw(Canvas(canvasBmp))
            } finally {
                canvasBmp.recycle()
            }

            val sheet = CompositionControlSheet(context)
            var latestConfig: PerspectiveConfig? = null
            sheet.onConfigChanged = { cfg, _ -> latestConfig = cfg }
            sheet.bind(
                PerspectiveConfig(mode = PerspectiveMode.AUTO, strength = 85, aspect = PerspectiveAspect.R_65_24),
                PerspectivePose(pitchDeg = 3f, rollDeg = -1.5f, yawDeg = 2f, focalLengthPx = 1000f, confidence = 0.7f),
            )
            sheet.findViewWithTag<View>("comp_rotate_90").performClick()
            val afterRotate = requireNotNull(latestConfig) { "Rotate 90 callback did not fire" }
            check(afterRotate.normalizedQuarterTurns == 1) { "Rotate 90 button must advance quarterTurns" }
            sheet.findViewWithTag<View>("comp_lock_manual").performClick()
            val afterLock = requireNotNull(latestConfig) { "Lock manual callback did not fire" }
            check(afterLock.mode == PerspectiveMode.MANUAL && afterLock.strength == 100) {
                "Lock manual button must freeze pose into MANUAL at 100% strength"
            }
            for (aspect in PerspectiveAspect.entries) {
                check(sheet.findViewWithTag<View>("aspect_${aspect.name}") != null) {
                    "Missing aspect chip for ${aspect.name}"
                }
            }
        }
    }
}
