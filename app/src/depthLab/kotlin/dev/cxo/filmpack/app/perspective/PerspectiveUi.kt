package dev.cxo.filmpack.app.perspective

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import dev.cxo.filmpack.app.NormalizedRect
import dev.cxo.filmpack.app.PerspectiveAspect
import dev.cxo.filmpack.app.PerspectiveConfig
import dev.cxo.filmpack.app.PerspectiveMode
import dev.cxo.filmpack.app.PerspectivePose
import dev.cxo.filmpack.app.ui.CatalogGlassEnvironment
import dev.cxo.filmpack.app.ui.CatalogGlassSlider
import dev.cxo.filmpack.app.ui.EditorPalette
import dev.cxo.filmpack.app.ui.SliderAxisScrollView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-screen composition overlay rendering:
 * - Outer crop scrim
 * - 9x9 rule-of-thirds / straighten alignment grid
 * - Draggable crop box with corner L-handles, edge handles, and interior pan
 */
internal class CompositionOverlayView(context: Context) : View(context) {
    private enum class DragHandle {
        NONE,
        MOVE,
        TOP_LEFT,
        TOP_RIGHT,
        BOTTOM_LEFT,
        BOTTOM_RIGHT,
        LEFT,
        RIGHT,
        TOP,
        BOTTOM,
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val scrimPaint = Paint().apply {
        color = 0x99000000.toInt()
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF2E6D4.toInt()
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
    }
    private val thirdsPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAAFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = dp(1.0f)
    }
    private val fineGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x44FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = dp(0.75f)
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = EditorPalette.accent
        style = Paint.Style.STROKE
        strokeWidth = dp(3.0f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val handlePath = Path()
    private val cropRectPx = RectF()
    private val imageRectPx = RectF()

    var cropBox: NormalizedRect = NormalizedRect(0f, 0f, 1f, 1f)
        set(value) {
            field = value.clamped()
            invalidate()
        }

    var lockedAspectRatio: Float? = null
        set(value) {
            field = value?.takeIf { it.isFinite() && it > 0f }
            invalidate()
        }

    var showFineGrid: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var sourceWidth: Int = 0
        private set
    var sourceHeight: Int = 0
        private set

    var onCropBoxChanged: ((NormalizedRect, Boolean) -> Unit)? = null

    private var customImageBounds: RectF? = null
    private var activeHandle = DragHandle.NONE
    private var downX = 0f
    private var downY = 0f
    private var startBox = cropBox

    init {
        tag = "composition_overlay"
        isClickable = true
        isFocusable = true
    }

    fun setSourceDimensions(width: Int, height: Int) {
        sourceWidth = max(0, width)
        sourceHeight = max(0, height)
        invalidate()
    }

    fun setImageDisplayBounds(bounds: RectF?) {
        customImageBounds = bounds?.let { RectF(it) }
        invalidate()
    }

    private fun resolveImageBounds(): RectF {
        customImageBounds?.let {
            imageRectPx.set(it)
            return imageRectPx
        }
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) {
            imageRectPx.set(0f, 0f, 0f, 0f)
            return imageRectPx
        }
        if (sourceWidth <= 0 || sourceHeight <= 0) {
            imageRectPx.set(0f, 0f, vw, vh)
            return imageRectPx
        }
        val scale = min(vw / sourceWidth.toFloat(), vh / sourceHeight.toFloat())
        val dw = sourceWidth * scale
        val dh = sourceHeight * scale
        val left = (vw - dw) * 0.5f
        val top = (vh - dh) * 0.5f
        imageRectPx.set(left, top, left + dw, top + dh)
        return imageRectPx
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val img = resolveImageBounds()
        if (img.width() <= 1f || img.height() <= 1f) return

        val box = cropBox.clamped()
        cropRectPx.set(
            img.left + box.x * img.width(),
            img.top + box.y * img.height(),
            img.left + (box.x + box.width) * img.width(),
            img.top + (box.y + box.height) * img.height(),
        )

        // Outer scrim
        canvas.drawRect(0f, 0f, width.toFloat(), cropRectPx.top, scrimPaint)
        canvas.drawRect(0f, cropRectPx.bottom, width.toFloat(), height.toFloat(), scrimPaint)
        canvas.drawRect(0f, cropRectPx.top, cropRectPx.left, cropRectPx.bottom, scrimPaint)
        canvas.drawRect(cropRectPx.right, cropRectPx.top, width.toFloat(), cropRectPx.bottom, scrimPaint)

        // 9x9 fine alignment / straighten grid + 3x3 rule-of-thirds highlights
        val cw = cropRectPx.width()
        val ch = cropRectPx.height()
        if (showFineGrid || activeHandle != DragHandle.NONE) {
            fineGridPaint.alpha = if (activeHandle != DragHandle.NONE) 0x77 else 0x44
            for (i in 1 until 9) {
                if (i % 3 == 0) continue
                val gx = cropRectPx.left + cw * (i / 9f)
                val gy = cropRectPx.top + ch * (i / 9f)
                canvas.drawLine(gx, cropRectPx.top, gx, cropRectPx.bottom, fineGridPaint)
                canvas.drawLine(cropRectPx.left, gy, cropRectPx.right, gy, fineGridPaint)
            }
        }
        for (i in 1..2) {
            val gx = cropRectPx.left + cw * (i / 3f)
            val gy = cropRectPx.top + ch * (i / 3f)
            canvas.drawLine(gx, cropRectPx.top, gx, cropRectPx.bottom, thirdsPaint)
            canvas.drawLine(cropRectPx.left, gy, cropRectPx.right, gy, thirdsPaint)
        }

        // Crop border
        canvas.drawRect(cropRectPx, borderPaint)

        // Corner L-handles + edge mid-handles
        val arm = min(dp(18f), min(cw, ch) * 0.35f)
        handlePath.reset()
        // Top-left
        handlePath.moveTo(cropRectPx.left, cropRectPx.top + arm)
        handlePath.lineTo(cropRectPx.left, cropRectPx.top)
        handlePath.lineTo(cropRectPx.left + arm, cropRectPx.top)
        // Top-right
        handlePath.moveTo(cropRectPx.right - arm, cropRectPx.top)
        handlePath.lineTo(cropRectPx.right, cropRectPx.top)
        handlePath.lineTo(cropRectPx.right, cropRectPx.top + arm)
        // Bottom-right
        handlePath.moveTo(cropRectPx.right, cropRectPx.bottom - arm)
        handlePath.lineTo(cropRectPx.right, cropRectPx.bottom)
        handlePath.lineTo(cropRectPx.right - arm, cropRectPx.bottom)
        // Bottom-left
        handlePath.moveTo(cropRectPx.left + arm, cropRectPx.bottom)
        handlePath.lineTo(cropRectPx.left, cropRectPx.bottom)
        handlePath.lineTo(cropRectPx.left, cropRectPx.bottom - arm)

        val midArm = min(dp(12f), min(cw, ch) * 0.2f)
        val cx = cropRectPx.centerX()
        val cy = cropRectPx.centerY()
        handlePath.moveTo(cx - midArm, cropRectPx.top)
        handlePath.lineTo(cx + midArm, cropRectPx.top)
        handlePath.moveTo(cx - midArm, cropRectPx.bottom)
        handlePath.lineTo(cx + midArm, cropRectPx.bottom)
        handlePath.moveTo(cropRectPx.left, cy - midArm)
        handlePath.lineTo(cropRectPx.left, cy + midArm)
        handlePath.moveTo(cropRectPx.right, cy - midArm)
        handlePath.lineTo(cropRectPx.right, cy + midArm)

        canvas.drawPath(handlePath, handlePaint)
    }

    private fun hitHandle(x: Float, y: Float, rect: RectF): DragHandle {
        val tol = dp(24f)
        val nearL = abs(x - rect.left) <= tol
        val nearR = abs(x - rect.right) <= tol
        val nearT = abs(y - rect.top) <= tol
        val nearB = abs(y - rect.bottom) <= tol

        if (nearL && nearT) return DragHandle.TOP_LEFT
        if (nearR && nearT) return DragHandle.TOP_RIGHT
        if (nearL && nearB) return DragHandle.BOTTOM_LEFT
        if (nearR && nearB) return DragHandle.BOTTOM_RIGHT
        if (nearL && y in (rect.top - tol)..(rect.bottom + tol)) return DragHandle.LEFT
        if (nearR && y in (rect.top - tol)..(rect.bottom + tol)) return DragHandle.RIGHT
        if (nearT && x in (rect.left - tol)..(rect.right + tol)) return DragHandle.TOP
        if (nearB && x in (rect.left - tol)..(rect.right + tol)) return DragHandle.BOTTOM
        if (rect.contains(x, y)) return DragHandle.MOVE
        return DragHandle.NONE
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val img = resolveImageBounds()
        if (img.width() <= 1f || img.height() <= 1f) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val box = cropBox.clamped()
                cropRectPx.set(
                    img.left + box.x * img.width(),
                    img.top + box.y * img.height(),
                    img.left + (box.x + box.width) * img.width(),
                    img.top + (box.y + box.height) * img.height(),
                )
                activeHandle = hitHandle(event.x, event.y, cropRectPx)
                if (activeHandle == DragHandle.NONE) return false
                downX = event.x
                downY = event.y
                startBox = box
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (activeHandle == DragHandle.NONE) return false
                val dx = (event.x - downX) / img.width()
                val dy = (event.y - downY) / img.height()
                val next = computeDraggedBox(startBox, activeHandle, dx, dy, img.width() / img.height())
                cropBox = next
                onCropBoxChanged?.invoke(next, true)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (activeHandle == DragHandle.NONE) return false
                activeHandle = DragHandle.NONE
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                onCropBoxChanged?.invoke(cropBox, false)
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun computeDraggedBox(
        start: NormalizedRect,
        handle: DragHandle,
        dx: Float,
        dy: Float,
        canvasAspect: Float,
    ): NormalizedRect {
        val minEdge = 0.08f
        var l = start.x
        var t = start.y
        var r = start.x + start.width
        var b = start.y + start.height

        if (handle == DragHandle.MOVE) {
            val w = start.width
            val h = start.height
            val nl = (l + dx).coerceIn(0f, 1f - w)
            val nt = (t + dy).coerceIn(0f, 1f - h)
            return NormalizedRect(nl, nt, w, h)
        }

        when (handle) {
            DragHandle.TOP_LEFT -> {
                l = (l + dx).coerceIn(0f, r - minEdge)
                t = (t + dy).coerceIn(0f, b - minEdge)
            }
            DragHandle.TOP_RIGHT -> {
                r = (r + dx).coerceIn(l + minEdge, 1f)
                t = (t + dy).coerceIn(0f, b - minEdge)
            }
            DragHandle.BOTTOM_LEFT -> {
                l = (l + dx).coerceIn(0f, r - minEdge)
                b = (b + dy).coerceIn(t + minEdge, 1f)
            }
            DragHandle.BOTTOM_RIGHT -> {
                r = (r + dx).coerceIn(l + minEdge, 1f)
                b = (b + dy).coerceIn(t + minEdge, 1f)
            }
            DragHandle.LEFT -> l = (l + dx).coerceIn(0f, r - minEdge)
            DragHandle.RIGHT -> r = (r + dx).coerceIn(l + minEdge, 1f)
            DragHandle.TOP -> t = (t + dy).coerceIn(0f, b - minEdge)
            DragHandle.BOTTOM -> b = (b + dy).coerceIn(t + minEdge, 1f)
            else -> {}
        }

        val targetAspect = lockedAspectRatio
        val hasLockedAspect = targetAspect != null && targetAspect > 0f && canvasAspect > 0f
        if (hasLockedAspect) {
            // In normalized coordinates, (w * canvasAspect) / h == targetAspect => w / h == targetAspect / canvasAspect
            val normAspect = targetAspect!! / canvasAspect
            var w = r - l
            var h = b - t
            if (handle == DragHandle.TOP || handle == DragHandle.BOTTOM) {
                w = h * normAspect
            } else {
                h = w / normAspect
            }
            if (h < minEdge) {
                h = minEdge
                w = h * normAspect
            }
            if (w < minEdge) {
                w = minEdge
                h = w / normAspect
            }
            if (h > 1f) {
                h = 1f
                w = h * normAspect
            }
            if (w > 1f) {
                w = 1f
                h = w / normAspect
            }

            when (handle) {
                DragHandle.TOP -> {
                    val cx = (l + r) * 0.5f
                    l = cx - w * 0.5f
                    r = l + w
                    t = b - h
                }
                DragHandle.BOTTOM -> {
                    val cx = (l + r) * 0.5f
                    l = cx - w * 0.5f
                    r = l + w
                    b = t + h
                }
                DragHandle.TOP_LEFT -> {
                    l = r - w
                    t = b - h
                }
                DragHandle.TOP_RIGHT -> {
                    r = l + w
                    t = b - h
                }
                DragHandle.BOTTOM_LEFT -> {
                    l = r - w
                    b = t + h
                }
                DragHandle.BOTTOM_RIGHT -> {
                    r = l + w
                    b = t + h
                }
                DragHandle.LEFT -> {
                    l = r - w
                    val cy = (t + b) * 0.5f
                    t = cy - h * 0.5f
                    b = t + h
                }
                DragHandle.RIGHT -> {
                    r = l + w
                    val cy = (t + b) * 0.5f
                    t = cy - h * 0.5f
                    b = t + h
                }
                else -> {
                    val cy = (t + b) * 0.5f
                    t = cy - h * 0.5f
                    b = t + h
                }
            }
            if (l < 0f) {
                l = 0f
                r = w
            }
            if (r > 1f) {
                r = 1f
                l = 1f - w
            }
            if (t < 0f) {
                t = 0f
                b = h
            }
            if (b > 1f) {
                b = 1f
                t = 1f - h
            }
        }

        val minFinal = if (hasLockedAspect) 0.01f else minEdge
        val finalW = (r - l).coerceIn(minFinal, 1f)
        val finalH = (b - t).coerceIn(minFinal, 1f)
        val finalX = l.coerceIn(0f, 1f - finalW)
        val finalY = t.coerceIn(0f, 1f - finalH)
        return NormalizedRect(finalX, finalY, finalW, finalH)
    }
}

/**
 * Full-screen composition control sheet helper for M6:
 * - Aspect ratio chips (all 12 presets incl. XPan 65:24)
 * - Quarter-turn 90° rotation + Auto-Crop toggle + Auto-Analyze + Lock-to-Manual + Reset
 * - Perspective Mode selector (`OFF`, `AUTO`, `VERTICAL`, `HORIZONTAL`, `FULL`, `MANUAL`)
 * - Straighten, Strength, Pitch, Yaw, Roll sliders
 */
internal class CompositionControlSheet(
    context: Context,
    private val environment: CatalogGlassEnvironment = CatalogGlassEnvironment(),
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(n: Int): Int = (n * density + 0.5f).roundToInt()

    private var config = PerspectiveConfig()
    private var currentPose: PerspectivePose? = null
    private var bindingSilently = false

    private val aspectButtons = LinkedHashMap<PerspectiveAspect, TextView>()
    private val modeButtons = LinkedHashMap<PerspectiveMode, TextView>()
    private val autoCropButton: TextView
    private val lockManualButton: TextView
    private val cropTab: TextView
    private val perspectiveTab: TextView
    private val cropPanel = LinearLayout(context).apply {
        tag = "comp_crop_panel"
        orientation = VERTICAL
    }
    private val perspectivePanel = LinearLayout(context).apply {
        tag = "comp_perspective_panel"
        orientation = VERTICAL
    }
    private val fineTuneButton: TextView
    private val poseSummaryLabel: TextView
    private var showingPerspective = false
    private var fineTuneExpanded = false

    private val straightenRow: SliderRow
    private val strengthRow: SliderRow
    private val pitchRow: SliderRow
    private val yawRow: SliderRow
    private val rollRow: SliderRow

    var onConfigChanged: ((PerspectiveConfig, Boolean) -> Unit)? = null
    var onAutoAnalyzeRequested: (() -> Unit)? = null
    var onCancel: (() -> Unit)? = null
    var onDone: (() -> Unit)? = null

    private inner class SliderRow(
        title: String,
        val minVal: Float,
        val maxVal: Float,
        val stepScale: Float,
        val suffix: String,
        sliderTag: String,
        val onValueChange: (Float, Boolean) -> Unit,
    ) : LinearLayout(context) {
        val valueLabel = TextView(context).apply {
            textSize = 11.5f
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setTextColor(EditorPalette.accent)
        }
        val slider = CatalogGlassSlider(context, environment).apply {
            tag = sliderTag
            contentDescription = title
            max = ((maxVal - minVal) * stepScale).roundToInt().coerceAtLeast(1)
            setOnSeekBarChangeListener(object : CatalogGlassSlider.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: CatalogGlassSlider?, value: Int, fromUser: Boolean) {
                    val v = minVal + value / stepScale
                    valueLabel.text = formatValue(v)
                    if (fromUser && !bindingSilently) {
                        onValueChange(v, true)
                    }
                }

                override fun onStartTrackingTouch(bar: CatalogGlassSlider?) {}

                override fun onStopTrackingTouch(bar: CatalogGlassSlider?) {
                    val v = minVal + (bar?.progress ?: 0) / stepScale
                    if (!bindingSilently) {
                        onValueChange(v, false)
                    }
                }
            })
        }

        init {
            orientation = VERTICAL
            setPadding(dp(12), dp(2), dp(12), dp(2))
            val header = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            header.addView(TextView(context).apply {
                text = title
                textSize = 12f
                setTextColor(EditorPalette.text)
            }, LayoutParams(0, -2, 1f))
            header.addView(valueLabel, LayoutParams(-2, -2))
            addView(header, LayoutParams(-1, -2))
            addView(slider, LayoutParams(-1, dp(42)))
            valueLabel.text = formatValue(0f.coerceIn(minVal, maxVal))
        }

        private fun formatValue(v: Float): String = if (stepScale >= 10f) {
            String.format(Locale.US, "%.1f%s", v, suffix)
        } else {
            String.format(Locale.US, "%d%s", v.roundToInt(), suffix)
        }

        fun setValue(value: Float) {
            val clamped = value.coerceIn(minVal, maxVal)
            val p = ((clamped - minVal) * stepScale).roundToInt().coerceIn(0, slider.max)
            slider.progress = p
            valueLabel.text = formatValue(clamped)
        }
    }

    init {
        orientation = VERTICAL
        tag = "composition_control_sheet"
        setBackgroundColor(EditorPalette.background)
        setPadding(0, dp(6), 0, dp(8))

        // Top action bar
        val topBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(6))
        }
        topBar.addView(makeActionChip("取消", "comp_cancel") {
            onCancel?.invoke()
        })
        cropTab = makeSelectableChip("裁切", "comp_tab_crop") {
            showingPerspective = false
            refreshUi()
        }
        perspectiveTab = makeSelectableChip("透视", "comp_tab_perspective") {
            showingPerspective = true
            refreshUi()
        }
        topBar.addView(cropTab, LayoutParams(0, dp(40), 1f).apply { marginStart = dp(8) })
        topBar.addView(perspectiveTab, LayoutParams(0, dp(40), 1f).apply {
            marginStart = dp(4)
            marginEnd = dp(8)
        })
        topBar.addView(makeActionChip("完成", "comp_done", accent = true) {
            onDone?.invoke()
        })
        addView(topBar, LayoutParams(-1, -2))

        // Aspect ratio horizontal strip (12 presets incl. XPan 65:24)
        val aspectStrip = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(2), dp(10), dp(4))
        }
        for (aspect in PerspectiveAspect.entries) {
            val chip = makeSelectableChip(aspect.title, "aspect_${aspect.name}") {
                updateConfig(
                    config.copy(aspect = aspect, cropBox = null, zoom = 1f, panX = 0f, panY = 0f),
                    fromDrag = false,
                )
            }
            aspectButtons[aspect] = chip
            aspectStrip.addView(chip, LayoutParams(-2, dp(36)).apply { marginEnd = dp(6) })
        }
        cropPanel.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(aspectStrip, LayoutParams(-2, -2))
        }, LayoutParams(-1, -2))

        // The crop page stays independent of camera pose analysis.
        val toolRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(2), dp(10), dp(4))
        }
        toolRow.addView(makeActionChip("旋转90°", "comp_rotate_90") {
            val nextTurns = (config.normalizedQuarterTurns + 1) % 4
            val nextConfig = if (config.aspect != PerspectiveAspect.FREE) {
                config.copy(quarterTurns = nextTurns, cropBox = null, zoom = 1f, panX = 0f, panY = 0f)
            } else {
                config.copy(quarterTurns = nextTurns)
            }
            updateConfig(nextConfig, fromDrag = false)
        }, LayoutParams(-2, dp(36)).apply { marginEnd = dp(6) })

        autoCropButton = makeSelectableChip("自动裁剪", "comp_auto_crop") {
            updateConfig(config.copy(autoCrop = !config.autoCrop), fromDrag = false)
        }
        toolRow.addView(autoCropButton, LayoutParams(-2, dp(36)).apply { marginEnd = dp(6) })

        toolRow.addView(makeActionChip("全部重置", "comp_reset") {
            updateConfig(PerspectiveConfig(), fromDrag = false)
        }, LayoutParams(-2, dp(36)))

        cropPanel.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(toolRow, LayoutParams(-2, -2))
        }, LayoutParams(-1, -2))

        // Mode selector strip
        val modeStrip = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(2), dp(10), dp(4))
        }
        val modeLabels = listOf(
            PerspectiveMode.OFF to "关闭",
            PerspectiveMode.AUTO to "自动",
            PerspectiveMode.VERTICAL to "垂直",
            PerspectiveMode.HORIZONTAL to "水平",
            PerspectiveMode.FULL to "全向",
            PerspectiveMode.MANUAL to "手动",
        )
        for ((mode, label) in modeLabels) {
            val chip = makeSelectableChip(label, "mode_${mode.name}") {
                updateConfig(config.copy(mode = mode), fromDrag = false)
            }
            modeButtons[mode] = chip
            modeStrip.addView(chip, LayoutParams(-2, dp(36)).apply { marginEnd = dp(6) })
        }
        perspectivePanel.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(modeStrip, LayoutParams(-2, -2))
        }, LayoutParams(-1, -2))

        val analysisRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(2), dp(10), dp(4))
        }
        analysisRow.addView(makeActionChip("自动分析", "comp_auto_analyze") {
            if (config.mode == PerspectiveMode.OFF || config.mode == PerspectiveMode.MANUAL) {
                updateConfig(config.copy(mode = PerspectiveMode.AUTO), fromDrag = false)
            }
            onAutoAnalyzeRequested?.invoke()
        }, LayoutParams(-2, dp(36)).apply { marginEnd = dp(6) })

        lockManualButton = makeActionChip("转为手动", "comp_lock_manual") {
            val locked = PoseEstimator.lockCurrentPoseToManual(config, currentPose)
            updateConfig(locked, fromDrag = false)
        }
        analysisRow.addView(lockManualButton, LayoutParams(-2, dp(36)).apply { marginEnd = dp(6) })

        fineTuneButton = makeSelectableChip("微调角度", "comp_fine_tune") {
            fineTuneExpanded = !fineTuneExpanded
            refreshUi()
        }
        analysisRow.addView(fineTuneButton, LayoutParams(-2, dp(36)))
        perspectivePanel.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(analysisRow, LayoutParams(-2, -2))
        }, LayoutParams(-1, -2))
        poseSummaryLabel = TextView(context).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(EditorPalette.muted)
        }
        perspectivePanel.addView(poseSummaryLabel, LayoutParams(-1, -2))
        straightenRow = SliderRow("拉直水平", -45f, 45f, 10f, "°", "slider_straighten") { v, drag ->
            updateConfig(config.copy(straighten = v), fromDrag = drag)
        }
        strengthRow = SliderRow("校正强度", 0f, 100f, 1f, "%", "slider_strength") { v, drag ->
            updateConfig(config.copy(strength = v.roundToInt().coerceIn(0, 100)), fromDrag = drag)
        }
        pitchRow = SliderRow("垂直透视", -45f, 45f, 10f, "°", "slider_pitch") { v, drag ->
            val nextMode = if (config.mode == PerspectiveMode.OFF) PerspectiveMode.MANUAL else config.mode
            updateConfig(config.copy(mode = nextMode, pitch = v), fromDrag = drag)
        }
        yawRow = SliderRow("水平透视", -45f, 45f, 10f, "°", "slider_yaw") { v, drag ->
            val nextMode = if (config.mode == PerspectiveMode.OFF) PerspectiveMode.MANUAL else config.mode
            updateConfig(config.copy(mode = nextMode, yaw = v), fromDrag = drag)
        }
        rollRow = SliderRow("旋转微调", -45f, 45f, 10f, "°", "slider_roll") { v, drag ->
            val nextMode = if (config.mode == PerspectiveMode.OFF) PerspectiveMode.MANUAL else config.mode
            updateConfig(config.copy(mode = nextMode, roll = v), fromDrag = drag)
        }

        cropPanel.addView(straightenRow)
        perspectivePanel.addView(strengthRow)
        perspectivePanel.addView(pitchRow)
        perspectivePanel.addView(yawRow)
        perspectivePanel.addView(rollRow)

        // Keep cancel/done reachable even with enlarged fonts or a short viewport.
        val pages = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(cropPanel, LayoutParams(-1, -2))
            addView(perspectivePanel, LayoutParams(-1, -2))
        }
        addView(SliderAxisScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            addView(pages, LayoutParams(-1, -2))
        }, LayoutParams(-1, -2))
        refreshUi()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val limit = dp((resources.configuration.screenHeightDp * 0.44f).roundToInt().coerceAtLeast(160))
        val capped = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.AT_MOST) {
            MeasureSpec.makeMeasureSpec(min(limit, MeasureSpec.getSize(heightMeasureSpec)), MeasureSpec.AT_MOST)
        } else heightMeasureSpec
        super.onMeasure(widthMeasureSpec, capped)
    }

    private fun makeActionChip(
        label: String,
        chipTag: String,
        accent: Boolean = false,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        tag = chipTag
        text = label
        textSize = 12f
        minimumHeight = dp(40)
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(4), dp(12), dp(4))
        setTextColor(if (accent) EditorPalette.background else EditorPalette.text)
        background = EditorPalette.rounded(
            color = if (accent) EditorPalette.accent else EditorPalette.surface,
            radius = dp(14).toFloat(),
            stroke = 0x33D9B780,
        )
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun makeSelectableChip(
        label: String,
        chipTag: String,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        tag = chipTag
        text = label
        textSize = 11.5f
        gravity = Gravity.CENTER
        setPadding(dp(11), dp(3), dp(11), dp(3))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    fun bind(perspectiveConfig: PerspectiveConfig, pose: PerspectivePose? = currentPose) {
        config = perspectiveConfig
        currentPose = pose
        refreshUi()
    }

    private fun updateConfig(next: PerspectiveConfig, fromDrag: Boolean) {
        config = next
        refreshUi()
        onConfigChanged?.invoke(next, fromDrag)
    }

    private fun select(chip: TextView, selected: Boolean) {
        if (chip.background != null && chip.isSelected == selected) return
        chip.isSelected = selected
        chip.setTextColor(if (selected) EditorPalette.background else EditorPalette.text)
        chip.background = EditorPalette.rounded(
            color = if (selected) EditorPalette.accent else EditorPalette.surface,
            radius = dp(14).toFloat(),
            stroke = if (selected) EditorPalette.accent else 0x22D9B780,
        )
    }

    private fun refreshUi() {
        bindingSilently = true
        try {
            select(cropTab, !showingPerspective)
            select(perspectiveTab, showingPerspective)
            cropPanel.visibility = if (showingPerspective) GONE else VISIBLE
            perspectivePanel.visibility = if (showingPerspective) VISIBLE else GONE
            for ((aspect, chip) in aspectButtons) select(chip, config.aspect == aspect)
            for ((mode, chip) in modeButtons) select(chip, config.mode == mode)
            select(autoCropButton, config.autoCrop)

            val manual = config.mode == PerspectiveMode.MANUAL
            val assisted = !manual && config.mode != PerspectiveMode.OFF
            val showAngles = manual || (assisted && fineTuneExpanded)
            strengthRow.visibility = if (assisted) VISIBLE else GONE
            fineTuneButton.visibility = if (assisted) VISIBLE else GONE
            select(fineTuneButton, fineTuneExpanded)
            pitchRow.visibility = if (showAngles) VISIBLE else GONE
            yawRow.visibility = pitchRow.visibility
            rollRow.visibility = pitchRow.visibility
            val pose = currentPose
            lockManualButton.visibility = if (assisted && pose != null) VISIBLE else GONE
            poseSummaryLabel.visibility = if (assisted && fineTuneExpanded && pose != null && pose.confidence > 0f) {
                poseSummaryLabel.text = String.format(
                    Locale.US, "估算角度 · 垂直 %.1f° · 水平 %.1f° · 旋转 %.1f°",
                    pose.pitchDeg, pose.yawDeg, pose.rollDeg,
                )
                VISIBLE
            } else GONE

            straightenRow.setValue(config.straighten)
            strengthRow.setValue(config.strength.toFloat())
            pitchRow.setValue(config.pitch)
            yawRow.setValue(config.yaw)
            rollRow.setValue(config.roll)
        } finally {
            bindingSilently = false
        }
    }
}
