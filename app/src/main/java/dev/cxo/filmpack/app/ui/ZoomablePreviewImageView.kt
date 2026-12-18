package dev.cxo.filmpack.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ImageView
import dev.cxo.filmpack.app.DebugFlags
import dev.cxo.filmpack.app.DetailTile
import dev.cxo.filmpack.app.DetailWindow
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/** A magnified viewport in drawable fractions, for a view that replaces the
 *  one it was read from while showing the same photograph. */
class ZoomState(val zoom: Float, val centerX: Float, val centerY: Float)

/**
 * A FIT_CENTER photograph with a 500 ms, stationary hold-to-compare gesture.
 *
 * The matrix is in drawable coordinates, so ordinary ImageView rendering and
 * glass backdrop sampling use the same transform. A same-size bitmap swap
 * (original/effect) preserves zoom and pan; a different drawable size resets it.
 * Call [resetZoom] when importing another photo with the same dimensions.
 * All state and callbacks belong to the UI thread.
 */
class ZoomablePreviewImageView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : ImageView(context, attrs, defStyleAttr) {
    var onCompareChanged: ((Boolean) -> Unit)? = null
    var onTransformChanged: (() -> Unit)? = null
    var onSwipePhoto: ((Int) -> Unit)? = null
    /** Asked once the gesture settles inside a magnified viewport; the host
     * answers with [setDetail] or keeps the interpolated preview. */
    var onDetailRequest: ((DetailWindow) -> Unit)? = null

    /** The tile drawn over the preview: real sensor pixels at the screen's own
     * density. Null while zoomed out or before the host answers. */
    private var detail: DetailTile? = null
    private var detailDrawableWidth = 0
    private var detailDrawableHeight = 0
    private var lastRequest: DetailWindow? = null
    private val detailMatrix = Matrix()
    private val paddingMatrix = Matrix()
    private val detailPaint = Paint().apply { isAntiAlias = false; isDither = false }
    private val checkDetail = Runnable { requestDetail() }

    var comparisonEnabled: Boolean = true
        set(value) {
            field = value
            if (!value) cancelComparison()
        }

    val zoomScale: Float get() = zoom
    val isComparing: Boolean get() = comparing

    private var ready = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val transform = Matrix()
    private var sourceWidth = 0
    private var sourceHeight = 0
    private var viewportWidth = 0f
    private var viewportHeight = 0f
    private var fitScale = 1f
    private var zoom = 1f
    /** Applied to the next image of a different size instead of a centred fit. */
    private var pendingZoom: ZoomState? = null
    private var imageLeft = 0f
    private var imageTop = 0f
    private var comparing = false
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false
    private var multiTouchGesture = false
    private var holding = false

    private val compareAfterHold = Runnable {
        if (holding && !moved && !multiTouchGesture && comparisonEnabled && drawable != null) {
            setComparing(true)
        }
    }
    private val endAccessibleComparison = Runnable { setComparing(false) }
    private var pinchSpan = 0f
    private var pinchFocusX = 0f
    private var pinchFocusY = 0f
    private var pinchStarted = false
    private val tapDetector = GestureDetector(context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent): Boolean = true
            override fun onDoubleTap(event: MotionEvent): Boolean {
                // Do not finish the pointer stream here: the second tap still
                // has an UP to consume, but must not schedule a comparison.
                cancelComparison()
                moved = true
                if (zoom > MIN_ZOOM + .01f) {
                    restoreFit()
                } else if (drawable != null && viewportWidth > 0f) {
                    // From fit, jump into the detail level with the tapped
                    // point kept under the finger — the same focus math a
                    // pinch uses — then let the debounce fetch the tile.
                    val focusX = event.x - paddingLeft
                    val focusY = event.y - paddingTop
                    val next = (DETAIL_DOUBLE_TAP_SCALE / fitScale).coerceIn(MIN_ZOOM, MAX_ZOOM)
                    if (next > MIN_ZOOM + .01f) {
                        val ratio = next / zoom
                        imageLeft = focusX - (focusX - imageLeft) * ratio
                        imageTop = focusY - (focusY - imageTop) * ratio
                        zoom = next
                        constrainAndApply()
                        scheduleDetail()
                    }
                }
                return true
            }
        }).apply { setIsLongpressEnabled(false) }

    /**
     * Measure the actual pointer span instead of ScaleGestureDetector's
     * density-dependent minimum scaling span. That detector ends an inward
     * pinch once fingers get too close, which can leave the photo above fit.
     * Our touchSlop still rejects jitter, but a begun pinch can shrink to fit.
     */
    private fun updatePinch(event: MotionEvent, rebase: Boolean = false) {
        val skipped = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
        val indices = (0 until event.pointerCount).filter { it != skipped }
        if (indices.size < 2) { pinchSpan = 0f; pinchStarted = false; return }
        val focusX = indices.sumOf { event.getX(it).toDouble() }.toFloat() / indices.size - paddingLeft
        val focusY = indices.sumOf { event.getY(it).toDouble() }.toFloat() / indices.size - paddingTop
        val span = indices.sumOf {
            hypot(event.getX(it) - paddingLeft - focusX, event.getY(it) - paddingTop - focusY).toDouble()
        }.toFloat() * 2f / indices.size
        if (!span.isFinite() || span <= 0f) return
        if (rebase || pinchSpan <= 0f) {
            pinchSpan = span
            pinchFocusX = focusX; pinchFocusY = focusY
            pinchStarted = false
            return
        }
        if (!pinchStarted) {
            if (kotlin.math.abs(span - pinchSpan) <= touchSlop &&
                hypot(focusX - pinchFocusX, focusY - pinchFocusY) <= touchSlop) return
            pinchStarted = true
        }
        val next = (zoom * span / pinchSpan).coerceIn(MIN_ZOOM, MAX_ZOOM)
        val ratio = next / zoom
        imageLeft = focusX - (pinchFocusX - imageLeft) * ratio
        imageTop = focusY - (pinchFocusY - imageTop) * ratio
        zoom = next
        pinchSpan = span
        pinchFocusX = focusX; pinchFocusY = focusY
        constrainAndApply()
    }

    init {
        super.setScaleType(ScaleType.MATRIX)
        cropToPadding = true
        defaultFocusHighlightEnabled = false
        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        ready = true
    }

    /** Always keep our actual FIT_CENTER-plus-zoom matrix authoritative. */
    override fun setScaleType(scaleType: ScaleType?) {
        if (!ready) super.setScaleType(scaleType)
        else {
            super.setScaleType(ScaleType.MATRIX)
            rebuildTransform()
        }
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        if (ready) rebuildTransform()
    }

    override fun setPadding(left: Int, top: Int, right: Int, bottom: Int) {
        super.setPadding(left, top, right, bottom)
        if (ready) rebuildTransform()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (ready) rebuildTransform()
    }

    /** Clear a hold and return to a centred fit; also use this on a new import. */
    fun resetZoom() {
        pendingZoom = null
        finishGesture()
        restoreFit()
    }

    /** The magnified viewport, or null at fit or without an image. */
    fun zoomState(): ZoomState? {
        val scale = fitScale * zoom
        if (sourceWidth <= 0 || sourceHeight <= 0 || viewportWidth <= 0f || viewportHeight <= 0f ||
            zoom <= MIN_ZOOM + .01f || scale <= 0f) return null
        return ZoomState(
            zoom,
            ((viewportWidth * 0.5f - imageLeft) / scale / sourceWidth).coerceIn(0f, 1f),
            ((viewportHeight * 0.5f - imageTop) / scale / sourceHeight).coerceIn(0f, 1f),
        )
    }

    /** Carry [state], read from a view that is being replaced, into the first
     *  image this one receives. */
    fun restoreZoom(state: ZoomState?) { pendingZoom = state }

    private fun restoreFit() {
        zoom = MIN_ZOOM
        sourceWidth = 0
        sourceHeight = 0
        rebuildTransform()
    }

    /** Show real sensor pixels under the magnified preview. The rect arrives in
     * drawable coordinates, so panning and zooming keep working untouched: the
     * tile is drawn through the same matrix as the drawable it refines. */
    fun setDetail(tile: DetailTile?) {
        if (tile != null) {
            val frameWidth = drawable?.intrinsicWidth ?: 0
            val frameHeight = drawable?.intrinsicHeight ?: 0
            // Measured on another frame: the rect would land on the wrong part
            // of the photograph. Drop it and ask again against the frame that
            // is on screen now. This is the case where a tile requested from
            // the 640 px interactive frame arrives after the 1280 px base has
            // replaced it — the old code recorded the *new* frame as the
            // tile's own and drew it misplaced.
            if (tile.drawableWidth > 0 &&
                (tile.drawableWidth != frameWidth || tile.drawableHeight != frameHeight)) {
                lastRequest = null
                scheduleDetail()
                return
            }
        }
        detail = tile
        detailDrawableWidth = if (tile == null) 0 else drawable?.intrinsicWidth ?: 0
        detailDrawableHeight = if (tile == null) 0 else drawable?.intrinsicHeight ?: 0
        invalidate()
    }

    /** A new render invalidates any tile built from the old one. */
    fun refreshDetail() {
        clearDetail()
        lastRequest = null
        scheduleDetail()
    }

    fun clearDetail() {
        if (detail != null) { detail = null; invalidate() }
    }

    /** Test hook for `debug.cxo.zoom`: adb cannot synthesise a two-finger
     * pinch, so a magnified viewport is otherwise unreproducible on a device
     * without recording a gesture. Magnifies around the viewport centre, the
     * way a pinch does at its focus point — a hook that merely raised [zoom]
     * would keep the top-left corner pinned and land on an arbitrary region. */
    fun applyDebugZoom(scale: Float) {
        val target = scale.coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (kotlin.math.abs(target - zoom) < .01f) return
        val ratio = target / zoom
        imageLeft = viewportWidth * 0.5f - (viewportWidth * 0.5f - imageLeft) * ratio
        imageTop = viewportHeight * 0.5f - (viewportHeight * 0.5f - imageTop) * ratio
        zoom = target
        constrainAndApply()
        scheduleDetail()
    }

    private fun scheduleDetail() {
        mainHandler.removeCallbacks(checkDetail)
        // Debounce: a pinch emits a transform per frame, and a tile is only
        // worth its decode once the fingers stop moving.
        if (onDetailRequest != null) mainHandler.postDelayed(checkDetail, DETAIL_SETTLE_MS)
    }

    private fun requestDetail() {
        val answer = onDetailRequest ?: return
        val image = drawable
        val scale = fitScale * zoom
        if (image == null || sourceWidth <= 0 || sourceHeight <= 0 || viewportWidth <= 0f ||
            scale < DETAIL_MIN_SCALE || comparing) {
            clearDetail(); return
        }
        val visibleLeft = (-imageLeft / scale).coerceIn(0f, sourceWidth.toFloat())
        val visibleTop = (-imageTop / scale).coerceIn(0f, sourceHeight.toFloat())
        val visibleRight = ((viewportWidth - imageLeft) / scale).coerceIn(visibleLeft, sourceWidth.toFloat())
        val visibleBottom = ((viewportHeight - imageTop) / scale).coerceIn(visibleTop, sourceHeight.toFloat())
        if (visibleRight - visibleLeft < 1f || visibleBottom - visibleTop < 1f) { clearDetail(); return }
        // A settled pan inside the tile's own margin still shows real sensor
        // pixels: the tile is drawn through [imageMatrix], so it already follows
        // the finger exactly as the base does. Re-rendering here was the source
        // of the stutter — one full sensor tile per touch-up, each preempting
        // the last on the single detail worker, so the sharp tile never landed.
        // Only a zoom change (sampling density) or panning past the edge needs
        // a new tile.
        detail?.let { tile ->
            if (tile.drawableWidth == image.intrinsicWidth &&
                tile.drawableHeight == image.intrinsicHeight &&
                kotlin.math.abs(tile.scale - scale) < 0.02f &&
                tile.left <= visibleLeft + 0.5f && tile.top <= visibleTop + 0.5f &&
                tile.right >= visibleRight - 0.5f && tile.bottom >= visibleBottom - 0.5f) return
        }
        // A small margin lets the user pan a little without the base showing
        // through at an edge; the tile is still only ~1.5x the viewport. Its
        // cost is the whole tile render, so it is a device-tunable knob.
        val margin = DebugFlags.integer("debug.cxo.detailmargin", DETAIL_MARGIN_PERCENT, 0..40) / 100f
        val window = DetailWindow(
            (visibleLeft - (visibleRight - visibleLeft) * margin).coerceAtLeast(0f),
            (visibleTop - (visibleBottom - visibleTop) * margin).coerceAtLeast(0f),
            (visibleRight + (visibleRight - visibleLeft) * margin).coerceAtMost(sourceWidth.toFloat()),
            (visibleBottom + (visibleBottom - visibleTop) * margin).coerceAtMost(sourceHeight.toFloat()),
            scale, image.intrinsicWidth, image.intrinsicHeight,
        )
        val previous = lastRequest
        if (previous != null && kotlin.math.abs(previous.left - window.left) < .5f &&
            kotlin.math.abs(previous.top - window.top) < .5f &&
            kotlin.math.abs(previous.right - window.right) < .5f &&
            kotlin.math.abs(previous.bottom - window.bottom) < .5f &&
            kotlin.math.abs(previous.scale - window.scale) < .02f) return
        lastRequest = window
        answer(window)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val tile = detail ?: return
        val bitmap = tile.bitmap
        if (bitmap.isRecycled || comparing || bitmap.width <= 0 || bitmap.height <= 0) return
        val rectWidth = tile.right - tile.left
        val rectHeight = tile.bottom - tile.top
        if (rectWidth <= 0f || rectHeight <= 0f) return
        // Tile bitmap pixel -> view coordinate. ImageView draws the base as
        //   T(pad) ∘ imageMatrix ∘ drawablePoint,
        // so the tile has to land on exactly the same chain, with its bitmap
        // first mapped into the drawable rect it refines:
        //   T(pad) ∘ imageMatrix ∘ T(tile.left,top) ∘ S(rect/bitmap).
        // Matrix.postConcat(x) means "x applies after the current mapping".
        // The old code concatenated imageMatrix twice (squaring the zoom and
        // doubling its translation) and put the padding pre-concatenated, so
        // the tile slid off the photograph exactly where detail matters most.
        detailMatrix.setScale(rectWidth / bitmap.width, rectHeight / bitmap.height)
        detailMatrix.postTranslate(tile.left, tile.top)
        detailMatrix.postConcat(imageMatrix)
        paddingMatrix.setTranslate(paddingLeft.toFloat(), paddingTop.toFloat())
        detailMatrix.postConcat(paddingMatrix)
        // The tile was sampled at the screen's density, so this is a 1:1 blit;
        // filtering only matters when integer rounding left it slightly larger.
        detailPaint.isFilterBitmap = rectWidth * fitScale * zoom / bitmap.width < 1.005f
        canvas.drawBitmap(bitmap, detailMatrix, detailPaint)
    }

    /** Cancel pending/active comparison when the editor becomes busy or stops. */
    fun cancelComparison() {
        mainHandler.removeCallbacks(compareAfterHold)
        mainHandler.removeCallbacks(endAccessibleComparison)
        holding = false
        setComparing(false)
    }

    private fun setComparing(value: Boolean) {
        if (comparing == value) return
        comparing = value
        onCompareChanged?.invoke(value)
    }

    private fun rebuildTransform() {
        val image = drawable
        val nextWidth = image?.intrinsicWidth?.coerceAtLeast(0) ?: 0
        val nextHeight = image?.intrinsicHeight?.coerceAtLeast(0) ?: 0
        val nextViewportWidth = (width - paddingLeft - paddingRight).coerceAtLeast(0).toFloat()
        val nextViewportHeight = (height - paddingTop - paddingBottom).coerceAtLeast(0).toFloat()
        // Import explicitly resets zoom; resolution swaps preserve normalized center.
        val sameSource = sourceWidth > 0 && sourceHeight > 0 && nextWidth > 0 && nextHeight > 0 &&
            kotlin.math.abs(nextWidth.toDouble()/nextHeight-sourceWidth.toDouble()/sourceHeight) < .005
        // A carried viewport is spent on the first real image, not on the empty
        // drawable a rebuild passes through first.
        val carried = if (!sameSource && nextWidth > 0 && nextHeight > 0) pendingZoom else null
        if (carried != null) pendingZoom = null
        val previousScale = fitScale * zoom
        val centerX = if (sameSource && viewportWidth > 0f && previousScale > 0f)
            (viewportWidth * 0.5f - imageLeft) / previousScale * nextWidth / sourceWidth
            else carried?.let { it.centerX * nextWidth } ?: nextWidth * 0.5f
        val centerY = if (sameSource && viewportHeight > 0f && previousScale > 0f)
            (viewportHeight * 0.5f - imageTop) / previousScale * nextHeight / sourceHeight
            else carried?.let { it.centerY * nextHeight } ?: nextHeight * 0.5f
        zoom = if (sameSource) zoom else carried?.zoom ?: MIN_ZOOM
        // A tile is only valid for the frame it was measured against; the
        // interactive 640 px frame and the 1280 px base have different sizes.
        if (nextWidth != detailDrawableWidth || nextHeight != detailDrawableHeight) clearDetail()
        if (!sameSource) lastRequest = null
        sourceWidth = nextWidth
        sourceHeight = nextHeight
        viewportWidth = nextViewportWidth
        viewportHeight = nextViewportHeight
        if (sourceWidth <= 0 || sourceHeight <= 0 || viewportWidth <= 0f || viewportHeight <= 0f) {
            transform.reset()
            imageMatrix = transform
            onTransformChanged?.invoke()
            return
        }
        fitScale = min(viewportWidth / sourceWidth, viewportHeight / sourceHeight)
        val scale = fitScale * zoom
        imageLeft = viewportWidth * 0.5f - centerX * scale
        imageTop = viewportHeight * 0.5f - centerY * scale
        constrainAndApply()
    }

    private fun constrainAndApply() {
        val scale = fitScale * zoom
        val scaledWidth = sourceWidth * scale
        val scaledHeight = sourceHeight * scale
        imageLeft = if (scaledWidth <= viewportWidth) (viewportWidth - scaledWidth) * 0.5f
            else imageLeft.coerceIn(viewportWidth - scaledWidth, 0f)
        imageTop = if (scaledHeight <= viewportHeight) (viewportHeight - scaledHeight) * 0.5f
            else imageTop.coerceIn(viewportHeight - scaledHeight, 0f)
        transform.setScale(scale, scale)
        transform.postTranslate(imageLeft, imageTop)
        imageMatrix = transform
        invalidate()
        onTransformChanged?.invoke()
        scheduleDetail()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) {
            finishGesture()
            return super.onTouchEvent(event)
        }
        // A photo whose decode failed has no drawable, but it is still the
        // photo on screen: the horizontal swipe that moves to the previous or
        // next one has to keep working, otherwise the only way out of a file
        // the decoder cannot read is the back button. Pan and pinch are the
        // only parts that need pixels, and they stay behind [hasImage].
        val hasImage = drawable != null
        // A reset/import can terminate a gesture while fingers are still down.
        // Ignore its remaining events rather than applying them to the new photo.
        if (activePointerId == MotionEvent.INVALID_POINTER_ID && event.actionMasked != MotionEvent.ACTION_DOWN) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelComparison()
                activePointerId = event.getPointerId(0)
                downX = event.x; downY = event.y
                lastX = downX; lastY = downY
                moved = false
                multiTouchGesture = false
                pinchSpan = 0f
                pinchStarted = false
                holding = true
                if (comparisonEnabled) mainHandler.postDelayed(compareAfterHold, COMPARE_HOLD_MS)
                if (zoom > MIN_ZOOM) parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                multiTouchGesture = true
                cancelComparison()
                parent?.requestDisallowInterceptTouchEvent(true)
                if (hasImage) updatePinch(event, rebase = true)
            }
        }
        tapDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(activePointerId)
                if (index < 0) { finishGesture(); return true }
                val x = event.getX(index); val y = event.getY(index)
                if (!moved && hypot(x - downX, y - downY) > touchSlop) {
                    moved = true
                    cancelComparison()
                }
                if (hasImage && event.pointerCount >= 2) updatePinch(event)
                if (hasImage && zoom > MIN_ZOOM && event.pointerCount == 1) {
                    imageLeft += x - lastX
                    imageTop += y - lastY
                    constrainAndApply()
                }
                lastX = x; lastY = y
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (hasImage) updatePinch(event, rebase = true)
                // Keep single-finger pan continuous when one pinch finger lifts.
                if (event.getPointerId(event.actionIndex) == activePointerId) {
                    val remaining = if (event.actionIndex == 0) 1 else 0
                    activePointerId = event.getPointerId(remaining)
                }
                val index = event.findPointerIndex(activePointerId)
                if (index >= 0) { lastX = event.getX(index); lastY = event.getY(index) }
            }
            MotionEvent.ACTION_UP -> {
                val dx = lastX - downX
                val dy = lastY - downY
                val swipeThreshold = 56f * resources.displayMetrics.density
                val horizontal = kotlin.math.abs(dx) >= swipeThreshold && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.4f
                // At fit, any decisive horizontal flick changes photo. When
                // magnified, a small horizontal drag pans to inspect detail, but
                // a wide, almost-purely-horizontal sweep still changes photo —
                // otherwise a user browsing with the filter drawer collapsed is
                // trapped on one image until they pinch back out first.
                val wideSweep = kotlin.math.abs(dx) >= width * 0.33f &&
                    kotlin.math.abs(dx) > kotlin.math.abs(dy) * 3f
                val wasSwipe = moved && !multiTouchGesture && !comparing &&
                    horizontal && (zoom <= FIT_SNAP_ZOOM || wideSweep)
                val wasTap = !moved && !multiTouchGesture && !comparing
                finishGesture()
                if (wasSwipe) onSwipePhoto?.invoke(if (dx < 0f) 1 else -1)
                else if (wasTap) performClick()
            }
            MotionEvent.ACTION_CANCEL -> finishGesture()
        }
        return true
    }

    override fun performClick(): Boolean {
        cancelComparison()
        return super.performClick()
    }

    private fun finishGesture() {
        cancelComparison()
        activePointerId = MotionEvent.INVALID_POINTER_ID
        pinchSpan = 0f
        pinchStarted = false
        if (zoom > MIN_ZOOM && zoom < FIT_SNAP_ZOOM) restoreFit()
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    override fun onDetachedFromWindow() {
        finishGesture()
        mainHandler.removeCallbacks(checkDetail)
        clearDetail()
        super.onDetachedFromWindow()
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (comparisonEnabled && drawable != null) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(
                AccessibilityNodeInfo.ACTION_LONG_CLICK, "短暂查看原图"))
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (action == AccessibilityNodeInfo.ACTION_LONG_CLICK && comparisonEnabled && drawable != null) {
            cancelComparison()
            setComparing(true)
            mainHandler.postDelayed(endAccessibleComparison, ACCESSIBLE_COMPARE_MS)
            return true
        }
        return super.performAccessibilityAction(action, arguments)
    }

    companion object {
        const val COMPARE_HOLD_MS = 500L
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 8f
        private const val FIT_SNAP_ZOOM = 1.04f
        private const val ACCESSIBLE_COMPARE_MS = 1500L
        /** Below this the drawable is still being shrunk or only gently
         * magnified, and nearest sensor sampling would trade the preview's
         * smooth interpolation for aliasing with nothing gained. At 1.5 the
         * base is already one and a half screen pixels per preview pixel, and a
         * tile is roughly three times denser in sensor samples. */
        private const val DETAIL_MIN_SCALE = 1.5f
        /** Double-tap from fit lands here, in screen pixels per preview pixel.
         * Past the 1.5 tile threshold, so the view is showing real sensor
         * pixels ("1:1 detail"); a second double-tap returns to fit. */
        private const val DETAIL_DOUBLE_TAP_SCALE = 2f
        /** Pan allowance around the tile, as a fraction of the visible size;
         * `debug.cxo.detailmargin` overrides it in percent. */
        private const val DETAIL_MARGIN_PERCENT = 28
        private const val DETAIL_SETTLE_MS = 90L
    }
}
