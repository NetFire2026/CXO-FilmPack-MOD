package dev.cxo.filmpack.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.denoise.DenoiseEngine
import dev.cxo.filmpack.app.denoise.DenoiseMath
import dev.cxo.filmpack.app.denoise.DenoiseTileModel
import dev.cxo.filmpack.app.export.ContactSheetFrame
import dev.cxo.filmpack.app.export.ContactSheetRenderer
import dev.cxo.filmpack.app.export.WatermarkInfo
import dev.cxo.filmpack.app.export.WatermarkRenderer
import dev.cxo.filmpack.app.models.ModelSource
import dev.cxo.filmpack.app.models.ModelStore
import dev.cxo.filmpack.app.perspective.CropBoundsSolver
import dev.cxo.filmpack.app.perspective.PerspectiveEngine
import dev.cxo.filmpack.app.perspective.PerspectiveWarp
import dev.cxo.filmpack.app.perspective.PoseEstimator
import dev.cxo.filmpack.app.perspective.ProxyFrame
import dev.cxo.filmpack.app.perspective.Vec3
import dev.cxo.filmpack.app.post.EdgeDefectSettings
import dev.cxo.filmpack.app.post.EdgePosition
import dev.cxo.filmpack.app.post.PostEditingSettings
import dev.cxo.filmpack.app.superres.SuperResEngine
import dev.cxo.filmpack.app.superres.SuperResPlan
import dev.cxo.filmpack.app.superres.SuperResTileModel
import dev.cxo.filmpack.core.NativeGrain8Geometry
import dev.cxo.filmpack.core.PostProcessSettings
import dev.cxo.filmpack.core.ToneCurvePreset
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.math.max

/**
 * Gate 2 Empirical Challenger regression tests (Shard 1: Math Differential, Boundary, Failure-Path & Memory Probes).
 */
@Suppress("DEPRECATION")
class Gate2BoundaryAndStressTest : InstrumentationTestCase() {

    // -------------------------------------------------------------------------
    // 1. Perspective extreme & boundary probes
    // -------------------------------------------------------------------------

    fun testPerspectiveExtremeAnglesZoomPanQuarterTurnsAll12Aspects() {
        val context = instrumentation.targetContext
        val srcW = 600
        val srcH = 400
        val src = Bitmap.createBitmap(srcW, srcH, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(180, 120, 80))
        }
        try {
            val pose = PerspectivePose(
                pitchDeg = 12f,
                rollDeg = -8f,
                yawDeg = 10f,
                focalLengthPx = ProxyFrame.focalLengthForSize(srcW, srcH).toFloat(),
                confidence = 0.9f,
            )

            // Sweep all quarterTurns (0..3) x all 12 aspects (incl. XPan R_65_24) x zoom {1, 50} x pan {±1}
            for (aspect in PerspectiveAspect.entries) {
                for (qt in 0..3) {
                    for (zoom in listOf(1f, 50f)) {
                        for (pan in listOf(-1f to -1f, 1f to 1f)) {
                            val cfg = PerspectiveConfig(
                                mode = PerspectiveMode.MANUAL,
                                pitch = 15f,
                                yaw = -15f,
                                roll = 10f,
                                straighten = -10f,
                                quarterTurns = qt,
                                strength = 100,
                                autoCrop = true,
                                aspect = aspect,
                                zoom = zoom,
                                panX = pan.first,
                                panY = pan.second,
                            )
                            val plan = CropBoundsSolver.buildWarpPlan(srcW, srcH, pose, cfg)
                            if (plan.isSafeWarp) {
                                check(plan.dstWidth >= 16 && plan.dstHeight >= 16)
                                check(plan.back.m.all { it.isFinite() }) {
                                    "Non-finite back matrix for $aspect qt=$qt zoom=$zoom pan=$pan"
                                }
                                // Zero-black-border invariant: every output corner maps inside [0, srcW-1]x[0, srcH-1]
                                val corners = arrayOf(
                                    Vec3(0.0, 0.0, 1.0),
                                    Vec3((plan.dstWidth - 1).toDouble(), 0.0, 1.0),
                                    Vec3((plan.dstWidth - 1).toDouble(), (plan.dstHeight - 1).toDouble(), 1.0),
                                    Vec3(0.0, (plan.dstHeight - 1).toDouble(), 1.0),
                                )
                                for (corner in corners) {
                                    val u = plan.back * corner
                                    check(u.z.isFinite() && u.z > 1e-5)
                                    val sx = u.x / u.z
                                    val sy = u.y / u.z
                                    check(sx in -1.5..(srcW + 0.5) && sy in -1.5..(srcH + 0.5)) {
                                        "Black border leak ($sx, $sy) for $aspect qt=$qt zoom=$zoom pan=$pan"
                                    }
                                }
                            } else {
                                // Safe degenerate fallback: engine must return original bitmap with identity effective config
                                val out = PerspectiveEngine.applyPreview(context, src, cfg, cachedPose = pose, useGpu = false)
                                check(out.value.bitmap === src)
                                check(out.value.effectivePerspective == PerspectiveConfig())
                                check(out.diagnostics.any { it.code == DiagnosticCodes.PERSPECTIVE_DEGENERATE_WARP })
                            }
                        }
                    }
                }
            }

            // Extreme ±45 angles across pitch/yaw/roll/straighten with zoom=50 & pan=±1
            val extremeSigns = listOf(-45f, 45f)
            for (p in extremeSigns) {
                for (y in extremeSigns) {
                    for (r in extremeSigns) {
                        for (st in extremeSigns) {
                            val cfg = PerspectiveConfig(
                                mode = PerspectiveMode.MANUAL,
                                pitch = p,
                                yaw = y,
                                roll = r,
                                straighten = st,
                                quarterTurns = 1,
                                strength = 100,
                                autoCrop = true,
                                aspect = PerspectiveAspect.R_65_24,
                                zoom = 50f,
                                panX = 1f,
                                panY = -1f,
                            )
                            val out = PerspectiveEngine.applyPreview(context, src, cfg, cachedPose = pose, useGpu = false)
                            try {
                                check(out.value.bitmap.width > 0 && out.value.bitmap.height > 0)
                                // Must be either safe warp or clean identity fallback
                                if (out.value.bitmap !== src) {
                                    val centerPx = out.value.bitmap.getPixel(out.value.bitmap.width / 2, out.value.bitmap.height / 2)
                                    check(Color.alpha(centerPx) == 255)
                                }
                            } finally {
                                if (out.value.bitmap !== src) out.value.bitmap.recycle()
                            }
                        }
                    }
                }
            }

            // Non-NaN guard for NaN inputs in PerspectiveConfig & solveCrop
            val nanCfg = PerspectiveConfig(
                mode = PerspectiveMode.MANUAL,
                pitch = Float.NaN,
                yaw = Float.NaN,
                roll = Float.NaN,
                straighten = Float.NaN,
                zoom = Float.NaN,
                panX = Float.NaN,
                panY = Float.NaN,
            )
            val nanRes = PerspectiveEngine.applyPreview(context, src, nanCfg, cachedPose = pose, useGpu = false)
            check(nanRes.value.bitmap === src)

            // Verify GPU & CPU warp on an active extreme-valid configuration (e.g., XPan qt=1)
            val validExtreme = PerspectiveConfig(
                mode = PerspectiveMode.MANUAL,
                pitch = 20f,
                yaw = -15f,
                roll = 10f,
                straighten = -5f,
                quarterTurns = 1,
                strength = 100,
                autoCrop = true,
                aspect = PerspectiveAspect.R_65_24,
                zoom = 1.5f,
                panX = -1f,
                panY = 1f,
            )
            val gpuExtreme = PerspectiveEngine.applyPreview(context, src, validExtreme, cachedPose = pose, useGpu = true)
            try {
                check(gpuExtreme.value.bitmap !== src)
                check(gpuExtreme.value.bitmap.width >= 16 && gpuExtreme.value.bitmap.height >= 16)
                // All border pixels must remain non-black (source is RGB(180,120,80))
                val b = gpuExtreme.value.bitmap
                for (pt in listOf(0 to 0, b.width - 1 to 0, 0 to b.height - 1, b.width - 1 to b.height - 1)) {
                    val px = b.getPixel(pt.first, pt.second)
                    check(Color.red(px) > 100 && Color.green(px) > 60 && Color.blue(px) > 40) {
                        "Unexpected black border pixel at $pt: r=${Color.red(px)} g=${Color.green(px)} b=${Color.blue(px)}"
                    }
                }
            } finally {
                if (gpuExtreme.value.bitmap !== src) gpuExtreme.value.bitmap.recycle()
            }
        } finally {
            src.recycle()
        }
    }

    fun testPerspectiveTinyAndDegenerateDimensions16x16And1x1And0x0() {
        val context = instrumentation.targetContext

        // 0x0 and 1x1 in pure solver must never throw or produce NaNs
        for (dims in listOf(0 to 0, 1 to 1, 1 to 500, 500 to 1, 15 to 15)) {
            val (w, h) = dims
            val plan = CropBoundsSolver.buildWarpPlan(
                srcWidth = w,
                srcHeight = h,
                pose = null,
                config = PerspectiveConfig(mode = PerspectiveMode.MANUAL, pitch = 10f, aspect = PerspectiveAspect.R_65_24),
            )
            check(!plan.isSafeWarp) { "Dimensions ${w}x$h must fail safely as degenerate warp" }
            val box = CropBoundsSolver.cropBoxInUncroppedFrame(
                w.toDouble(),
                h.toDouble(),
                null,
                PerspectiveConfig(mode = PerspectiveMode.AUTO),
            )
            check(box.x.isFinite() && box.y.isFinite() && box.width.isFinite() && box.height.isFinite())
            val solved = CropBoundsSolver.solveCrop(
                0.5, 0.5, 0.8, 0.8,
                w.toDouble(), h.toDouble(), null, PerspectiveConfig(), null, true,
            )
            check(solved.zoom.isFinite() && solved.panX.isFinite() && solved.panY.isFinite())
        }

        // 16x16 bitmap across both MANUAL and AUTO modes
        val bmp16 = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
        try {
            val auto16 = PerspectiveEngine.applyPreview(
                context, bmp16, PerspectiveConfig(mode = PerspectiveMode.AUTO, aspect = PerspectiveAspect.R_1_1), useGpu = false,
            )
            try {
                check(auto16.value.bitmap.width >= 16 && auto16.value.bitmap.height >= 16)
            } finally {
                if (auto16.value.bitmap !== bmp16) auto16.value.bitmap.recycle()
            }

            val xpan16 = PerspectiveEngine.applyPreview(
                context, bmp16, PerspectiveConfig(mode = PerspectiveMode.MANUAL, pitch = 5f, aspect = PerspectiveAspect.R_65_24), useGpu = false,
            )
            check(xpan16.value.bitmap === bmp16) { "16x16 XPan collapses height < 16px, must fall back safely" }
            check(xpan16.diagnostics.any { it.code == DiagnosticCodes.PERSPECTIVE_DEGENERATE_WARP })
        } finally {
            bmp16.recycle()
        }

        // 1x1 and 1x64 and 64x1 bitmaps in AUTO mode (triggers ProxyFrame.fromBitmap + PoseEstimator!)
        for (dims in listOf(1 to 1, 1 to 64, 64 to 1)) {
            val tiny = Bitmap.createBitmap(dims.first, dims.second, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.WHITE)
            }
            try {
                val poseRes = PoseEstimator.analyzeBitmap(tiny, recordDiagnostic = false)
                check(poseRes.value.confidence == 0f)
                check(poseRes.diagnostics.any { it.code == DiagnosticCodes.PERSPECTIVE_LOW_LINE_CONFIDENCE })

                val previewRes = PerspectiveEngine.applyPreview(
                    context, tiny, PerspectiveConfig(mode = PerspectiveMode.AUTO), useGpu = false,
                )
                check(previewRes.value.bitmap === tiny)
            } finally {
                tiny.recycle()
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. SuperRes boundary probes
    // -------------------------------------------------------------------------

    fun testSuperResPixelCountAndDetailBoundaries() {
        val context = instrumentation.targetContext

        // Exact 3,100,000 vs 3,100,001 & 3,100,002 pixels
        val pAt31 = SuperResPlan.plan(2000, 1550) // 3_100_000
        check(pAt31.inputPixels == 3_100_000L)
        check(pAt31.passes == 2 && !pAt31.bypassedBecauseAlreadyHighRes)
        check(pAt31.outputWidth == 8000 && pAt31.outputHeight == 6200)

        val pOver31Exact = SuperResPlan.plan(182353, 17) // 3_100_001
        check(pOver31Exact.inputPixels == 3_100_001L)
        check(pOver31Exact.passes == 1 && !pOver31Exact.bypassedBecauseAlreadyHighRes)

        val pOver31Grid = SuperResPlan.plan(2298, 1349) // 3_100_002
        check(pOver31Grid.inputPixels == 3_100_002L)
        check(pOver31Grid.passes == 1 && pOver31Grid.outputWidth == 4596 && pOver31Grid.outputHeight == 2698)

        // Exact 49,999,999 / 49,999,998 vs 50,000,000 pixels
        val pUnder50Exact = SuperResPlan.plan(310559, 161) // 49_999_999
        check(pUnder50Exact.inputPixels == 49_999_999L)
        check(pUnder50Exact.passes == 1 && !pUnder50Exact.bypassedBecauseAlreadyHighRes)
        check(pUnder50Exact.outputPixels <= 50_000_000L)

        val pUnder50Grid = SuperResPlan.plan(9998, 5001) // 49_999_998
        check(pUnder50Grid.inputPixels == 49_999_998L)
        check(pUnder50Grid.passes == 1 && !pUnder50Grid.bypassedBecauseAlreadyHighRes)
        check(pUnder50Grid.needsDownscaleCap)
        check(pUnder50Grid.outputPixels <= 50_000_000L)

        val pAt50 = SuperResPlan.plan(10000, 5000) // 50_000_000
        check(pAt50.inputPixels == 50_000_000L)
        check(pAt50.passes == 0 && pAt50.bypassedBecauseAlreadyHighRes)
        check(pAt50.outputWidth == 10000 && pAt50.outputHeight == 5000)

        // Tiny 0x0 / 1x1 clamp safely to 2x2
        val pZero = SuperResPlan.plan(0, 0)
        check(pZero.inputWidth == 2 && pZero.inputHeight == 2 && pZero.passes == 2 && pZero.outputWidth == 8 && pZero.outputHeight == 8)

        // detail = 0f / 1f / NaN clamped & missing sr_x2_512.onnx fallback
        check(SuperResConfig(enabled = true, detail = Float.NaN).clamped().detail == 0.75f)
        check(SuperResConfig(enabled = true, detail = -5f).clamped().detail == 0f)
        check(SuperResConfig(enabled = true, detail = 5f).clamped().detail == 1f)

        ExperimentalLinearFrame(16, 12, channels = 3, cacheDir = context.cacheDir).use { small ->
            small.fill(0.25f)
            // Missing super-res model with detail = NaN must fall back to Lanczos-3 + emit
            // SUPERRES_MODEL_MISSING without NaN. Models ship inside the APK now, so force
            // the missing case through the resolver hook.
            val missing = SuperResEngine.apply(
                context = context,
                frame = small,
                config = SuperResConfig(enabled = true, detail = Float.NaN),
                interactive = false,
                resolveModel = { _, _ -> null },
            )
            check(missing.diagnostics.any { it.code == DiagnosticCodes.SUPERRES_MODEL_MISSING })
            missing.value.use { out ->
                check(out.width == 64 && out.height == 48)
                val px = FloatArray(3)
                out.getPixel(32, 24, px)
                check(px.all { it.isFinite() && abs(it - 0.25f) < 0.02f })
            }

            // detail = 0f, 1f, NaN with mock model
            val mockSr = object : SuperResTileModel {
                override val tileSize: Int = 64
                override val overlap: Int = 8
                override fun inferX2(inputNchw: FloatArray): FloatArray = FloatArray(128 * 128 * 3) { 0.85f }
                override fun close() {}
            }
            for (d in listOf(0f, 1f, Float.NaN)) {
                val res = SuperResEngine.apply(
                    context = context,
                    frame = small,
                    config = SuperResConfig(enabled = true, detail = d),
                    interactive = false,
                    tileModelOverride = mockSr,
                )
                check(res.diagnostics.isEmpty())
                res.value.use { out ->
                    val px = FloatArray(3)
                    out.getPixel(32, 24, px)
                    val expected = when {
                        d == 0f -> 0.25f
                        d == 1f -> 0.85f
                        else -> 0.25f + 0.75f * (0.85f - 0.25f) // NaN -> 0.75f
                    }
                    check(px.all { it.isFinite() && abs(it - expected) < 0.03f }) {
                        "Detail=$d mismatch: got ${px.contentToString()} vs expected $expected"
                    }
                }
            }
        }
    }

    fun testSuperResNear50MpDoesNotFail2GibMappedBufferLimit() {
        val context = instrumentation.targetContext
        // 6700x6700 = 44,890,000 px (< 50MP). A naive 2x pass allocates 13400x13400x3x4 = 2.154 GB > Int.MAX_VALUE!
        ExperimentalLinearFrame(6700, 6700, channels = 3, cacheDir = context.cacheDir).use { near50 ->
            val mockSr = object : SuperResTileModel {
                override val tileSize: Int = 512
                override val overlap: Int = 32
                override fun inferX2(inputNchw: FloatArray): FloatArray = FloatArray(1024 * 1024 * 3) { 0.5f }
                override fun close() {}
            }
            val res = SuperResEngine.apply(
                context = context,
                frame = near50,
                config = SuperResConfig(enabled = true, detail = 0.75f),
                interactive = false,
                tileModelOverride = mockSr,
            )
            try {
                check(res.diagnostics.none { it.code == DiagnosticCodes.GPU_COMPUTE_FAILED }) {
                    "SuperRes near 50MP failed with 2GiB MappedByteBuffer error: ${res.diagnostics}"
                }
                check(res.value.width * res.value.height.toLong() <= 50_000_000L)
            } finally {
                if (res.value !== near50) res.value.close()
            }
        }
    }

    // -------------------------------------------------------------------------
    // 3. Denoise boundary probes
    // -------------------------------------------------------------------------

    fun testDenoiseBlackFrameNegativeAndNanPixels() {
        val context = instrumentation.targetContext
        val mockModel = object : DenoiseTileModel {
            override val channels: Int = 4
            override fun run(inputNchw: FloatArray): FloatArray {
                // Verify no NaN leaked into model input
                check(inputNchw.all { it.isFinite() }) { "Non-finite value passed to denoise model!" }
                val area = DenoiseMath.TILE_SIZE * DenoiseMath.TILE_SIZE
                return FloatArray(3 * area) { 0.5f }
            }
            override fun close() {}
        }
        val cfg = DenoiseConfig(enabled = true, model = DenoiseModel.DRUNET)

        // 1. peak = 0f (pure black frame) -> safe passthrough
        ExperimentalLinearFrame(32, 32, channels = 3, cacheDir = context.cacheDir).use { black ->
            black.fill(0f)
            val res = DenoiseEngine.apply(
                context = context,
                frame = black,
                config = cfg,
                isCameraBayerRaw = true,
                interactive = false,
                tileModelOverride = mockModel,
            )
            check(res.value === black)
            check(res.diagnostics.isEmpty())
        }

        // 2. All negative pixels -> peak = 0f -> safe passthrough
        ExperimentalLinearFrame(32, 32, channels = 3, cacheDir = context.cacheDir).use { neg ->
            neg.fill(-0.25f)
            val res = DenoiseEngine.apply(
                context = context,
                frame = neg,
                config = cfg,
                isCameraBayerRaw = true,
                interactive = false,
                tileModelOverride = mockModel,
            )
            check(res.value === neg)
        }

        // 3. Mixed positive, negative, and NaN pixels -> must not poison the entire output frame with NaN
        var sawNonFiniteInput = false
        val probeModel = object : DenoiseTileModel {
            override val channels: Int = 4
            override fun run(inputNchw: FloatArray): FloatArray {
                if (!inputNchw.all { it.isFinite() }) {
                    sawNonFiniteInput = true
                }
                val area = DenoiseMath.TILE_SIZE * DenoiseMath.TILE_SIZE
                return FloatArray(3 * area) { 0.5f }
            }
            override fun close() {}
        }
        ExperimentalLinearFrame(32, 32, channels = 3, cacheDir = context.cacheDir).use { mixed ->
            mixed.fill(0.4f)
            mixed.setPixel(2, 2, -0.3f, -0.1f, 0.2f)
            mixed.setPixel(5, 5, Float.NaN, 0.5f, 0.5f)
            val res = DenoiseEngine.apply(
                context = context,
                frame = mixed,
                config = cfg,
                isCameraBayerRaw = true,
                interactive = false,
                tileModelOverride = probeModel,
            )
            try {
                check(!sawNonFiniteInput) { "NaN pixel leaked into Denoise model input tensor!" }
                check(res.diagnostics.isEmpty()) { "Unexpected denoise failure: ${res.diagnostics}" }
                check(res.value !== mixed) { "Expected denoised output frame, got fallback" }
                val px = FloatArray(3)
                res.value.getPixel(20, 20, px)
                check(px.all { it.isFinite() && it >= 0f }) {
                    "Single NaN pixel poisoned clean pixel (20,20): ${px.contentToString()}"
                }
            } finally {
                if (res.value !== mixed) res.value.close()
            }
        }

        // 4. Non-Bayer RAW gate (DENOISE_NON_RAW_SKIPPED) + missing model (DENOISE_MODEL_MISSING) for both DRUNET & NAFNET
        ExperimentalLinearFrame(16, 16, channels = 3, cacheDir = context.cacheDir).use { frame ->
            frame.fill(0.3f)
            val nonRaw = DenoiseEngine.apply(context, frame, cfg, isCameraBayerRaw = false, interactive = false)
            check(nonRaw.value === frame && nonRaw.diagnostics.any { it.code == DiagnosticCodes.DENOISE_NON_RAW_SKIPPED })

            // Models ship inside the APK now; force the missing-model path via the resolver hook.
            for (m in DenoiseModel.entries) {
                val missing = DenoiseEngine.apply(
                    context, frame, cfg.copy(model = m), isCameraBayerRaw = true, interactive = false,
                    resolveModel = { _, _ -> null },
                )
                check(missing.value === frame && missing.diagnostics.any { it.code == DiagnosticCodes.DENOISE_MODEL_MISSING })
            }
        }
    }

    // -------------------------------------------------------------------------
    // 4. ModelStore security, zip-bomb & concurrency probes
    // -------------------------------------------------------------------------

    fun testModelStoreZipSlipVariantsCorruptTruncatedZipBombAndConcurrency() {
        val context = instrumentation.targetContext
        val root = File(context.cacheDir, "ms-probe-${System.nanoTime()}").apply { mkdirs() }
        val modelsDir = File(root, "Models").apply { mkdirs() }
        val outsideEvil = File(root, "evil.onnx")
        val tmpEvil = File("/tmp/evil.onnx")
        outsideEvil.delete()

        try {
            // 1. Zip-Slip variants: ../, a/../../b.onnx, /tmp/evil.onnx, ..\evil.onnx
            for (entryName in listOf("../evil.onnx", "a/../../b.onnx", "/tmp/evil.onnx", "..\\evil.onnx")) {
                val zipBytes = ByteArrayOutputStream().apply {
                    ZipOutputStream(this).use { zos ->
                        zos.putNextEntry(ZipEntry(entryName))
                        zos.write("bad".toByteArray())
                        zos.closeEntry()
                    }
                }.toByteArray()
                val res = ModelStore.importFromStream(
                    context = context,
                    inputStream = ByteArrayInputStream(zipBytes),
                    sourceName = "slip.zip",
                    modelsDirOverride = modelsDir,
                )
                check(res.value.isEmpty()) { "Zip-Slip entry '$entryName' was not rejected!" }
                check(res.diagnostics.any { it.code == DiagnosticCodes.MODEL_IMPORT_INVALID })
                check(!outsideEvil.exists()) { "Escaped file created for '$entryName'" }
                check(modelsDir.listFiles().orEmpty().isEmpty()) { "Staging remnants left in modelsDir" }
            }
            check(!tmpEvil.exists() || tmpEvil.length() == 0L)

            // 2. Corrupt truncated proxy.onnx (first 256 bytes) & empty .onnx
            val truncatedProxy = context.assets.open("proxy.onnx").use { input ->
                ByteArray(256).also { buf ->
                    var off = 0
                    while (off < buf.size) {
                        val n = input.read(buf, off, buf.size - off)
                        if (n <= 0) break
                        off += n
                    }
                }
            }
            val truncRes = ModelStore.importFromStream(
                context = context,
                inputStream = ByteArrayInputStream(truncatedProxy),
                sourceName = "sr_x2_512.onnx",
                modelsDirOverride = modelsDir,
            )
            check(truncRes.value.isEmpty()) { "Truncated ONNX must be rejected by ORT" }
            check(truncRes.diagnostics.any { it.code == DiagnosticCodes.MODEL_IMPORT_INVALID })
            check(modelsDir.listFiles().orEmpty().isEmpty())

            val emptyRes = ModelStore.importFromStream(
                context = context,
                inputStream = ByteArrayInputStream(ByteArray(0)),
                sourceName = "nafnet_rgb_512.onnx",
                modelsDirOverride = modelsDir,
            )
            check(emptyRes.value.isEmpty())
            check(emptyRes.diagnostics.any { it.code == DiagnosticCodes.MODEL_IMPORT_INVALID })

            // 3. Zip-bomb guard (> 512 MB uncompressed entry streamed via pipe so zero disk/RAM spike)
            val pipedIn = PipedInputStream(64 * 1024)
            val pipedOut = PipedOutputStream(pipedIn)
            val writerErr = AtomicReference<Throwable?>(null)
            val writerThread = Thread {
                try {
                    ZipOutputStream(pipedOut).use { zos ->
                        zos.putNextEntry(ZipEntry("sr_x2_512.onnx"))
                        val zeros = ByteArray(1024 * 1024) // 1 MB chunk
                        // Stream 520 MB (> 512 MB cap); pipe breaks cleanly once reader aborts
                        repeat(520) {
                            zos.write(zeros)
                        }
                        zos.closeEntry()
                    }
                } catch (_: Throwable) {
                    // Expected IOException: Pipe closed when ModelStore rejects >512MB
                } finally {
                    runCatching { pipedOut.close() }
                }
            }.apply { start() }

            val bombRes = ModelStore.importFromStream(
                context = context,
                inputStream = pipedIn,
                sourceName = "bomb.zip",
                modelsDirOverride = modelsDir,
            )
            runCatching { pipedIn.close() }
            writerThread.join(5_000)
            check(writerErr.get() == null)
            check(bombRes.value.isEmpty()) { "Zip bomb > 512MB was not rejected!" }
            check(bombRes.diagnostics.any { it.code == DiagnosticCodes.MODEL_IMPORT_INVALID })
            check(modelsDir.listFiles().orEmpty().isEmpty()) {
                "Zip bomb left residual files: ${modelsDir.listFiles()?.map { it.name }}"
            }

            // 4. Concurrent status queries (inventory / isInstalled / resolve) across 8 threads
            val pool = Executors.newFixedThreadPool(8)
            val startLatch = CountDownLatch(1)
            val doneLatch = CountDownLatch(8)
            val failure = AtomicReference<Throwable?>(null)
            repeat(8) { threadIdx ->
                pool.submit {
                    try {
                        startLatch.await()
                        repeat(40) { iter ->
                            val inv = ModelStore.inventory(context)
                            check(inv.size == 9)
                            check(ModelStore.isInstalled(context, "proxy_depth"))
                            val spec = ModelStore.catalog[(threadIdx + iter) % ModelStore.catalog.size]
                            ModelStore.resolve(context, spec)
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        doneLatch.countDown()
                    }
                }
            }
            startLatch.countDown()
            check(doneLatch.await(15, TimeUnit.SECONDS)) { "Concurrent ModelStore queries timed out" }
            pool.shutdownNow()
            failure.get()?.let { throw AssertionError("Concurrent ModelStore failure", it) }
        } finally {
            outsideEvil.delete()
            root.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 5. Watermark & ContactSheet stress probes
    // -------------------------------------------------------------------------

    fun testWatermarkOddTinyPanoramicAndEmptyMetadataAll7Styles() {
        val context = instrumentation.targetContext
        val oddShapes = listOf(1 to 1, 7 to 9, 15 to 15, 1000 to 100, 100 to 1000)
        val emptyOptsByStyle = WatermarkStyle.entries.map { style ->
            WatermarkOptions(
                style = style,
                stripOrientation = StripOrientation.AUTO,
                caption = "",
                dateText = "",
                cameraText = "",
                exposureText = "",
            )
        }

        for ((w, h) in oddShapes) {
            val src = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                Canvas(this).drawColor(Color.rgb(60, 90, 120))
            }
            try {
                for (opts in emptyOptsByStyle) {
                    val res = WatermarkRenderer.applyWithMetadata(
                        context = context,
                        bitmap = src,
                        options = opts,
                        info = WatermarkInfo(
                            film = "",
                            category = "",
                            strength = 100,
                            number = 1,
                            camera = "",
                            exposure = "",
                            caption = "",
                            dateText = "",
                            stampText = "",
                        ),
                    )
                    val out = res.value
                    try {
                        check(!out.isRecycled && out.width >= 1 && out.height >= 1) {
                            "Invalid watermark output for ${w}x$h style=${opts.style}"
                        }
                    } finally {
                        if (out !== src) out.recycle()
                    }
                }

                // Also verify FILM_135 VERTICAL on panoramic 1000x100 and 100x1000
                val vertRes = WatermarkRenderer.apply(
                    context = context,
                    bitmap = src,
                    options = WatermarkOptions(
                        style = WatermarkStyle.FILM_135,
                        stripOrientation = StripOrientation.VERTICAL,
                    ),
                    filmName = "",
                    filmCategory = "",
                )
                try {
                    check(vertRes.value.width >= 1 && vertRes.value.height >= 1)
                } finally {
                    if (vertRes.value !== src) vertRes.value.recycle()
                }
            } finally {
                src.recycle()
            }
        }
    }

    fun testContactSheet24ItemsColumns1To12ClampingAndRender() {
        val context = instrumentation.targetContext

        // 1. Layout math across sheetColumns = 1..12, F135 & F120, horizontal & vertical
        for (fmt in SheetFormat.entries) {
            for (vert in listOf(false, true)) {
                for (cols in 1..12) {
                    val layout = ContactSheetRenderer.computeLayout(
                        frameCount = 24,
                        options = ContactSheetOptions(format = fmt, sheetColumns = cols, sheetVertical = vert),
                        requestedCellEdge = ContactSheetRenderer.DEFAULT_CELL_EDGE,
                    )
                    check(max(layout.width, layout.height) <= ContactSheetRenderer.MAX_SHEET_EDGE) {
                        "ContactSheet exceeded 8192px for fmt=$fmt cols=$cols vert=$vert: ${layout.width}x${layout.height}"
                    }
                    check(layout.rows * layout.columns >= 24)
                    val shouldClamp = max(layout.unclampedWidth, layout.unclampedHeight) > ContactSheetRenderer.MAX_SHEET_EDGE
                    check(layout.clamped == shouldClamp) {
                        "Clamping mismatch for fmt=$fmt cols=$cols vert=$vert: clamped=${layout.clamped} vs unclamped=${layout.unclampedWidth}x${layout.unclampedHeight}"
                    }
                }
            }
        }

        // 2. Real render with 24 items across columns {1, 4, 8, 12} (160x107 bitmaps to keep emulator memory lean)
        for (cols in listOf(1, 4, 8, 12)) {
            val frames = List(24) { idx ->
                val bmp = Bitmap.createBitmap(160, 107, Bitmap.Config.ARGB_8888).apply {
                    Canvas(this).drawColor(Color.rgb(30 + idx * 8, 100, 200 - idx * 5))
                }
                ContactSheetFrame(
                    bitmap = bmp,
                    name = if (idx % 2 == 0) "Portra 400" else "",
                    category = if (idx % 3 == 0) "黑白胶片" else "彩色负片",
                    params = if (idx % 2 == 0) "ISO 400  F/2.8" else "",
                    vertical = idx % 5 == 0,
                    recycleAfterDraw = true,
                )
            }
            val expectedLayout = ContactSheetRenderer.computeLayout(
                frameCount = 24,
                options = ContactSheetOptions(format = SheetFormat.F135, sheetColumns = cols, sheetVertical = false),
                requestedCellEdge = 1200,
            )
            val res = ContactSheetRenderer.render(
                context = context,
                frames = frames,
                options = ContactSheetOptions(format = SheetFormat.F135, sheetColumns = cols, sheetVertical = false),
                cellEdge = 1200,
            )
            val sheet = requireNotNull(res.value) { "ContactSheet 24-item render returned null for cols=$cols" }
            try {
                check(max(sheet.width, sheet.height) <= ContactSheetRenderer.MAX_SHEET_EDGE)
                if (expectedLayout.clamped) {
                    check(res.diagnostics.any { it.code == DiagnosticCodes.CONTACT_SHEET_CLAMPED }) {
                        "Expected CONTACT_SHEET_CLAMPED for cols=$cols"
                    }
                }
                check(frames.all { it.bitmap.isRecycled })
            } finally {
                sheet.recycle()
            }
        }
    }

    // -------------------------------------------------------------------------
    // 6. PhotoLibraryStore backwards compatibility, corrupt enums & CopySettingsMask
    // -------------------------------------------------------------------------

    fun testPhotoLibraryStoreLegacyV1No120KeysAndCorruptEnums() {
        val context = instrumentation.targetContext
        val dir = File(context.cacheDir, "legacy-corrupt-${System.nanoTime()}").apply { mkdirs() }
        try {
            // load() drops file:// entries whose target is unreadable, so the fixture must be real files.
            val legacyJpg = File(dir, "IMG_0001.JPG").apply { writeBytes(ByteArray(8)) }
            val legacyDng = File(dir, "IMG_0002.DNG").apply { writeBytes(ByteArray(8)) }
            val catalog = File(dir, "photo-library-v1.json")
            catalog.writeText(
                """
                {
                  "version": 1,
                  "photos": [
                    {
                      "id": "legacy-minimal",
                      "uri": "file://${legacyJpg.absolutePath}",
                      "displayName": "IMG_0001.JPG",
                      "isRaw": false,
                      "addedAt": 1000,
                      "edited": false,
                      "recipe": {
                        "filmToken": "fuji-400h",
                        "intensity": 100
                      }
                    },
                    {
                      "id": "corrupt-enums",
                      "uri": "file://${legacyDng.absolutePath}",
                      "displayName": "IMG_0002.DNG",
                      "isRaw": true,
                      "addedAt": 2000,
                      "edited": true,
                      "recipe": {
                        "filmToken": "portra-400",
                        "intensity": 110,
                        "grain": {
                          "enabled": true,
                          "identifier": "g1",
                          "intensity": 75,
                          "format": "UNKNOWN_GRAIN_FORMAT",
                          "manualSize": 1.2,
                          "seed": 42
                        },
                        "post": {
                          "lens": { "profile": "SUMMILUX_50", "f": 2.0, "x": 0.4, "y": 0.6, "dofWidth": 9.0, "catEye": -1.0, "swirl": 2.0 },
                          "curve": "UNKNOWN_CURVE_ENUM",
                          "edgePosition": "UNKNOWN_EDGE_POS",
                          "experimental": {
                            "portrait": {
                              "enabled": true,
                              "smoothMode": "UNKNOWN_SMOOTH",
                              "acne": -50,
                              "texture": 999,
                              "blemishSpots": [ { "x": "not_a_num", "y": 0.5 }, { "x": 0.4, "y": 0.6, "r": 0.02 } ]
                            },
                            "perspective": {
                              "mode": "UNKNOWN_PERSP_MODE",
                              "aspect": "UNKNOWN_ASPECT",
                              "pitch": 999.0,
                              "zoom": -10.0,
                              "panX": 5.0,
                              "cropBox": { "x": -1.0, "y": 2.0, "width": 0.001, "height": 5.0 }
                            },
                            "denoise": {
                              "enabled": true,
                              "model": "UNKNOWN_DENOISE_MODEL",
                              "lumaStrength": 5.0,
                              "chromaStrength": -3.0,
                              "k": -10.0
                            },
                            "superRes": { "enabled": true, "detail": 42.0 },
                            "watermark": { "style": "UNKNOWN_WM", "stripOrientation": "DIAG" },
                            "contactSheet": { "format": "F70MM", "sheetColumns": 99, "sheetVertical": true },
                            "indigoColorMode": "UNKNOWN_INDIGO",
                            "sheetCrop": "UNKNOWN_CROP",
                            "sheetCropFraming": { "x": 5.0, "y": -5.0, "zoom": 99.0, "mode": "UNKNOWN_FRAMING" }
                          }
                        }
                      }
                    }
                  ]
                }
                """.trimIndent(),
            )

            val loaded = PhotoLibraryStore(context, dir).load()
            assertEquals(2, loaded.size)

            val legacy = loaded[0].recipe
            assertEquals("fuji-400h", legacy.filmToken)
            assertNull(legacy.post.lens)
            assertTrue(legacy.post.experimental.isIdentity)

            val corrupt = loaded[1].recipe
            assertEquals(NativeGrain8Geometry.Format.SMALL, corrupt.grain.format)
            assertEquals(ToneCurvePreset.LINEAR, corrupt.post.development.curve)
            assertEquals(EdgePosition.ALL, corrupt.post.edge.position)
            val lens = corrupt.post.lens!!
            assertEquals(2.0f, lens.aperture, 1e-5f)
            assertEquals(0.4f, lens.x, 1e-5f)
            assertEquals(0.6f, lens.y, 1e-5f)
            assertEquals(0.45f, lens.dofWidth, 1e-5f)
            assertEquals(0f, lens.catEye!!, 1e-5f)
            assertEquals(1f, lens.swirl!!, 1e-5f)

            val exp = corrupt.post.experimental
            assertEquals(PortraitSmoothMode.NEUTRAL_GRAY, exp.portrait.smoothMode)
            assertEquals(0, exp.portrait.acne)
            assertEquals(100, exp.portrait.texture)
            assertEquals(1, exp.portrait.blemishSpots.size)
            assertEquals(PerspectiveMode.OFF, exp.perspective.mode)
            assertEquals(PerspectiveAspect.FREE, exp.perspective.aspect)
            assertEquals(45f, exp.perspective.pitch, 1e-5f)
            assertEquals(1f, exp.perspective.zoom, 1e-5f)
            assertEquals(1f, exp.perspective.panX, 1e-5f)
            assertEquals(DenoiseModel.NAFNET, exp.denoise.model)
            assertEquals(1f, exp.denoise.lumaStrength, 1e-5f)
            assertEquals(0f, exp.denoise.chromaStrength, 1e-5f)
            assertEquals(10f, exp.denoise.k, 1e-5f)
            assertEquals(1f, exp.superRes.detail, 1e-5f)
            assertEquals(WatermarkStyle.NONE, exp.watermark.style)
            assertEquals(StripOrientation.AUTO, exp.watermark.stripOrientation)
            assertEquals(SheetFormat.F135, exp.contactSheet.format)
            assertEquals(IndigoColorMode.LINEAR, exp.indigoColorMode)
            assertEquals(SheetCropMode.FREE, exp.sheetCrop)
            assertEquals(1f, exp.sheetCropFraming.x, 1e-5f)
            assertEquals(-1f, exp.sheetCropFraming.y, 1e-5f)
            assertEquals(3f, exp.sheetCropFraming.zoom, 1e-5f)
        } finally {
            dir.deleteRecursively()
        }
    }

    fun testAll10CopySettingsMaskFlagsRoundTrip() {
        val context = instrumentation.targetContext
        val dir = File(context.cacheDir, "copy-mask-10-${System.nanoTime()}").apply { mkdirs() }
        try {
            val src = PhotoRecipe(
                filmToken = "src-film",
                intensity = 150,
                grain = GrainSettings(enabled = true, identifier = "g-src", intensity = 90),
                post = PostEditingSettings(
                    development = PostProcessSettings(exposureEv = 1.25f, contrast = 15),
                    // Must be an edge id shipped by assets/edge-defects/catalog.json;
                    // load() switches off ids this build no longer ships.
                    edge = EdgeDefectSettings(id = "fuitelum1", intensity = 70, position = EdgePosition.TOP, seed = 9L),
                    lens = LensRecipe("ZEISS_BIOTAR", 1.4f, 0.3f, 0.7f, enabled = true, dofWidth = 0.22f),
                    experimental = ExperimentalSettings(
                        portrait = PortraitConfig(enabled = true, smooth = 60, acne = 20),
                        perspective = PerspectiveConfig(mode = PerspectiveMode.MANUAL, pitch = 6f, aspect = PerspectiveAspect.R_16_9),
                        denoise = DenoiseConfig(enabled = true, model = DenoiseModel.NAFNET, lumaStrength = 0.5f),
                        superRes = SuperResConfig(enabled = true, detail = 0.88f),
                        watermark = WatermarkOptions(style = WatermarkStyle.INFO_BAR, caption = "SRC"),
                        contactSheet = ContactSheetOptions(format = SheetFormat.F120, sheetColumns = 6, sheetVertical = true),
                        indigoColorMode = IndigoColorMode.ADOBE_SDR,
                        sheetCrop = SheetCropMode.FIT,
                        sheetCropFraming = SheetCrop(x = 0.3f, y = -0.2f, zoom = 1.5f, mode = SheetCropMode.FIT),
                        sheetVertical = true,
                    ),
                ),
            )
            val dst = PhotoRecipe(
                filmToken = "dst-film",
                intensity = 80,
                grain = GrainSettings(enabled = false),
                post = PostEditingSettings(),
            )

            val allFalse = CopySettingsMask(
                includeFilm = false,
                includeGrain = false,
                includePost = false,
                includeBokeh = false,
                includePortrait = false,
                includePerspective = false,
                includeDenoise = false,
                includeSuperRes = false,
                includeIndigoColorMode = false,
                includeSheetLayout = false,
            )
            check(!allFalse.anySelected)
            check(allFalse.apply(src, dst) == dst) { "All-false CopySettingsMask must preserve dst verbatim" }

            // Toggle each of the 10 flags individually
            val masks = listOf(
                "includeFilm" to allFalse.copy(includeFilm = true),
                "includeGrain" to allFalse.copy(includeGrain = true),
                "includePost" to allFalse.copy(includePost = true),
                "includeBokeh" to allFalse.copy(includeBokeh = true),
                "includePortrait" to allFalse.copy(includePortrait = true),
                "includePerspective" to allFalse.copy(includePerspective = true),
                "includeDenoise" to allFalse.copy(includeDenoise = true),
                "includeSuperRes" to allFalse.copy(includeSuperRes = true),
                "includeIndigoColorMode" to allFalse.copy(includeIndigoColorMode = true),
                "includeSheetLayout" to allFalse.copy(includeSheetLayout = true),
            )
            val persisted = masks.mapIndexed { idx, (name, mask) ->
                check(mask.anySelected) { "$name must set anySelected=true" }
                val applied = mask.apply(src, dst)
                // Verify exact single-module delta
                when (name) {
                    "includeFilm" -> {
                        check(applied.filmToken == src.filmToken && applied.intensity == src.intensity)
                        check(applied.grain == dst.grain && applied.post == dst.post)
                    }
                    "includeGrain" -> {
                        check(applied.grain == src.grain)
                        check(applied.filmToken == dst.filmToken && applied.post == dst.post)
                    }
                    "includePost" -> {
                        check(applied.post.development == src.post.development)
                        check(applied.post.edge == src.post.edge)
                        check(applied.post.experimental.watermark == src.post.experimental.watermark)
                        check(applied.post.lens == dst.post.lens)
                    }
                    "includeBokeh" -> {
                        check(applied.post.lens == src.post.lens)
                        check(applied.post.experimental == dst.post.experimental)
                    }
                    "includePortrait" -> {
                        check(applied.post.experimental.portrait == src.post.experimental.portrait)
                        check(applied.post.experimental.perspective == dst.post.experimental.perspective)
                    }
                    "includePerspective" -> {
                        check(applied.post.experimental.perspective == src.post.experimental.perspective)
                        check(applied.post.experimental.portrait == dst.post.experimental.portrait)
                    }
                    "includeDenoise" -> {
                        check(applied.post.experimental.denoise == src.post.experimental.denoise)
                        check(applied.post.experimental.superRes == dst.post.experimental.superRes)
                    }
                    "includeSuperRes" -> {
                        check(applied.post.experimental.superRes == src.post.experimental.superRes)
                        check(applied.post.experimental.denoise == dst.post.experimental.denoise)
                    }
                    "includeIndigoColorMode" -> {
                        check(applied.post.experimental.indigoColorMode == src.post.experimental.indigoColorMode)
                        check(applied.post.experimental.sheetCrop == dst.post.experimental.sheetCrop)
                    }
                    "includeSheetLayout" -> {
                        check(applied.post.experimental.contactSheet == src.post.experimental.contactSheet)
                        check(applied.post.experimental.sheetCrop == src.post.experimental.sheetCrop)
                        check(applied.post.experimental.sheetCropFraming == src.post.experimental.sheetCropFraming)
                        check(applied.post.experimental.sheetVertical == src.post.experimental.sheetVertical)
                    }
                }
                val photoFile = File(dir, "m-$idx.dng").apply { writeBytes(ByteArray(8)) }
                LibraryPhoto("m-$idx", "file://${photoFile.absolutePath}", "m-$idx.dng", true, 100L + idx, true, applied)
            }

            // Full PhotoLibraryStore save/load round-trip across all 10 masked recipes
            val store = PhotoLibraryStore(context, dir)
            store.load()
            store.save(persisted)
            val reloaded = PhotoLibraryStore(context, dir).load()
            check(reloaded.size == 10)
            for (i in persisted.indices) {
                check(reloaded[i].recipe == persisted[i].recipe) {
                    "Round-trip mismatch for ${masks[i].first}: ${reloaded[i].recipe} != ${persisted[i].recipe}"
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
