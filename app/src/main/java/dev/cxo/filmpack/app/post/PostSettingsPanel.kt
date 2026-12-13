package dev.cxo.filmpack.app.post

import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.ComponentActivity
import dev.cxo.filmpack.app.ui.CatalogGlassButton
import dev.cxo.filmpack.app.ui.CatalogGlassEnvironment
import dev.cxo.filmpack.app.ui.CatalogGlassSlider
import dev.cxo.filmpack.app.ui.EditorIcon
import dev.cxo.filmpack.app.ui.EditorPalette
import dev.cxo.filmpack.app.ui.SliderAxisScrollView
import dev.cxo.filmpack.core.PostProcessSettings
import dev.cxo.filmpack.core.ToneCurvePreset
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Lightroom-inspired two-tier post-processing workbench:
 * 1) Upper compact scrollable stage displaying only the active category's sliders (collapsed when none selected).
 * 2) Lower pinned horizontal sub-category icon bar (光效 / 颜色 / 曲线 / 边缘 / 重置) with per-group active dots.
 */
fun createPostSettingsPanel(
    activity: ComponentActivity,
    current: () -> PostEditingSettings,
    environment: CatalogGlassEnvironment,
    onSectionChanged: () -> Unit = {},
    onResetAll: (() -> Unit)? = null,
    onChange: (PostEditingSettings, Boolean) -> Unit,
): PostSettingsPanel = PostSettingsPanel(activity, current, environment, onSectionChanged, onResetAll, onChange)

class PostSettingsPanel internal constructor(
    private val activity: ComponentActivity,
    private val current: () -> PostEditingSettings,
    private val environment: CatalogGlassEnvironment,
    private val onSectionChanged: () -> Unit,
    private val onResetAll: (() -> Unit)?,
    private val onChange: (PostEditingSettings, Boolean) -> Unit,
) : LinearLayout(activity) {
    private data class Section(
        val key: String,
        val title: String,
        val iconKind: String,
        val tab: FrameLayout,
        val iconView: ImageView,
        val titleView: TextView,
        val dotView: View,
        val body: LinearLayout,
    )

    private val sections = mutableListOf<Section>()
    private var expanded: String? = null
    private var revision = 0

    private val stageScroll: SliderAxisScrollView
    private val stageHeader: LinearLayout
    private val stageTitle: TextView
    private val stageResetHolder: FrameLayout
    private val stageBodyHolder: LinearLayout
    private val resetAllTab: FrameLayout
    private val resetAllIcon: ImageView
    private val resetAllLabel: TextView
    private val topDivider: View

    init {
        orientation = VERTICAL
        tag = "post_settings_panel"
        clipChildren = false; clipToPadding = false

        // ---- 1. Upper compact stage (hidden when no sub-tab is active) ----
        stageHeader = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(2), dp(10), dp(2))
            visibility = GONE
        }
        stageTitle = TextView(activity).apply {
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(EditorPalette.muted)
        }
        stageResetHolder = FrameLayout(activity)
        stageHeader.addView(stageTitle, LayoutParams(0, -2, 1f))
        stageHeader.addView(stageResetHolder, LayoutParams(-2, dp(28)))
        addView(stageHeader, LayoutParams(-1, dp(30)))

        stageBodyHolder = LinearLayout(activity).apply {
            orientation = VERTICAL
            clipChildren = false; clipToPadding = false
        }
        stageScroll = SliderAxisScrollView(activity).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                view.clipBounds = android.graphics.Rect(0, 0, view.width, view.height)
            }
            addView(stageBodyHolder, FrameLayout.LayoutParams(-1, -2))
        }
        val cappedStage = object : FrameLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxH = dp(212)
                val mode = MeasureSpec.getMode(heightMeasureSpec)
                val size = MeasureSpec.getSize(heightMeasureSpec)
                val cappedSpec = when (mode) {
                    MeasureSpec.UNSPECIFIED -> MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST)
                    MeasureSpec.AT_MOST -> MeasureSpec.makeMeasureSpec(minOf(size, maxH), MeasureSpec.AT_MOST)
                    else -> MeasureSpec.makeMeasureSpec(minOf(size, maxH), mode)
                }
                super.onMeasure(widthMeasureSpec, cappedSpec)
            }
        }.apply {
            addView(stageScroll, FrameLayout.LayoutParams(-1, -2))
        }
        addView(cappedStage, LayoutParams(-1, -2))

        topDivider = View(activity).apply {
            setBackgroundColor(0x22D9B780)
            visibility = GONE
        }
        addView(topDivider, LayoutParams(-1, dp(1)).apply { topMargin = dp(2); bottomMargin = dp(4) })

        // ---- 2. Lower pinned horizontal sub-tab icon strip (Lightroom style) ----
        val tabStrip = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(2), dp(8), dp(2))
            clipChildren = false; clipToPadding = false
        }

        val specs = listOf(
            Triple("light", "光效", "light"),
            Triple("color", "颜色", "color"),
            Triple("curve", "曲线", "curve"),
            Triple("edge", "边缘", "edge"),
        )
        for ((key, title, iconKind) in specs) {
            val iconView = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val titleView = TextView(activity).apply {
                text = title
                textSize = 10.5f
                gravity = Gravity.CENTER
                maxLines = 1
            }
            val dotView = View(activity).apply {
                background = EditorPalette.rounded(EditorPalette.accent, dp(3).toFloat())
                visibility = GONE
            }
            val inner = LinearLayout(activity).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                addView(iconView, LayoutParams(dp(20), dp(20)))
                addView(titleView, LayoutParams(-2, -2).apply { topMargin = dp(4) })
            }
            val tab = FrameLayout(activity).apply {
                tag = "post_$key"
                isClickable = true; isFocusable = true
                addView(inner, FrameLayout.LayoutParams(-1, -1))
                addView(dotView, FrameLayout.LayoutParams(dp(5), dp(5), Gravity.TOP or Gravity.END).apply {
                    setMargins(0, dp(6), dp(8), 0)
                })
                setOnClickListener { if (this@PostSettingsPanel.isEnabled) toggle(key) }
            }
            tabStrip.addView(tab, LayoutParams(0, dp(56), 1f).apply { marginEnd = dp(4) })

            val body = LinearLayout(activity).apply {
                orientation = VERTICAL
                tag = "post_${key}_content"
                visibility = GONE
                clipChildren = false; clipToPadding = false
                setPadding(dp(4), 0, dp(4), dp(4))
            }
            stageBodyHolder.addView(body, LayoutParams(-1, -2))
            sections += Section(key, title, iconKind, tab, iconView, titleView, dotView, body)
        }

        // 5th slot: Reset All post adjustments
        resetAllIcon = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        resetAllLabel = TextView(activity).apply {
            text = "重置"
            textSize = 10.5f
            gravity = Gravity.CENTER
            maxLines = 1
        }
        val resetInner = LinearLayout(activity).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            addView(resetAllIcon, LayoutParams(dp(20), dp(20)))
            addView(resetAllLabel, LayoutParams(-2, -2).apply { topMargin = dp(4) })
        }
        resetAllTab = FrameLayout(activity).apply {
            tag = "post_reset"
            contentDescription = "重置全部后处理"
            isClickable = true; isFocusable = true
            addView(resetInner, FrameLayout.LayoutParams(-1, -1))
            setOnClickListener {
                if (!this@PostSettingsPanel.isEnabled) return@setOnClickListener
                if (onResetAll != null) {
                    onResetAll.invoke()
                } else {
                    onChange(PostEditingSettings(), false)
                    refresh()
                }
            }
        }
        tabStrip.addView(resetAllTab, LayoutParams(0, dp(56), 1f))
        addView(tabStrip, LayoutParams(-1, dp(60)))

        refresh()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()

    private fun toggle(key: String) {
        expanded = if (expanded == key) null else key
        refresh()
        onSectionChanged()
    }

    /** Call after an external reset or state replacement, never on each drag frame. */
    fun refresh() {
        revision++
        val activeSection = sections.firstOrNull { it.key == expanded }
        val hasOpen = activeSection != null
        stageHeader.visibility = if (hasOpen) VISIBLE else GONE
        stageScroll.visibility = if (hasOpen) VISIBLE else GONE
        topDivider.visibility = if (hasOpen) VISIBLE else GONE

        stageResetHolder.removeAllViews()
        if (activeSection != null) {
            stageTitle.text = activeSection.title
            val resetText = TextView(activity).apply {
                tag = "post_${activeSection.key}_reset"
                text = "重置${activeSection.title}"
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(if (isGroupModified(activeSection.key)) EditorPalette.accent else EditorPalette.muted)
                background = EditorPalette.rounded(0x22D9B780, dp(12).toFloat())
                setPadding(dp(10), dp(2), dp(10), dp(2))
                isClickable = true; isFocusable = true
                contentDescription = "重置${activeSection.title}"
                setOnClickListener {
                    if (this@PostSettingsPanel.isEnabled) {
                        onChange(resetGroup(activeSection.key), false)
                        refresh()
                    }
                }
            }
            stageResetHolder.addView(resetText, FrameLayout.LayoutParams(-2, -1))
        }

        sections.forEach { section ->
            val open = section.key == expanded
            val modified = isGroupModified(section.key)
            val tint = if (open) EditorPalette.accent else if (modified) EditorPalette.text else EditorPalette.muted
            section.tab.isSelected = open
            section.tab.contentDescription = section.title + if (open) "，已展开，点击收起" else "，已收起，点击展开"
            section.tab.background = if (open) {
                EditorPalette.rounded(0x2ED9B780, dp(12).toFloat(), 0x77D9B780)
            } else {
                EditorPalette.rounded(Color.TRANSPARENT, dp(12).toFloat())
            }
            section.iconView.setImageDrawable(EditorIcon(section.iconKind, tint))
            section.titleView.setTextColor(tint)
            section.dotView.visibility = if (modified) VISIBLE else GONE

            section.body.removeAllViews()
            section.body.visibility = if (open) VISIBLE else GONE
            if (open) {
                build(section.key, section.body, revision)
                stageScroll.post { stageScroll.scrollTo(0, 0) }
            }
        }

        val anyModified = !current().isIdentity
        val resetTint = if (anyModified) EditorPalette.text else EditorPalette.muted
        resetAllIcon.setImageDrawable(EditorIcon("reset", resetTint))
        resetAllLabel.setTextColor(resetTint)
        resetAllTab.alpha = if (anyModified) 1f else 0.5f

        requestLayout()
    }

    private fun updateDotsOnly() {
        sections.forEach { section ->
            val open = section.key == expanded
            val modified = isGroupModified(section.key)
            section.dotView.visibility = if (modified) VISIBLE else GONE
            if (!open) {
                val tint = if (modified) EditorPalette.text else EditorPalette.muted
                section.iconView.setImageDrawable(EditorIcon(section.iconKind, tint))
                section.titleView.setTextColor(tint)
            }
        }
        val anyModified = !current().isIdentity
        val resetTint = if (anyModified) EditorPalette.text else EditorPalette.muted
        resetAllIcon.setImageDrawable(EditorIcon("reset", resetTint))
        resetAllLabel.setTextColor(resetTint)
        resetAllTab.alpha = if (anyModified) 1f else 0.5f
    }

    private fun edit(tracking: Boolean = false, transform: (PostEditingSettings) -> PostEditingSettings) {
        if (!isEnabled) return
        val previous = current()
        val next = transform(previous)
        if (next != previous) {
            onChange(next, tracking)
            updateDotsOnly()
        }
    }

    private fun build(key: String, body: LinearLayout, version: Int) {
        val d = current().development

        fun slider(
            title: String,
            field: String,
            minimum: Int,
            maximum: Int,
            initial: Int,
            defaultValue: Int = 0,
            format: (Int) -> String = { if (it > 0) "+$it" else it.toString() },
            change: (PostEditingSettings, Int) -> PostEditingSettings,
        ) {
            var tracking = false
            val headerRow = LinearLayout(activity).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(3), dp(12), 0)
            }
            val titleView = TextView(activity).apply {
                text = title
                textSize = 12f
                setTextColor(EditorPalette.text)
            }
            val valueView = TextView(activity).apply {
                tag = "post_${field}_value"
                text = format(initial)
                textSize = 11.5f
                gravity = Gravity.END
                setTextColor(if (initial != defaultValue) EditorPalette.accent else EditorPalette.muted)
            }
            headerRow.addView(titleView, LayoutParams(0, -2, 1f))
            headerRow.addView(valueView, LayoutParams(-2, -2))

            val bar = CatalogGlassSlider(activity, environment).apply {
                tag = "post_$field"
                max = maximum - minimum
                progress = initial - minimum
                contentDescription = "$title，$minimum 到 $maximum"
                setOnSeekBarChangeListener(object : CatalogGlassSlider.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: CatalogGlassSlider?, progress: Int, fromUser: Boolean) {
                        if (version != revision) return
                        val actual = progress + minimum
                        valueView.text = format(actual)
                        valueView.setTextColor(if (actual != defaultValue) EditorPalette.accent else EditorPalette.muted)
                        edit(tracking) { change(it, actual) }
                    }
                    override fun onStartTrackingTouch(bar: CatalogGlassSlider?) { tracking = true }
                    override fun onStopTrackingTouch(bar: CatalogGlassSlider?) {
                        tracking = false
                        if (version == revision && this@PostSettingsPanel.isEnabled) onChange(current(), false)
                    }
                })
            }
            // Tap the value to quickly reset this single slider to its default.
            // The setter reports through onProgressChanged, which renders once;
            // a second onChange here rendered the same settings a second time.
            valueView.setOnClickListener {
                if (this@PostSettingsPanel.isEnabled && bar.progress != defaultValue - minimum) {
                    bar.progress = defaultValue - minimum
                }
            }
            body.addView(headerRow, LayoutParams(-1, -2))
            body.addView(bar, LayoutParams(-1, dp(44)).apply { topMargin = -dp(2) })
        }

        fun development(
            title: String,
            field: String,
            initial: Int,
            minimum: Int = -100,
            maximum: Int = 100,
            format: (Int) -> String = { if (it > 0) "+$it" else it.toString() },
            change: (PostProcessSettings, Int) -> PostProcessSettings,
        ) {
            slider(title, field, minimum, maximum, initial, 0, format) { s, v ->
                s.copy(development = change(s.development, v))
            }
        }

        fun spinner(title: String, field: String, names: List<String>, selected: Int, change: (PostEditingSettings, Int) -> PostEditingSettings) {
            body.addView(TextView(activity).apply {
                text = title; textSize = 11.5f; setTextColor(EditorPalette.muted)
                setPadding(dp(12), dp(6), dp(12), dp(2))
            })
            body.addView(Spinner(activity).apply {
                tag = "post_$field"; contentDescription = title
                adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, names)
                setSelection(selected.coerceIn(names.indices))
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                        if (version == revision) edit { change(it, position) }
                    }
                    override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                }
            }, LayoutParams(-1, dp(48)))
        }

        when (key) {
            "light" -> {
                development(
                    "曝光度", "exposure", (d.exposureEv * 100).roundToInt(), -300, 300,
                    { if (it == 0) "0.00 EV" else String.format(Locale.ROOT, "%+.2f EV", it / 100f) }
                ) { s, v -> s.copy(exposureEv = v / 100f) }
                development("对比度", "contrast_amount", d.contrast) { s, v -> s.copy(contrast = v) }
                development("高光", "highlights", d.highlights) { s, v -> s.copy(highlights = v) }
                development("阴影", "shadows", d.shadows) { s, v -> s.copy(shadows = v) }
                development("白色色阶", "whites", d.whites) { s, v -> s.copy(whites = v) }
                development("黑色色阶", "blacks", d.blacks) { s, v -> s.copy(blacks = v) }
                development("亮度", "brightness", d.brightness) { s, v -> s.copy(brightness = v) }
            }
            "color" -> {
                development("色温 · 冷／暖", "temperature", d.temperature) { s, v -> s.copy(temperature = v) }
                development("色调 · 绿／洋红", "tint", d.tint) { s, v -> s.copy(tint = v) }
                development("自然饱和度", "vibrance", d.vibrance) { s, v -> s.copy(vibrance = v) }
                development("饱和度", "saturation", d.saturation) { s, v -> s.copy(saturation = v) }
                development("色相", "hue", d.hue, -180, 180, { if (it > 0) "+$it°" else "$it°" }) { s, v -> s.copy(hue = v) }
            }
            "curve" -> {
                val labels = listOf("线性", "柔和对比", "强对比", "哑光")
                val row = LinearLayout(activity).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(6), dp(8), dp(6), dp(8))
                    clipChildren = false; clipToPadding = false
                }
                ToneCurvePreset.entries.forEachIndexed { idx, preset ->
                    val chosen = d.curve == preset
                    val btn = CatalogGlassButton(activity, environment, chosen).apply {
                        text = labels[idx]
                        textSize = 11.5f
                        tag = "post_curve_${preset.name.lowercase()}"
                        setOnClickListener {
                            if (this@PostSettingsPanel.isEnabled && current().development.curve != preset) {
                                edit { it.copy(development = it.development.copy(curve = preset)) }
                                refresh()
                            }
                        }
                    }
                    row.addView(btn, LayoutParams(0, dp(48), 1f).apply {
                        if (idx < ToneCurvePreset.entries.lastIndex) marginEnd = dp(4)
                    })
                }
                body.addView(row, LayoutParams(-1, -2))
            }
            "edge" -> {
                val e = current().edge
                val choices = EdgeDefects.catalog(activity)
                val ids = listOf("") + choices.map { it.id }
                spinner(
                    "漏光与光斑效果", "edge_source",
                    listOf("关闭边缘缺陷") + choices.map { it.name },
                    ids.indexOf(e.id).coerceAtLeast(0)
                ) { s, i -> s.copy(edge = s.edge.copy(id = ids[i])) }
                slider("强度", "edge_intensity", 0, 100, e.intensity, 50, { "$it" }) { s, v ->
                    s.copy(edge = s.edge.copy(intensity = v))
                }
                val positions = EdgePosition.entries
                spinner(
                    "位置", "edge_position",
                    listOf("随机位置", "左侧", "顶部", "右侧", "底部"),
                    positions.indexOf(e.position)
                ) { s, i -> s.copy(edge = s.edge.copy(position = positions[i])) }
                body.addView(CatalogGlassButton(activity, environment).apply {
                    text = "重新随机"; tag = "post_edge_random"
                    setOnClickListener {
                        edit { it.copy(edge = it.edge.copy(seed = java.security.SecureRandom().nextLong())) }
                        text = "已重新随机"
                    }
                }, LayoutParams(-1, dp(50)).apply { topMargin = dp(4) })
            }
        }
    }

    private fun isGroupModified(key: String): Boolean {
        val s = current(); val d = s.development
        return when (key) {
            "light" -> d.exposureEv != 0f || d.contrast != 0 || d.highlights != 0 ||
                d.shadows != 0 || d.whites != 0 || d.blacks != 0 || d.brightness != 0
            "color" -> d.temperature != 0 || d.tint != 0 || d.vibrance != 0 || d.saturation != 0 || d.hue != 0
            "curve" -> d.curve != ToneCurvePreset.LINEAR
            "edge" -> s.edge.id.isNotEmpty() && s.edge.intensity > 0
            else -> false
        }
    }

    private fun resetGroup(key: String): PostEditingSettings {
        val s = current(); val d = s.development
        return when (key) {
            "light" -> s.copy(development = d.copy(
                exposureEv = 0f, contrast = 0, highlights = 0, shadows = 0,
                whites = 0, blacks = 0, brightness = 0,
            ))
            "color" -> s.copy(development = d.copy(
                temperature = 0, tint = 0, vibrance = 0, saturation = 0, hue = 0,
            ))
            "curve" -> s.copy(development = d.copy(curve = ToneCurvePreset.LINEAR))
            "edge" -> s.copy(edge = EdgeDefectSettings())
            else -> s
        }
    }
}
