package dev.cxo.filmpack.app

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.*
import android.view.*
import android.widget.*
import dev.cxo.filmpack.app.ui.EditorPalette as Palette
import kotlin.math.roundToInt

internal object DepthLab {
    val bridge: LensBridge? = LensPort
    const val enabled = true
    fun show(activity: MainActivity, original: Bitmap, result: Bitmap, input: LensInput): Dialog =
        FocusDialog(activity, original, result, input).apply { show() }
}

private class FocusDialog(
    private val host: MainActivity, private val original: Bitmap, private var styled: Bitmap, input: LensInput
) : Dialog(host, android.R.style.Theme_Material_NoActionBar) {
    private val executor = input.worker
    private val stops = listOf("0.95","1.2","1.4","1.8","2.0","2.8","4.0","5.6","8.0")
    private val saved = input.post.lens
    private var stop = stops.indexOfFirst { it.toFloat() == saved?.aperture }.takeIf { it >= 0 } ?: 2
    private var lens = Lens.entries.find { it.name == saved?.profile } ?: Lens.entries.first()
    private var tracking = false
    private var point = (saved?.x ?: .5f) to (saved?.y ?: .5f)
    private var comparing = false
    private var frame: DepthFrame? = null
    private var current = styled
    private var running = false
    private var revision = 0
    @Volatile private var closed = false
    private fun dp(n: Int) = (n * context.resources.displayMetrics.density).roundToInt()
    private fun label(value: String, size: Float, color: Int = Palette.text) = TextView(context).apply {
        text = value
        textSize = size
        gravity = Gravity.CENTER
        setTextColor(color)
    }
    private val status = label("正在估算景深…", 13f, Palette.muted)
    private val aperture = label("ƒ/" + stops[stop], 21f, Palette.accent)
    private val applyButton = label("应用",15f,Palette.accent)
    private val slider = SeekBar(context)
    private val photo = object : View(context) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        fun fit() = FocusFit(width, height, styled.width, styled.height)
        override fun onDraw(canvas: Canvas) {
            val f = fit()
            val bounds = RectF(f.left,f.top,f.left+f.width,f.top+f.height)
            canvas.drawBitmap(if (comparing) styled else current, null, bounds, paint)
            if (comparing) return
            val x = f.left + f.width*point.first
            val y = f.top + f.height*point.second
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(3).toFloat()
            paint.color = 0x88000000.toInt()
            canvas.drawCircle(x,y,dp(17).toFloat(),paint)
            paint.strokeWidth = dp(1).toFloat()
            paint.color = 0xffffd386.toInt()
            canvas.drawCircle(x,y,dp(17).toFloat(),paint)
            paint.style = Paint.Style.FILL
            canvas.drawCircle(x,y,dp(2).toFloat(),paint)
        }
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                fit().hit(event.x,event.y)?.let {
                    point = it
                    invalidate()
                    request()
                    performClick()
                }
            }
            return true
        }
        override fun performClick(): Boolean { super.performClick(); return true }
    }

    init {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.photoBackground)
            setOnApplyWindowInsetsListener { view, insets ->
                @Suppress("DEPRECATION")
                view.setPadding(insets.systemWindowInsetLeft,insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,insets.systemWindowInsetBottom)
                insets
            }
        }
        val bar = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        bar.addView(label("返回",16f,Palette.accent).apply {
            tag = "depth_close"
            setOnClickListener { dismiss() }
        },dp(92),-1)
        bar.addView(label("深度虚化",17f),LinearLayout.LayoutParams(0,-1,1f))
        bar.addView(label("按住对比",14f,Palette.accent).apply {
            tag = "depth_compare"
            setOnTouchListener { _, e ->
                comparing = e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_MOVE
                photo.invalidate()
                true
            }
        },dp(92),-1)
        root.addView(bar,-1,dp(50))
        photo.tag = "depth_photo"
        photo.contentDescription = "轻点照片对焦"
        root.addView(photo,LinearLayout.LayoutParams(-1,0,1f))
        status.tag = "depth_status"
        root.addView(status,-1,dp(36))
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.background)
            setPadding(dp(20),dp(10),dp(20),dp(14))
        }
        val choices = LinearLayout(context)
        val buttons = Lens.entries.map { item ->
            label(item.title,14f).apply {
                tag = "lens_" + item.ordinal
                setPadding(dp(14),0,dp(14),0)
                choices.addView(this,-2,-1)
            }
        }
        fun mark() {
            buttons.forEachIndexed { i, button ->
                button.setTextColor(if (lens.ordinal == i) Palette.background else Palette.text)
                button.background = if (lens.ordinal == i)
                    Palette.rounded(Palette.accent,dp(16).toFloat(),0) else null
            }
        }
        buttons.forEachIndexed { i, button ->
            button.setOnClickListener { lens = Lens.entries[i]; mark(); request() }
        }
        mark()
        panel.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(choices,-2,-1)
        },-1,dp(36))
        val row = LinearLayout(context)
        row.addView(label("光圈",15f),-2,-1)
        row.addView(aperture,LinearLayout.LayoutParams(0,-1,1f))
        row.addView(label("关闭虚化",14f,Palette.muted).apply {
            tag = "lens_clear"
            setOnClickListener { dismiss(); host.commitLens(null) }
        },dp(86),-1)
        row.addView(applyButton.apply {
            isEnabled = false
            alpha = .4f
            tag = "lens_apply"
            setOnClickListener {
                if (running || frame == null) return@setOnClickListener
                val f = stops[stop].toFloat()
                dismiss()
                host.commitLens(if (f >= 8f) null else LensRecipe(lens.name,f,point.first,point.second))
            }
        },dp(62),-1)
        panel.addView(row,-1,dp(32))
        slider.apply {
            tag = "depth_aperture"
            contentDescription = "虚拟光圈"
            max = stops.lastIndex
            progress = stop
            progressTintList = ColorStateList.valueOf(Palette.accent)
            thumbTintList = progressTintList
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                    stop = value
                    aperture.text = "ƒ/" + stops[value]
                    request()
                }
                override fun onStartTrackingTouch(bar: SeekBar) { tracking = true }
                override fun onStopTrackingTouch(bar: SeekBar) { tracking = false; request() }
            })
        }
        panel.addView(slider,-1,dp(48))
        root.addView(panel,-1,-2)
        setContentView(root)
        window?.setLayout(-1,-1)
        executor.execute {
            val prepared = runCatching {
                if (saved != null) {
                    val plain = input.engine.render(original,input.film,{}, { closed },input.strength,input.grain(),
                        input.uri,input.post.copy(lens=null))
                    host.runOnUiThread { if (!closed) styled = plain }
                }
                DepthFrame.prepare(host.applicationContext,original,input) { closed }
            }
            host.runOnUiThread {
                if (closed) {
                    prepared.getOrNull()?.close()
                    return@runOnUiThread
                }
                prepared.onSuccess { frame = it; request() }.onFailure { failed(it) }
            }
        }
    }

    private fun failed(error: Throwable) {
        android.util.Log.e("DepthLab","Depth preview failed",error)
        status.text = "虚化失败，请返回重试或换一张照片"
        slider.isEnabled = false
        frame?.close()
        frame = null
    }

    // Only one render in flight. Coalesce taps and aperture changes to the newest state.
    private fun request() {
        val source = frame ?: return
        val id = ++revision
        if (running || closed) return
        running = true
        applyButton.isEnabled = false
        applyButton.alpha = .4f
        val focus = point
        val profile = lens
        val quick = tracking
        val f = stops[stop].toFloat()
        status.text = "正在虚化…"
        executor.execute {
            val result = runCatching { if (f >= 7.99f) styled else source.render(focus.first,focus.second,f,profile,quick) }
            host.runOnUiThread {
                if (closed) return@runOnUiThread
                running = false
                if (id != revision) { request(); return@runOnUiThread }
                result.onSuccess {
                    applyButton.isEnabled = true
                    applyButton.alpha = 1f
                    current = it
                    photo.invalidate()
                    status.text = "轻点照片对焦"
                }.onFailure { failed(it) }
            }
        }
    }

    override fun onStop() {
        closed = true
        frame?.let { executor.execute { it.close() } }
        frame = null
        super.onStop()
    }
}
