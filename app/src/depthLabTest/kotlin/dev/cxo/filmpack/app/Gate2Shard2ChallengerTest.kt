package dev.cxo.filmpack.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.indigo.DngTagParser
import dev.cxo.filmpack.app.models.ResolvedModel
import dev.cxo.filmpack.app.perspective.PerspectiveEngine
import dev.cxo.filmpack.app.portrait.PortraitAnalyzer
import dev.cxo.filmpack.app.portrait.PortraitDetectionHooks
import dev.cxo.filmpack.app.portrait.PortraitFaceGeometry
import dev.cxo.filmpack.app.portrait.PortraitGpuEngine
import dev.cxo.filmpack.app.portrait.PortraitWarpSolver
import dev.cxo.filmpack.app.post.PostEditingSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException as JavaCancellationException
import kotlinx.coroutines.CancellationException as CoroutineCancellationException

/**
 * Gate 2 Empirical Challenger (Shard 2):
 * Granular boundary, failure-path, cancellation, and Indigo DNG probes.
 */
@Suppress("DEPRECATION")
class Gate2Shard2ChallengerTest : InstrumentationTestCase() {

    private fun makeSkinBitmap(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (y in 0 until h) {
            for (x in 0 until w) {
                bmp.setPixel(x, y, Color.rgb(200, 148, 120))
            }
        }
        return bmp
    }

    private fun canonicalHooks(aspect: Float = 1f): PortraitDetectionHooks = object : PortraitDetectionHooks {
        override fun resolveModel(context: Context, modelId: String): ResolvedModel? = null
        override fun detectFacesAosp(previewBitmap: Bitmap, maxFaces: Int): List<PortraitFaceGeometry> =
            listOf(PortraitAnalyzer.synthesizeCanonicalFace(0.5f, 0.45f, 0.20f, aspect))
    }

    private fun assertRethrowsBothCancellations(label: String, block: (cancelled: () -> Boolean) -> Unit) {
        for (kind in listOf("true_flag", "kotlinx", "java_util")) {
            ExperimentalLab.facade.takeRecentDiagnostics()
            ExperimentalDiagnostic.collector.clear()
            var caught = false
            try {
                block {
                    when (kind) {
                        "kotlinx" -> throw CoroutineCancellationException("probe kotlinx cancel")
                        "java_util" -> throw JavaCancellationException("probe java cancel")
                        else -> true
                    }
                }
            } catch (t: Throwable) {
                if (t is CoroutineCancellationException || t is JavaCancellationException) {
                    caught = true
                } else {
                    fail("$label ($kind) threw non-cancellation ${t::class.java.name}: ${t.message}")
                }
            }
            assertTrue("$label ($kind) did not propagate CancellationException", caught)
            val recorded = ExperimentalDiagnostic.collector.drain()
            assertTrue(
                "$label ($kind) recorded false diagnostics on cancellation: $recorded",
                recorded.isEmpty(),
            )
        }
    }

    // ========================================================================
    // 1. PortraitRetouch Boundary Probes
    // ========================================================================

    fun testPortraitOutOfBoundsNegativeAndOver64BlemishSpots() {
        val context = instrumentation.targetContext
        PortraitAnalyzer.clearCache()
        val w = 160
        val h = 160
        val bmp = makeSkinBitmap(w, h)
        try {
            val p0x = (0.20f * w).toInt()
            val p0y = (0.20f * h).toInt()
            val p65x = (0.80f * w).toInt()
            val p65y = (0.80f * h).toInt()
            for (dy in -2..2) for (dx in -2..2) {
                bmp.setPixel(p0x + dx, p0y + dy, Color.rgb(250, 20, 20))
                bmp.setPixel(p65x + dx, p65y + dy, Color.rgb(250, 20, 20))
            }

            val spots = ArrayList<BlemishSpot>(70)
            spots += BlemishSpot(0.20f, 0.20f, 0.025f, id = "valid0")
            spots += BlemishSpot(-0.5f, 1.8f, -0.2f, id = "oobNeg")
            for (i in 2 until 64) {
                spots += BlemishSpot(0.10f + (i % 5) * 0.01f, 0.85f, 0.005f, id = "pad$i")
            }
            for (i in 64 until 70) {
                spots += BlemishSpot(0.80f, 0.80f, 0.025f, id = "overCap$i")
            }

            val cfg = PortraitConfig(enabled = true, blemishSpots = spots)
            val gpuSpots = PortraitWarpSolver.buildBlemishSpots(cfg, w, h)
            assertEquals(64, gpuSpots.size)
            assertTrue(gpuSpots[1].centerX in 0f..1f && gpuSpots[1].centerY in 0f..1f)
            assertTrue(gpuSpots[1].radius >= 0.003f)

            val res = PortraitGpuEngine.processBitmap(
                context = context,
                bitmap = bmp,
                config = cfg,
                hooks = object : PortraitDetectionHooks {
                    override fun resolveModel(context: Context, modelId: String): ResolvedModel? = null
                    override fun detectFacesAosp(previewBitmap: Bitmap, maxFaces: Int): List<PortraitFaceGeometry> = emptyList()
                },
            )
            try {
                val healed0 = res.value.getPixel(p0x, p0y)
                assertTrue("Spot #0 should heal, red=${Color.red(healed0)}", Color.red(healed0) < 225)
                val untouched65 = res.value.getPixel(p65x, p65y)
                assertTrue("Spot #65 beyond 64 cap should be ignored, red=${Color.red(untouched65)}", Color.red(untouched65) >= 240)
            } finally {
                if (res.value !== bmp && !res.value.isRecycled) res.value.recycle()
            }
        } finally {
            bmp.recycle()
        }
    }

    fun testPortraitNanBlemishSpotConfigClamping() {
        val cfg = PortraitConfig(
            enabled = true,
            blemishSpots = listOf(
                BlemishSpot(Float.NaN, 0.5f, 0.02f),
                BlemishSpot(0.5f, Float.NaN, 0.02f),
                BlemishSpot(0.5f, 0.5f, Float.NaN),
                BlemishSpot(0.5f, 0.5f, Float.POSITIVE_INFINITY),
            ),
        )
        val clamped = cfg.clamped()
        for (sp in clamped.blemishSpots) {
            assertTrue("PortraitConfig.clamped() leaked non-finite x=${sp.x}", sp.x.isFinite())
            assertTrue("PortraitConfig.clamped() leaked non-finite y=${sp.y}", sp.y.isFinite())
            assertTrue("PortraitConfig.clamped() leaked non-finite radius=${sp.radius}", sp.radius.isFinite())
        }
    }

    fun testPortraitNanAndInfinityBlemishSpotEngineExecution() {
        val context = instrumentation.targetContext
        PortraitAnalyzer.clearCache()
        val cfg = PortraitConfig(
            enabled = true,
            blemishSpots = listOf(
                BlemishSpot(Float.NaN, 0.5f, 0.02f),
                BlemishSpot(0.5f, 0.5f, Float.POSITIVE_INFINITY),
            ),
        )
        val bmp = makeSkinBitmap(64, 64)
        try {
            val hooks = object : PortraitDetectionHooks {
                override fun resolveModel(context: Context, modelId: String): ResolvedModel? = null
                override fun detectFacesAosp(previewBitmap: Bitmap, maxFaces: Int): List<PortraitFaceGeometry> = emptyList()
            }
            val cpuRes = PortraitGpuEngine.processBitmap(
                context = context,
                bitmap = bmp,
                config = cfg,
                hooks = hooks,
                options = PortraitGpuEngine.ExecutionOptions(forceGpuFailure = true),
            )
            if (cpuRes.value !== bmp && !cpuRes.value.isRecycled) cpuRes.value.recycle()
        } finally {
            bmp.recycle()
        }
    }

    fun testPortraitExtremeSkinToneAndAllSlidersAt100() {
        val context = instrumentation.targetContext
        PortraitAnalyzer.clearCache()
        val bmp = makeSkinBitmap(128, 128)
        try {
            val hooks = canonicalHooks(1f)
            val darkRes = PortraitGpuEngine.processBitmap(
                context, bmp, PortraitConfig(enabled = true, skinTone = -100), hooks = hooks,
            )
            val brightRes = PortraitGpuEngine.processBitmap(
                context, bmp, PortraitConfig(enabled = true, skinTone = 100), hooks = hooks,
            )
            try {
                val pDark = darkRes.value.getPixel(64, 64)
                val pOrig = bmp.getPixel(64, 64)
                val pBright = brightRes.value.getPixel(64, 64)
                assertTrue("skinTone=-100 should darken skin (${Color.red(pDark)} < ${Color.red(pOrig)})", Color.red(pDark) < Color.red(pOrig))
                assertTrue("skinTone=+100 should brighten skin (${Color.red(pBright)} > ${Color.red(pOrig)})", Color.red(pBright) > Color.red(pOrig))
            } finally {
                if (darkRes.value !== bmp) darkRes.value.recycle()
                if (brightRes.value !== bmp) brightRes.value.recycle()
            }

            for (mode in PortraitSmoothMode.entries) {
                val allMax = PortraitConfig(
                    enabled = true,
                    acne = 100,
                    freckles = 100,
                    deShine = 100,
                    wrinkles = 100,
                    blemishSpots = listOf(BlemishSpot(0.5f, 0.5f, 0.02f)),
                    darkCircles = 100,
                    smileLines = 100,
                    smoothMode = mode,
                    smooth = 100,
                    texture = 100,
                    skinTone = 100,
                    skinEven = 100,
                    skinRosy = 100,
                    faceSlim = 100,
                    vFace = 100,
                    cheekboneSlim = 100,
                    eyeEnlarge = 100,
                    eyeBrighten = 100,
                    teethWhiten = 100,
                    lipTint = 100,
                    bodySlim = 100,
                    waistSlim = 100,
                    legLengthen = 100,
                    headShrink = 100,
                    limbSlim = 100,
                )
                val maxRes = PortraitGpuEngine.processBitmap(context, bmp, allMax, hooks = hooks)
                try {
                    assertEquals(bmp.width, maxRes.value.width)
                    assertEquals(bmp.height, maxRes.value.height)
                } finally {
                    if (maxRes.value !== bmp) maxRes.value.recycle()
                }
            }
        } finally {
            bmp.recycle()
        }
    }

    fun testPortrait1x1BitmapDimensionProbe() {
        val context = instrumentation.targetContext
        PortraitAnalyzer.clearCache()
        val oddBmp = makeSkinBitmap(1, 1)
        try {
            val oddCfg = PortraitConfig(
                enabled = true,
                acne = 50,
                smooth = 60,
                skinTone = 30,
                blemishSpots = listOf(BlemishSpot(0.5f, 0.5f, 0.02f)),
            )
            val res = PortraitGpuEngine.processBitmap(
                context = context,
                bitmap = oddBmp,
                config = oddCfg,
                hooks = canonicalHooks(1f),
            )
            try {
                assertEquals(1, res.value.width)
                assertEquals(1, res.value.height)
            } finally {
                if (res.value !== oddBmp && !res.value.isRecycled) res.value.recycle()
            }
        } finally {
            oddBmp.recycle()
        }
    }

    fun testPortrait17x19OddDimensionBitmapProbe() {
        val context = instrumentation.targetContext
        PortraitAnalyzer.clearCache()
        val oddBmp = makeSkinBitmap(17, 19)
        try {
            val oddCfg = PortraitConfig(
                enabled = true,
                acne = 50,
                smooth = 60,
                skinTone = 30,
                faceSlim = 40,
                headShrink = 40,
                blemishSpots = listOf(BlemishSpot(0.5f, 0.5f, 0.02f)),
            )
            val res = PortraitGpuEngine.processBitmap(
                context = context,
                bitmap = oddBmp,
                config = oddCfg,
                hooks = canonicalHooks(17f / 19f),
            )
            try {
                assertEquals(17, res.value.width)
                assertEquals(19, res.value.height)
            } finally {
                if (res.value !== oddBmp && !res.value.isRecycled) res.value.recycle()
            }
        } finally {
            oddBmp.recycle()
        }
    }

    fun testPortraitGeometryKeyMatchesEffectiveIdentityOnPerspectiveFallback() {
        val context = instrumentation.targetContext
        PortraitAnalyzer.clearCache()
        val bmp = makeSkinBitmap(128, 128)
        try {
            val extremeDegenerate = PerspectiveConfig(
                mode = PerspectiveMode.MANUAL,
                pitch = 45f,
                yaw = 45f,
                cropBox = NormalizedRect(0f, 0f, 0.05f, 0.05f),
            )
            val checkPlan = PerspectiveEngine.applyPreview(context, bmp, extremeDegenerate)
            try {
                assertEquals(PerspectiveConfig(), checkPlan.value.effectivePerspective)
                assertTrue(checkPlan.diagnostics.any { it.code == DiagnosticCodes.PERSPECTIVE_DEGENERATE_WARP })
                assertEquals(
                    PortraitConfig().geometryKey(bmp.width, bmp.height, PerspectiveConfig()),
                    PortraitConfig().geometryKey(bmp.width, bmp.height, checkPlan.value.effectivePerspective),
                )
            } finally {
                if (checkPlan.value.bitmap !== bmp) checkPlan.value.bitmap.recycle()
            }
        } finally {
            bmp.recycle()
        }
    }

    // ========================================================================
    // 2. CancellationException Propagation Probes (Isolated per component)
    // ========================================================================

    fun testCancellationPropagationPortraitAnalyzerAndGpuEngine() {
        val context = instrumentation.targetContext
        val bmp = makeSkinBitmap(64, 64)
        val portraitCfg = PortraitConfig(enabled = true, smooth = 40, acne = 40, bodySlim = 30)
        try {
            assertRethrowsBothCancellations("PortraitAnalyzer") { cancelled ->
                PortraitAnalyzer.clearCache()
                PortraitAnalyzer.analyze(
                    context = context,
                    bitmap = bmp,
                    config = portraitCfg,
                    geometryKey = portraitCfg.geometryKey(bmp.width, bmp.height),
                    hooks = canonicalHooks(),
                    cancelled = cancelled,
                )
            }
            assertRethrowsBothCancellations("PortraitGpuEngine") { cancelled ->
                PortraitAnalyzer.clearCache()
                PortraitGpuEngine.processBitmap(
                    context = context,
                    bitmap = bmp,
                    config = portraitCfg,
                    hooks = canonicalHooks(),
                    cancelled = cancelled,
                )
            }
        } finally {
            bmp.recycle()
        }
    }

    fun testCancellationPropagationPerspectiveEngineAndDepthFrame() {
        val context = instrumentation.targetContext
        val bmp = makeSkinBitmap(64, 64)
        val perspCfg = PerspectiveConfig(mode = PerspectiveMode.MANUAL, roll = 5f)
        try {
            assertRethrowsBothCancellations("PerspectiveEngine") { cancelled ->
                PerspectiveEngine.applyPreview(
                    context = context,
                    bitmap = bmp,
                    config = perspCfg,
                    cancelled = cancelled,
                )
            }
            assertRethrowsBothCancellations("DepthFrame.inferWithFallback") { cancelled ->
                DepthFrame.inferWithFallback(context, bmp, cancelled = cancelled)
            }
        } finally {
            bmp.recycle()
        }
    }

    fun testCancellationPropagationFacadePortraitPreviewNonInteractive() {
        val context = instrumentation.targetContext
        val bmp = makeSkinBitmap(64, 64)
        val portraitCfg = PortraitConfig(enabled = true, smooth = 40, acne = 40)
        try {
            assertRethrowsBothCancellations("ExperimentalFacadeImpl.applyPortraitPreview(interactive=false)") { cancelled ->
                PortraitAnalyzer.clearCache()
                ExperimentalFacadeImpl.applyPortraitPreview(
                    context = context,
                    bitmap = bmp,
                    config = portraitCfg,
                    interactive = false,
                    cancelled = cancelled,
                )
            }
        } finally {
            bmp.recycle()
        }
    }

    fun testCancellationPropagationFacadePortraitPreviewInteractive() {
        val context = instrumentation.targetContext
        val bmp = makeSkinBitmap(64, 64)
        val portraitCfg = PortraitConfig(enabled = true, smooth = 40, acne = 40)
        try {
            assertRethrowsBothCancellations("ExperimentalFacadeImpl.applyPortraitPreview(interactive=true)") { cancelled ->
                PortraitAnalyzer.clearCache()
                ExperimentalFacadeImpl.applyPortraitPreview(
                    context = context,
                    bitmap = bmp,
                    config = portraitCfg,
                    interactive = true,
                    cancelled = cancelled,
                )
            }
        } finally {
            bmp.recycle()
        }
    }

    fun testCancellationPropagationFacadeRenderPreviewWithRawUri() {
        val context = instrumentation.targetContext
        val bmp = makeSkinBitmap(64, 64)
        val srcFile = File(context.cacheDir, "cancel-probe-r-${System.nanoTime()}.jpg")
        FileOutputStream(srcFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        val srcUri = Uri.fromFile(srcFile)
        try {
            PhotoProcessor(context).use { processor ->
                val film = processor.films.first()
                assertRethrowsBothCancellations("ExperimentalFacadeImpl.renderExperimentalPreview(rawUri!=null)") { cancelled ->
                    ExperimentalFacadeImpl.renderExperimentalPreview(
                        context = context,
                        processor = processor,
                        source = bmp,
                        film = film,
                        progress = {},
                        cancelled = cancelled,
                        intensity = 100,
                        grain = null,
                        rawUri = srcUri,
                        post = PostEditingSettings(),
                        interactive = false,
                    )
                }
            }
        } finally {
            bmp.recycle()
            srcFile.delete()
        }
    }

    fun testCancellationPropagationFacadeExportExperimental() {
        val context = instrumentation.targetContext
        val bmp = makeSkinBitmap(64, 64)
        val srcFile = File(context.cacheDir, "cancel-probe-e-${System.nanoTime()}.jpg")
        val outFile = File(context.cacheDir, "cancel-probe-eo-${System.nanoTime()}.jpg")
        FileOutputStream(srcFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        val srcUri = Uri.fromFile(srcFile)
        val outUri = Uri.fromFile(outFile)
        try {
            PhotoProcessor(context).use { processor ->
                val film = processor.films.first()
                assertRethrowsBothCancellations("ExperimentalFacadeImpl.exportExperimental") { cancelled ->
                    ExperimentalFacadeImpl.exportExperimental(
                        context = context,
                        processor = processor,
                        sourceUri = srcUri,
                        film = film,
                        outputUri = outUri,
                        progress = {},
                        cancelled = cancelled,
                        intensity = 100,
                        grain = null,
                        post = PostEditingSettings(),
                        settings = ExportSettings(),
                        filmName = film.name,
                        filmCategory = film.category,
                        frameNumber = 1,
                    )
                }
            }
        } finally {
            bmp.recycle()
            srcFile.delete()
            outFile.delete()
        }
    }

    // ========================================================================
    // 3. Indigo Linear DNG Tag Parser & Routing Probes
    // ========================================================================

    fun testIndigoMalformedTruncatedCyclicIfdAndInvalidTags() {
        assertNull(DngTagParser.parse(ByteArray(0)))
        assertNull(DngTagParser.parse(ByteArray(16)))
        assertNull(DngTagParser.parse(ByteArray(64)))

        assertNull(DngTagParser.parse(tiffHeader(little = true, ifdOffset = 0L) + ByteArray(32)))
        assertNull(DngTagParser.parse(tiffHeader(little = true, ifdOffset = 999999L) + ByteArray(32)))
        assertNull(DngTagParser.parse(tiffHeader(little = true, ifdOffset = 0xFFFFFFFFL) + ByteArray(32)))

        val truncIfd = ByteArrayOutputStream().apply {
            write(tiffHeader(little = true, ifdOffset = 8L))
            writeU16Le(100)
            write(ByteArray(20))
        }.toByteArray()
        assertNull(DngTagParser.parse(truncIfd))

        val cyclicBytes = buildTiffWithCustomTags(
            ifd0Next = 8L,
            subIfdOffsets = listOf(8L, 0xFFFFL),
            extraEntries = listOf(
                TiffEntrySpec(254, 4, 1, 0L, null),
                TiffEntrySpec(262, 3, 1, 34892L, null),
                TiffEntrySpec(305, 2, 19, 0L, "Project Indigo 1.0\u0000".toByteArray()),
            ),
        )
        val startMs = System.currentTimeMillis()
        val cyclicParsed = DngTagParser.parse(cyclicBytes)
        val elapsedMs = System.currentTimeMillis() - startMs
        assertNotNull("Cyclic IFD offset must not hang or fail valid IFD0", cyclicParsed)
        assertTrue("Cyclic IFD parse took too long: ${elapsedMs}ms", elapsedMs < 1000L)

        val cycFile = File(instrumentation.targetContext.cacheDir, "cyclic-indigo-${System.nanoTime()}.dng")
        val cycOut = File(instrumentation.targetContext.cacheDir, "cyclic-indigo-out-${System.nanoTime()}.rgb16")
        try {
            cycFile.writeBytes(cyclicBytes)
            val t0 = System.currentTimeMillis()
            val nativeRes = NativeRawBridge.decodeIndigoLinearDng(
                cycFile.absolutePath, cycOut.absolutePath, RawCancellationProbe { false },
            )
            assertNull("Incomplete cyclic DNG should safely return null", nativeRes)
            assertTrue("Native cyclic IFD probe took too long", System.currentTimeMillis() - t0 < 2000L)
        } finally {
            cycFile.delete()
            cycOut.delete()
        }

        val bad52543Count21 = lePayload { putInt(21); putInt(0) }
        val bad52544 = lePayload {
            putInt(0); putInt(1)
            putDouble(1.0); putDouble(1.0); putDouble(0.0); putDouble(0.0)
            putInt(1)
            putFloat(1f); putFloat(0f); putFloat(0f); putFloat(0f); putFloat(0f)
            putInt(9)
            putFloat(0.1f); putFloat(1f); putFloat(2f)
        }
        val nanToneCurve = lePayload {
            putFloat(0f); putFloat(0f); putFloat(Float.NaN); putFloat(1f)
        }
        val invalidTagsDng = buildTiffWithCustomTags(
            ifd0Next = 0L,
            subIfdOffsets = emptyList(),
            extraEntries = listOf(
                TiffEntrySpec(254, 4, 1, 0L, null),
                TiffEntrySpec(262, 3, 1, 34892L, null),
                TiffEntrySpec(305, 2, 19, 0L, "Project Indigo 1.0\u0000".toByteArray()),
                TiffEntrySpec(50940, 11, 4, 0L, nanToneCurve),
                TiffEntrySpec(52543, 1, bad52543Count21.size, 0L, bad52543Count21),
                TiffEntrySpec(52544, 1, bad52544.size, 0L, bad52544),
            ),
        )
        val parsedBad = requireNotNull(DngTagParser.parse(invalidTagsDng))
        assertTrue(parsedBad.isIndigo)
        assertNull("NaN 50940 tone curve must be rejected", parsedBad.toneCurve)
        assertTrue("Invalid 52543 table count=21 must yield empty tables", parsedBad.tables.isEmpty())
        assertNull("Invalid 52544 GainMap2 must return null", parsedBad.gainMap)
        assertTrue(
            "Invalid 52543/52544 tags must emit INDIGO_GAINMAP_FALLBACK",
            parsedBad.diagnostics.any { it.code == DiagnosticCodes.INDIGO_GAINMAP_FALLBACK },
        )
    }

    fun testIndigoLosslessJpegMalformedSosBoundsProbe() {
        val badLjpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xC3.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x04, 0x00, 0x04, 0x01, 0x01, 0x11, 0x00,
            0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0xFF.toByte(), 0x01, 0x40, 0x00, 0x00, 0x00,
        )
        val directJpegOut = DngTagParser.LosslessJpeg.decode(badLjpeg)
        assertNull("Malformed SOS ns=255 must return null, not throw ArrayIndexOutOfBoundsException", directJpegOut)
    }

    fun testIndigoNonIndigoBayerDngAppleProRawAndUnknownCameraNefRejection() {
        val context = instrumentation.targetContext

        val bayerDng = buildTiffWithCustomTags(
            ifd0Next = 0L,
            subIfdOffsets = emptyList(),
            extraEntries = listOf(
                TiffEntrySpec(254, 4, 1, 0L, null),
                TiffEntrySpec(256, 4, 1, 16L, null),
                TiffEntrySpec(257, 4, 1, 16L, null),
                TiffEntrySpec(262, 3, 1, 32803L, null),
                TiffEntrySpec(271, 2, 6, 0L, "Canon\u0000".toByteArray()),
            ),
        )
        val parsedBayer = requireNotNull(DngTagParser.parse(bayerDng))
        assertFalse(parsedBayer.isIndigo)
        assertFalse(parsedBayer.needsAdobeRender)

        val dir = File(context.cacheDir, "indigo-routing-${System.nanoTime()}").apply { mkdirs() }
        try {
            val bayerFile = File(dir, "bayer.dng").apply { writeBytes(bayerDng) }
            val outFile = File(dir, "out.rgb16")
            assertNull(
                "Bayer DNG must be rejected by decodeIndigoLinearDng",
                NativeRawBridge.decodeIndigoLinearDng(bayerFile.absolutePath, outFile.absolutePath, RawCancellationProbe { false }),
            )
            RawPhotoStore(context).use { store ->
                assertNull(store.openIndigoLinearDng(Uri.fromFile(bayerFile)))
            }

            val appleDng = buildTiffWithCustomTags(
                ifd0Next = 0L,
                subIfdOffsets = emptyList(),
                extraEntries = listOf(
                    TiffEntrySpec(254, 4, 1, 0L, null),
                    TiffEntrySpec(256, 4, 1, 16L, null),
                    TiffEntrySpec(257, 4, 1, 16L, null),
                    TiffEntrySpec(262, 3, 1, 34892L, null),
                    TiffEntrySpec(271, 2, 6, 0L, "Apple\u0000".toByteArray()),
                    TiffEntrySpec(277, 3, 1, 3L, null),
                ),
            )
            val appleFile = File(dir, "apple.dng").apply { writeBytes(appleDng) }
            assertNull(
                "Apple Linear DNG must return null from decodeIndigoLinearDng",
                NativeRawBridge.decodeIndigoLinearDng(appleFile.absolutePath, outFile.absolutePath, RawCancellationProbe { false }),
            )

            val unknownNef = File(context.cacheDir, "raw-fixtures/unknown-camera.NEF")
            if (unknownNef.isFile) {
                val nefUri = Uri.fromFile(unknownNef)
                assertFalse(ExperimentalLab.facade.isIndigoLinearDng(context, nefUri))
                PhotoProcessor(context).use { processor ->
                    val film = processor.films.single { it.token == "KodakEliteColor400" }
                    val dummyBmp = makeSkinBitmap(32, 32)
                    try {
                        var threw = false
                        try {
                            processor.render(
                                source = dummyBmp,
                                film = film,
                                progress = {},
                                cancelled = { false },
                                rawUri = nefUri,
                                post = PostEditingSettings(
                                    experimental = ExperimentalSettings(
                                        portrait = PortraitConfig(enabled = true, smooth = 40),
                                    ),
                                ),
                            ).recycle()
                        } catch (e: IOException) {
                            threw = e.message?.contains("缺少机身标定") == true
                        }
                        assertTrue("Experimental pipeline must still reject unknown-camera.NEF with 缺少机身标定", threw)
                    } finally {
                        dummyBmp.recycle()
                    }
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    // ========================================================================
    // Helpers for TIFF Construction
    // ========================================================================

    private data class TiffEntrySpec(
        val tag: Int,
        val type: Int,
        val count: Int,
        val inlineValue: Long,
        val payload: ByteArray?,
    )

    private fun ByteArrayOutputStream.writeU16Le(v: Int) {
        write(v and 0xFF)
        write((v ushr 8) and 0xFF)
    }

    private fun ByteArrayOutputStream.writeU32Le(v: Long) {
        write((v and 0xFF).toInt())
        write(((v ushr 8) and 0xFF).toInt())
        write(((v ushr 16) and 0xFF).toInt())
        write(((v ushr 24) and 0xFF).toInt())
    }

    private fun tiffHeader(little: Boolean, ifdOffset: Long): ByteArray {
        val out = ByteArrayOutputStream()
        if (little) {
            out.write('I'.code); out.write('I'.code)
            out.writeU16Le(42)
            out.writeU32Le(ifdOffset)
        } else {
            out.write('M'.code); out.write('M'.code)
            out.write(0); out.write(42)
            out.write(((ifdOffset ushr 24) and 0xFF).toInt())
            out.write(((ifdOffset ushr 16) and 0xFF).toInt())
            out.write(((ifdOffset ushr 8) and 0xFF).toInt())
            out.write((ifdOffset and 0xFF).toInt())
        }
        return out.toByteArray()
    }

    private fun lePayload(block: ByteBuffer.() -> Unit): ByteArray {
        val buf = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        buf.block()
        return buf.array().copyOf(buf.position())
    }

    private fun buildTiffWithCustomTags(
        ifd0Next: Long,
        subIfdOffsets: List<Long>,
        extraEntries: List<TiffEntrySpec>,
    ): ByteArray {
        val allEntries = extraEntries.toMutableList()
        if (subIfdOffsets.isNotEmpty()) {
            if (subIfdOffsets.size == 1) {
                allEntries += TiffEntrySpec(330, 4, 1, subIfdOffsets[0], null)
            } else {
                val subPayload = lePayload { for (o in subIfdOffsets) putInt(o.toInt()) }
                allEntries += TiffEntrySpec(330, 4, subIfdOffsets.size, 0L, subPayload)
            }
        }
        allEntries.sortBy { it.tag }

        val out = ByteArrayOutputStream()
        out.write(tiffHeader(little = true, ifdOffset = 8L))
        var nextPayloadOffset = 8 + 2 + allEntries.size * 12 + 4
        val resolvedOffsets = LongArray(allEntries.size)
        for (i in allEntries.indices) {
            val p = allEntries[i].payload
            if (p != null && p.size > 4) {
                resolvedOffsets[i] = nextPayloadOffset.toLong()
                nextPayloadOffset += p.size
            } else {
                resolvedOffsets[i] = allEntries[i].inlineValue
            }
        }
        out.writeU16Le(allEntries.size)
        for (i in allEntries.indices) {
            val e = allEntries[i]
            out.writeU16Le(e.tag)
            out.writeU16Le(e.type)
            out.writeU32Le(e.count.toLong())
            if (e.payload != null && e.payload.size <= 4) {
                val inline4 = ByteArray(4)
                e.payload.copyInto(inline4)
                out.write(inline4)
            } else {
                out.writeU32Le(resolvedOffsets[i])
            }
        }
        out.writeU32Le(ifd0Next)
        for (e in allEntries) {
            val p = e.payload
            if (p != null && p.size > 4) {
                out.write(p)
            }
        }
        return out.toByteArray()
    }
}
