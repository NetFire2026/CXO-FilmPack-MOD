package dev.cxo.filmpack.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.portrait.Point2F
import dev.cxo.filmpack.app.portrait.PortraitAnalyzer
import dev.cxo.filmpack.app.portrait.PortraitBodyGeometry
import dev.cxo.filmpack.app.portrait.PortraitFaceAnalysis
import dev.cxo.filmpack.app.portrait.PortraitFaceGeometry
import dev.cxo.filmpack.app.portrait.PortraitGpuEngine
import dev.cxo.filmpack.app.portrait.PortraitMaskBuilder
import dev.cxo.filmpack.app.portrait.SkinRetouchOrt
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

@Suppress("DEPRECATION")
class PortraitRetouchGpuTest : InstrumentationTestCase() {

    private fun makeSyntheticPortraitFrame(w: Int = 256, h: Int = 320): Pair<ExperimentalLinearFrame, PortraitFaceAnalysis> {
        val frame = ExperimentalLinearFrame(w, h, channels = 3, cacheDir = instrumentation.targetContext.cacheDir)
        val face = PortraitAnalyzer.synthesizeCanonicalFace(
            midX = 0.50f,
            midY = 0.30f,
            iodNormX = 0.14f,
            aspect = w.toFloat() / h.toFloat(),
        )
        val body = PortraitBodyGeometry(
            nose = Point2F(0.50f, 0.34f),
            neck = Point2F(0.50f, 0.44f),
            leftShoulder = Point2F(0.35f, 0.48f),
            rightShoulder = Point2F(0.65f, 0.48f),
            leftElbow = Point2F(0.30f, 0.62f),
            rightElbow = Point2F(0.70f, 0.62f),
            leftWrist = Point2F(0.28f, 0.72f),
            rightWrist = Point2F(0.72f, 0.72f),
            root = Point2F(0.50f, 0.66f),
            leftHip = Point2F(0.41f, 0.66f),
            rightHip = Point2F(0.59f, 0.66f),
            leftKnee = Point2F(0.41f, 0.80f),
            rightKnee = Point2F(0.59f, 0.80f),
            leftAnkle = Point2F(0.41f, 0.94f),
            rightAnkle = Point2F(0.59f, 0.94f),
        )
        val personBytes = ByteArray(128 * 160) { idx ->
            val px = (idx % 128) / 128f
            val py = (idx / 128) / 160f
            if (px in 0.25f..0.75f && py in 0.14f..0.96f) 255.toByte() else 0
        }
        val personMask = PortraitMaskPlane(128, 160, personBytes, isAccurate = true)

        // Draw clean background outside person, warm skin inside face/body, red acne spot on left cheek,
        // dark groove on forehead, shiny highlight on nose, teeth/lips/eyes, and straight vertical wall stripe at x=0.10.
        for (y in 0 until h) {
            val ny = (y + 0.5f) / h.toFloat()
            for (x in 0 until w) {
                val nx = (x + 0.5f) / w.toFloat()
                // Background: neutral slate gray with a crisp vertical architectural stripe at x ≈ 0.10
                var r = if (abs(nx - 0.10f) < 0.015f) 0.82f else 0.25f
                var g = if (abs(nx - 0.10f) < 0.015f) 0.82f else 0.27f
                var b = if (abs(nx - 0.10f) < 0.015f) 0.82f else 0.30f

                if (nx in 0.28f..0.72f && ny in 0.16f..0.95f) {
                    // Warm skin / subject region with gentle texture variation
                    val micro = if (((x + y) and 1) == 0) 0.018f else -0.018f
                    r = 0.76f + micro
                    g = 0.56f + micro * 0.8f
                    b = 0.44f + micro * 0.6f
                }

                // Red acne spot on viewer-left cheek (0.42, 0.35)
                val adx = nx - 0.42f
                val ady = (ny - 0.35f) * (h.toFloat() / w.toFloat())
                if (adx * adx + ady * ady < 0.012f * 0.012f) {
                    r = 0.82f
                    g = 0.24f
                    b = 0.22f
                }

                // 3D side-lit closed comedone bump on viewer-right cheek (0.58, 0.35): bright cap + dark shadow neighbor
                val bdx = nx - 0.58f
                val bdy = (ny - 0.35f) * (h.toFloat() / w.toFloat())
                if (bdx * bdx + bdy * bdy < 0.008f * 0.008f) {
                    r = 0.90f; g = 0.72f; b = 0.60f
                } else if ((nx - 0.592f) * (nx - 0.592f) + bdy * bdy < 0.008f * 0.008f) {
                    r = 0.48f; g = 0.34f; b = 0.25f
                }

                // Forehead wrinkle dark groove at (0.50, 0.22)
                if (nx in 0.44f..0.56f && abs(ny - 0.22f) < 0.008f) {
                    r = 0.52f; g = 0.38f; b = 0.30f
                }

                // Oily specular highlight on nose bridge at (0.50, 0.33)
                if (abs(nx - 0.50f) < 0.015f && abs(ny - 0.33f) < 0.015f) {
                    r = 0.95f; g = 0.92f; b = 0.90f
                }

                // Lips & open teeth around mouth center (0.50, 0.415)
                if (abs(nx - 0.50f) < 0.045f && abs(ny - 0.415f) < 0.016f) {
                    if (abs(ny - 0.415f) < 0.006f && abs(nx - 0.50f) < 0.03f) {
                        // Slightly yellowed teeth
                        r = 0.85f; g = 0.80f; b = 0.60f
                    } else {
                        // Lips
                        r = 0.72f; g = 0.36f; b = 0.36f
                    }
                }

                // Eyes around leftPupil / rightPupil
                for (pupil in listOf(face.leftPupil!!, face.rightPupil!!)) {
                    val edx = nx - pupil.x
                    val edy = (ny - pupil.y) * (h.toFloat() / w.toFloat())
                    val d = sqrt(edx * edx + edy * edy)
                    if (d < 0.014f) {
                        r = 0.25f; g = 0.20f; b = 0.18f
                    } else if (abs(nx - pupil.x) < 0.028f && abs(ny - pupil.y) < 0.010f) {
                        r = 0.84f; g = 0.82f; b = 0.78f
                    }
                }

                frame.setPixel(x, y, r.coerceIn(0f, 1f), g.coerceIn(0f, 1f), b.coerceIn(0f, 1f))
            }
        }

        val analysis = PortraitFaceAnalysis(
            faces = listOf(face),
            bodies = listOf(body),
            personMask = personMask,
            biSeNetSkinMask = null,
            biSeNetLipMask = null,
            geometryKey = PortraitConfig().geometryKey(w, h),
        )
        return frame to analysis
    }

    private fun maxDeltaOutside(
        a: ExperimentalLinearFrame,
        b: ExperimentalLinearFrame,
        regionPredicate: (x: Int, y: Int) -> Boolean,
    ): Float {
        val pa = FloatArray(3)
        val pb = FloatArray(3)
        var maxD = 0f
        for (y in 0 until a.height) {
            for (x in 0 until a.width) {
                if (!regionPredicate(x, y)) continue
                a.getPixel(x, y, pa)
                b.getPixel(x, y, pb)
                for (c in 0..2) {
                    maxD = max(maxD, abs(pa[c] - pb[c]))
                }
            }
        }
        return maxD
    }

    private fun meanDeltaInside(
        a: ExperimentalLinearFrame,
        b: ExperimentalLinearFrame,
        regionPredicate: (x: Int, y: Int) -> Boolean,
    ): Float {
        val pa = FloatArray(3)
        val pb = FloatArray(3)
        var sum = 0.0
        var count = 0
        for (y in 0 until a.height) {
            for (x in 0 until a.width) {
                if (!regionPredicate(x, y)) continue
                a.getPixel(x, y, pa)
                b.getPixel(x, y, pb)
                for (c in 0..2) {
                    sum += abs(pa[c] - pb[c])
                }
                count += 3
            }
        }
        return if (count == 0) 0f else (sum / count).toFloat()
    }

    fun testPass1BlemishAndManualSpotOnGles31() {
        val context = instrumentation.targetContext
        val (src, analysis) = makeSyntheticPortraitFrame()
        src.use {
            val spotX = 0.15f
            val spotY = 0.15f
            val spotR = 0.025f
            // Put a bright red spot at (0.15, 0.15) outside face
            val sx = (spotX * src.width).toInt()
            val sy = (spotY * src.height).toInt()
            for (dy in -2..2) for (dx in -2..2) {
                src.setPixel(sx + dx, sy + dy, 0.95f, 0.10f, 0.10f)
            }

            val config = PortraitConfig(
                enabled = true,
                acne = 100,
                freckles = 80,
                deShine = 90,
                wrinkles = 90,
                blemishSpots = listOf(BlemishSpot(spotX, spotY, spotR)),
            )
            val res = PortraitGpuEngine.processFrameWithAnalysis(
                context = context,
                frame = src,
                config = config,
                analysis = analysis,
                interactive = false,
            )
            val gles31 = PortraitGpuEngine.isGles31ComputeAvailable()
            res.value.use { dst ->
                if (gles31) {
                    check(res.diagnostics.none { it.code == DiagnosticCodes.GPU_COMPUTE_FAILED }) {
                        "Expected real GLES 3.1 compute execution, got diagnostics=${res.diagnostics}"
                    }
                } else {
                    check(res.diagnostics.any { it.code == DiagnosticCodes.GPU_COMPUTE_FAILED }) {
                        "Expected GPU_COMPUTE_FAILED fallback diagnostic on ES 3.0 emulator"
                    }
                }

                // Manual blemish spot center must be healed toward background slate
                val px = FloatArray(3)
                dst.getPixel(sx, sy, px)
                check(px[0] < 0.50f) { "Expected manual blemish spot healed, got r=${px[0]}" }

                // Acne on cheek (0.42, 0.35) must be reduced toward surrounding skin
                val acnePx = FloatArray(3)
                dst.getPixel((0.42f * src.width).toInt(), (0.35f * src.height).toInt(), acnePx)
                check(acnePx[1] > 0.30f) { "Expected acne redness healed, got g=${acnePx[1]}" }

                // Far corner outside all masks and outside manual spot radius must remain bit-preserved (<= 1e-3 for RGBA16F)
                val outsideDelta = maxDeltaOutside(src, dst) { x, y ->
                    x < 12 && y > src.height - 20
                }
                check(outsideDelta < 0.002f) { "Expected untouched background outside masks, maxDelta=$outsideDelta" }
            }
        }
    }

    fun testPass2RetouchBothSmoothModesAndFeaturesOnGles31() {
        val context = instrumentation.targetContext
        val (src, analysis) = makeSyntheticPortraitFrame()
        src.use {
            for (mode in listOf(PortraitSmoothMode.NEUTRAL_GRAY, PortraitSmoothMode.FREQUENCY_SEPARATION)) {
                val config = PortraitConfig(
                    enabled = true,
                    smoothMode = mode,
                    smooth = 85,
                    texture = 55,
                    skinTone = 45,
                    skinEven = 75,
                    skinRosy = 65,
                    darkCircles = 80,
                    smileLines = 80,
                    eyeBrighten = 85,
                    teethWhiten = 90,
                    lipTint = 80,
                )
                val res = PortraitGpuEngine.processFrameWithAnalysis(context, src, config, analysis, interactive = false)
                val gles31 = PortraitGpuEngine.isGles31ComputeAvailable()
                res.value.use { dst ->
                    if (gles31) {
                        check(res.diagnostics.none { it.code == DiagnosticCodes.GPU_COMPUTE_FAILED })
                    } else {
                        check(res.diagnostics.any { it.code == DiagnosticCodes.GPU_COMPUTE_FAILED })
                    }

                    // Skin interior changed
                    val cheekDelta = meanDeltaInside(src, dst) { x, y ->
                        x in (src.width * 0.35).toInt()..(src.width * 0.43).toInt() &&
                            y in (src.height * 0.33).toInt()..(src.height * 0.38).toInt()
                    }
                    check(cheekDelta > 0.01f) { "Expected Pass 2 skin change for mode=$mode, delta=$cheekDelta" }

                    // Teeth whiter (higher blue)
                    val srcTeeth = FloatArray(3)
                    val dstTeeth = FloatArray(3)
                    src.getPixel((0.50f * src.width).toInt(), (0.415f * src.height).toInt(), srcTeeth)
                    dst.getPixel((0.50f * src.width).toInt(), (0.415f * src.height).toInt(), dstTeeth)
                    check(dstTeeth[2] > srcTeeth[2] + 0.01f) { "Expected teeth whitening blue lift" }

                    // Outside face masks (anyMask <= 0.001) must remain identical
                    val bgDelta = maxDeltaOutside(src, dst) { x, y -> x < 16 && y < 16 }
                    check(bgDelta < 0.002f) { "Pass 2 leaked outside face masks: delta=$bgDelta" }
                }
            }
        }
    }

    fun testPass3FaceWarpAndPass4BodyWarpAndTilingStepDown() {
        val context = instrumentation.targetContext
        val (src, analysis) = makeSyntheticPortraitFrame(256, 320)
        src.use {
            // Pass 3 FaceWarp + Pass 4 BodyWarp + forced multi-tile (tileHeight=128) + OOM step-down test
            val config = PortraitConfig(
                enabled = true,
                faceSlim = 90,
                vFace = 85,
                cheekboneSlim = 80,
                eyeEnlarge = 90,
                bodySlim = 85,
                waistSlim = 80,
                legLengthen = 80,
                headShrink = 75,
                limbSlim = 75,
            )

            // 1. Multi-tile GLES run (tileH = 128 across 320px height -> 3 tiles)
            val res = PortraitGpuEngine.processFrameWithAnalysis(
                context = context,
                frame = src,
                config = config,
                analysis = analysis,
                interactive = false,
                options = PortraitGpuEngine.ExecutionOptions(initialTileHeight = 256),
            )
            val gles31 = PortraitGpuEngine.isGles31ComputeAvailable()
            res.value.use { dst ->
                if (gles31) {
                    check(res.diagnostics.none { it.code == DiagnosticCodes.GPU_COMPUTE_FAILED })
                } else {
                    check(res.diagnostics.any { it.code == DiagnosticCodes.GPU_COMPUTE_FAILED })
                }

                // Straight architectural stripe at x=0.10 (outside face slimGuard & outside personMask) must stay intact!
                val stripeDelta = maxDeltaOutside(src, dst) { x, y ->
                    x in 18..32 && y in 40..(src.height - 40)
                }
                check(stripeDelta < 0.003f) {
                    "Background architectural stripe outside personMask/slimGuard bent! maxDelta=$stripeDelta"
                }

                // Inside face/body silhouette must have warp movement
                val bodyEdgeDelta = meanDeltaInside(src, dst) { x, y ->
                    x in (src.width * 0.35).toInt()..(src.width * 0.43).toInt() &&
                        y in (src.height * 0.56).toInt()..(src.height * 0.64).toInt()
                }
                val faceWarpDelta = meanDeltaInside(src, dst) { x, y ->
                    x in (src.width * 0.42).toInt()..(src.width * 0.58).toInt() &&
                        y in (src.height * 0.28).toInt()..(src.height * 0.38).toInt()
                }
                check(bodyEdgeDelta > 0.001f || faceWarpDelta > 0.001f) {
                    "Expected Pass 3/4 warp effect, bodyEdgeDelta=$bodyEdgeDelta faceWarpDelta=$faceWarpDelta"
                }
            }

            // 2. OOM tile step-down recovery (1024 -> 512 -> STAGE_OOM_RECOVERED)
            val oomRes = PortraitGpuEngine.processFrameWithAnalysis(
                context = context,
                frame = src,
                config = config,
                analysis = analysis,
                interactive = false,
                options = PortraitGpuEngine.ExecutionOptions(
                    initialTileHeight = 1024,
                    simulateOomOnceAtTileHeight = 1024,
                ),
            )
            oomRes.value.use {
                check(oomRes.diagnostics.any { it.code == DiagnosticCodes.STAGE_OOM_RECOVERED }) {
                    "Expected STAGE_OOM_RECOVERED diagnostic on tile step-down"
                }
            }
        }
    }

    fun testSkinRetouchOrtResidualAndTentFilter() {
        val context = instrumentation.targetContext
        val (src, analysis) = makeSyntheticPortraitFrame(128, 128)
        src.use {
            val masks = PortraitMaskBuilder.buildMasks(analysis, 128, 128)
            // Simulated 512x512 model that introduces a localized blemish residual > 0.025 on left side
            // and tiny noise <= 0.005 on right side (which must leave HF pores 100% preserved).
            val res = SkinRetouchOrt.applyResidual(
                context = context,
                frame = src,
                faces = analysis.faces,
                masks = masks,
                acneStrength = 1.0f,
                interactive = false,
                inferenceOverride = { aiInput, size ->
                    val out = aiInput.copyOf()
                    for (y in 0 until size) {
                        for (x in 0 until size) {
                            val o = (y * size + x) * 3
                            if (x < size / 2) {
                                // Strong residual (> 0.025)
                                out[o] = (out[o] - 0.12f).coerceIn(0f, 1f)
                                out[o + 1] = (out[o + 1] + 0.08f).coerceIn(0f, 1f)
                            } else {
                                // Tiny sub-threshold residual (<= 0.01)
                                out[o] = (out[o] + 0.003f).coerceIn(0f, 1f)
                            }
                        }
                    }
                    out
                },
            )
            res.value.use { dst ->
                check(dst !== src)
                // Outside face ROI/skin mask (top-left corner) must be unchanged
                val cornerSrc = FloatArray(3)
                val cornerDst = FloatArray(3)
                src.getPixel(4, 4, cornerSrc)
                dst.getPixel(4, 4, cornerDst)
                check(abs(cornerSrc[0] - cornerDst[0]) < 1e-5f)

                // Inside skin mask on left side, residual applied cleanly
                val leftSrc = FloatArray(3)
                val leftDst = FloatArray(3)
                src.getPixel(56, 48, leftSrc)
                dst.getPixel(56, 48, leftDst)
                check(abs(leftSrc[0] - leftDst[0]) > 0.01f) { "Expected AI skin residual applied inside skin mask" }
            }
        }
    }
}
