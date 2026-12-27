package dev.cxo.filmpack.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.test.InstrumentationTestCase
import android.view.View
import dev.cxo.filmpack.app.export.ContactSheetFrame
import dev.cxo.filmpack.app.export.ContactSheetRenderer
import dev.cxo.filmpack.app.export.PerPhotoSheetCropView
import dev.cxo.filmpack.app.export.SevenSegmentRenderer
import dev.cxo.filmpack.app.export.WatermarkInfo
import dev.cxo.filmpack.app.export.WatermarkOptionsPanel
import dev.cxo.filmpack.app.export.WatermarkRenderer
import java.util.concurrent.CancellationException
import kotlin.math.max
import kotlin.math.roundToInt

@Suppress("DEPRECATION")
class WatermarkAndContactSheetTest : InstrumentationTestCase() {

    private fun solidBitmap(width: Int, height: Int, color: Int): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(color)
        return bmp
    }

    private fun countMatchingPixels(
        bitmap: Bitmap,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        predicate: (r: Int, g: Int, b: Int) -> Boolean,
    ): Int {
        val sx = x0.coerceIn(0, bitmap.width)
        val sy = y0.coerceIn(0, bitmap.height)
        val ex = x1.coerceIn(sx, bitmap.width)
        val ey = y1.coerceIn(sy, bitmap.height)
        var hits = 0
        for (y in sy until ey) {
            for (x in sx until ex) {
                val c = bitmap.getPixel(x, y)
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                if (predicate(r, g, b)) hits++
            }
        }
        return hits
    }

    fun testSevenSegmentRendererDrawsOrangeDigitsAndFormatsDate() {
        check(SevenSegmentRenderer.formatStampText("2026.12.16") == "'26  12  16")
        check(SevenSegmentRenderer.formatStampText("2025:04:09 18:30:00") == "'25  04  09")
        check(SevenSegmentRenderer.formatStampText("'24  01  02") == "'24  01  02")

        val bmp = solidBitmap(400, 120, Color.rgb(16, 18, 22))
        try {
            val canvas = Canvas(bmp)
            SevenSegmentRenderer.draw(canvas, "'26  12  16", right = 370f, baseline = 92f, height = 34f)
            val orangePixels = countMatchingPixels(bmp, 150, 40, 385, 105) { r, g, b ->
                r >= 190 && g in 70..225 && b < 140 && r > b + 70
            }
            check(orangePixels > 120) { "Expected warm orange 7-segment LED pixels, found $orangePixels" }

            val topLeftChanged = countMatchingPixels(bmp, 0, 0, 80, 40) { r, g, b ->
                r != 16 || g != 18 || b != 22
            }
            check(topLeftChanged == 0) { "Expected top-left region untouched, found $topLeftChanged changed pixels" }
        } finally {
            bmp.recycle()
        }
    }

    fun testAllSevenWatermarkStyles() {
        val context = instrumentation.targetContext
        val landscape = solidBitmap(600, 400, Color.rgb(42, 68, 96))
        val portrait = solidBitmap(400, 600, Color.rgb(42, 68, 96))
        try {
            // 1. NONE -> passthrough
            val noneRes = WatermarkRenderer.apply(
                context,
                landscape,
                WatermarkOptions(style = WatermarkStyle.NONE),
                filmName = "Kodak Portra 400",
                filmCategory = "彩色负片",
            )
            check(noneRes.value === landscape) { "NONE must pass through source bitmap" }
            check(noneRes.diagnostics.isEmpty())

            // 2. FILM_135 (AUTO, HORIZONTAL, VERTICAL)
            val f135Auto = WatermarkRenderer.apply(
                context,
                portrait,
                WatermarkOptions(
                    style = WatermarkStyle.FILM_135,
                    stripOrientation = StripOrientation.AUTO,
                    exposureText = "ISO 400 · f/2.8 · 1/250 · 35mm",
                ),
                filmName = "Portra 400",
                filmCategory = "彩色负片",
                strength = 100,
                frameNumber = 12,
            )
            val out135Auto = f135Auto.value
            try {
                check(out135Auto !== portrait)
                check(out135Auto.width > out135Auto.height) {
                    "AUTO 135 strip should run horizontally: ${out135Auto.width}x${out135Auto.height}"
                }
                val corner = out135Auto.getPixel(2, 2)
                check(Color.red(corner) == 240 && Color.green(corner) == 232 && Color.blue(corner) == 212) {
                    "Expected warm paper mat at outer corner, got rgb(${Color.red(corner)},${Color.green(corner)},${Color.blue(corner)})"
                }
                val amberTextHits = countMatchingPixels(
                    out135Auto,
                    out135Auto.width / 8,
                    0,
                    out135Auto.width * 7 / 8,
                    out135Auto.height / 4,
                ) { r, g, b -> r > 180 && g > 100 && b < 110 }
                check(amberTextHits > 30) { "Expected amber C-41 edge print pixels, got $amberTextHits" }
                val sprocketHoleHits = countMatchingPixels(
                    out135Auto,
                    out135Auto.width / 6,
                    out135Auto.height / 10,
                    out135Auto.width * 5 / 6,
                    out135Auto.height / 3,
                ) { r, g, b -> r > 220 && g > 215 && b > 195 }
                check(sprocketHoleHits > 100) { "Expected bright sprocket hole pixels, got $sprocketHoleHits" }
            } finally {
                if (out135Auto !== portrait) out135Auto.recycle()
            }

            val f135Vert = WatermarkRenderer.apply(
                context,
                portrait,
                WatermarkOptions(
                    style = WatermarkStyle.FILM_135,
                    stripOrientation = StripOrientation.VERTICAL,
                ),
                filmName = "Ilford HP5",
                filmCategory = "黑白胶片",
                frameNumber = 7,
            )
            val out135Vert = f135Vert.value
            try {
                check(out135Vert.height > out135Vert.width) {
                    "VERTICAL 135 strip should be taller than wide: ${out135Vert.width}x${out135Vert.height}"
                }
            } finally {
                if (out135Vert !== portrait) out135Vert.recycle()
            }

            // 3. FILM_120
            val f120Res = WatermarkRenderer.apply(
                context,
                landscape,
                WatermarkOptions(style = WatermarkStyle.FILM_120),
                filmName = "Fuji Pro 400H",
                filmCategory = "彩色负片",
                frameNumber = 5,
            )
            val out120 = f120Res.value
            try {
                val longEdge = 600.0
                val expectedW = 600 + (longEdge * 0.022).roundToInt() + (longEdge * 0.048).roundToInt()
                val expectedH = 400 + (longEdge * 0.045).roundToInt() + (longEdge * 0.062).roundToInt()
                check(out120.width == expectedW && out120.height == expectedH) {
                    "FILM_120 dimensions ${out120.width}x${out120.height} != ${expectedW}x${expectedH}"
                }
                val bottomMarkHits = countMatchingPixels(
                    out120,
                    0,
                    out120.height - (longEdge * 0.062).roundToInt(),
                    out120.width,
                    out120.height,
                ) { r, g, b -> r > 120 && g > 70 && b < 100 }
                check(bottomMarkHits > 15) { "Expected dim amber 120 edge markings, got $bottomMarkHits" }
            } finally {
                if (out120 !== landscape) out120.recycle()
            }

            // 4. INFO_BAR
            val infoRes = WatermarkRenderer.apply(
                context,
                landscape,
                WatermarkOptions(
                    style = WatermarkStyle.INFO_BAR,
                    dateText = "2026.12.16",
                    cameraText = "Leica M6",
                    exposureText = "ISO 400 · f/2 · 1/500",
                ),
                filmName = "Kodak Gold 200",
                filmCategory = "彩色负片",
                strength = 85,
            )
            val outInfo = infoRes.value
            try {
                val expectedBar = (600.0 * 0.085).roundToInt()
                check(outInfo.width == 600 && outInfo.height == 400 + expectedBar)
                val cornerWhite = outInfo.getPixel(outInfo.width - 1, outInfo.height - 1)
                check(cornerWhite == Color.WHITE) { "Expected white INFO_BAR bottom background" }
                val leftTextHits = countMatchingPixels(outInfo, 10, 405, 280, outInfo.height - 2) { r, g, b ->
                    r < 190 && g < 190 && b < 190
                }
                val rightTextHits = countMatchingPixels(outInfo, 320, 405, 590, outInfo.height - 2) { r, g, b ->
                    r < 190 && g < 190 && b < 190
                }
                check(leftTextHits > 80 && rightTextHits > 80) {
                    "Expected INFO_BAR text pixels on left ($leftTextHits) and right ($rightTextHits)"
                }
            } finally {
                if (outInfo !== landscape) outInfo.recycle()
            }

            // 5. DATE_STAMP
            val dateRes = WatermarkRenderer.apply(
                context,
                landscape,
                WatermarkOptions(style = WatermarkStyle.DATE_STAMP, dateText = "2026.12.16"),
            )
            val outDate = dateRes.value
            try {
                check(outDate.width == 600 && outDate.height == 400)
                val ledHits = countMatchingPixels(outDate, 430, 340, 595, 395) { r, g, b ->
                    r > 180 && g > 60 && r > b + 60
                }
                check(ledHits > 60) { "Expected orange DATE_STAMP LED pixels, got $ledHits" }
            } finally {
                if (outDate !== landscape) outDate.recycle()
            }

            // 6. PRINT
            val printRes = WatermarkRenderer.apply(
                context,
                landscape,
                WatermarkOptions(
                    style = WatermarkStyle.PRINT,
                    caption = "Kyoto Autumn · Portra 400",
                    dateText = "2026.12.16",
                ),
                filmName = "Portra 400",
            )
            val outPrint = printRes.value
            try {
                val side = (600.0 * 0.045).roundToInt()
                val bottom = (600.0 * 0.15).roundToInt()
                check(outPrint.width == 600 + 2 * side && outPrint.height == 400 + side + bottom)
                val mat = outPrint.getPixel(0, 0)
                check(Color.red(mat) == 251 && Color.green(mat) == 250 && Color.blue(mat) == 246)
                val captionHits = countMatchingPixels(
                    outPrint,
                    outPrint.width / 4,
                    side + 400 + 10,
                    outPrint.width * 3 / 4,
                    outPrint.height - 10,
                ) { r, g, b -> r < 180 && g < 180 && b < 180 }
                check(captionHits > 50) { "Expected PRINT caption pixels, got $captionHits" }
            } finally {
                if (outPrint !== landscape) outPrint.recycle()
            }

            // 7. CORNER_TAG
            val tagRes = WatermarkRenderer.apply(
                context,
                landscape,
                WatermarkOptions(style = WatermarkStyle.CORNER_TAG),
                filmName = "Cinestill 800T",
                strength = 90,
            )
            val outTag = tagRes.value
            try {
                check(outTag.width == 600 && outTag.height == 400)
                val whiteTextHits = countMatchingPixels(outTag, 18, 350, 280, 390) { r, g, b ->
                    r > 200 && g > 200 && b > 200
                }
                check(whiteTextHits > 35) { "Expected white CORNER_TAG text pixels, got $whiteTextHits" }
                val pillDarkHits = countMatchingPixels(outTag, 18, 350, 280, 390) { r, g, b ->
                    r < 32 && g < 50 && b < 68
                }
                check(pillDarkHits > 200) { "Expected translucent dark pill background, got $pillDarkHits" }
            } finally {
                if (outTag !== landscape) outTag.recycle()
            }
        } finally {
            landscape.recycle()
            portrait.recycle()
        }
    }

    fun testWatermarkCancellationAndRecycledFallback() {
        val context = instrumentation.targetContext
        val src = solidBitmap(120, 90, Color.DKGRAY)
        var cancelled = false
        try {
            try {
                WatermarkRenderer.applyWithMetadata(
                    context = context,
                    bitmap = src,
                    options = WatermarkOptions(style = WatermarkStyle.INFO_BAR),
                    info = WatermarkInfo(film = "Test", strength = 100),
                    cancelled = { true },
                )
            } catch (_: CancellationException) {
                cancelled = true
            }
            check(cancelled) { "WatermarkRenderer must rethrow CancellationException" }
        } finally {
            src.recycle()
        }

        // Recycled bitmap fallback must not crash and must emit diagnostic
        val fallback = WatermarkRenderer.apply(
            context,
            src,
            WatermarkOptions(style = WatermarkStyle.PRINT),
            filmName = "Test",
        )
        check(fallback.value === src)
        check(fallback.diagnostics.any { it.code == DiagnosticCodes.EXPORT_WRITE_FAILED })
    }

    fun testContactSheetF135F120CropVerticalAndRecycling() {
        val context = instrumentation.targetContext
        val frames135 = (0 until 6).map { idx ->
            val landscape = idx % 2 == 0
            val color = Color.rgb(40 + idx * 25, 90, 180 - idx * 20)
            val bmp = if (landscape) solidBitmap(300, 200, color) else solidBitmap(200, 300, color)
            ContactSheetFrame(
                bitmap = bmp,
                name = "Film ${idx + 1}",
                category = "彩色负片",
                params = "ISO 400  F/2.8",
                vertical = idx == 1, // Keep one portrait frame upright
                crop = if (idx == 1) SheetCrop(x = 0.25f, y = -0.25f, zoom = 1.4f, mode = SheetCropMode.FREE)
                else SheetCrop(mode = SheetCropMode.FIT),
                recycleAfterDraw = true,
            )
        }

        val horizRes = ContactSheetRenderer.render(
            context = context,
            frames = frames135,
            options = ContactSheetOptions(format = SheetFormat.F135, sheetColumns = 4, sheetVertical = false),
            cellEdge = 240,
        )
        val horizSheet = requireNotNull(horizRes.value)
        try {
            check(horizRes.diagnostics.isEmpty())
            check(horizSheet.width > horizSheet.height) {
                "4-col 2-row 135 sheet should be wider than tall: ${horizSheet.width}x${horizSheet.height}"
            }
            val paperCorner = horizSheet.getPixel(0, 0)
            check(Color.red(paperCorner) == 240 && Color.green(paperCorner) == 232 && Color.blue(paperCorner) == 212)
            check(frames135.all { it.bitmap.isRecycled }) {
                "Expected recycleAfterDraw=true to recycle intermediate frame bitmaps"
            }

            // Re-render vertical sheet and F120 sheet
            val framesVert = (0 until 4).map { idx ->
                ContactSheetFrame(
                    bitmap = solidBitmap(240, 240, Color.rgb(60 + idx * 30, 110, 140)),
                    name = "Medium $idx",
                    category = "正片",
                    recycleAfterDraw = true,
                )
            }
            val vertRes = ContactSheetRenderer.render(
                context = context,
                frames = framesVert,
                options = ContactSheetOptions(format = SheetFormat.F120, sheetColumns = 2, sheetVertical = true),
                cellEdge = 220,
            )
            val vertSheet = requireNotNull(vertRes.value)
            try {
                check(vertSheet.height > 0 && vertSheet.width > 0)
                // With 2 cols and 2 rows of square 120 slots, sheetW < sheetH when margin+gap+bands accumulate;
                // transposing via sheetVertical swaps dimensions relative to horizontal layout.
                val expectedLayout = ContactSheetRenderer.computeLayout(
                    frameCount = 4,
                    options = ContactSheetOptions(format = SheetFormat.F120, sheetColumns = 2, sheetVertical = true),
                    requestedCellEdge = 220,
                )
                check(vertSheet.width == expectedLayout.width && vertSheet.height == expectedLayout.height)
                check(framesVert.all { it.bitmap.isRecycled })
            } finally {
                vertSheet.recycle()
            }
        } finally {
            horizSheet.recycle()
        }
    }

    fun testContactSheetClampsAt8192AndEmitsDiagnostic() {
        val context = instrumentation.targetContext
        val sample = solidBitmap(120, 80, Color.rgb(90, 120, 150))
        try {
            val frames = List(16) { idx ->
                ContactSheetFrame(
                    bitmap = sample,
                    name = "Frame $idx",
                    category = "电影胶片",
                    recycleAfterDraw = false,
                )
            }
            val res = ContactSheetRenderer.render(
                context = context,
                frames = frames,
                options = ContactSheetOptions(format = SheetFormat.F135, sheetColumns = 8, sheetVertical = false),
                cellEdge = 2200,
            )
            val sheet = requireNotNull(res.value)
            try {
                check(max(sheet.width, sheet.height) <= ContactSheetRenderer.MAX_SHEET_EDGE) {
                    "Expected clamped edge <= 8192, got ${sheet.width}x${sheet.height}"
                }
                check(res.diagnostics.any { it.code == DiagnosticCodes.CONTACT_SHEET_CLAMPED }) {
                    "Expected CONTACT_SHEET_CLAMPED diagnostic, got ${res.diagnostics}"
                }
            } finally {
                sheet.recycle()
            }
        } finally {
            sample.recycle()
        }
    }

    fun testWatermarkOptionsUiControls() {
        val context = instrumentation.targetContext
        val panel = WatermarkOptionsPanel(context)
        panel.findViewWithTag<View>("watermark_style_${WatermarkStyle.PRINT.name}").performClick()
        check(panel.currentWatermarkOptions().style == WatermarkStyle.PRINT)
        check(panel.captionInput.visibility == View.VISIBLE)
        check(panel.dateInput.visibility == View.VISIBLE)

        panel.captionInput.setText("Osaka Film Walk")
        panel.dateInput.setText("2026.12.16")
        panel.findViewWithTag<View>("watermark_style_${WatermarkStyle.FILM_135.name}").performClick()
        panel.findViewWithTag<View>("strip_orientation_${StripOrientation.VERTICAL.name}").performClick()

        val wm = panel.currentWatermarkOptions()
        check(wm.style == WatermarkStyle.FILM_135)
        check(wm.stripOrientation == StripOrientation.VERTICAL)
        check(wm.caption == "Osaka Film Walk")
        check(wm.dateText == "2026.12.16")

        panel.setContactSheetMode(true)
        check(panel.isContactSheetMode())
        panel.findViewWithTag<View>("sheet_format_${SheetFormat.F120.name}").performClick()
        panel.findViewWithTag<View>("sheet_columns_5").performClick()
        panel.sheetVerticalSwitch.isChecked = true

        val sheetOpts = panel.currentContactSheetOptions()
        check(sheetOpts.format == SheetFormat.F120)
        check(sheetOpts.sheetColumns == 5)
        check(sheetOpts.sheetVertical)

        val cropView = PerPhotoSheetCropView(context)
        cropView.setVertical(true)
        cropView.selectMode(SheetCropMode.CENTER)
        check(cropView.currentVertical())
        check(cropView.currentCrop().mode == SheetCropMode.CENTER)
        check(cropView.currentCrop().zoom == 1f)
    }
}
