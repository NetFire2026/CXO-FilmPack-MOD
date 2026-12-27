package dev.cxo.filmpack.app.export

import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min

/**
 * Vector 7-segment LED date stamp renderer matching iOS `Encoder.swift` (`SevenSegment`).
 * Draws slanted hexagonal LED segments with a warm red-orange outer bloom and a hotter inner core.
 */
internal object SevenSegmentRenderer {

    private val segmentMap: Map<Char, String> = mapOf(
        '0' to "abcdef",
        '1' to "bc",
        '2' to "abged",
        '3' to "abgcd",
        '4' to "fgbc",
        '5' to "afgcd",
        '6' to "afgedc",
        '7' to "abc",
        '8' to "abcdefg",
        '9' to "abcdfg",
    )

    // sRGB(1, 0.55, 0.16, 0.95)
    private val BODY_COLOR = Color.argb(242, 255, 140, 41)
    // sRGB(1, 0.32, 0.04, 0.75)
    private val OUTER_GLOW_COLOR = Color.argb(191, 255, 82, 10)
    // sRGB(1, 0.78, 0.45, 0.55)
    private val CORE_COLOR = Color.argb(140, 255, 199, 115)
    // sRGB(1, 0.6, 0.2, 0.9)
    private val CORE_GLOW_COLOR = Color.argb(230, 255, 153, 51)

    fun draw(canvas: Canvas, text: String, right: Float, baseline: Float, height: Float) {
        if (text.isEmpty() || height <= 0f) return

        val w = height * 0.52f
        val t = height * 0.13f
        val g = t * 0.22f
        val gap = height * 0.2f

        fun advance(c: Char): Float = when (c) {
            ' ' -> w * 0.45f
            '\'' -> t * 2.2f
            else -> w + gap
        }

        var total = 0f
        for (c in text) total += advance(c)
        total -= gap
        if (total <= 0f) return

        var x0 = right - total
        val slant = 0.1f
        val path = Path()

        fun px(x: Float, y: Float): Float = x + (baseline - y) * slant

        fun addSegment(x: Float, y: Float, sw: Float, sh: Float) {
            if (sw <= 0f || sh <= 0f) return
            val horizontal = sw > sh
            val k = min(sw, sh) / 2f
            if (horizontal) {
                path.moveTo(px(x, y + k), y + k)
                path.lineTo(px(x + k, y), y)
                path.lineTo(px(x + sw - k, y), y)
                path.lineTo(px(x + sw, y + k), y + k)
                path.lineTo(px(x + sw - k, y + sh), y + sh)
                path.lineTo(px(x + k, y + sh), y + sh)
            } else {
                path.moveTo(px(x + k, y), y)
                path.lineTo(px(x + sw, y + k), y + k)
                path.lineTo(px(x + sw, y + sh - k), y + sh - k)
                path.lineTo(px(x + k, y + sh), y + sh)
                path.lineTo(px(x, y + sh - k), y + sh - k)
                path.lineTo(px(x, y + k), y + k)
            }
            path.close()
        }

        val top = baseline - height
        val mid = baseline - height / 2f
        for (c in text) {
            if (c == '\'') {
                addSegment(x0, top, t, height * 0.3f)
            } else {
                val segs = segmentMap[c]
                if (segs != null) {
                    for (s in segs) {
                        when (s) {
                            'a' -> addSegment(x0 + g, top, w - 2f * g, t)
                            'g' -> addSegment(x0 + g, mid - t / 2f, w - 2f * g, t)
                            'd' -> addSegment(x0 + g, baseline - t, w - 2f * g, t)
                            'f' -> addSegment(x0, top + g, t, height / 2f - 2f * g)
                            'b' -> addSegment(x0 + w - t, top + g, t, height / 2f - 2f * g)
                            'e' -> addSegment(x0, mid + g, t, height / 2f - 2f * g)
                            'c' -> addSegment(x0 + w - t, mid + g, t, height / 2f - 2f * g)
                        }
                    }
                }
            }
            x0 += advance(c)
        }

        if (path.isEmpty) return

        // Pass 1: Soft outer red-orange bloom
        val outerBlur = (height * 0.35f).coerceAtLeast(1f)
        val bloomPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = OUTER_GLOW_COLOR
            maskFilter = BlurMaskFilter(outerBlur, BlurMaskFilter.Blur.NORMAL)
        }
        canvas.drawPath(path, bloomPaint)

        // Pass 2: Main orange LED segment body with tight orange shadow halo
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = BODY_COLOR
            setShadowLayer((height * 0.18f).coerceAtLeast(0.5f), 0f, 0f, OUTER_GLOW_COLOR)
        }
        canvas.drawPath(path, bodyPaint)

        // Pass 3: Hot brighter core over the same segments
        val coreGlowRadius = (height * 0.08f).coerceAtLeast(0.5f)
        val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = CORE_COLOR
            setShadowLayer(coreGlowRadius, 0f, 0f, CORE_GLOW_COLOR)
        }
        canvas.drawPath(path, corePaint)
    }

    /** Formats a date or input date string (`yyyy.MM.dd`, `yyyy:MM:dd ...`, `yyyy-MM-dd`) into `"'yy  MM  dd"`. */
    fun formatStampText(rawDateText: String = "", now: Date = Date()): String {
        val trimmed = rawDateText.trim()
        if (trimmed.isNotEmpty()) {
            // If already in classic stamp format like '26  12  16, preserve it.
            if (trimmed.startsWith("'")) return trimmed
            val parsed = parseDate(trimmed)
            if (parsed != null) {
                return SimpleDateFormat("''yy  MM  dd", Locale.US).format(parsed)
            }
            // Extract digits fallback (e.g. 2026.12.16 or 26.12.16)
            val digits = Regex("\\d+").findAll(trimmed).map { it.value }.toList()
            if (digits.size >= 3) {
                val yy = digits[0].takeLast(2).padStart(2, '0')
                val mm = digits[1].takeLast(2).padStart(2, '0')
                val dd = digits[2].takeLast(2).padStart(2, '0')
                return "'$yy  $mm  $dd"
            }
        }
        return SimpleDateFormat("''yy  MM  dd", Locale.US).format(now)
    }

    private fun parseDate(text: String): Date? {
        val formats = arrayOf(
            "yyyy:MM:dd HH:mm:ss",
            "yyyy.MM.dd",
            "yyyy-MM-dd",
            "yyyy/MM/dd",
        )
        for (pattern in formats) {
            try {
                val df = SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }
                return df.parse(text)
            } catch (_: Exception) {
            }
        }
        return null
    }
}
