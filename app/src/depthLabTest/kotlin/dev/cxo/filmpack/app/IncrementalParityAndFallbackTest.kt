package dev.cxo.filmpack.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.media.ExifInterface
import android.net.Uri
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.util.Base64
import android.view.MotionEvent
import dev.cxo.filmpack.app.perspective.CompositionOverlayView
import dev.cxo.filmpack.app.export.WatermarkInfo
import dev.cxo.filmpack.app.indigo.DngTagParser
import dev.cxo.filmpack.app.perspective.CropBoundsSolver
import dev.cxo.filmpack.app.portrait.PortraitAnalyzer
import dev.cxo.filmpack.app.portrait.PortraitGpuEngine
import dev.cxo.filmpack.app.post.PostEditingSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Date
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Incremental acceptance & parity tests for `orchestrator_gen2`:
 * - Bokeh strip CPU fallback (initial + mid-stream) & GPU_COMPUTE_FAILED diagnostics
 * - Preview vs full-res depth source consistency (XMP GDepth + EXIF orientation + cache isolation + planar fallback)
 * - Composition crop display & export parity (`resolveCompositionCropBox`, `renderPreview`, `export`)
 * - Watermark auto EXIF population + manual override precedence + INFO_BAR export height
 * - Real multi-face portrait, real Indigo Linear DNG roundtrip (LINEAR vs ADOBE_SDR), and proxy.onnx ORT execution
 */
@Suppress("DEPRECATION")
class IncrementalParityAndFallbackTest : InstrumentationTestCase() {

    private fun makeTempDir(prefix: String): File =
        File(instrumentation.targetContext.cacheDir, "$prefix-${System.nanoTime()}").apply { mkdirs() }

    private fun createHighContrastBokehTarget(width: Int, height: Int): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height)
        val cx = width * 0.5f
        val cy = height * 0.25f
        val rFocus = min(width, height) * 0.16f
        for (y in 0 until height) {
            for (x in 0 until width) {
                val dx = x - cx
                val dy = y - cy
                val inFocus = (dx * dx + dy * dy) <= rFocus * rFocus
                pixels[y * width + x] = if (inFocus) {
                    Color.rgb(225, 195, 150)
                } else {
                    // High-frequency 4px checkerboard so bokeh blur produces strong measurable smoothing
                    val checker = ((x / 4) + (y / 4)) and 1
                    if (checker == 0) Color.rgb(235, 235, 240) else Color.rgb(25, 35, 55)
                }
            }
        }
        bmp.setPixels(pixels, 0, width, 0, 0, width, height)
        return bmp
    }

    private fun createCenterFocusDepthPngBytes(width: Int, height: Int, verticalGradient: Boolean = false): ByteArray {
        val depthBmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val px = IntArray(width * height)
        val cx = width * 0.5f
        val cy = height * 0.25f
        val rFocus = min(width, height) * 0.18f
        for (y in 0 until height) {
            for (x in 0 until width) {
                val v = if (verticalGradient) {
                    ((x.toFloat() / max(1, width - 1)) * 255f).roundToInt().coerceIn(0, 255)
                } else {
                    val dx = x - cx
                    val dy = y - cy
                    if (dx * dx + dy * dy <= rFocus * rFocus) 245 else 25
                }
                px[y * width + x] = Color.rgb(v, v, v)
            }
        }
        depthBmp.setPixels(px, 0, width, 0, 0, width, height)
        val pngOut = ByteArrayOutputStream()
        depthBmp.compress(Bitmap.CompressFormat.PNG, 100, pngOut)
        depthBmp.recycle()
        return pngOut.toByteArray()
    }

    private fun injectXmpIntoJpeg(jpegBytes: ByteArray, xmpXml: String): ByteArray {
        // Insert APP1 XMP marker right after SOI (FF D8)
        assertTrue("Expected valid JPEG SOI", jpegBytes.size >= 2 && jpegBytes[0] == 0xFF.toByte() && jpegBytes[1] == 0xD8.toByte())
        val nsHeader = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
        val xmpBody = xmpXml.toByteArray(Charsets.UTF_8)
        val payloadLen = 2 + nsHeader.size + xmpBody.size
        require(payloadLen <= 65535) { "XMP payload too large for single APP1 segment: $payloadLen" }
        val out = ByteArrayOutputStream(jpegBytes.size + payloadLen + 2)
        out.write(0xFF)
        out.write(0xD8)
        out.write(0xFF)
        out.write(0xE1)
        out.write((payloadLen ushr 8) and 0xFF)
        out.write(payloadLen and 0xFF)
        out.write(nsHeader)
        out.write(xmpBody)
        out.write(jpegBytes, 2, jpegBytes.size - 2)
        return out.toByteArray()
    }

    private fun writeJpegWithXmpDepth(
        file: File,
        bmp: Bitmap,
        depthPngBytes: ByteArray,
        orientation: Int = ExifInterface.ORIENTATION_NORMAL,
    ) {
        val rawJpg = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 96, rawJpg)
        val b64 = android.util.Base64.encodeToString(depthPngBytes, android.util.Base64.NO_WRAP)
        val xmp = """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"><rdf:Description GDepth:Format="RangeInverse" GDepth:Data="$b64"/></rdf:RDF></x:xmpmeta>"""
        file.writeBytes(injectXmpIntoJpeg(rawJpg.toByteArray(), xmp))
        if (orientation != ExifInterface.ORIENTATION_NORMAL) {
            val exif = ExifInterface(file.absolutePath)
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            exif.saveAttributes()
        }
    }

    private fun meanAbsRegionDiff(a: Bitmap, b: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int): Double {
        var sum = 0L
        var count = 0L
        for (y in y0 until y1) {
            for (x in x0 until x1) {
                val pa = a.getPixel(x, y)
                val pb = b.getPixel(x, y)
                sum += abs(Color.red(pa) - Color.red(pb)) +
                    abs(Color.green(pa) - Color.green(pb)) +
                    abs(Color.blue(pa) - Color.blue(pb))
                count += 3L
            }
        }
        return if (count > 0L) sum.toDouble() / count.toDouble() else 0.0
    }

    private fun regionMeanLuma(bmp: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int): Double {
        var sum = 0.0
        var count = 0L
        for (y in y0 until y1) {
            for (x in x0 until x1) {
                val p = bmp.getPixel(x, y)
                sum += 0.2126 * Color.red(p) + 0.7152 * Color.green(p) + 0.0722 * Color.blue(p)
                count++
            }
        }
        return if (count > 0L) sum / count.toDouble() else 0.0
    }

    // -------------------------------------------------------------------------
    // 1. Bokeh strip CPU fallback (initial + mid-stream)
    // -------------------------------------------------------------------------

    fun testBokehStripForcedGpuFailureCpuFallbackAndDiagnostics() {
        val context = instrumentation.targetContext
        val dir = makeTempDir("bokeh-cpu-fb")
        val srcFile = File(dir, "src.jpg")
        val outFallback = File(dir, "out_bokeh_cpu.jpg")
        val outControl = File(dir, "out_control.jpg")
        val bmp = createHighContrastBokehTarget(320, 240)
        try {
            writeJpegWithXmpDepth(srcFile, bmp, createCenterFocusDepthPngBytes(320, 240))
            val srcUri = Uri.fromFile(srcFile)
            val recipe = LensRecipe(
                profile = "ZEISS_BIOTAR",
                aperture = 1.4f,
                x = 0.5f,
                y = 0.25f,
                enabled = true,
                dofWidth = 0.05f,
            )

            PhotoProcessor(context).use { processor ->
                val film = processor.films.first()
                // Unblurred control export
                processor.export(
                    sourceUri = srcUri,
                    film = film,
                    outputUri = Uri.fromFile(outControl),
                    progress = {},
                    cancelled = { false },
                    intensity = 100,
                    post = PostEditingSettings(),
                    settings = ExportSettings(format = ExportFormat.JPEG, jpegQuality = 95),
                )

                ExperimentalLab.facade.takeRecentDiagnostics()
                LensPort.forceGpuFailureForTest = true
                try {
                    val res = processor.export(
                        sourceUri = srcUri,
                        film = film,
                        outputUri = Uri.fromFile(outFallback),
                        progress = {},
                        cancelled = { false },
                        intensity = 100,
                        post = PostEditingSettings(lens = recipe),
                        settings = ExportSettings(format = ExportFormat.JPEG, jpegQuality = 95),
                    )
                    assertTrue("Fallback export output missing", outFallback.isFile && outFallback.length() > 500L)
                    assertEquals(320, res.width)
                    assertEquals(240, res.height)

                    val diags = ExperimentalLab.facade.takeRecentDiagnostics()
                    assertTrue(
                        "Expected GPU_COMPUTE_FAILED diagnostic, got $diags",
                        diags.any { it.code == DiagnosticCodes.GPU_COMPUTE_FAILED },
                    )

                    val fbBmp = requireNotNull(BitmapFactory.decodeFile(outFallback.absolutePath))
                    val ctrlBmp = requireNotNull(BitmapFactory.decodeFile(outControl.absolutePath))
                    try {
                        assertEquals(320, fbBmp.width)
                        assertEquals(240, fbBmp.height)
                        // Out-of-focus background region must be visibly blurred compared to unblurred control
                        val bgDiff = meanAbsRegionDiff(fbBmp, ctrlBmp, 0, 120, 120, 240)
                        assertTrue("Expected CPU fallback bokeh to blur background (diff=$bgDiff)", bgDiff > 10.0)
                        val luma = regionMeanLuma(fbBmp, 0, 0, 320, 240)
                        assertTrue("Expected non-black output (luma=$luma)", luma > 25.0)
                    } finally {
                        fbBmp.recycle()
                        ctrlBmp.recycle()
                    }
                } finally {
                    LensPort.forceGpuFailureForTest = false
                }
            }
        } finally {
            bmp.recycle()
            dir.deleteRecursively()
        }
    }

    fun testBokehStripMidStreamGpuFailureCpuFallbackSeamless() {
        val context = instrumentation.targetContext
        val dir = makeTempDir("bokeh-mid-fb")
        val srcFile = File(dir, "tall.jpg")
        val outMid = File(dir, "out_mid.jpg")
        val outCtrl = File(dir, "out_ctrl.jpg")
        val w = 640
        val h = 960 // StripeReader.rows = min(256, max(32, 1_300_000/640)) = 256 -> 4 strips (0, 256, 512, 768)
        val bmp = createHighContrastBokehTarget(w, h)
        try {
            writeJpegWithXmpDepth(srcFile, bmp, createCenterFocusDepthPngBytes(w, h))
            val srcUri = Uri.fromFile(srcFile)
            val recipe = LensRecipe(
                profile = "SUMMILUX_50",
                aperture = 1.4f,
                x = 0.5f,
                y = 0.25f,
                enabled = true,
                dofWidth = 0.05f,
            )

            // 1. Direct StripeReader / LensPort.rows mid-stream failure check
            ExperimentalLab.facade.takeRecentDiagnostics()
            val srcPixels = IntArray(w * h)
            bmp.getPixels(srcPixels, 0, w, 0, 0, w, h)
            val baseReader: (Int, Int, ShortArray) -> Unit = { top, count, dst ->
                for (r in 0 until count) {
                    val rowOff = (top + r) * w
                    val dstOff = r * w * 3
                    for (x in 0 until w) {
                        val px = srcPixels[rowOff + x]
                        dst[dstOff + x * 3] = (Color.red(px) * 257).toShort()
                        dst[dstOff + x * 3 + 1] = (Color.green(px) * 257).toShort()
                        dst[dstOff + x * 3 + 2] = (Color.blue(px) * 257).toShort()
                    }
                }
            }

            LensPort.testGpuFailureHook = { top -> top > 0 }
            try {
                val stripOut = ShortArray(w * 64 * 3)
                var bottomSum = 0L
                var bottomDiff = 0L
                var bottomCount = 0L
                LensPort.rows(
                    context = context,
                    bitmap = bmp,
                    setting = recipe,
                    w = w,
                    h = h,
                    exif = 1,
                    rgb = true,
                    read = baseReader,
                    cancelled = { false },
                    sourceUri = srcUri,
                ).use { rows ->
                    for (top in 0 until h step 64) {
                        val cnt = min(64, h - top)
                        rows.read(top, cnt, stripOut)
                        if (top >= 768) {
                            for (r in 0 until cnt) {
                                val rowOff = (top + r) * w
                                val sOff = r * w * 3
                                for (x in 0 until w) {
                                    val px = srcPixels[rowOff + x]
                                    val rOut = (stripOut[sOff + x * 3].toInt() and 65535) / 257
                                    val gOut = (stripOut[sOff + x * 3 + 1].toInt() and 65535) / 257
                                    val bOut = (stripOut[sOff + x * 3 + 2].toInt() and 65535) / 257
                                    bottomSum += rOut + gOut + bOut
                                    bottomDiff += abs(rOut - Color.red(px)) +
                                        abs(gOut - Color.green(px)) +
                                        abs(bOut - Color.blue(px))
                                    bottomCount += 3L
                                }
                            }
                        }
                    }
                }
                val directDiags = ExperimentalLab.facade.takeRecentDiagnostics()
                assertTrue(
                    "Expected GPU_COMPUTE_FAILED on mid-stream StripeReader failure, got $directDiags",
                    directDiags.any { it.code == DiagnosticCodes.GPU_COMPUTE_FAILED },
                )
                val meanBottomChannel = bottomSum.toDouble() / bottomCount
                val meanBottomDiff = bottomDiff.toDouble() / bottomCount
                assertTrue("Bottom strip must not be black ($meanBottomChannel)", meanBottomChannel > 40.0)
                assertTrue("Bottom strip must be blurred via CPU fallback (diff=$meanBottomDiff)", meanBottomDiff > 10.0)
            } finally {
                LensPort.testGpuFailureHook = null
            }

            // 2. Full PhotoProcessor.export with mid-stream GPU failure hook
            PhotoProcessor(context).use { processor ->
                val film = processor.films.first()
                processor.export(
                    sourceUri = srcUri,
                    film = film,
                    outputUri = Uri.fromFile(outCtrl),
                    progress = {},
                    cancelled = { false },
                    intensity = 100,
                    post = PostEditingSettings(),
                    settings = ExportSettings(format = ExportFormat.JPEG, jpegQuality = 95),
                )

                ExperimentalLab.facade.takeRecentDiagnostics()
                LensPort.testGpuFailureHook = { top -> top > 0 }
                try {
                    val res = processor.export(
                        sourceUri = srcUri,
                        film = film,
                        outputUri = Uri.fromFile(outMid),
                        progress = {},
                        cancelled = { false },
                        intensity = 100,
                        post = PostEditingSettings(lens = recipe),
                        settings = ExportSettings(format = ExportFormat.JPEG, jpegQuality = 95),
                    )
                    assertEquals(w, res.width)
                    assertEquals(h, res.height)
                    val diags = ExperimentalLab.facade.takeRecentDiagnostics()
                    assertTrue(
                        "Expected GPU_COMPUTE_FAILED on export mid-stream failure, got $diags",
                        diags.any { it.code == DiagnosticCodes.GPU_COMPUTE_FAILED },
                    )
                    val midBmp = requireNotNull(BitmapFactory.decodeFile(outMid.absolutePath))
                    val ctrlBmp = requireNotNull(BitmapFactory.decodeFile(outCtrl.absolutePath))
                    try {
                        val bottomDiff = meanAbsRegionDiff(midBmp, ctrlBmp, 0, 768, w, h)
                        val bottomLuma = regionMeanLuma(midBmp, 0, 768, w, h)
                        assertTrue("Export bottom strip must not be black ($bottomLuma)", bottomLuma > 30.0)
                        assertTrue("Export bottom strip must be blurred via CPU fallback (diff=$bottomDiff)", bottomDiff > 10.0)
                    } finally {
                        midBmp.recycle()
                        ctrlBmp.recycle()
                    }
                } finally {
                    LensPort.testGpuFailureHook = null
                }
            }
        } finally {
            bmp.recycle()
            dir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 2. Preview vs Full-Res Depth Source Consistency
    // -------------------------------------------------------------------------

    fun testPreviewVsFullResDepthSourceConsistencyAndPlanarFocus() {
        val context = instrumentation.targetContext
        val dir = makeTempDir("depth-parity")
        val fileA = File(dir, "xmp_rot90_a.jpg")
        val fileB = File(dir, "xmp_rot90_b.jpg")
        // Raw sensor 160x120 with EXIF orientation 6 (90° CW) -> display size is 120x160
        val rawSensorBmp = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(120, 140, 160))
        }
        // Depth map in raw sensor coords (left=0 -> right=255); after EXIF 6 (90° CW), top=0 -> bottom=255
        val gradPngA = createCenterFocusDepthPngBytes(160, 120, verticalGradient = true)
        // Inverted PNG for fileB to verify DepthFrame cache keys by sourceUri!
        val gradBmpB = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
        val pxB = IntArray(160 * 120)
        for (y in 0 until 120) {
            for (x in 0 until 160) {
                val v = (255f - (x.toFloat() / 159f) * 255f).roundToInt().coerceIn(0, 255)
                pxB[y * 160 + x] = Color.rgb(v, v, v)
            }
        }
        gradBmpB.setPixels(pxB, 0, 160, 0, 0, 160, 120)
        val gradPngB = ByteArrayOutputStream().also { gradBmpB.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        gradBmpB.recycle()

        try {
            writeJpegWithXmpDepth(fileA, rawSensorBmp, gradPngA, orientation = ExifInterface.ORIENTATION_ROTATE_90)
            writeJpegWithXmpDepth(fileB, rawSensorBmp, gradPngB, orientation = ExifInterface.ORIENTATION_ROTATE_90)
            val uriA = Uri.fromFile(fileA)
            val uriB = Uri.fromFile(fileB)

            PhotoProcessor(context).use { processor ->
                val previewBmp = processor.decodePreview(uriA, 1280)
                // Display orientation after EXIF 6 on 160x120 is 120x160
                assertEquals(120, previewBmp.width)
                assertEquals(160, previewBmp.height)

                val fullDisplayBmp = Bitmap.createScaledBitmap(previewBmp, 480, 640, true)
                try {
                    val recipe = LensRecipe("STANDARD", 1.8f, 0.5f, 0.85f, enabled = true)
                    val input = LensInput(
                        worker = Executor { it.run() },
                        engine = processor,
                        uri = uriA,
                        film = processor.films.first(),
                        strength = 100,
                        post = PostEditingSettings(lens = recipe),
                        grain = { null },
                    )
                    DepthFrame.prepare(context, previewBmp, input) { false }.use { df ->
                        assertEquals(DepthSource.EXIF_AUX, df.depthSource)
                    }

                    val previewDepth = DepthFrame.inferWithFallback(
                        context = context,
                        original = previewBmp,
                        sourceUri = uriA,
                        focusX = recipe.x,
                        focusY = recipe.y,
                    )
                    assertEquals(DepthSource.EXIF_AUX, previewDepth.source)

                    // Full-res path (like LensPort.rows) must also resolve EXIF_AUX and match focus depth
                    var fullRowsCreated = false
                    LensPort.rows(
                        context = context,
                        bitmap = fullDisplayBmp,
                        setting = recipe,
                        w = fullDisplayBmp.width,
                        h = fullDisplayBmp.height,
                        exif = 1,
                        rgb = true,
                        read = { _, count, dst -> dst.fill(16384.toShort(), 0, count * fullDisplayBmp.width * 3) },
                        cancelled = { false },
                        sourceUri = uriA,
                    ).use {
                        fullRowsCreated = true
                    }
                    assertTrue(fullRowsCreated)

                    val fullDepth = DepthFrame.inferWithFallback(
                        context = context,
                        original = fullDisplayBmp,
                        sourceUri = uriA,
                        focusX = recipe.x,
                        focusY = recipe.y,
                    )
                    assertEquals(DepthSource.EXIF_AUX, fullDepth.source)

                    val focusPreview = Optics.focus(previewDepth.values, previewDepth.width, previewDepth.height, recipe.x, recipe.y)
                    val focusFull = Optics.focus(fullDepth.values, fullDepth.width, fullDepth.height, recipe.x, recipe.y)
                    assertEquals(focusPreview, focusFull, 0.02f)

                    // Top should be near 0 and bottom near 1 after 90° CW rotation of left->right gradient
                    val topFocus = Optics.focus(previewDepth.values, previewDepth.width, previewDepth.height, 0.5f, 0.1f)
                    val botFocus = Optics.focus(previewDepth.values, previewDepth.width, previewDepth.height, 0.5f, 0.9f)
                    assertTrue("Expected rotated XMP depth top < bottom ($topFocus vs $botFocus)", botFocus > topFocus + 0.5f)

                    // Cache isolation: same previewBmp with uriB must NOT return uriA's cached XMP depth
                    val depthB = DepthFrame.inferWithFallback(
                        context = context,
                        original = previewBmp,
                        sourceUri = uriB,
                        focusX = 0.5f,
                        focusY = 0.1f,
                    )
                    assertEquals(DepthSource.EXIF_AUX, depthB.source)
                    val topFocusB = Optics.focus(depthB.values, depthB.width, depthB.height, 0.5f, 0.1f)
                    val botFocusB = Optics.focus(depthB.values, depthB.width, depthB.height, 0.5f, 0.9f)
                    assertTrue("Reused bitmap with different URI must not hit stale XMP cache ($topFocusB vs $botFocusB)", topFocusB > botFocusB + 0.5f)
                } finally {
                    fullDisplayBmp.recycle()
                    previewBmp.recycle()
                }
            }

            // Planar fallback focus coordinate propagation parity
            val planarPreview = DepthFrame.planarFallbackDepth(120, 160, focusX = 0.2f, focusY = 0.8f)
            val planarFull = DepthFrame.planarFallbackDepth(480, 640, focusX = 0.2f, focusY = 0.8f)
            assertEquals(DepthSource.PLANAR_FALLBACK, planarPreview.source)
            assertEquals(DepthSource.PLANAR_FALLBACK, planarFull.source)
            val pf1 = Optics.focus(planarPreview.values, planarPreview.width, planarPreview.height, 0.2f, 0.8f)
            val pf2 = Optics.focus(planarFull.values, planarFull.width, planarFull.height, 0.2f, 0.8f)
            assertEquals(0.5f, pf1, 0.02f)
            assertEquals(pf1, pf2, 0.02f)
        } finally {
            rawSensorBmp.recycle()
            dir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 3. Composition Crop Display & Export Parity
    // -------------------------------------------------------------------------

    fun testCompositionCropDisplayAndExportParity() {
        val context = instrumentation.targetContext
        val dir = makeTempDir("comp-parity")
        val srcW = 600
        val srcH = 400
        val srcBmp = Bitmap.createBitmap(srcW, srcH, Bitmap.Config.ARGB_8888).apply {
            val c = Canvas(this)
            c.drawColor(Color.rgb(30, 80, 140))
            val p = Paint().apply { color = Color.rgb(230, 190, 90) }
            c.drawRect(120f, 60f, 480f, 340f, p)
        }
        val srcFile = File(dir, "src.jpg")
        FileOutputStream(srcFile).use { srcBmp.compress(Bitmap.CompressFormat.JPEG, 96, it) }
        val srcUri = Uri.fromFile(srcFile)

        try {
            // 1. resolveCompositionCropBox with quarterTurns = 1 (rotated dims = 400x600)
            val box11 = ExperimentalLab.facade.resolveCompositionCropBox(
                sourceWidth = srcW,
                sourceHeight = srcH,
                config = PerspectiveConfig(quarterTurns = 1, aspect = PerspectiveAspect.R_1_1),
                pose = null,
            )
            assertEquals(1f, box11.width, 0.01f)
            assertEquals(400f / 600f, box11.height, 0.02f)
            assertEquals((1f - box11.height) / 2f, box11.y, 0.02f)

            val box169 = ExperimentalLab.facade.resolveCompositionCropBox(
                sourceWidth = srcW,
                sourceHeight = srcH,
                config = PerspectiveConfig(quarterTurns = 1, aspect = PerspectiveAspect.R_16_9),
                pose = null,
            )
            assertEquals(1f, box169.width, 0.01f)
            assertEquals((400f / (16f / 9f)) / 600f, box169.height, 0.02f)

            val boxOrig = ExperimentalLab.facade.resolveCompositionCropBox(
                sourceWidth = srcW,
                sourceHeight = srcH,
                config = PerspectiveConfig(quarterTurns = 1, aspect = PerspectiveAspect.ORIGINAL),
                pose = null,
            )
            assertEquals(0f, boxOrig.x, 0.01f)
            assertEquals(0f, boxOrig.y, 0.01f)
            assertEquals(1f, boxOrig.width, 0.01f)
            assertEquals(1f, boxOrig.height, 0.01f)

            PhotoProcessor(context).use { processor ->
                val film = processor.films.first()

                // 2. Uncropped composition canvas (aspect=FREE, zoom=1, pan=0, cropBox=null, qt=1) -> matches CropBoundsSolver
                val uncroppedCfg = PerspectiveConfig(
                    quarterTurns = 1,
                    aspect = PerspectiveAspect.FREE,
                    zoom = 1f,
                    panX = 0f,
                    panY = 0f,
                    cropBox = null,
                )
                val planUncrop = CropBoundsSolver.buildWarpPlan(srcW, srcH, null, uncroppedCfg)
                val uncroppedPreview = requireNotNull(
                    ExperimentalPipeline.renderPreview(
                        context = context,
                        processor = processor,
                        source = srcBmp,
                        film = film,
                        progress = {},
                        cancelled = { false },
                        intensity = 100,
                        grain = null,
                        rawUri = srcUri,
                        post = PostEditingSettings(experimental = ExperimentalSettings(perspective = uncroppedCfg)),
                        interactive = false,
                    ),
                ).value
                try {
                    assertEquals(planUncrop.dstWidth, uncroppedPreview.width)
                    assertEquals(planUncrop.dstHeight, uncroppedPreview.height)
                    assertEquals(400f / 600f, uncroppedPreview.width.toFloat() / uncroppedPreview.height.toFloat(), 0.01f)
                } finally {
                    uncroppedPreview.recycle()
                }

                // 3. Cropped R_1_1 preview & export vs CropBoundsSolver
                val crop11Cfg = PerspectiveConfig(quarterTurns = 1, aspect = PerspectiveAspect.R_1_1)
                val plan11 = CropBoundsSolver.buildWarpPlan(srcW, srcH, null, crop11Cfg)
                assertTrue(plan11.isSafeWarp)

                val prev11 = requireNotNull(
                    ExperimentalPipeline.renderPreview(
                        context = context,
                        processor = processor,
                        source = srcBmp,
                        film = film,
                        progress = {},
                        cancelled = { false },
                        intensity = 100,
                        grain = null,
                        rawUri = srcUri,
                        post = PostEditingSettings(experimental = ExperimentalSettings(perspective = crop11Cfg)),
                        interactive = false,
                    ),
                ).value
                try {
                    assertEquals(plan11.dstWidth, prev11.width)
                    assertEquals(plan11.dstHeight, prev11.height)
                    assertEquals(1f, prev11.width.toFloat() / prev11.height.toFloat(), 0.02f)
                } finally {
                    prev11.recycle()
                }

                val out11 = File(dir, "out_11.jpg")
                val exp11 = processor.export(
                    sourceUri = srcUri,
                    film = film,
                    outputUri = Uri.fromFile(out11),
                    progress = {},
                    cancelled = { false },
                    post = PostEditingSettings(experimental = ExperimentalSettings(perspective = crop11Cfg)),
                    settings = ExportSettings(format = ExportFormat.JPEG, jpegQuality = 95),
                )
                assertEquals(plan11.dstWidth, exp11.width)
                assertEquals(plan11.dstHeight, exp11.height)

                // 4. Custom dragged cropBox = NormalizedRect(0.2f, 0.1f, 0.5f, 0.5f) preview & export parity
                val draggedCfg = PerspectiveConfig(
                    aspect = PerspectiveAspect.FREE,
                    zoom = 1f,
                    panX = 0f,
                    panY = 0f,
                    cropBox = NormalizedRect(0.2f, 0.1f, 0.5f, 0.5f),
                )
                val planDrag = CropBoundsSolver.buildWarpPlan(srcW, srcH, null, draggedCfg)
                assertTrue(planDrag.isSafeWarp)

                val prevDrag = requireNotNull(
                    ExperimentalPipeline.renderPreview(
                        context = context,
                        processor = processor,
                        source = srcBmp,
                        film = film,
                        progress = {},
                        cancelled = { false },
                        intensity = 100,
                        grain = null,
                        rawUri = srcUri,
                        post = PostEditingSettings(experimental = ExperimentalSettings(perspective = draggedCfg)),
                        interactive = false,
                    ),
                ).value
                try {
                    assertEquals(planDrag.dstWidth, prevDrag.width)
                    assertEquals(planDrag.dstHeight, prevDrag.height)
                    // 0.5 * 600 = 300 wide, 0.5 * 400 = 200 tall -> 1.5 aspect
                    assertEquals(1.5f, prevDrag.width.toFloat() / prevDrag.height.toFloat(), 0.03f)
                } finally {
                    prevDrag.recycle()
                }

                val outDrag = File(dir, "out_drag.jpg")
                val expDrag = processor.export(
                    sourceUri = srcUri,
                    film = film,
                    outputUri = Uri.fromFile(outDrag),
                    progress = {},
                    cancelled = { false },
                    post = PostEditingSettings(experimental = ExperimentalSettings(perspective = draggedCfg)),
                    settings = ExportSettings(format = ExportFormat.JPEG, jpegQuality = 95),
                )
                assertEquals(planDrag.dstWidth, expDrag.width)
                assertEquals(planDrag.dstHeight, expDrag.height)
            }
        } finally {
            srcBmp.recycle()
            dir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 4. Watermark Auto EXIF Population
    // -------------------------------------------------------------------------

    fun testWatermarkAutoExifPopulationOverridesAndInfoBarExport() {
        val context = instrumentation.targetContext
        val dir = makeTempDir("wm-exif")
        val srcFile = File(dir, "leica.jpg")
        val outFile = File(dir, "leica_infobar.jpg")
        val w = 400
        val h = 300
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(65, 95, 125))
        }
        try {
            FileOutputStream(srcFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            val exif = ExifInterface(srcFile.absolutePath)
            exif.setAttribute(ExifInterface.TAG_MAKE, "Leica")
            exif.setAttribute(ExifInterface.TAG_MODEL, "Leica M11")
            exif.setAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS, "400")
            exif.setAttribute(ExifInterface.TAG_F_NUMBER, "2.0")
            exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, "0.004")
            exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "35/1")
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2024:05:12 14:30:00")
            exif.saveAttributes()

            val uri = Uri.fromFile(srcFile)
            val autoInfo = WatermarkInfo.from(
                context = context,
                sourceUri = uri,
                options = WatermarkOptions(style = WatermarkStyle.INFO_BAR),
                filmName = "Classic",
                filmCategory = "彩色负片",
                strength = 80,
                frameNumber = 3,
                now = Date(0L),
            )
            assertEquals("Leica M11", autoInfo.camera)
            assertEquals("ISO 400 · f/2 · 1/250 · 35mm", autoInfo.exposure)
            assertEquals("2024.05.12", autoInfo.dateText)
            assertEquals("'24  05  12", autoInfo.stampText)

            val overrideInfo = WatermarkInfo.from(
                context = context,
                sourceUri = uri,
                options = WatermarkOptions(
                    style = WatermarkStyle.INFO_BAR,
                    cameraText = "Custom",
                    exposureText = "ISO 100",
                    dateText = "2025.01.01",
                ),
                filmName = "Classic",
                filmCategory = "彩色负片",
                strength = 80,
                frameNumber = 3,
                now = Date(0L),
            )
            assertEquals("Custom", overrideInfo.camera)
            assertEquals("ISO 100", overrideInfo.exposure)
            assertEquals("2025.01.01", overrideInfo.dateText)
            assertEquals("'25  01  01", overrideInfo.stampText)

            PhotoProcessor(context).use { processor ->
                val film = processor.films.first()
                val res = processor.export(
                    sourceUri = uri,
                    film = film,
                    outputUri = Uri.fromFile(outFile),
                    progress = {},
                    cancelled = { false },
                    intensity = 80,
                    settings = ExportSettings(
                        format = ExportFormat.JPEG,
                        jpegQuality = 95,
                        watermark = WatermarkOptions(style = WatermarkStyle.INFO_BAR),
                    ),
                    frameNumber = 3,
                )
                assertTrue(outFile.isFile && outFile.length() > 1000L)
                val expectedBarH = kotlin.math.round(max(w, h) * 0.085).toInt()
                assertEquals(w, res.width)
                assertEquals(h + expectedBarH, res.height)
            }
        } finally {
            bmp.recycle()
            dir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 5. Real Asset/Model Verification (Multi-face, Indigo DNG, proxy.onnx)
    // -------------------------------------------------------------------------

    private fun drawRealisticFace(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = RadialGradient(
            cx,
            cy,
            r * 1.15f,
            Color.rgb(232, 184, 154),
            Color.rgb(172, 126, 98),
            Shader.TileMode.CLAMP,
        )
        canvas.drawOval(RectF(cx - r * 0.85f, cy - r * 1.10f, cx + r * 0.85f, cy + r * 1.10f), p)
        p.shader = null

        val eyeY = cy - r * 0.14f
        val eyeDx = r * 0.36f
        // Eyebrows
        p.color = Color.rgb(42, 30, 24)
        p.strokeWidth = max(2f, r * 0.09f)
        canvas.drawLine(cx - eyeDx - r * 0.18f, eyeY - r * 0.18f, cx - eyeDx + r * 0.16f, eyeY - r * 0.21f, p)
        canvas.drawLine(cx + eyeDx - r * 0.16f, eyeY - r * 0.21f, cx + eyeDx + r * 0.18f, eyeY - r * 0.18f, p)

        // Eye sclera + dark iris/pupil
        p.color = Color.rgb(242, 238, 232)
        canvas.drawOval(RectF(cx - eyeDx - r * 0.16f, eyeY - r * 0.07f, cx - eyeDx + r * 0.16f, eyeY + r * 0.07f), p)
        canvas.drawOval(RectF(cx + eyeDx - r * 0.16f, eyeY - r * 0.07f, cx + eyeDx + r * 0.16f, eyeY + r * 0.07f), p)
        p.color = Color.rgb(24, 18, 15)
        canvas.drawCircle(cx - eyeDx, eyeY, r * 0.075f, p)
        canvas.drawCircle(cx + eyeDx, eyeY, r * 0.075f, p)

        // Nose bridge + nostrils shadow
        p.color = Color.rgb(142, 94, 70)
        canvas.drawOval(RectF(cx - r * 0.11f, cy + r * 0.16f, cx + r * 0.11f, cy + r * 0.28f), p)

        // Lips
        p.color = Color.rgb(176, 74, 72)
        canvas.drawOval(RectF(cx - r * 0.26f, cy + r * 0.44f, cx + r * 0.26f, cy + r * 0.58f), p)
    }

    fun testMultiFacePortraitAndProxyOnnxRealExecution() {
        val context = instrumentation.targetContext
        PortraitAnalyzer.clearCache()
        val w = 640
        val h = 480
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.rgb(40, 52, 68))
            drawRealisticFace(canvas, w * 0.30f, h * 0.45f, 88f)
            drawRealisticFace(canvas, w * 0.70f, h * 0.45f, 88f)

            // 1. Real proxy.onnx ORT depth inference
            val depthRes = requireNotNull(DepthFrame.inferWithProxyOnnx(context, bmp) { false }) {
                "Expected bundled proxy.onnx to be available and execute"
            }
            assertEquals(DepthSource.AI_DEPTH_MODEL, depthRes.source)
            assertTrue(depthRes.width > 0 && depthRes.height > 0 && depthRes.values.size == depthRes.width * depthRes.height)
            assertTrue(depthRes.values.all { it.isFinite() && it in 0f..1f })
            val dMin = depthRes.values.minOrNull() ?: 0f
            val dMax = depthRes.values.maxOrNull() ?: 0f
            assertTrue("Expected non-constant proxy.onnx depth output (min=$dMin max=$dMax)", dMax - dMin > 0.05f)

            // 2. Multi-face detection + PortraitGpuEngine execution
            val cfg = PortraitConfig(
                enabled = true,
                smooth = 55,
                texture = 65,
                skinTone = 25,
                faceSlim = 35,
                eyeBrighten = 40,
            )
            val analysisRes = PortraitAnalyzer.analyze(
                context = context,
                bitmap = bmp,
                config = cfg,
                geometryKey = cfg.geometryKey(w, h, PerspectiveConfig()),
                interactive = false,
            )
            val detected = analysisRes.value.faceCount
            android.util.Log.i("IncrementalTest", "AOSP FaceDetector multi-face detected=$detected, depthSegFallback=${analysisRes.value.usedDepthSegFallback}")
            assertTrue("Expected AOSP FaceDetector to detect >= 2 faces on dual-face portrait, got $detected", detected >= 2)
            assertTrue("Expected AOSP face fallback path", analysisRes.value.usedAospFaceFallback)
            assertTrue("Expected proxy.onnx depth-seg fallback mask", analysisRes.value.usedDepthSegFallback && analysisRes.value.personMask != null)

            val outRes = PortraitGpuEngine.processBitmap(
                context = context,
                bitmap = bmp,
                config = cfg,
                interactive = false,
            )
            try {
                assertEquals(w, outRes.value.width)
                assertEquals(h, outRes.value.height)
                val diff = meanAbsRegionDiff(bmp, outRes.value, 0, 0, w, h)
                assertTrue("Expected portrait retouch to smoothly modify face pixels (diff=$diff)", diff > 0.2)
            } finally {
                if (outRes.value !== bmp && !outRes.value.isRecycled) outRes.value.recycle()
            }
        } finally {
            bmp.recycle()
        }
    }

    fun testRealIndigoLinearDngNativeDecodeAndModeParity() {
        val context = instrumentation.targetContext
        val dir = makeTempDir("indigo-real")
        val dngFile = File(dir, "indigo_linear.dng")
        val outLin = File(dir, "out_linear.jpg")
        val outSdr = File(dir, "out_sdr.jpg")
        try {
            val dngBytes = buildDecodableIndigoLinearDng(width = 32, height = 32)
            dngFile.writeBytes(dngBytes)
            val uri = Uri.fromFile(dngFile)

            assertTrue("Expected isIndigoLinearDng == true", ExperimentalLab.facade.isIndigoLinearDng(context, uri))
            val parsed = requireNotNull(DngTagParser.parse(context, uri))
            assertTrue(parsed.isIndigo && parsed.hasSupportedRawIfd)
            assertTrue(parsed.tables.isNotEmpty())
            assertNotNull(parsed.baselineExposure)
            assertNotNull(parsed.toneCurve)

            // Verify real native indigo_dng_bridge.cpp decode via RawPhotoStore
            RawPhotoStore(context).use { store ->
                val rawPhoto = requireNotNull(store.openIndigoLinearDng(uri)) {
                    "Native RawPhotoStore.openIndigoLinearDng failed on valid Indigo Linear DNG"
                }
                rawPhoto.use { photo ->
                    assertEquals(32, photo.width)
                    assertEquals(32, photo.height)
                }
            }

            // Full PhotoProcessor.render + PhotoProcessor.export parity between LINEAR and ADOBE_SDR
            PhotoProcessor(context).use { processor ->
                val film = processor.films.first()
                val previewInput = processor.decodePreview(uri, 1280)
                val postLinear = PostEditingSettings(
                    experimental = ExperimentalSettings(indigoColorMode = IndigoColorMode.LINEAR),
                )
                val postSdr = PostEditingSettings(
                    experimental = ExperimentalSettings(indigoColorMode = IndigoColorMode.ADOBE_SDR),
                )
                val renderLinear = processor.render(
                    source = previewInput,
                    film = film,
                    progress = {},
                    cancelled = { false },
                    intensity = 100,
                    grain = null,
                    rawUri = uri,
                    post = postLinear,
                    interactive = false,
                )
                val renderSdr = processor.render(
                    source = previewInput,
                    film = film,
                    progress = {},
                    cancelled = { false },
                    intensity = 100,
                    grain = null,
                    rawUri = uri,
                    post = postSdr,
                    interactive = false,
                )
                try {
                    val renderDiff = meanAbsRegionDiff(renderLinear, renderSdr, 0, 0, renderLinear.width, renderLinear.height)
                    assertTrue(
                        "Expected LINEAR and ADOBE_SDR render outputs to differ (diff=$renderDiff)",
                        renderDiff > 5.0,
                    )
                } finally {
                    renderLinear.recycle()
                    renderSdr.recycle()
                    previewInput.recycle()
                }

                processor.export(
                    sourceUri = uri,
                    film = film,
                    outputUri = Uri.fromFile(outLin),
                    progress = {},
                    cancelled = { false },
                    post = postLinear,
                    settings = ExportSettings(format = ExportFormat.JPEG, jpegQuality = 96),
                )
                processor.export(
                    sourceUri = uri,
                    film = film,
                    outputUri = Uri.fromFile(outSdr),
                    progress = {},
                    cancelled = { false },
                    post = postSdr,
                    settings = ExportSettings(format = ExportFormat.JPEG, jpegQuality = 96),
                )
                val expLinBmp = requireNotNull(BitmapFactory.decodeFile(outLin.absolutePath))
                val expSdrBmp = requireNotNull(BitmapFactory.decodeFile(outSdr.absolutePath))
                try {
                    val expDiff = meanAbsRegionDiff(expLinBmp, expSdrBmp, 0, 0, expLinBmp.width, expLinBmp.height)
                    assertTrue(
                        "Expected LINEAR and ADOBE_SDR export outputs to differ (diff=$expDiff)",
                        expDiff > 5.0,
                    )
                } finally {
                    expLinBmp.recycle()
                    expSdrBmp.recycle()
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * Builds a complete Little-Endian LinearRaw (34892) 16-bit RGB DNG accepted by LibRaw,
     * Adobe DNG SDK 1.7.1 (`indigo_dng_bridge.cpp`), and `DngTagParser` with tags
     * `Software`, `UniqueCameraModel`, `50730` (`BaselineExposure`), `50940` (`ProfileToneCurve`),
     * and `52543` (`RGBTables` 2x2x2 LUT).
     */
    private fun buildDecodableIndigoLinearDng(width: Int, height: Int): ByteArray {
        fun leBytes(block: ByteBuffer.() -> Unit): ByteArray {
            val buf = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
            buf.block()
            return buf.array().copyOf(buf.position())
        }

        val makeBytes = "Google\u0000".toByteArray(Charsets.US_ASCII)
        val softwareBytes = "Project Indigo\u0000".toByteArray(Charsets.US_ASCII)
        val uniqueModelBytes = "Project Indigo\u0000".toByteArray(Charsets.US_ASCII)
        val bitsPerSampleBytes = leBytes { putShort(16); putShort(16); putShort(16) }
        val colorMatrix1Bytes = leBytes {
            // Identity 3x3 as SRATIONAL (9 pairs of num, den)
            val m = intArrayOf(1, 1, 0, 1, 0, 1, 0, 1, 1, 1, 0, 1, 0, 1, 0, 1, 1, 1)
            for (v in m) putInt(v)
        }
        val asShotNeutralBytes = leBytes {
            repeat(3) { putInt(1); putInt(1) }
        }
        val defaultScaleBytes = leBytes {
            putInt(1); putInt(1); putInt(1); putInt(1)
        }
        val defaultCropOriginBytes = leBytes {
            putInt(0); putInt(1); putInt(0); putInt(1)
        }
        val defaultCropSizeBytes = leBytes {
            putInt(width); putInt(1); putInt(height); putInt(1)
        }
        val activeAreaBytes = leBytes {
            putInt(0); putInt(0); putInt(height); putInt(width)
        }
        val baselineExposureBytes = leBytes {
            putInt(1); putInt(2) // +0.5 EV
        }
        val toneCurveBytes = leBytes {
            putFloat(0f); putFloat(0f)
            putFloat(0.5f); putFloat(0.75f)
            putFloat(1f); putFloat(1f)
        }
        // 2x2x2 RGBTable boosting red & suppressing blue so ADOBE_SDR clearly diverges from LINEAR
        val rgbTableBytes = leBytes {
            putInt(1) // 1 table
            putInt(0) // sequential = false
            putShort(0) // background table nameLen = 0
            put(2) // div = 2
            put(0) // ptype = 0 (u8)
            put(0) // gamma = 0 (linear)
            put(0) // primaries = 0 (sRGB)
            put(0) // extendsGamut = 0
            for (b in 0 until 2) for (g in 0 until 2) for (r in 0 until 2) {
                put((r * 240).coerceIn(0, 255).toByte())
                put((g * 120).coerceIn(0, 255).toByte())
                put((b * 40).coerceIn(0, 255).toByte())
            }
        }

        // Uncompressed 16-bit RGB image strip (mid-gray/warm gradient so LUT shifts strongly)
        val imageData = ByteArray(width * height * 3 * 2)
        val imgBuf = ByteBuffer.wrap(imageData).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until height) {
            for (x in 0 until width) {
                imgBuf.putShort(26000.toShort())
                imgBuf.putShort(20000.toShort())
                imgBuf.putShort(18000.toShort())
            }
        }

        // 28 tags in IFD0 (strictly sorted by tag ID)
        val ifdCount = 28
        val ifdOffset = 8
        var payloadOffset = ifdOffset + 2 + ifdCount * 12 + 4

        val payloads = listOf(
            bitsPerSampleBytes,     // 0: 258
            makeBytes,              // 1: 271
            softwareBytes,          // 2: 305
            uniqueModelBytes,       // 3: 50708
            defaultScaleBytes,      // 4: 50718
            defaultCropOriginBytes, // 5: 50719
            defaultCropSizeBytes,   // 6: 50720
            colorMatrix1Bytes,      // 7: 50721
            asShotNeutralBytes,     // 8: 50728
            baselineExposureBytes,  // 9: 50730
            activeAreaBytes,        // 10: 50829
            toneCurveBytes,         // 11: 50940
            rgbTableBytes,          // 12: 52543
            imageData,              // 13: 273 StripOffsets
        )
        val offsets = IntArray(payloads.size)
        for (i in payloads.indices) {
            offsets[i] = payloadOffset
            payloadOffset += payloads[i].size
        }

        val out = ByteArrayOutputStream(payloadOffset)
        fun writeU16(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }
        fun writeU32(v: Long) {
            out.write((v and 0xFF).toInt())
            out.write(((v ushr 8) and 0xFF).toInt())
            out.write(((v ushr 16) and 0xFF).toInt())
            out.write(((v ushr 24) and 0xFF).toInt())
        }
        fun entry(tag: Int, type: Int, count: Int, valOrOff: Long) {
            writeU16(tag)
            writeU16(type)
            writeU32(count.toLong())
            writeU32(valOrOff)
        }

        // TIFF Header
        out.write('I'.code)
        out.write('I'.code)
        writeU16(42)
        writeU32(ifdOffset.toLong())

        // IFD0
        writeU16(ifdCount)
        entry(254, 4, 1, 0L) // NewSubfileType = 0 (main image)
        entry(256, 4, 1, width.toLong()) // ImageWidth
        entry(257, 4, 1, height.toLong()) // ImageLength
        entry(258, 3, 3, offsets[0].toLong()) // BitsPerSample = [16,16,16]
        entry(259, 3, 1, 1L) // Compression = 1 (uncompressed)
        entry(262, 3, 1, 34892L) // PhotometricInterpretation = LinearRaw
        entry(271, 2, makeBytes.size, offsets[1].toLong()) // Make
        entry(273, 4, 1, offsets[13].toLong()) // StripOffsets
        entry(274, 3, 1, 1L) // Orientation = 1
        entry(277, 3, 1, 3L) // SamplesPerPixel = 3
        entry(278, 4, 1, height.toLong()) // RowsPerStrip
        entry(279, 4, 1, imageData.size.toLong()) // StripByteCounts
        entry(284, 3, 1, 1L) // PlanarConfiguration = 1 (chunky)
        entry(305, 2, softwareBytes.size, offsets[2].toLong()) // Software
        entry(50706, 1, 4, 0x00000401L) // DNGVersion [1, 4, 0, 0]
        entry(50708, 2, uniqueModelBytes.size, offsets[3].toLong()) // UniqueCameraModel
        entry(50714, 3, 1, 0L) // BlackLevel = 0
        entry(50717, 4, 1, 65535L) // WhiteLevel = 65535
        entry(50718, 5, 2, offsets[4].toLong()) // DefaultScale
        entry(50719, 5, 2, offsets[5].toLong()) // DefaultCropOrigin
        entry(50720, 5, 2, offsets[6].toLong()) // DefaultCropSize
        entry(50721, 10, 9, offsets[7].toLong()) // ColorMatrix1
        entry(50728, 5, 3, offsets[8].toLong()) // AsShotNeutral
        entry(50730, 10, 1, offsets[9].toLong()) // BaselineExposure
        entry(50778, 3, 1, 21L) // CalibrationIlluminant1 = D65
        entry(50829, 4, 4, offsets[10].toLong()) // ActiveArea
        entry(50940, 11, 6, offsets[11].toLong()) // ProfileToneCurve
        entry(52543, 1, rgbTableBytes.size, offsets[12].toLong()) // RGBTables
        writeU32(0L)
        for (p in payloads) out.write(p)
        return out.toByteArray()
    }

    // -------------------------------------------------------------------------
    // 6. Gate 2 Edge-Case Regression Tests
    // -------------------------------------------------------------------------

    fun testBokehStripEdgeCasesPadExifRgbAndZeroRadius() {
        val context = instrumentation.targetContext
        val w = 240
        val h = 16 // small strip where 2*pad > n at aperture=0.95
        val bmp = createHighContrastBokehTarget(w, h)
        val depthBmp = createHighContrastBokehTarget(160, 120)
        try {
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            val srcShorts = ShortArray(w * h * 3)
            for (i in px.indices) {
                srcShorts[i * 3] = (Color.red(px[i]) * 257).toShort()
                srcShorts[i * 3 + 1] = (Color.green(px[i]) * 257).toShort()
                srcShorts[i * 3 + 2] = (Color.blue(px[i]) * 257).toShort()
            }

            val activeRecipe = LensRecipe("ZEISS_BIOTAR", 0.95f, 0.5f, 0.5f, enabled = true, dofWidth = 0.04f)
            for (exif in listOf(6, 8)) {
                for (rgb in listOf(true, false)) {
                    val out = ShortArray(w * h * 3)
                    LensPort.forceGpuFailureForTest = true
                    try {
                        LensPort.rows(
                            context = context,
                            bitmap = depthBmp,
                            setting = activeRecipe,
                            w = w,
                            h = h,
                            exif = exif,
                            rgb = rgb,
                            read = { top, count, dst -> srcShorts.copyInto(dst, 0, top * w * 3, (top + count) * w * 3) },
                            cancelled = { false },
                        ).use { rows ->
                            val chunk = ShortArray(w * 7 * 3)
                            var top = 0
                            while (top < h) {
                                val cnt = min(7, h - top)
                                rows.read(top, cnt, chunk)
                                chunk.copyInto(out, top * w * 3, 0, cnt * w * 3)
                                top += cnt
                            }
                        }
                    } finally {
                        LensPort.forceGpuFailureForTest = false
                    }
                    val mean255 = out.sumOf { (it.toInt() and 65535).toDouble() } / out.size / 257.0
                    assertTrue("Expected non-black CPU bokeh strip output for exif=$exif rgb=$rgb ($mean255)", mean255 > 30.0)
                }
            }

            // maxRadius < 0.75f passthrough check (aperture = 8.0f -> maxRadius = 0)
            val zeroBlur = LensRecipe("STANDARD", 8.0f, 0.5f, 0.5f, enabled = true)
            for (rgb in listOf(true, false)) {
                val out = ShortArray(w * h * 3)
                LensPort.forceGpuFailureForTest = true
                try {
                    LensPort.rows(
                        context = context,
                        bitmap = depthBmp,
                        setting = zeroBlur,
                        w = w,
                        h = h,
                        exif = 1,
                        rgb = rgb,
                        read = { top, count, dst -> srcShorts.copyInto(dst, 0, top * w * 3, (top + count) * w * 3) },
                        cancelled = { false },
                    ).use { rows ->
                        rows.read(0, h, out)
                    }
                } finally {
                    LensPort.forceGpuFailureForTest = false
                }
                var maxDiff = 0
                for (i in out.indices) {
                    val d = abs((out[i].toInt() and 65535) - (srcShorts[i].toInt() and 65535))
                    if (d > maxDiff) maxDiff = d
                }
                if (!rgb) {
                    assertEquals(0, maxDiff)
                } else {
                    assertTrue("Expected bounded sRGB roundtrip diff for maxRadius<0.75 ($maxDiff)", maxDiff <= 300)
                }
            }

            // Strip-boundary spanning read (top=200, count=100 crossing rows=256) + mid-stream cancellation
            val bw = 640
            val bh = 600
            val bigDepth = createHighContrastBokehTarget(320, 300)
            val bigSrc = ShortArray(bw * bh * 3) { i -> ((i % 256) * 257).toShort() }
            try {
                LensPort.testGpuFailureHook = { top -> top > 0 }
                try {
                    val chunk = ShortArray(bw * 100 * 3)
                    LensPort.rows(
                        context = context,
                        bitmap = bigDepth,
                        setting = activeRecipe,
                        w = bw,
                        h = bh,
                        exif = 6,
                        rgb = true,
                        read = { top, count, dst -> bigSrc.copyInto(dst, 0, top * bw * 3, (top + count) * bw * 3) },
                        cancelled = { false },
                    ).use { rows ->
                        for (top in 0 until bh step 100) {
                            rows.read(top, 100, chunk)
                        }
                    }
                } finally {
                    LensPort.testGpuFailureHook = null
                }

                var calls = 0
                var threwCancel = false
                try {
                    LensPort.rows(
                        context = context,
                        bitmap = bigDepth,
                        setting = activeRecipe,
                        w = bw,
                        h = bh,
                        exif = 1,
                        rgb = true,
                        read = { top, count, dst -> bigSrc.copyInto(dst, 0, top * bw * 3, (top + count) * bw * 3) },
                        cancelled = { calls > 300 },
                    ).use { rows ->
                        val chunk = ShortArray(bw * 100 * 3)
                        for (top in 0 until bh step 100) {
                            calls += 100
                            rows.read(top, 100, chunk)
                        }
                    }
                } catch (_: CancellationException) {
                    threwCancel = true
                }
                assertTrue("Expected CancellationException on mid-stream cancel", threwCancel)
            } finally {
                bigDepth.recycle()
            }
        } finally {
            bmp.recycle()
            depthBmp.recycle()
        }
    }

    fun testDepthSourceSquareXmpExifRotation() {
        val context = instrumentation.targetContext
        val dir = makeTempDir("depth-sq-xmp")
        val srcBmp = Bitmap.createBitmap(384, 384, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
        val gradPng = createCenterFocusDepthPngBytes(384, 384, verticalGradient = true)
        try {
            val f6 = File(dir, "sq_rot6.jpg")
            writeJpegWithXmpDepth(f6, srcBmp, gradPng, orientation = ExifInterface.ORIENTATION_ROTATE_90)
            val res6 = requireNotNull(DepthFrame.extractXmpGDepth(context, Uri.fromFile(f6), 384, 384) { false })
            val top6 = Optics.focus(res6.values, res6.width, res6.height, 0.5f, 0.1f)
            val bot6 = Optics.focus(res6.values, res6.width, res6.height, 0.5f, 0.9f)
            assertTrue("Square 384x384 EXIF=6 should rotate 90 CW (top=$top6 < bot=$bot6)", bot6 > top6 + 0.5f)

            val f8 = File(dir, "sq_rot8.jpg")
            writeJpegWithXmpDepth(f8, srcBmp, gradPng, orientation = ExifInterface.ORIENTATION_ROTATE_270)
            val res8 = requireNotNull(DepthFrame.extractXmpGDepth(context, Uri.fromFile(f8), 384, 384) { false })
            val top8 = Optics.focus(res8.values, res8.width, res8.height, 0.5f, 0.1f)
            val bot8 = Optics.focus(res8.values, res8.width, res8.height, 0.5f, 0.9f)
            assertTrue("Square 384x384 EXIF=8 should rotate 270 CW (top=$top8 > bot=$bot8)", top8 > bot8 + 0.5f)
        } finally {
            srcBmp.recycle()
            dir.deleteRecursively()
        }
    }

    fun testWatermarkRationalExifAndMissingUris() {
        val context = instrumentation.targetContext
        val dir = makeTempDir("wm-rational")
        val bmp = Bitmap.createBitmap(120, 90, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(80, 100, 120)) }
        try {
            fun writeWithRawExifRationals(
                file: File,
                make: String,
                model: String,
                iso: Int,
                fNumNum: Int, fNumDen: Int,
                expNum: Int, expDen: Int,
                focalNum: Int, focalDen: Int,
                dateTimeOrig: String?,
            ) {
                val raw = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
                val ifd0Offset = 8
                val ifd0Count = 3
                val makeBytes = (make + "\u0000").toByteArray(Charsets.US_ASCII)
                val modelBytes = (model + "\u0000").toByteArray(Charsets.US_ASCII)
                val makeOff = ifd0Offset + 2 + ifd0Count * 12 + 4
                val modelOff = makeOff + makeBytes.size
                val exifIfdOff = modelOff + modelBytes.size
                val exifCount = if (dateTimeOrig != null) 5 else 4
                var dataOff = exifIfdOff + 2 + exifCount * 12 + 4
                val expOff = dataOff; dataOff += 8
                val fOff = dataOff; dataOff += 8
                val dtBytes = dateTimeOrig?.let { (it + "\u0000").toByteArray(Charsets.US_ASCII) }
                val dtOff = if (dtBytes != null) { val o = dataOff; dataOff += dtBytes.size; o } else 0
                val focalOff = dataOff
                val app1 = ByteArrayOutputStream()
                fun u16(v: Int) { app1.write(v and 0xFF); app1.write((v ushr 8) and 0xFF) }
                fun u32(v: Int) { app1.write(v and 0xFF); app1.write((v ushr 8) and 0xFF); app1.write((v ushr 16) and 0xFF); app1.write((v ushr 24) and 0xFF) }
                fun entry(tag: Int, type: Int, count: Int, valOrOff: Int) { u16(tag); u16(type); u32(count); u32(valOrOff) }
                app1.write("Exif\u0000\u0000".toByteArray(Charsets.US_ASCII))
                app1.write('I'.code); app1.write('I'.code); u16(42); u32(ifd0Offset)
                u16(ifd0Count)
                entry(271, 2, makeBytes.size, makeOff)
                entry(272, 2, modelBytes.size, modelOff)
                entry(34665, 4, 1, exifIfdOff)
                u32(0)
                app1.write(makeBytes); app1.write(modelBytes)
                u16(exifCount)
                entry(33434, 5, 1, expOff)
                entry(33437, 5, 1, fOff)
                entry(34855, 3, 1, iso)
                if (dtBytes != null) entry(36867, 2, dtBytes.size, dtOff)
                entry(37386, 5, 1, focalOff)
                u32(0)
                u32(expNum); u32(expDen)
                u32(fNumNum); u32(fNumDen)
                if (dtBytes != null) app1.write(dtBytes)
                u32(focalNum); u32(focalDen)
                val app1Bytes = app1.toByteArray()
                val segLen = app1Bytes.size + 2
                val jpeg = ByteArrayOutputStream()
                jpeg.write(0xFF); jpeg.write(0xD8); jpeg.write(0xFF); jpeg.write(0xE1)
                jpeg.write((segLen ushr 8) and 0xFF); jpeg.write(segLen and 0xFF)
                jpeg.write(app1Bytes); jpeg.write(raw, 2, raw.size - 2)
                file.writeBytes(jpeg.toByteArray())
            }

            val fixedNow = Date(1700000000000L)
            val expectedNowDate = java.text.SimpleDateFormat("yyyy.MM.dd", java.util.Locale.US).format(fixedNow)

            val fNikon = File(dir, "nikon_rat.jpg")
            writeWithRawExifRationals(fNikon, "NIKON CORPORATION", "NIKON Z 6_2", 800, 28, 10, 1, 250, 50, 1, null)
            val infoNikon = WatermarkInfo.from(
                context, Uri.fromFile(fNikon), WatermarkOptions(style = WatermarkStyle.INFO_BAR),
                "Film", "Cat", 100, 1, now = fixedNow,
            )
            assertEquals("ISO 800 · f/2.8 · 1/250 · 50mm", infoNikon.exposure)
            assertEquals(expectedNowDate, infoNikon.dateText)

            val fApple = File(dir, "apple_10s.jpg")
            writeWithRawExifRationals(fApple, "Apple", "iPhone 15 Pro", 100, 28, 10, 10, 1, 24, 1, "bad-date")
            val infoApple = WatermarkInfo.from(
                context, Uri.fromFile(fApple), WatermarkOptions(style = WatermarkStyle.INFO_BAR),
                "Film", "Cat", 100, 1, now = fixedNow,
            )
            assertEquals("Apple iPhone 15 Pro", infoApple.camera)
            assertEquals("ISO 100 · f/2.8 · 10s · 24mm", infoApple.exposure)
            assertEquals(expectedNowDate, infoApple.dateText)

            val missingFile = WatermarkInfo.from(
                context, Uri.fromFile(File(dir, "missing.jpg")), WatermarkOptions(style = WatermarkStyle.INFO_BAR),
                "Film", "Cat", 100, 1, now = fixedNow,
            )
            assertEquals("", missingFile.camera)
            assertEquals("", missingFile.exposure)

            val missingContent = WatermarkInfo.from(
                context, Uri.parse("content://dev.cxo.filmpack.nonexistent/1"), WatermarkOptions(style = WatermarkStyle.INFO_BAR),
                "Film", "Cat", 100, 1, now = fixedNow,
            )
            assertEquals("", missingContent.camera)
            assertEquals("", missingContent.exposure)
        } finally {
            bmp.recycle()
            dir.deleteRecursively()
        }
    }

    fun testCompositionOverlayLockedAspectDragAllHandles() {
        val context = instrumentation.targetContext
        val overlay = CompositionOverlayView(context)
        overlay.layout(0, 0, 1600, 900)
        overlay.setSourceDimensions(1600, 900)
        overlay.setImageDisplayBounds(RectF(0f, 0f, 1600f, 900f))
        val initialBox = ExperimentalLab.facade.resolveCompositionCropBox(
            sourceWidth = 1600,
            sourceHeight = 900,
            config = PerspectiveConfig(aspect = PerspectiveAspect.R_1_1),
            pose = null,
        )
        overlay.lockedAspectRatio = 1f
        overlay.cropBox = initialBox
        var latestBox = initialBox
        overlay.onCropBoxChanged = { box, _ -> latestBox = box }

        fun drag(startX: Float, startY: Float, dx: Float, dy: Float, label: String) {
            val now = SystemClock.uptimeMillis()
            assertTrue("$label ACTION_DOWN missed", overlay.onTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, startX, startY, 0)))
            assertTrue("$label ACTION_MOVE missed", overlay.onTouchEvent(MotionEvent.obtain(now, now + 16, MotionEvent.ACTION_MOVE, startX + dx, startY + dy, 0)))
            assertTrue("$label ACTION_UP missed", overlay.onTouchEvent(MotionEvent.obtain(now, now + 32, MotionEvent.ACTION_UP, startX + dx, startY + dy, 0)))
            assertTrue("$label x out of bounds: $latestBox", latestBox.x in -1e-4f..1.0001f)
            assertTrue("$label y out of bounds: $latestBox", latestBox.y in -1e-4f..1.0001f)
            assertTrue("$label right out of bounds: $latestBox", latestBox.x + latestBox.width <= 1.0001f)
            assertTrue("$label bottom out of bounds: $latestBox", latestBox.y + latestBox.height <= 1.0001f)
            val aspect = (latestBox.width * 1600f) / (latestBox.height * 900f)
            assertEquals("$label broke 1:1 locked aspect ($latestBox)", 1.0f, aspect, 0.02f)
        }

        // 1. Drag BOTTOM_RIGHT past full height
        drag(
            (latestBox.x + latestBox.width) * 1600f,
            (latestBox.y + latestBox.height) * 900f,
            350f,
            0f,
            "BOTTOM_RIGHT_OUTWARD",
        )
        // 2. Shrink inward so there is room to drag TOP_LEFT / LEFT / TOP
        drag(
            (latestBox.x + latestBox.width) * 1600f,
            (latestBox.y + latestBox.height) * 900f,
            -450f,
            -450f,
            "BOTTOM_RIGHT_SHRINK",
        )
        // 3. Drag TOP_LEFT outward
        drag(
            latestBox.x * 1600f,
            latestBox.y * 900f,
            -450f,
            0f,
            "TOP_LEFT_OUTWARD",
        )
        // 4. Shrink again via BOTTOM_RIGHT, then test LEFT and TOP edge handles
        drag(
            (latestBox.x + latestBox.width) * 1600f,
            (latestBox.y + latestBox.height) * 900f,
            -350f,
            -350f,
            "BOTTOM_RIGHT_SHRINK_2",
        )
        drag(
            latestBox.x * 1600f,
            (latestBox.y + latestBox.height * 0.5f) * 900f,
            -400f,
            0f,
            "LEFT_OUTWARD",
        )
        drag(
            (latestBox.x + latestBox.width * 0.5f) * 1600f,
            latestBox.y * 900f,
            0f,
            -300f,
            "TOP_OUTWARD",
        )
        drag(
            (latestBox.x + latestBox.width * 0.5f) * 1600f,
            latestBox.y * 900f,
            0f,
            250f,
            "TOP_INWARD",
        )
    }

    fun testHeicExportPreservesExifInInfoBarWatermark() {
        val context = instrumentation.targetContext
        val dir = makeTempDir("heic-wm-export")
        val heicPart1 = "AAAAJGZ0eXBoZWljAAAAAG1pZjFNaVBybWlhZk1pSEJoZWljAAACB21ldGEAAAAAAAAAIWhkbHIAAAAAAAAAAHBpY3QAAAAAAAAAAAAAAAAAAAAAJGRpbmYAAAAcZHJlZgAAAAAAAAABAAAADHVybCAAAAABAAAADnBpdG0AAAAAAAEAAABhaWluZgAAAAAAAwAAABVpbmZlAgAAAAABAABodmMxAAAAABVpbmZlAgAAAQACAABFeGlmAAAAAClpbmZlAgAAAQADAABtaW1lAGFwcGxpY2F0aW9uL3JkZit4bWwAAAAAKGlyZWYAAAAAAAAADmNkc2MAAgABAAEAAAAOY2RzYwADAAEAAQAAAOVpcHJwAAAAxGlwY28AAAATY29scm5jbHgAAgACAAaAAAAADGNsbGkAywBAAAAAFGlzcGUAAAAAAAACgAAAAaoAAAAJaXJvdAAAAAAQcGl4aQAAAAADCAgIAAAAcGh2Y0MBA3AAAACwAAAAAABa8AD8/fj4AAALA6AAAQAXQAEMAf//A3AAAAMAsAAAAwAAAwBacCShAAEAIkIBAQNwAAADALAAAAMAAAMAWqAFAgGx8mIe5FlU3AgIGAKiAAEACUQBwGFyyERTZAAAABlpcG1hAAAAAAAAAAEAAQaBAgMFhoQAAAA6aWxvYwAAAABEAAADAAEAAAABAAANywAAXBUAAgAAAAEAAAI7AAAGoAADAAAAAQAACNsAAATwAAAAAW1kYXQAAAAAAABntQAAAAZFeGlmAABNTQAqAAAACAANAQ8AAgAAAAkAAACqARAAAgAAAAcAAAC0ARIAAwAAAAEAAQAAARoABQAAAAEAAAC8ARsABQAAAAEAAADEASgAAwAAAAEAAgAAATEAAgAAABIAAADMATIAAgAAABQAAADeATsAAgAAAQAAAADyAUIABAAAAAEAAA+AAUMABAAAAAEAAApAgpgAAgAAAQAAAAHyh2kABAAAAAEAAALyAAAAAEZVSklGSUxNAABYMTAwVkkAAAAAAEgAAAABAAAASAAAAAFYaW5ndHUgaU9TIDExLjguMAAyMDI1OjAzOjIyIDIzOjA1OjQ4ACAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgIAAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAAACaCmgAFAAAAAQAABMCCnQAFAAAAAQAABMiIIgADAAAAAQADAACIJwADAAAAAQFAAACIMAADAAAAAQABAACQAAAHAAAABDAyMzKQEAACAAAABwAABNCQEQACAAAABwAABNiQEgACAAAABwAABOCSAQAKAAAAAQAABOiSAgAFAAAAAQAABPCSAwAKAAAAAQAABPiSBAAKAAAAAQAABQCSBQAFAAAAAQAABQiSBwADAAAAAQAFAACSCAADAAAAAQAAAACSCQADAAAAAQAAAACSCgAFAAAAAQAABRCSfAAHAAAAFAAABRiShgAHAAABTwAABSySkAACAAAAAzkyAACSkQACAAAAAzkyAACSkgACAAAAAzkyAACgAAAHAAAABDAxMDCiDgAFAAAAAQAABnyiDwAFAAAAAQAABoSiEAADAAAAAQADAACiFwADAAAAAQACAACjAAAHAAAAAQMAAACjAQAHAAAAAQEAAACkAQADAAAAAQAAAACkAgADAAAAAQAAAACkAwADAAAAAQAAAACkBgADAAAAAQAAAACkCgADAAAAAQAAAACkDAADAAAAAQAAAACkMQACAAAACQAABoykYAADAAAAAQABAAAAAAAAAAAAAQAAAB4AAAACAAAAASswODowMAAAKzA4OjAwAAArMDg6MDAAAAAAAAUAAAABAAAAAgAAAAEAAAAdAAAAGQAAAAAAAAABAAAAAgAAAAEAAAAXAAAAAUFwcGxlIGlPUwAAAU1NAAAAAAAAQVNDSUkAAAB7InNvdXJjZV90eXBlIjoiZG91eWluX2JlYXV0eV9tZSIsImRhdGEiOnsiYWN0aXZpdHlOYW1lIjoiIiwib3MiOiJpb3MiLCJwbGF5SWQiOiIiLCJjYXBhYmlsaXR5X2tleSI6WyJwb3J0cmFpdCJdLCJjYXBhYmlsaXR5X2V4dHJhX3YyIjp7fSwiYXBwdmVyc2lvbiI6IjExLjguMCIsInN0aWNrZXJJZCI6IiIsImZpbHRlcklkIjoiIiwiZW50ZXJfZnJvbSI6ImVudGVyX2xhdW5jaCIsImltYWdlRWZmZWN0SWQiOiIiLCJpbmZvU3RpY2tlcklkIjoiIiwicHJvZHVjdCI6InJldG91Y2giLCJwaWN0dXJlSWQiOiIzOTgxMDMyQi0zMTZBLTQxMTYtODg0NS02M0IyN0Q3MTdEREMifX0AAAAM2QAAAAEAAAzZAAAAATREMDIyMzM4AAA8eDp4bXBtZXRhIHhtbG5zOng9ImFkb2JlOm5zOm1ldGEvIiB4OnhtcHRrPSJYTVAgQ29yZSA2LjAuMCI+CiAgIDxyZGY6UkRGIHhtbG5zOnJkZj0iaHR0cDovL3d3dy53My5vcmcvMTk5OS8wMi8yMi1yZGYtc3ludGF4LW5zIyI+CiAgICAgIDxyZGY6RGVzY3JpcHRpb24gcmRmOmFib3V0PSIiCiAgICAgICAgICAgIHhtbG5zOnhtcD0iaHR0cDovL25zLmFkb2JlLmNvbS94YXAvMS4wLyIKICAgICAgICAgICAgeG1sbnM6ZGM9Imh0dHA6Ly9wdXJsLm9yZy9kYy9lbGVtZW50cy8xLjEvIj4KICAgICAgICAgPHhtcDpSYXRpbmc+MDwveG1wOlJhdGluZz4KICAgICAgICAgPHhtcDpDcmVhdG9yVG9vbD5YaW5ndHUgaU9TIDExLjguMDwveG1wOkNyZWF0b3JUb29sPgogICAgICAgICA8eG1wOk1vZGlmeURhdGU+MjAyNS0wMy0yMlQyMzowNTo0ODwveG1wOk1vZGlmeURhdGU+CiAgICAgICAgIDxkYzpyaWdodHM+CiAgICAgICAgICAgIDxyZGY6QWx0PgogICAgICAgICAgICAgICA8cmRmOmxpIHhtbDpsYW5nPSJ4LWRlZmF1bHQiPiAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgIDwvcmRmOmxpPgogICAgICAgICAgICA8L3JkZjpBbHQ+CiAgICAgICAgIDwvZGM6cmlnaHRzPgogICAgICAgICA8ZGM6Y3JlYXRvcj4KICAgICAgICAgICAgPHJkZjpTZXE+CiAgICAgICAgICAgICAgIDxyZGY6bGk+ICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgPC9yZGY6bGk+CiAgICAgICAgICAgIDwvcmRmOlNlcT4KICAgICAgICAgPC9kYzpjcmVhdG9yPgogICAgICA8L3JkZjpEZXNjcmlwdGlvbj4KICAgPC9yZGY6UkRGPgo8L3g6eG1wbWV0YT4KAABcESgBr44YJOMOsYr8WcnUnH0U+LdbgheEvhBGnDP6uV7zVs96mZHY6Y6SHu4FhPdRFYof3lu9Uk9PVXXvbyR1N1Ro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"
        val heicPart2 = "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"
        val heicFile = File(dir, "sample.heic")
        val outAuto = File(dir, "out_auto.jpg")
        val outExpected = File(dir, "out_expected.jpg")
        val outBlank = File(dir, "out_blank.jpg")
        try {
            heicFile.writeBytes(Base64.decode(heicPart1 + heicPart2, Base64.DEFAULT))
            val heicUri = Uri.fromFile(heicFile)

            val directInfo = WatermarkInfo.from(
                context = context,
                sourceUri = heicUri,
                options = WatermarkOptions(style = WatermarkStyle.INFO_BAR, dateText = "2025.03.22"),
                filmName = "Classic",
                filmCategory = "彩色负片",
                strength = 100,
                frameNumber = 1,
            )
            assertEquals("FUJIFILM X100VI", directInfo.camera)
            assertEquals("ISO 320 · f/2 · 1/30 · 23mm", directInfo.exposure)

            PhotoProcessor(context).use { processor ->
                val film = processor.films.first()
                val resAuto = processor.export(
                    sourceUri = heicUri,
                    film = film,
                    outputUri = Uri.fromFile(outAuto),
                    progress = {},
                    cancelled = { false },
                    intensity = 100,
                    settings = ExportSettings(
                        format = ExportFormat.JPEG,
                        jpegQuality = 98,
                        watermark = WatermarkOptions(
                            style = WatermarkStyle.INFO_BAR,
                            dateText = "2025.03.22",
                        ),
                    ),
                )
                processor.export(
                    sourceUri = heicUri,
                    film = film,
                    outputUri = Uri.fromFile(outExpected),
                    progress = {},
                    cancelled = { false },
                    intensity = 100,
                    settings = ExportSettings(
                        format = ExportFormat.JPEG,
                        jpegQuality = 98,
                        watermark = WatermarkOptions(
                            style = WatermarkStyle.INFO_BAR,
                            dateText = "2025.03.22",
                            cameraText = "FUJIFILM X100VI",
                            exposureText = "ISO 320 · f/2 · 1/30 · 23mm",
                        ),
                    ),
                )
                processor.export(
                    sourceUri = heicUri,
                    film = film,
                    outputUri = Uri.fromFile(outBlank),
                    progress = {},
                    cancelled = { false },
                    intensity = 100,
                    settings = ExportSettings(
                        format = ExportFormat.JPEG,
                        jpegQuality = 98,
                        watermark = WatermarkOptions(
                            style = WatermarkStyle.INFO_BAR,
                            dateText = "2025.03.22",
                            cameraText = "MANUAL_CAM",
                            exposureText = "MANUAL_EXP",
                        ),
                    ),
                )

                val bmpAuto = requireNotNull(BitmapFactory.decodeFile(outAuto.absolutePath))
                val bmpExpected = requireNotNull(BitmapFactory.decodeFile(outExpected.absolutePath))
                val bmpBlank = requireNotNull(BitmapFactory.decodeFile(outBlank.absolutePath))
                try {
                    val expectedBarH = kotlin.math.round(640 * 0.085).toInt()
                    assertEquals(640, resAuto.width)
                    assertEquals(426 + expectedBarH, resAuto.height)
                    val diffVsExpected = meanAbsRegionDiff(bmpAuto, bmpExpected, 0, 426, 640, 426 + expectedBarH)
                    val diffVsBlank = meanAbsRegionDiff(bmpAuto, bmpBlank, 0, 426, 640, 426 + expectedBarH)
                    assertTrue(
                        "HEIC auto-EXIF watermark info bar must match explicit EXIF info bar (diff=$diffVsExpected)",
                        diffVsExpected < 0.5,
                    )
                    assertTrue(
                        "HEIC auto-EXIF watermark info bar must differ from manual override bar (diff=$diffVsBlank)",
                        diffVsBlank > 2.5,
                    )
                } finally {
                    bmpAuto.recycle()
                    bmpExpected.recycle()
                    bmpBlank.recycle()
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
