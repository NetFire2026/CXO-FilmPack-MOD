package dev.cxo.filmpack.app.export

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.ExifInterface
import android.net.Uri
import dev.cxo.filmpack.app.DiagnosticCodes
import dev.cxo.filmpack.app.DiagnosticSeverity
import dev.cxo.filmpack.app.ExperimentalDiagnostic
import dev.cxo.filmpack.app.ExperimentalDiagnosticItem
import dev.cxo.filmpack.app.SheetCrop
import dev.cxo.filmpack.app.SheetCropMode
import dev.cxo.filmpack.app.StageResult
import dev.cxo.filmpack.app.StripOrientation
import dev.cxo.filmpack.app.WatermarkOptions
import dev.cxo.filmpack.app.WatermarkStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Metadata carried into watermark rendering, mirroring iOS `WatermarkInfo` (`Encoder.swift`).
 */
internal data class WatermarkInfo(
    val film: String = "",
    val category: String = "",
    val strength: Int = 100,
    val number: Int = 1,
    val camera: String = "",
    val lens: String = "",
    val exposure: String = "",
    val caption: String = "",
    val dateText: String = "",
    val stampText: String = "",
) {
    val edgeParams: String
        get() = exposure.replace(" · ", "  ").uppercase(Locale.US)

    companion object {
        fun from(
            options: WatermarkOptions,
            filmName: String,
            filmCategory: String,
            strength: Int,
            frameNumber: Int,
            now: Date = Date(),
        ): WatermarkInfo {
            val resolvedDate = options.dateText.trim().ifEmpty {
                SimpleDateFormat("yyyy.MM.dd", Locale.US).format(now)
            }
            val resolvedStamp = SevenSegmentRenderer.formatStampText(options.dateText, now)
            return WatermarkInfo(
                film = filmName.trim(),
                category = filmCategory.trim(),
                strength = strength.coerceIn(0, 200),
                number = frameNumber.coerceAtLeast(1),
                camera = options.cameraText.trim(),
                exposure = options.exposureText.trim(),
                caption = options.caption.trim(),
                dateText = resolvedDate,
                stampText = resolvedStamp,
            )
        }

        fun from(
            context: Context,
            sourceUri: Uri?,
            options: WatermarkOptions,
            filmName: String,
            filmCategory: String,
            strength: Int,
            frameNumber: Int,
            now: Date = Date(),
        ): WatermarkInfo {
            val manualCamera = options.cameraText.trim()
            val manualExposure = options.exposureText.trim()
            val manualDate = options.dateText.trim()

            var exifCamera = ""
            var exifExposure = ""
            var exifDate: Date? = null

            if (sourceUri != null && sourceUri != Uri.EMPTY &&
                (manualCamera.isEmpty() || manualExposure.isEmpty() || manualDate.isEmpty())
            ) {
                runCatching {
                    context.contentResolver.openInputStream(sourceUri)?.use { stream ->
                        val exif = ExifInterface(stream)
                        if (manualCamera.isEmpty()) {
                            exifCamera = formatCamera(
                                make = exif.getAttribute(ExifInterface.TAG_MAKE),
                                model = exif.getAttribute(ExifInterface.TAG_MODEL),
                            )
                        }
                        if (manualExposure.isEmpty()) {
                            exifExposure = formatExposure(exif)
                        }
                        if (manualDate.isEmpty()) {
                            val rawDate = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)?.trim()
                            if (!rawDate.isNullOrEmpty()) {
                                exifDate = runCatching {
                                    SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US)
                                        .apply { isLenient = false }
                                        .parse(rawDate)
                                }.getOrNull()
                            }
                        }
                    }
                }
            }

            val resolvedDate: String
            val resolvedStamp: String
            if (manualDate.isNotEmpty()) {
                resolvedDate = manualDate
                resolvedStamp = SevenSegmentRenderer.formatStampText(manualDate, now)
            } else {
                val targetDate = exifDate ?: now
                resolvedDate = SimpleDateFormat("yyyy.MM.dd", Locale.US).format(targetDate)
                resolvedStamp = SevenSegmentRenderer.formatStampText("", targetDate)
            }

            return WatermarkInfo(
                film = filmName.trim(),
                category = filmCategory.trim(),
                strength = strength.coerceIn(0, 200),
                number = frameNumber.coerceAtLeast(1),
                camera = manualCamera.ifEmpty { exifCamera },
                exposure = manualExposure.ifEmpty { exifExposure },
                caption = options.caption.trim(),
                dateText = resolvedDate,
                stampText = resolvedStamp,
            )
        }

        private fun formatCamera(make: String?, model: String?): String {
            val mk = make?.trim().orEmpty()
            val md = model?.trim().orEmpty()
            if (mk.isEmpty()) return md
            if (md.isEmpty()) return mk
            return if (md.startsWith(mk, ignoreCase = true)) md else "$mk $md".trim()
        }

        private fun formatExposure(exif: ExifInterface): String {
            val parts = mutableListOf<String>()
            val iso = exif.getAttributeInt(ExifInterface.TAG_ISO_SPEED_RATINGS, 0)
                .takeIf { it > 0 }
                ?: exif.getAttributeInt("PhotographicSensitivity", 0)
                    .takeIf { it > 0 }
            if (iso != null && iso > 0) {
                parts += "ISO $iso"
            }
            val f = exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0)
            if (f.isFinite() && f > 0.0) {
                parts += "f/${trimmed(f)}"
            }
            val t = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
            if (t.isFinite() && t > 0.0) {
                val denom = if (t < 1.0) (1.0 / t).roundToInt() else 0
                parts += if (denom >= 2) "1/$denom" else "${trimmed(t)}s"
            }
            val mm = exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0)
            if (mm.isFinite() && mm > 0.0) {
                parts += "${mm.roundToInt()}mm"
            }
            return parts.joinToString(" · ")
        }

        private fun trimmed(value: Double): String {
            val s = String.format(Locale.US, "%.2f", value)
            if (!s.contains('.')) return s
            return s.trimEnd('0').trimEnd('.').ifEmpty { "0" }
        }
    }
}

/**
 * Film-strip artwork shared by `FILM_135`, `FILM_120`, and `ContactSheetRenderer`.
 * Faithfully ports `FilmStripArt` from iOS `Encoder.swift`.
 */
internal object FilmStripArt {
    // sRGB(0.94, 0.91, 0.83)
    val PAPER_COLOR: Int = Color.rgb(240, 232, 212)
    // sRGB(0.957, 0.929, 0.875) -> #F4EDDF
    private val HOLE_FILL_COLOR: Int = Color.rgb(244, 237, 223)

    private val condensedBoldTypeface: Typeface by lazy {
        Typeface.create("sans-serif-condensed", Typeface.BOLD)
    }

    data class Frame(
        val bitmap: Bitmap,
        val name: String,
        val params: String = "",
        val number: Int = 1,
        val rotate: Boolean = false,
        val crop: SheetCrop = SheetCrop(),
    )

    class Process(category: String, alphaScale: Float = 1f) {
        val ink: Int
        val glow: Int
        val numberSuffix: Boolean
        val presets135: List<String>
        val presets120: List<String>

        init {
            fun rgba(r: Float, g: Float, b: Float, a: Float): Int = Color.argb(
                (a * alphaScale * 255f).roundToInt().coerceIn(0, 255),
                (r * 255f).roundToInt().coerceIn(0, 255),
                (g * 255f).roundToInt().coerceIn(0, 255),
                (b * 255f).roundToInt().coerceIn(0, 255),
            )
            when (category) {
                "黑白胶片" -> {
                    ink = rgba(0.933f, 0.933f, 0.91f, 0.92f)
                    glow = rgba(0.94f, 0.94f, 0.92f, 0.35f)
                    numberSuffix = true
                    presets135 = listOf("135-36", "SAFETY FILM", "DX 5063", "PANCHROMATIC", "135")
                    presets120 = listOf("120", "SAFETY FILM", "PANCHROMATIC")
                }
                "正片", "直出正片" -> {
                    ink = rgba(0.976f, 0.765f, 0.58f, 0.92f)
                    glow = rgba(0.976f, 0.765f, 0.58f, 0.4f)
                    numberSuffix = false
                    presets135 = listOf("135-36", "E-6", "SAFETY FILM", "135")
                    presets120 = listOf("120", "E-6")
                }
                "电影胶片" -> {
                    ink = rgba(0.98f, 0.90f, 0.745f, 0.92f)
                    glow = rgba(0.98f, 0.90f, 0.745f, 0.35f)
                    numberSuffix = false
                    presets135 = listOf("EASTMAN", "KEEP FILM 5219", "ECN-2", "SAFETY FILM")
                    presets120 = listOf("EASTMAN", "ECN-2", "SAFETY FILM")
                }
                else -> {
                    ink = rgba(1f, 0.69f, 0.25f, 0.92f)
                    glow = rgba(1f, 0.667f, 0.235f, 0.45f)
                    numberSuffix = true
                    presets135 = listOf("135-36", "C-41", "DX 5063", "SAFETY FILM", "135")
                    presets120 = listOf("120", "C-41", "SAFETY FILM")
                }
            }
        }
    }

    class Spec(val is120: Boolean, val slotW: Double, val slotH: Double) {
        val gap: Double
        val bandH: Double
        val sprocketH: Double
        val textH: Double
        val shift: Double
        val pitch: Double
        val holeW: Double
        val padX: Double

        init {
            if (is120) {
                textH = kotlin.math.round(slotH * 0.044)
                sprocketH = 0.0
                shift = 0.0
                bandH = max(textH, kotlin.math.round(slotH * 0.02))
                padX = kotlin.math.round(slotH * 0.05)
                gap = kotlin.math.round(slotH * 0.085)
                pitch = slotH * (4.75 / 56.0)
                holeW = slotH * (2.8 / 56.0)
            } else {
                val mm = slotW / 36.0
                textH = kotlin.math.round(slotW * 0.068)
                sprocketH = kotlin.math.round(slotW * 0.1)
                shift = min(kotlin.math.round(slotW * 0.022), textH)
                bandH = max(sprocketH + textH - shift, kotlin.math.round(mm * (35.0 - 24.0) / 2.0))
                gap = max(0.0, mm * 38.0 - slotW)
                padX = gap / 2.0
                pitch = mm * 4.75
                holeW = kotlin.math.round(slotW * 0.058)
            }
        }

        val stripH: Double get() = slotH + 2.0 * bandH
        fun stripWidth(frames: Int): Double =
            frames * slotW + max(0, frames - 1) * gap + 2.0 * padX

        val markPitch: Double get() = slotW + gap
    }

    fun drawStrip(
        canvas: Canvas,
        spec: Spec,
        x: Double,
        y: Double,
        process: Process,
        rowIndex: Int,
        centeredHoles: Boolean,
        frames: List<Frame>,
    ) {
        if (frames.isEmpty()) return
        val stripW = spec.stripWidth(frames.size)
        val stripH = spec.stripH
        val radius = if (spec.is120) {
            max(2.0, kotlin.math.round(spec.slotW * 0.004))
        } else {
            max(6.0, kotlin.math.round(spec.slotW * 0.015))
        }.toFloat()

        val xf = x.toFloat()
        val yf = y.toFloat()
        val swf = stripW.toFloat()
        val shf = stripH.toFloat()
        val stripRect = RectF(xf, yf, xf + swf, yf + shf)
        val stripPath = roundedPath(stripRect, radius)

        // Drop shadow + dark film base
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.rgb(19, 17, 16)
            setShadowLayer(
                kotlin.math.round(spec.slotW * 0.05).toFloat().coerceAtLeast(1f),
                0f,
                kotlin.math.round(spec.slotW * 0.018).toFloat(),
                Color.argb(89, 26, 20, 13),
            )
        }
        canvas.drawPath(stripPath, shadowPaint)

        // Dark vertical gradient + subtle diagonal sheen clipped to strip
        canvas.save()
        canvas.clipPath(stripPath)
        val baseGrad = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, yf, 0f, yf + shf,
                intArrayOf(
                    0xFF231E19.toInt(),
                    0xFF161311.toInt(),
                    0xFF191512.toInt(),
                    0xFF151210.toInt(),
                    0xFF241F1A.toInt(),
                ),
                floatArrayOf(0f, 0.12f, 0.5f, 0.88f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(stripRect, baseGrad)

        val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                xf, yf, xf + swf * 0.55f, yf + shf,
                intArrayOf(
                    Color.argb(13, 255, 250, 235),
                    Color.argb(0, 255, 250, 235),
                    Color.argb(6, 255, 250, 235),
                    Color.argb(0, 255, 250, 235),
                ),
                floatArrayOf(0f, 0.35f, 0.8f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(stripRect, sheenPaint)
        canvas.restore()

        // Frames
        for (i in frames.indices) {
            val fx = x + spec.padX + i * spec.markPitch
            val fy = y + spec.bandH
            drawFrame(canvas, frames[i], fx, fy, spec)
        }

        // Sprockets (135 only)
        if (!spec.is120) {
            drawSprockets(canvas, spec, x, y + spec.textH - spec.shift, stripW, centeredHoles)
            drawSprockets(canvas, spec, x, y + stripH - spec.textH - spec.sprocketH + spec.shift, stripW, centeredHoles)
        }

        // Edge print
        if (spec.is120) {
            edgePrint120(canvas, spec, x, y, process, frames)
        } else {
            edgePrint135(canvas, spec, x, y, process, rowIndex, frames)
        }

        // Subtle outer rim highlight
        val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f
            color = Color.argb(18, 255, 248, 230)
        }
        val rimRect = RectF(xf + 0.5f, yf + 0.5f, xf + swf - 0.5f, yf + shf - 0.5f)
        canvas.drawPath(roundedPath(rimRect, radius), rimPaint)
    }

    private fun drawFrame(canvas: Canvas, f: Frame, x: Double, y: Double, spec: Spec) {
        val slot = RectF(x.toFloat(), y.toFloat(), (x + spec.slotW).toFloat(), (y + spec.slotH).toFloat())
        val radius = max(2.0, kotlin.math.round(spec.slotW * 0.008)).toFloat()
        val slotPath = roundedPath(slot, radius)

        canvas.save()
        canvas.clipPath(slotPath)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.rgb(27, 27, 27)
        }
        canvas.drawRect(slot, fillPaint)

        if (!f.bitmap.isRecycled && f.bitmap.width > 0 && f.bitmap.height > 0) {
            val iw = f.bitmap.width.toDouble()
            val ih = f.bitmap.height.toDouble()
            val sw = if (f.rotate) ih else iw
            val sh = if (f.rotate) iw else ih
            val zoom = if (f.crop.mode == SheetCropMode.CENTER) 1.0 else max(1.0, f.crop.zoom.toDouble())
            val baseScale = if (f.crop.mode == SheetCropMode.FIT) {
                min(spec.slotW / sw, spec.slotH / sh)
            } else {
                max(spec.slotW / sw, spec.slotH / sh)
            }
            val scale = baseScale * zoom
            val overflowX = max(0.0, (sw * scale - spec.slotW) / 2.0)
            val overflowY = max(0.0, (sh * scale - spec.slotH) / 2.0)
            val panX = if (f.crop.mode == SheetCropMode.CENTER) 0.0 else f.crop.x.toDouble().coerceIn(-1.0, 1.0)
            val panY = if (f.crop.mode == SheetCropMode.CENTER) 0.0 else f.crop.y.toDouble().coerceIn(-1.0, 1.0)

            canvas.translate(
                (slot.centerX() + panX * overflowX).toFloat(),
                (slot.centerY() + panY * overflowY).toFloat(),
            )
            if (f.rotate) {
                canvas.rotate(90f)
            }
            val drawW = (iw * scale).toFloat()
            val drawH = (ih * scale).toFloat()
            val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
            canvas.drawBitmap(
                f.bitmap,
                null,
                RectF(-drawW / 2f, -drawH / 2f, drawW / 2f, drawH / 2f),
                bmpPaint,
            )
        }
        canvas.restore()

        val frameRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f
            color = Color.argb(26, 255, 214, 150)
        }
        val innerRect = RectF(slot.left + 0.5f, slot.top + 0.5f, slot.right - 0.5f, slot.bottom - 0.5f)
        canvas.drawPath(roundedPath(innerRect, radius), frameRim)
    }

    private fun drawSprockets(
        canvas: Canvas,
        spec: Spec,
        x: Double,
        zoneY: Double,
        stripW: Double,
        centered: Boolean,
    ) {
        val holeH = kotlin.math.round(spec.sprocketH * 0.76)
        val holeY = zoneY + kotlin.math.round((spec.sprocketH - holeH) / 2.0)
        val r = max(2.0, kotlin.math.round(spec.holeW * 0.28)).toFloat()
        val margin = kotlin.math.round(spec.slotW * 0.04)
        val count = if (centered) {
            max(1, kotlin.math.round(stripW / spec.pitch).toInt())
        } else {
            max(0, floor((stripW - 2.0 * margin - spec.holeW) / spec.pitch).toInt() + 1)
        }
        val startX = if (centered) {
            x + (stripW - ((count - 1) * spec.pitch + spec.holeW)) / 2.0
        } else {
            x + margin
        }

        val holePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = HOLE_FILL_COLOR
        }
        val bevelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        for (i in 0 until count) {
            val hx = (startX + i * spec.pitch).toFloat()
            val hy = holeY.toFloat()
            val rect = RectF(hx, hy, hx + spec.holeW.toFloat(), hy + holeH.toFloat())
            val holePath = roundedPath(rect, r)
            canvas.drawPath(holePath, holePaint)

            canvas.save()
            canvas.clipPath(holePath)
            bevelPaint.shader = LinearGradient(
                0f, hy, 0f, hy + holeH.toFloat(),
                intArrayOf(
                    Color.argb(102, 40, 30, 18),
                    Color.argb(0, 40, 30, 18),
                    Color.argb(64, 255, 255, 255),
                ),
                floatArrayOf(0f, 0.35f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRect(rect, bevelPaint)
            canvas.restore()
        }
    }

    private fun edgePaint(size: Double, process: Process): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = condensedBoldTypeface
        textSize = size.toFloat()
        letterSpacing = 0.06f
        color = process.ink
        setShadowLayer(max(1.5, size * 0.22).toFloat(), 0f, 0f, process.glow)
    }

    private fun measureEdge(s: String, size: Double): Double {
        if (s.isEmpty()) return 0.0
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = condensedBoldTypeface
            textSize = size.toFloat()
            letterSpacing = 0.06f
        }
        return p.measureText(s).toDouble()
    }

    private fun drawEdgeText(
        canvas: Canvas,
        s: String,
        x: Double,
        cy: Double,
        size: Double,
        process: Process,
        maxWidth: Double? = null,
        rightAlign: Boolean = false,
    ): Double {
        if (s.isEmpty()) return 0.0
        val paint = edgePaint(size, process)
        val rawWidth = paint.measureText(s).toDouble()
        val squeeze = if (maxWidth != null && rawWidth > maxWidth && rawWidth > 0.0) {
            maxWidth / rawWidth
        } else {
            1.0
        }
        val drawn = rawWidth * squeeze

        val capBounds = Rect()
        paint.getTextBounds("H", 0, 1, capBounds)
        val capH = capBounds.height().toDouble().takeIf { it > 0.0 } ?: (size * 0.72)

        canvas.save()
        val drawX = if (rightAlign) x - drawn else x
        canvas.translate(drawX.toFloat(), (cy + capH / 2.0).toFloat())
        if (squeeze < 0.999) {
            canvas.scale(squeeze.toFloat(), 1f)
        }
        canvas.drawText(s, 0f, 0f, paint)
        canvas.restore()
        return drawn
    }

    private fun drawArrow(
        canvas: Canvas,
        x: Double,
        cy: Double,
        size: Double,
        process: Process,
        pointsLeft: Boolean = false,
    ): Double {
        val w = kotlin.math.round(size * 0.5)
        val h = kotlin.math.round(size * 0.56)
        val tip = (if (pointsLeft) x else x + w).toFloat()
        val back = (if (pointsLeft) x + w else x).toFloat()
        val path = Path().apply {
            moveTo(back, (cy - h / 2.0).toFloat())
            lineTo(tip, cy.toFloat())
            lineTo(back, (cy + h / 2.0).toFloat())
            close()
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = process.ink
            setShadowLayer(max(1.5, size * 0.22).toFloat(), 0f, 0f, process.glow)
        }
        canvas.drawPath(path, paint)
        return w
    }

    private fun drawBarcode(
        canvas: Canvas,
        x: Double,
        width: Double,
        cy: Double,
        height: Double,
        seed: Int,
        process: Process,
    ) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = process.ink
            setShadowLayer(max(1.5, height * 0.22).toFloat(), 0f, 0f, process.glow)
        }
        val unit = max(1.0, kotlin.math.round(height * 0.09))
        var bx = x
        var i = 0
        while (bx < x + width) {
            val raw = (seed.toLong() * 2654435761L + i.toLong() * 40503L) and 0xffffL
            val r = raw.toDouble() / 65535.0
            val bw = unit * (if (r > 0.62) 2.0 else 1.0)
            if (bx + bw > x + width) break
            canvas.drawRect(
                bx.toFloat(),
                (cy - height / 2.0).toFloat(),
                (bx + bw).toFloat(),
                (cy + height / 2.0).toFloat(),
                paint,
            )
            bx += bw + unit * (if (r < 0.3) 2.0 else 1.0)
            i++
        }
    }

    private fun edgePrint135(
        canvas: Canvas,
        spec: Spec,
        x: Double,
        y: Double,
        process: Process,
        rowIndex: Int,
        frames: List<Frame>,
    ) {
        val regular = max(11.0, kotlin.math.round(spec.textH * 0.9))
        val small = max(7.0, kotlin.math.round(regular * 0.7))
        val topCY = y + kotlin.math.round(spec.textH * 0.4)
        val botCY = y + spec.stripH - kotlin.math.round(spec.textH * 0.4)
        val preset = process.presets135[rowIndex % process.presets135.size]

        for (i in frames.indices) {
            val f = frames[i]
            val mx = x + spec.padX + i * spec.markPitch
            val name = f.name.uppercase(Locale.US)
            val start = mx + kotlin.math.round(spec.slotW * 0.02)
            val end = mx + spec.slotW - kotlin.math.round(spec.slotW * 0.02)
            val room = end - start

            var params = f.params
            fun fit(p: String): Double {
                val need = measureEdge(name, regular) + measureEdge(p, regular) + regular * 1.5
                return if (need > 0.0) min(1.0, room / need) else 1.0
            }

            var scale = if (params.isEmpty()) 1.0 else fit(params)
            if (scale < 0.85 && params.endsWith("MM")) {
                val cut = params.lastIndexOf("  ")
                if (cut >= 0) {
                    params = params.substring(0, cut)
                    scale = fit(params)
                }
            }

            if (params.isEmpty()) {
                val label = if (i % 2 == 0 || frames.size == 1) name else preset
                drawEdgeText(canvas, label, start, topCY, regular, process, maxWidth = room)
            } else if (scale < 0.7 && frames.size > 1) {
                val label = if (i % 2 == 0) name else params
                drawEdgeText(canvas, label, start, topCY, regular, process, maxWidth = room)
            } else {
                val size = kotlin.math.round(regular * max(scale, 0.55))
                drawEdgeText(canvas, name, start, topCY, size, process, maxWidth = room * 0.5)
                drawEdgeText(
                    canvas,
                    params,
                    end,
                    topCY,
                    size,
                    process,
                    maxWidth = max(1.0, room * 0.5 - regular),
                    rightAlign = true,
                )
            }

            drawEdgeText(canvas, "${f.number}", start, botCY, regular, process)
            var ax = mx + kotlin.math.round(spec.slotW * 0.36)
            ax += drawArrow(canvas, ax, botCY, regular, process) + regular * 0.25
            val dw = drawEdgeText(canvas, "${f.number}", ax, botCY, regular, process)
            if (process.numberSuffix) {
                drawEdgeText(canvas, "A", ax + dw, botCY - (regular - small) * 0.18, small, process)
            }
            drawBarcode(
                canvas,
                mx + spec.slotW * 0.6,
                spec.slotW * 0.26,
                botCY,
                regular * 0.62,
                f.number * 197 + rowIndex,
                process,
            )
            val sq = kotlin.math.round(regular * 0.34).toFloat()
            val sqPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = process.ink
                setShadowLayer(max(1.5, regular * 0.22).toFloat(), 0f, 0f, process.glow)
            }
            canvas.drawRect(
                (end - sq).toFloat(),
                (botCY - sq / 2f).toFloat(),
                end.toFloat(),
                (botCY + sq / 2f).toFloat(),
                sqPaint,
            )
        }
    }

    private fun edgePrint120(
        canvas: Canvas,
        spec: Spec,
        x: Double,
        y: Double,
        process: Process,
        frames: List<Frame>,
    ) {
        val regular = max(1.0, kotlin.math.round(spec.textH * 0.78))
        val topCY = y + kotlin.math.round(spec.textH * 0.52)
        val botCY = y + spec.stripH - spec.textH + kotlin.math.round(spec.textH * 0.52)

        for (i in frames.indices) {
            val f = frames[i]
            val mx = x + spec.padX + i * spec.markPitch
            val start = mx + kotlin.math.round(spec.slotW * 0.04)
            val end = mx + spec.slotW - kotlin.math.round(spec.slotW * 0.04)
            val room = end - start

            val nw = drawEdgeText(canvas, "${f.number}", start, topCY, regular, process)
            drawArrow(canvas, start + nw + regular * 0.35, topCY, regular, process, pointsLeft = true)

            val name = f.name.uppercase(Locale.US)
            if (f.params.isEmpty() || (i % 2 == 1 && frames.size > 1)) {
                val label = if (i % 2 == 1 && f.params.isNotEmpty()) f.params else name
                drawEdgeText(canvas, label, start, botCY, regular, process, maxWidth = room)
            } else {
                val need = measureEdge(name, regular) + measureEdge(f.params, regular) + regular * 1.5
                val scale = if (need > 0.0) min(1.0, room / need) else 1.0
                val size = kotlin.math.round(regular * max(0.55, scale))
                drawEdgeText(canvas, name, start, botCY, size, process, maxWidth = room * 0.5)
                drawEdgeText(
                    canvas,
                    f.params,
                    end,
                    botCY,
                    size,
                    process,
                    maxWidth = max(1.0, room * 0.5 - regular),
                    rightAlign = true,
                )
            }
        }
    }

    /**
     * Medium-format 120 film scan matching `FilmStripArt.scan120` (`Encoder.swift` L491-573).
     * Applies irregular gate border, dim edge markings, and row-by-row rebate grain without
     * allocating a full-frame heap buffer.
     */
    fun scan120(src: Bitmap, film: String, category: String, number: Int): Bitmap? {
        if (src.isRecycled || src.width <= 0 || src.height <= 0) return null
        val w = src.width.toDouble()
        val h = src.height.toDouble()
        val longEdge = max(w, h)
        val left = kotlin.math.round(longEdge * 0.022)
        val right = kotlin.math.round(longEdge * 0.048)
        val top = kotlin.math.round(longEdge * 0.045)
        val bottom = kotlin.math.round(longEdge * 0.062)
        val cw = w + left + right
        val ch = h + top + bottom
        val fw = cw.toInt().coerceAtLeast(1)
        val fh = ch.toInt().coerceAtLeast(1)

        val process = Process(category, alphaScale = 0.72f)

        fun hash(a: Int, b: Int): Double {
            var v = (a * 73856093) xor (b * 19349663) xor (number * 83492791)
            v = v xor (v ushr 13)
            v *= 0x5bd1e995
            v = v xor (v ushr 15)
            return (v and 0xffff).toDouble() / 65535.0
        }

        val out = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        // Warm-black scanner rebate (#0E0C0B)
        canvas.drawColor(Color.rgb(14, 12, 11))

        // Slightly irregular camera gate edge
        val step = (longEdge / 48.0).coerceAtLeast(1.0)
        val amp = longEdge * 0.0014
        val edge = Path()
        edge.moveTo(left.toFloat(), top.toFloat())
        var t = 0.0
        while (t < w) {
            t = min(w, t + step)
            edge.lineTo((left + t).toFloat(), (top + amp * hash(t.toInt(), 1)).toFloat())
        }
        t = 0.0
        while (t < h) {
            t = min(h, t + step)
            edge.lineTo((left + w - amp * hash(t.toInt(), 2)).toFloat(), (top + t).toFloat())
        }
        t = w
        while (t > 0.0) {
            t = max(0.0, t - step)
            edge.lineTo((left + t).toFloat(), (top + h - amp * hash(t.toInt(), 3)).toFloat())
        }
        t = h
        while (t > 0.0) {
            t = max(0.0, t - step)
            edge.lineTo((left + amp * hash(t.toInt(), 4)).toFloat(), (top + t).toFloat())
        }
        edge.close()

        canvas.save()
        canvas.clipPath(edge)
        val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        canvas.drawBitmap(
            src,
            null,
            RectF(left.toFloat(), top.toFloat(), (left + w).toFloat(), (top + h).toFloat()),
            bmpPaint,
        )
        canvas.restore()

        // Soft inner falloff where the image meets the rebate
        canvas.save()
        canvas.clipPath(edge)
        val falloffPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (longEdge * 0.0015).toFloat().coerceAtLeast(1f)
            color = Color.argb(230, 0, 0, 0)
            setShadowLayer((longEdge * 0.004).toFloat().coerceAtLeast(1f), 0f, 0f, Color.argb(217, 0, 0, 0))
        }
        canvas.drawPath(edge, falloffPaint)
        canvas.restore()

        // Edge markings, small and dim
        val size = kotlin.math.round(top * 0.34).coerceAtLeast(6.0)
        val tcy = top * 0.5 + (hash(7, 7) - 0.5) * size * 0.15
        val topMarks = listOf((number + 1) to 0.15, number to 0.74)
        for (k in topMarks.indices) {
            val (n, fx) = topMarks[k]
            val tx = left + w * fx + (hash(k, 9) - 0.5) * size
            val nw = drawEdgeText(canvas, "$n", tx, tcy, size, process)
            drawArrow(canvas, tx + nw + size * 0.6, tcy, size * 1.15, process, pointsLeft = true)
        }
        val bcy = top + h + bottom * 0.5 + (hash(8, 8) - 0.5) * size * 0.15
        var code = 5381
        for (ch in film) {
            code = (code * 33 + ch.code) and 0x7fffffff
        }
        drawEdgeText(canvas, "${1000 + code % 9000}", left + w * 0.035, bcy, size, process)
        val name = film.uppercase(Locale.US)
        val nameW = measureEdge(name, size)
        drawEdgeText(
            canvas,
            name,
            left + (w - min(nameW, w * 0.5)) / 2.0,
            bcy,
            size,
            process,
            maxWidth = w * 0.5,
        )
        drawEdgeText(canvas, "${number + 1}", cw - size * 0.35, bcy, size, process)

        // Fine grain in the rebate only (row-by-row to avoid full-image heap allocation)
        val x0 = left.toInt().coerceIn(0, fw)
        val x1 = (left + w).toInt().coerceIn(0, fw)
        val y0 = top.toInt().coerceIn(0, fh)
        val y1 = (top + h).toInt().coerceIn(0, fh)
        val row = IntArray(fw)
        for (y in 0 until fh) {
            out.getPixels(row, 0, fw, 0, y, fw, 1)
            val insideY = y in y0 until y1
            var x = 0
            while (x < fw) {
                if (insideY && x == x0) {
                    x = x1
                    continue
                }
                val c = row[x]
                var v = x * 374761393 + y * 668265263
                v = (v xor (v ushr 13)) * 1274126177
                val n = ((v ushr 24) and 15) - 7
                val r = (((c ushr 16) and 0xFF) + n).coerceIn(0, 255)
                val g = (((c ushr 8) and 0xFF) + n).coerceIn(0, 255)
                val b = ((c and 0xFF) + n).coerceIn(0, 255)
                row[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                x++
            }
            out.setPixels(row, 0, fw, 0, y, fw, 1)
        }

        return out
    }

    fun roundedPath(rect: RectF, radius: Float): Path {
        val r = min(radius, min(rect.width() / 2f, rect.height() / 2f)).coerceAtLeast(0f)
        return Path().apply { addRoundRect(rect, r, r, Path.Direction.CW) }
    }
}

/**
 * Renders all 7 `WatermarkStyle` variants (`NONE`, `FILM_135`, `FILM_120`, `INFO_BAR`, `DATE_STAMP`,
 * `PRINT`, `CORNER_TAG`) matching iOS `Encoder.swift` with R3 OOM/bitmap-size guards and cancellation support.
 */
internal object WatermarkRenderer {

    private const val MAX_OUTPUT_EDGE = 16384
    private const val MAX_OUTPUT_PIXELS = 128_000_000L

    private val sansRegular: Typeface by lazy { Typeface.create("sans-serif", Typeface.NORMAL) }
    private val sansMedium: Typeface by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val sansSemiBold: Typeface by lazy { Typeface.create("sans-serif", Typeface.BOLD) }
    private val serifItalic: Typeface by lazy { Typeface.create("serif", Typeface.ITALIC) }

    /** Signature directly compatible with `ExperimentalFacadeImpl.watermarkRenderer`. */
    fun apply(
        context: Context,
        bitmap: Bitmap,
        options: WatermarkOptions,
        filmName: String = "",
        filmCategory: String = "",
        strength: Int = 100,
        frameNumber: Int = 1,
    ): StageResult<Bitmap> = applyWithMetadata(
        context = context,
        bitmap = bitmap,
        options = options,
        info = WatermarkInfo.from(options, filmName, filmCategory, strength, frameNumber),
        cancelled = { false },
    )

    fun applyWithMetadata(
        context: Context,
        bitmap: Bitmap,
        options: WatermarkOptions,
        info: WatermarkInfo,
        cancelled: () -> Boolean = { false },
    ): StageResult<Bitmap> {
        checkCancelled(cancelled)
        if (options.style == WatermarkStyle.NONE) {
            return StageResult(bitmap)
        }
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            val diag = ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.EXPORT_WRITE_FAILED,
                    stage = "watermark",
                    severity = DiagnosticSeverity.WARNING,
                    userMessage = "输入图像无效，已跳过水印边框",
                    detail = "recycled=${bitmap.isRecycled}, size=${bitmap.width}x${bitmap.height}",
                ),
            )
            return StageResult(bitmap, listOf(diag))
        }

        val diagnostics = mutableListOf<ExperimentalDiagnosticItem>()
        return try {
            checkCancelled(cancelled)
            val safeSource = guardSourceScale(bitmap, options.style, diagnostics)
            val ownsScaledSource = safeSource !== bitmap
            try {
                checkCancelled(cancelled)
                val rendered = when (options.style) {
                    WatermarkStyle.NONE -> safeSource
                    WatermarkStyle.FILM_135 -> renderFramed135(safeSource, info, options.stripOrientation)
                    WatermarkStyle.FILM_120 -> FilmStripArt.scan120(
                        safeSource,
                        film = info.film.ifBlank { info.caption },
                        category = info.category,
                        number = info.number,
                    )
                    WatermarkStyle.INFO_BAR,
                    WatermarkStyle.DATE_STAMP,
                    WatermarkStyle.PRINT,
                    WatermarkStyle.CORNER_TAG -> renderDecorated(safeSource, options.style, info)
                }
                checkCancelled(cancelled)
                if (rendered == null) {
                    diagnostics += ExperimentalDiagnostic.emit(
                        ExperimentalDiagnosticItem(
                            code = DiagnosticCodes.EXPORT_WRITE_FAILED,
                            stage = "watermark",
                            severity = DiagnosticSeverity.WARNING,
                            userMessage = "水印画布创建失败，已回退无水印输出",
                        ),
                    )
                    StageResult(bitmap, diagnostics)
                } else {
                    StageResult(rendered, diagnostics)
                }
            } finally {
                if (ownsScaledSource && !safeSource.isRecycled) {
                    safeSource.recycle()
                }
            }
        } catch (t: Throwable) {
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            val code = if (t is OutOfMemoryError) {
                DiagnosticCodes.STAGE_OOM_RECOVERED
            } else {
                DiagnosticCodes.EXPORT_WRITE_FAILED
            }
            val diag = ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = code,
                    stage = "watermark",
                    severity = DiagnosticSeverity.WARNING,
                    userMessage = "水印绘制异常，已安全保留原图",
                    detail = ExperimentalDiagnostic.describeError(t),
                ),
                cause = t,
            )
            diagnostics += diag
            StageResult(bitmap, diagnostics)
        }
    }

    private fun guardSourceScale(
        src: Bitmap,
        style: WatermarkStyle,
        diagnostics: MutableList<ExperimentalDiagnosticItem>,
    ): Bitmap {
        // Estimate expansion multiplier for border styles (~1.35x max edge for 135/print)
        val marginFactor = when (style) {
            WatermarkStyle.FILM_135 -> 1.45
            WatermarkStyle.PRINT -> 1.25
            WatermarkStyle.FILM_120 -> 1.15
            WatermarkStyle.INFO_BAR -> 1.10
            else -> 1.0
        }
        val estMaxEdge = (max(src.width, src.height) * marginFactor)
        val estPixels = (src.width.toDouble() * marginFactor) * (src.height.toDouble() * marginFactor)
        if (estMaxEdge <= MAX_OUTPUT_EDGE && estPixels <= MAX_OUTPUT_PIXELS) {
            return src
        }
        val edgeScale = MAX_OUTPUT_EDGE / estMaxEdge
        val areaScale = kotlin.math.sqrt(MAX_OUTPUT_PIXELS / estPixels)
        val scale = min(edgeScale, areaScale).coerceAtMost(1.0)
        val targetW = (src.width * scale).roundToInt().coerceAtLeast(1)
        val targetH = (src.height * scale).roundToInt().coerceAtLeast(1)
        diagnostics += ExperimentalDiagnostic.emit(
            ExperimentalDiagnosticItem(
                code = DiagnosticCodes.STAGE_OOM_RECOVERED,
                stage = "watermark",
                severity = DiagnosticSeverity.WARNING,
                userMessage = "原图尺寸过大，绘制水印前已按安全尺寸缩放",
                detail = "${src.width}x${src.height} -> ${targetW}x${targetH}",
            ),
        )
        return Bitmap.createScaledBitmap(src, targetW, targetH, true)
    }

    private fun renderFramed135(
        src: Bitmap,
        info: WatermarkInfo,
        orientation: StripOrientation,
    ): Bitmap? {
        val w = src.width.toDouble()
        val h = src.height.toDouble()
        val portrait = w < h
        val landscape = orientation != StripOrientation.VERTICAL
        val spec = FilmStripArt.Spec(is120 = false, slotW = max(w, h), slotH = min(w, h))
        val pad = kotlin.math.round(spec.slotW * 0.08)
        val lw = spec.stripWidth(1) + 2.0 * pad
        val lh = spec.stripH + 2.0 * pad
        val fw = kotlin.math.round(if (landscape) lw else lh).toInt().coerceAtLeast(1)
        val fh = kotlin.math.round(if (landscape) lh else lw).toInt().coerceAtLeast(1)

        val out = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(FilmStripArt.PAPER_COLOR)

        if (!landscape) {
            // Matches CGAffineTransform(a: 0, b: -1, c: 1, d: 0, tx: 0, ty: lw) in top-down space
            canvas.translate(0f, lw.toFloat())
            canvas.rotate(-90f)
        }

        val frameTitle = info.film.ifBlank { info.caption }
        FilmStripArt.drawStrip(
            canvas = canvas,
            spec = spec,
            x = pad,
            y = pad,
            process = FilmStripArt.Process(info.category),
            rowIndex = 0,
            centeredHoles = true,
            frames = listOf(
                FilmStripArt.Frame(
                    bitmap = src,
                    name = frameTitle,
                    params = info.edgeParams,
                    number = info.number,
                    rotate = portrait,
                ),
            ),
        )
        return out
    }

    private fun renderDecorated(src: Bitmap, style: WatermarkStyle, info: WatermarkInfo): Bitmap? {
        val w = src.width.toDouble()
        val h = src.height.toDouble()
        val longEdge = max(w, h)
        val shortEdge = min(w, h)

        var cw = w
        var ch = h
        var ox = 0.0
        var oy = 0.0
        var bar = 0.0
        var side = 0.0
        var bottom = 0.0

        when (style) {
            WatermarkStyle.INFO_BAR -> {
                bar = kotlin.math.round(longEdge * 0.085)
                ch = h + bar
            }
            WatermarkStyle.PRINT -> {
                side = kotlin.math.round(longEdge * 0.045)
                bottom = kotlin.math.round(longEdge * 0.15)
                cw = w + 2.0 * side
                ch = h + side + bottom
                ox = side
                oy = side
            }
            else -> Unit
        }

        val fw = kotlin.math.round(cw).toInt().coerceAtLeast(1)
        val fh = kotlin.math.round(ch).toInt().coerceAtLeast(1)
        val out = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        if (style == WatermarkStyle.INFO_BAR) {
            canvas.drawColor(Color.WHITE)
        } else if (style == WatermarkStyle.PRINT) {
            // rgb(0.984, 0.980, 0.965)
            canvas.drawColor(Color.rgb(251, 250, 246))
        }

        val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        canvas.drawBitmap(
            src,
            null,
            RectF(ox.toFloat(), oy.toFloat(), (ox + w).toFloat(), (oy + h).toFloat()),
            imgPaint,
        )

        when (style) {
            WatermarkStyle.INFO_BAR -> {
                val pad = bar * 0.45
                val ink = Color.rgb(28, 28, 28)
                val mid = Color.rgb(59, 59, 59)
                val soft = Color.rgb(138, 138, 138)

                val title = info.film.ifBlank { info.caption }
                drawLabel(
                    canvas,
                    title,
                    x = pad.toFloat(),
                    baseline = (h + bar * 0.47).toFloat(),
                    paint = textPaint(bar * 0.30, sansSemiBold, ink),
                )
                val leftSub = if (info.category.isNotBlank()) {
                    "${info.category} · 强度 ${info.strength}%"
                } else {
                    "强度 ${info.strength}%"
                }
                drawLabel(
                    canvas,
                    leftSub,
                    x = pad.toFloat(),
                    baseline = (h + bar * 0.78).toFloat(),
                    paint = textPaint(bar * 0.20, sansRegular, soft),
                )

                val topRight = info.exposure.ifEmpty { info.dateText }
                drawLabel(
                    canvas,
                    topRight,
                    x = (w - pad).toFloat(),
                    baseline = (h + bar * 0.47).toFloat(),
                    paint = textPaint(bar * 0.24, sansMedium, mid, tabularDigits = true),
                    anchor = 1f,
                )
                val subRight = listOf(
                    info.camera,
                    if (info.exposure.isEmpty()) "" else info.dateText,
                ).filter { it.isNotBlank() }.joinToString(" · ")
                drawLabel(
                    canvas,
                    subRight,
                    x = (w - pad).toFloat(),
                    baseline = (h + bar * 0.78).toFloat(),
                    paint = textPaint(bar * 0.20, sansRegular, soft, tabularDigits = true),
                    anchor = 1f,
                )
            }
            WatermarkStyle.DATE_STAMP -> {
                SevenSegmentRenderer.draw(
                    canvas = canvas,
                    text = info.stampText,
                    right = (w - longEdge * 0.035).toFloat(),
                    baseline = (h - longEdge * 0.035).toFloat(),
                    height = (shortEdge * 0.042).toFloat(),
                )
            }
            WatermarkStyle.PRINT -> {
                val captionText = info.caption.ifBlank {
                    listOf(info.film, info.dateText).filter { it.isNotBlank() }.joinToString(" · ")
                }
                drawLabel(
                    canvas,
                    captionText,
                    x = (cw / 2.0).toFloat(),
                    baseline = (side + h + bottom * 0.58).toFloat(),
                    paint = textPaint(bottom * 0.30, serifItalic, Color.rgb(74, 74, 74)),
                    anchor = 0.5f,
                )
            }
            WatermarkStyle.CORNER_TAG -> {
                val size = shortEdge * 0.03
                val font = textPaint(size, sansMedium, Color.WHITE)
                val text = when {
                    info.film.isNotBlank() && info.caption.isNotBlank() -> "${info.film} · ${info.caption}"
                    info.film.isNotBlank() -> "${info.film} · 强度 ${info.strength}%"
                    info.caption.isNotBlank() -> info.caption
                    else -> "强度 ${info.strength}%"
                }
                val padX = size * 0.9
                val padY = size * 0.55
                val pw = font.measureText(text).toDouble() + 2.0 * padX
                val ph = size + 2.0 * padY
                val left = (longEdge * 0.03).toFloat()
                val top = (h - longEdge * 0.03 - ph).toFloat()
                val pill = RectF(left, top, (left + pw).toFloat(), (top + ph).toFloat())
                val pillRadius = (ph / 2.0).toFloat()
                val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    setStyle(Paint.Style.FILL)
                    color = Color.argb(115, 0, 0, 0) // alpha = 0.45
                }
                canvas.drawRoundRect(pill, pillRadius, pillRadius, pillPaint)
                drawLabel(
                    canvas,
                    text,
                    x = (pill.left + padX).toFloat(),
                    baseline = (pill.top + padY + size * 0.82).toFloat(),
                    paint = font,
                )
            }
            else -> Unit
        }
        return out
    }

    private fun textPaint(
        size: Double,
        tf: Typeface,
        colorInt: Int,
        tabularDigits: Boolean = false,
    ): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = tf
        textSize = size.toFloat().coerceAtLeast(1f)
        color = colorInt
        if (tabularDigits) {
            fontFeatureSettings = "tnum"
        }
    }

    private fun drawLabel(
        canvas: Canvas,
        s: String,
        x: Float,
        baseline: Float,
        paint: Paint,
        anchor: Float = 0f,
    ) {
        if (s.isEmpty()) return
        val width = paint.measureText(s)
        canvas.drawText(s, x - width * anchor, baseline, paint)
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) {
            throw CancellationException("水印渲染已取消")
        }
    }
}
