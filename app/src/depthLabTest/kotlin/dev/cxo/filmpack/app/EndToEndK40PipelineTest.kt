package dev.cxo.filmpack.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.indigo.DngProfile
import dev.cxo.filmpack.app.indigo.IndigoDngRenderer
import dev.cxo.filmpack.app.post.EdgeDefectSettings
import dev.cxo.filmpack.app.post.EdgePosition
import dev.cxo.filmpack.app.post.PostEditingSettings
import dev.cxo.filmpack.core.NativeGrain8Geometry
import dev.cxo.filmpack.core.PostProcessSettings
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CancellationException

@Suppress("DEPRECATION")
class EndToEndK40PipelineTest : InstrumentationTestCase() {

    private fun createSyntheticPortraitJpeg(file: File, width: Int = 360, height: Int = 480) {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(45, 58, 72))
        val skin = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(218, 178, 152) }
        c.drawOval(width * 0.25f, height * 0.18f, width * 0.75f, height * 0.62f, skin)
        val highlight = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(250, 235, 200) }
        c.drawCircle(width * 0.15f, height * 0.15f, 18f, highlight)
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 96, it) }
        bmp.recycle()
    }

    fun testEightStageRgbPreviewAndWatermarkExportWithDiagnostics() {
        val context = instrumentation.targetContext
        val dir = File(context.cacheDir, "e2e-rgb-${System.nanoTime()}").apply { mkdirs() }
        val srcFile = File(dir, "portrait.jpg")
        val outFile = File(dir, "exported.jpg")
        createSyntheticPortraitJpeg(srcFile, 360, 480)

        PhotoProcessor(context).use { processor ->
            val grainStore = GrainPackStore(context)
            try {
                val identifiers = grainStore.openInstalled()
                val film = processor.films.first()
                val sourceUri = Uri.fromFile(srcFile)
                val outUri = Uri.fromFile(outFile)

                val grainSettings = GrainSettings(
                    enabled = identifiers.isNotEmpty(),
                    identifier = identifiers.firstOrNull() ?: "",
                    intensity = 70,
                    format = NativeGrain8Geometry.Format.SMALL,
                )
                val grainLayer = if (grainSettings.enabled) {
                    val grainPreview = processor.decodeGrainPreview(sourceUri)
                    try {
                        grainStore.prepare(
                            processor.grainRequest(
                                grainPreview,
                                film,
                                grainSettings.resolve(film, identifiers),
                                grainSettings.format,
                                grainSettings.manualSize,
                                grainSettings.intensity,
                                grainSettings.seed,
                            ),
                        )
                    } finally {
                        grainPreview.bitmap.recycle()
                    }
                } else null

                val post = PostEditingSettings(
                    development = PostProcessSettings(exposureEv = 0.25f, contrast = 10),
                    edge = EdgeDefectSettings(),
                    lens = LensRecipe(
                        profile = "ZEISS_BIOTAR",
                        aperture = 1.4f,
                        x = 0.5f,
                        y = 0.4f,
                        enabled = true,
                        dofWidth = 0.18f,
                        swirl = 0.75f,
                    ),
                    experimental = ExperimentalSettings(
                        denoise = DenoiseConfig(enabled = true, model = DenoiseModel.DRUNET),
                        perspective = PerspectiveConfig(
                            mode = PerspectiveMode.MANUAL,
                            quarterTurns = 1,
                            aspect = PerspectiveAspect.R_16_9,
                        ),
                        portrait = PortraitConfig(
                            enabled = true,
                            smooth = 45,
                            texture = 70,
                            blemishSpots = listOf(BlemishSpot(0.5f, 0.4f, 0.018f)),
                            bodySlim = if (ExperimentalLab.facade.isModelInstalled(context, "body_pose")) 20 else 0,
                        ),
                        superRes = SuperResConfig(enabled = true, detail = 0.75f),
                    ),
                )

                ExperimentalLab.facade.takeRecentDiagnostics()
                val previewInput = processor.decodePreview(sourceUri, 1280)
                val previewRendered = processor.render(
                    source = previewInput,
                    film = film,
                    progress = {},
                    cancelled = { false },
                    intensity = 100,
                    grain = grainLayer,
                    rawUri = sourceUri,
                    post = post,
                    interactive = false,
                )
                try {
                    // 360x480 rotated 90° -> landscape, cropped to 16:9 -> width > height
                    assertTrue("Expected landscape 16:9 preview, got ${previewRendered.width}x${previewRendered.height}", previewRendered.width > previewRendered.height)
                    val ratio = previewRendered.width.toFloat() / previewRendered.height.toFloat()
                    assertEquals(16f / 9f, ratio, 0.08f)

                    val diags = ExperimentalLab.facade.takeRecentDiagnostics()
                    assertTrue("Expected DENOISE_NON_RAW_SKIPPED diagnostic", diags.any { it.code == "DENOISE_NON_RAW_SKIPPED" })
                } finally {
                    previewRendered.recycle()
                    previewInput.recycle()
                }

                // Full-res export with Watermark + SuperRes attempt
                val exportSettings = ExportSettings(
                    format = ExportFormat.JPEG,
                    jpegQuality = 95,
                    watermark = WatermarkOptions(
                        style = WatermarkStyle.FILM_135,
                        stripOrientation = StripOrientation.HORIZONTAL,
                        caption = "E2E TEST",
                        dateText = "2026.12.16",
                        cameraText = "CXO",
                        exposureText = "f/1.4",
                    ),
                )
                val exportResult = processor.export(
                    sourceUri = sourceUri,
                    film = film,
                    outputUri = outUri,
                    progress = {},
                    cancelled = { false },
                    intensity = 100,
                    grain = grainLayer,
                    post = post,
                    settings = exportSettings,
                    frameNumber = 7,
                )
                assertTrue(outFile.isFile && outFile.length() > 1000L)
                assertTrue(exportResult.width > 0 && exportResult.height > 0)
                if (!ExperimentalLab.facade.isSuperResAvailable(context)) {
                    assertTrue(
                        "Expected SUPERRES_MODEL_MISSING diagnostic when super-res model missing",
                        exportResult.diagnostics.any { it.code == "SUPERRES_MODEL_MISSING" },
                    )
                }
                val exportedBmp = BitmapFactory.decodeFile(outFile.absolutePath)
                assertNotNull(exportedBmp)
                exportedBmp?.recycle()
            } finally {
                grainStore.close()
                dir.deleteRecursively()
            }
        }
    }

    fun testContactSheetBatchExport() {
        val context = instrumentation.targetContext
        val dir = File(context.cacheDir, "e2e-sheet-${System.nanoTime()}").apply { mkdirs() }
        try {
            val sources = (1..3).map { idx ->
                File(dir, "frame_$idx.jpg").also { createSyntheticPortraitJpeg(it, 320, 240) }
            }
            val outDir = File(dir, "out").apply { mkdirs() }
            var createdFile: File? = null
            val dest = BatchPhotoDestination { name, _ ->
                File(outDir, name).also { createdFile = it }.let { Uri.fromFile(it) }
            }

            PhotoProcessor(context).use { processor ->
                val grainStore = GrainPackStore(context)
                try {
                    val ids = grainStore.openInstalled()
                    val film = processor.films.first()
                    val sheetExportSettings = ExportSettings(
                        format = ExportFormat.JPEG,
                        jpegQuality = 92,
                        contactSheet = ContactSheetOptions(format = SheetFormat.F135, sheetColumns = 3, sheetVertical = false),
                        contactSheetMode = true,
                    )
                    val items = sources.mapIndexed { i, f ->
                        BatchPhotoItem(
                            uri = Uri.fromFile(f),
                            settings = BatchPhotoSettings(
                                film = film,
                                intensity = 100,
                                grain = GrainSettings(),
                                post = PostEditingSettings(
                                    experimental = ExperimentalSettings(
                                        sheetCrop = if (i == 0) SheetCropMode.FIT else SheetCropMode.FREE,
                                        sheetVertical = i == 1,
                                    ),
                                ),
                                export = sheetExportSettings,
                            ),
                            displayName = f.name,
                        )
                    }
                    val result = BatchPhotoExporter(context, processor, grainStore, ids)
                        .runItems(items, dest, {}, { false })
                    assertFalse(result.cancelled)
                    assertEquals(0, result.failures.size)
                    assertEquals(3, result.succeeded)
                    val out = requireNotNull(createdFile)
                    assertTrue("Contact sheet output must exist and be non-empty", out.isFile && out.length() > 2000L)
                    val bmp = BitmapFactory.decodeFile(out.absolutePath)
                    assertNotNull(bmp)
                    assertTrue((bmp?.width ?: 0) > (bmp?.height ?: 0))
                    bmp?.recycle()
                } finally {
                    grainStore.close()
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    fun testIndigoModesAndCancellationCleanup() {
        val context = instrumentation.targetContext
        val dir = File(context.cacheDir, "e2e-indigo-${System.nanoTime()}").apply { mkdirs() }
        try {
            // Verify Indigo LINEAR vs ADOBE_SDR rendering path difference over ExperimentalLinearFrame
            val w = 32
            val h = 32
            val frameLinear = ExperimentalLinearFrame(w, h, 3, cacheDir = dir)
            val row = FloatArray(w * 3) { idx ->
                when (idx % 3) {
                    0 -> 0.50f
                    1 -> 0.30f
                    else -> 0.20f
                }
            }
            for (y in 0 until h) frameLinear.writeRow(y, row)

            // Synthetic RGBTable LUT that boosts red / tones highlights when ADOBE_SDR is selected
            val div = 2
            val lutData = FloatArray(div * div * div * 3)
            for (b in 0 until div) for (g in 0 until div) for (r in 0 until div) {
                val base = ((b * div + g) * div + r) * 3
                lutData[base] = (r * 0.85f).coerceIn(0f, 1f)
                lutData[base + 1] = (g * 0.65f).coerceIn(0f, 1f)
                lutData[base + 2] = (b * 0.55f).coerceIn(0f, 1f)
            }
            val profile = DngProfile(
                isIndigo = true,
                hasSupportedRawIfd = true,
                tables = listOf(
                    DngProfile.RgbTable(
                        name = "",
                        divisions = div,
                        gamma = 0,
                        primaries = 0,
                        extendsGamut = false,
                        data = lutData,
                    ),
                ),
            )
            val resLinear = IndigoDngRenderer.render(frameLinear, profile, IndigoColorMode.LINEAR, cacheDir = dir)
            val frameSdrIn = ExperimentalLinearFrame(w, h, 3, cacheDir = dir)
            for (y in 0 until h) frameSdrIn.writeRow(y, row)
            val resSdr = IndigoDngRenderer.render(frameSdrIn, profile, IndigoColorMode.ADOBE_SDR, cacheDir = dir)
            val outLin = FloatArray(w * 3)
            val outSdr = FloatArray(w * 3)
            resLinear.value.readRow(0, outLin)
            resSdr.value.readRow(0, outSdr)
            var maxDiff = 0f
            for (i in outLin.indices) maxDiff = maxOf(maxDiff, kotlin.math.abs(outLin[i] - outSdr[i]))
            assertTrue("Indigo LINEAR and ADOBE_SDR modes must produce distinct outputs, diff=$maxDiff", maxDiff > 0.01f)
            resLinear.value.close()
            resSdr.value.close()

            // Verify cancellation removes partial export output and throws CancellationException
            val src = File(dir, "cancel_src.jpg").also { createSyntheticPortraitJpeg(it, 200, 200) }
            val out = File(dir, "cancel_out.jpg")
            PhotoProcessor(context).use { processor ->
                var threw = false
                try {
                    processor.export(
                        sourceUri = Uri.fromFile(src),
                        film = processor.films.first(),
                        outputUri = Uri.fromFile(out),
                        progress = {},
                        cancelled = { true },
                        post = PostEditingSettings(
                            experimental = ExperimentalSettings(perspective = PerspectiveConfig(quarterTurns = 1)),
                        ),
                    )
                } catch (_: CancellationException) {
                    threw = true
                }
                assertTrue("Expected CancellationException on cancelled export", threw)
                assertFalse("Cancelled export must delete output file", out.exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    fun testOptionalDeviceFixturesRawProRawHeicIfPresent() {
        val context = instrumentation.targetContext
        val dir = File(context.cacheDir, "e2e-fixtures-${System.nanoTime()}").apply { mkdirs() }
        try {
            val candidates = listOf(
                "/data/local/tmp/P1035087.RW2",
                "/data/local/tmp/IMG_3046.DNG",
                "/data/local/tmp/IMG_7515.HEIC",
            ).map { File(it) }.filter { it.isFile && it.canRead() }
            if (candidates.isEmpty()) return

            PhotoProcessor(context).use { processor ->
                val film = processor.films.first()
                for (fixture in candidates) {
                    val uri = Uri.fromFile(fixture)
                    val previewInput = try {
                        processor.decodePreview(uri, 1024)
                    } catch (e: java.io.IOException) {
                        if (fixture.extension.equals("HEIC", ignoreCase = true) &&
                            e.message?.contains("HEIC") == true
                        ) {
                            // Some AVD images lack hardware HEVC 10-bit ImageDecoder support
                            continue
                        }
                        throw e
                    }
                    val post = PostEditingSettings(
                        lens = LensRecipe("SUMMILUX_50", 1.8f, 0.5f, 0.5f, enabled = true),
                        experimental = ExperimentalSettings(
                            denoise = DenoiseConfig(enabled = true, model = DenoiseModel.DRUNET),
                            perspective = PerspectiveConfig(mode = PerspectiveMode.MANUAL, straighten = 1.5f),
                            portrait = PortraitConfig(enabled = true, smooth = 25),
                        ),
                    )
                    val rendered = processor.render(
                        source = previewInput,
                        film = film,
                        progress = {},
                        cancelled = { false },
                        intensity = 100,
                        grain = null,
                        rawUri = uri,
                        post = post,
                        interactive = false,
                    )
                    assertTrue(rendered.width > 100 && rendered.height > 100)
                    rendered.recycle()
                    previewInput.recycle()
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
