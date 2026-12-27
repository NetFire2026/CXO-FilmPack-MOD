package dev.cxo.filmpack.app.export

import android.content.Context
import android.content.res.ColorStateList
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import dev.cxo.filmpack.app.ContactSheetOptions
import dev.cxo.filmpack.app.SheetCrop
import dev.cxo.filmpack.app.SheetCropMode
import dev.cxo.filmpack.app.SheetFormat
import dev.cxo.filmpack.app.StripOrientation
import dev.cxo.filmpack.app.WatermarkOptions
import dev.cxo.filmpack.app.WatermarkStyle
import dev.cxo.filmpack.app.ui.EditorPalette as Palette
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Reusable Android View panel for M6 to embed into Export Dialog (`MainActivity.showExportOptions`).
 * Exposes all 7 `WatermarkStyle` options, `StripOrientation`, caption/date/camera/exposure metadata
 * fields, and Contact Sheet (`F135`/`F120`, `sheetColumns`, `sheetVertical`) controls.
 */
internal class WatermarkOptionsPanel(
    context: Context,
    initialWatermark: WatermarkOptions = WatermarkOptions(),
    initialSheet: ContactSheetOptions = ContactSheetOptions(),
    initialContactSheetMode: Boolean = false,
    showContactSheetControls: Boolean = true,
    private val onWatermarkChanged: (WatermarkOptions) -> Unit = {},
    private val onContactSheetChanged: (ContactSheetOptions, Boolean) -> Unit = { _, _ -> },
) : LinearLayout(context) {

    private var currentStyle: WatermarkStyle = initialWatermark.style
    private var currentOrientation: StripOrientation = initialWatermark.stripOrientation
    private var currentSheetFormat: SheetFormat = initialSheet.format
    private var currentSheetColumns: Int = initialSheet.sheetColumns.coerceIn(1, 8)
    private var currentSheetVertical: Boolean = initialSheet.sheetVertical
    private var contactSheetEnabled: Boolean = initialContactSheetMode

    private val styleChips = linkedMapOf<WatermarkStyle, TextView>()
    private val orientationChips = linkedMapOf<StripOrientation, TextView>()
    private val formatChips = linkedMapOf<SheetFormat, TextView>()
    private val columnChips = linkedMapOf<Int, TextView>()

    private val orientationGroup = LinearLayout(context).apply { orientation = VERTICAL }
    private val metadataGroup = LinearLayout(context).apply { orientation = VERTICAL }
    private val sheetConfigGroup = LinearLayout(context).apply { orientation = VERTICAL }

    val captionInput: EditText
    val dateInput: EditText
    val cameraInput: EditText
    val exposureInput: EditText
    val contactSheetSwitch: Switch
    val sheetVerticalSwitch: Switch

    init {
        orientation = VERTICAL
        setPadding(0, dp(4), 0, dp(8))

        // --- Watermark style selector ---
        addView(sectionTitle("水印与胶片边框"))
        val styleScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val styleRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        for (style in WatermarkStyle.entries) {
            val chip = chipView(style.title, "watermark_style_${style.name}") {
                selectStyle(style)
            }
            styleChips[style] = chip
            styleRow.addView(chip, chipLayoutParams())
        }
        styleScroll.addView(styleRow)
        addView(styleScroll, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // --- Strip orientation (FILM_135) ---
        orientationGroup.addView(subTitle("片条方向"))
        val orientRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        for (orient in StripOrientation.entries) {
            val chip = chipView(orient.title, "strip_orientation_${orient.name}") {
                selectOrientation(orient)
            }
            orientationChips[orient] = chip
            orientRow.addView(chip, chipLayoutParams())
        }
        orientationGroup.addView(orientRow)
        addView(orientationGroup, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // --- Metadata fields ---
        captionInput = styledEditText("相纸题字 / 自定义文案（可选）", initialWatermark.caption, "watermark_caption")
        dateInput = styledEditText("日期（如 2026.12.16，留空自动）", initialWatermark.dateText, "watermark_date")
        cameraInput = styledEditText("相机型号（可选）", initialWatermark.cameraText, "watermark_camera")
        exposureInput = styledEditText("曝光参数（可选，如 ISO 400 · f/2.8）", initialWatermark.exposureText, "watermark_exposure")

        metadataGroup.addView(subTitle("水印文字与 EXIF 覆盖"))
        metadataGroup.addView(captionInput, editLayoutParams())
        metadataGroup.addView(dateInput, editLayoutParams())
        metadataGroup.addView(cameraInput, editLayoutParams())
        metadataGroup.addView(exposureInput, editLayoutParams())
        addView(metadataGroup, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // --- Contact sheet controls ---
        if (showContactSheetControls) {
            val headerRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(4))
            }
            headerRow.addView(sectionTitle("胶片索引图 (Contact Sheet)"), LayoutParams(0, -2, 1f))
            contactSheetSwitch = Switch(context).apply {
                tag = "contact_sheet_toggle"
                isChecked = contactSheetEnabled
                thumbTintList = ColorStateList.valueOf(Palette.accent)
                setOnCheckedChangeListener { _, checked ->
                    contactSheetEnabled = checked
                    refreshVisibility()
                    notifySheetChanged()
                }
            }
            headerRow.addView(contactSheetSwitch)
            addView(headerRow)

            sheetConfigGroup.addView(subTitle("底片画幅"))
            val fmtRow = LinearLayout(context).apply { orientation = HORIZONTAL }
            for (fmt in SheetFormat.entries) {
                val chip = chipView("${fmt.title} 胶片", "sheet_format_${fmt.name}") {
                    selectSheetFormat(fmt)
                }
                formatChips[fmt] = chip
                fmtRow.addView(chip, chipLayoutParams())
            }
            sheetConfigGroup.addView(fmtRow, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

            sheetConfigGroup.addView(subTitle("每行张数"))
            val colRow = LinearLayout(context).apply { orientation = HORIZONTAL }
            for (col in listOf(2, 3, 4, 5, 6)) {
                val chip = chipView("$col 张", "sheet_columns_$col") {
                    selectSheetColumns(col)
                }
                columnChips[col] = chip
                colRow.addView(chip, chipLayoutParams())
            }
            sheetConfigGroup.addView(colRow, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

            val vertRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(2), 0, dp(4))
            }
            vertRow.addView(subTitle("竖排索引整页（片条纵向排列）"), LayoutParams(0, -2, 1f))
            sheetVerticalSwitch = Switch(context).apply {
                tag = "sheet_vertical_toggle"
                isChecked = currentSheetVertical
                thumbTintList = ColorStateList.valueOf(Palette.accent)
                setOnCheckedChangeListener { _, checked ->
                    currentSheetVertical = checked
                    notifySheetChanged()
                }
            }
            vertRow.addView(sheetVerticalSwitch)
            sheetConfigGroup.addView(vertRow)
            addView(sheetConfigGroup)
        } else {
            contactSheetSwitch = Switch(context)
            sheetVerticalSwitch = Switch(context)
        }

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = notifyWatermarkChanged()
        }
        captionInput.addTextChangedListener(watcher)
        dateInput.addTextChangedListener(watcher)
        cameraInput.addTextChangedListener(watcher)
        exposureInput.addTextChangedListener(watcher)

        refreshChipStates()
        refreshVisibility()
    }

    fun selectStyle(style: WatermarkStyle) {
        currentStyle = style
        refreshChipStates()
        refreshVisibility()
        notifyWatermarkChanged()
    }

    fun selectOrientation(orientation: StripOrientation) {
        currentOrientation = orientation
        refreshChipStates()
        notifyWatermarkChanged()
    }

    fun selectSheetFormat(format: SheetFormat) {
        currentSheetFormat = format
        refreshChipStates()
        notifySheetChanged()
    }

    fun selectSheetColumns(columns: Int) {
        currentSheetColumns = columns.coerceIn(1, 8)
        refreshChipStates()
        notifySheetChanged()
    }

    fun setContactSheetMode(enabled: Boolean) {
        contactSheetEnabled = enabled
        contactSheetSwitch.isChecked = enabled
        refreshVisibility()
        notifySheetChanged()
    }

    fun currentWatermarkOptions(): WatermarkOptions = WatermarkOptions(
        style = currentStyle,
        stripOrientation = currentOrientation,
        caption = captionInput.text?.toString().orEmpty().trim(),
        dateText = dateInput.text?.toString().orEmpty().trim(),
        cameraText = cameraInput.text?.toString().orEmpty().trim(),
        exposureText = exposureInput.text?.toString().orEmpty().trim(),
    )

    fun currentContactSheetOptions(): ContactSheetOptions = ContactSheetOptions(
        format = currentSheetFormat,
        sheetColumns = currentSheetColumns,
        sheetVertical = currentSheetVertical,
    )

    fun isContactSheetMode(): Boolean = contactSheetEnabled

    private fun refreshChipStates() {
        for ((style, chip) in styleChips) {
            applyChipStyle(chip, style == currentStyle)
        }
        for ((orient, chip) in orientationChips) {
            applyChipStyle(chip, orient == currentOrientation)
        }
        for ((fmt, chip) in formatChips) {
            applyChipStyle(chip, fmt == currentSheetFormat)
        }
        for ((col, chip) in columnChips) {
            applyChipStyle(chip, col == currentSheetColumns)
        }
    }

    private fun refreshVisibility() {
        orientationGroup.visibility = if (currentStyle == WatermarkStyle.FILM_135) View.VISIBLE else View.GONE
        val showMeta = currentStyle != WatermarkStyle.NONE
        metadataGroup.visibility = if (showMeta) View.VISIBLE else View.GONE
        captionInput.visibility = when (currentStyle) {
            WatermarkStyle.PRINT,
            WatermarkStyle.CORNER_TAG,
            WatermarkStyle.INFO_BAR,
            WatermarkStyle.FILM_135,
            WatermarkStyle.FILM_120 -> View.VISIBLE
            else -> View.GONE
        }
        dateInput.visibility = when (currentStyle) {
            WatermarkStyle.DATE_STAMP,
            WatermarkStyle.INFO_BAR,
            WatermarkStyle.PRINT -> View.VISIBLE
            else -> View.GONE
        }
        cameraInput.visibility = if (currentStyle == WatermarkStyle.INFO_BAR) View.VISIBLE else View.GONE
        exposureInput.visibility = when (currentStyle) {
            WatermarkStyle.INFO_BAR,
            WatermarkStyle.FILM_135,
            WatermarkStyle.FILM_120 -> View.VISIBLE
            else -> View.GONE
        }
        sheetConfigGroup.visibility = if (contactSheetEnabled) View.VISIBLE else View.GONE
    }

    private fun notifyWatermarkChanged() {
        onWatermarkChanged(currentWatermarkOptions())
    }

    private fun notifySheetChanged() {
        onContactSheetChanged(currentContactSheetOptions(), contactSheetEnabled)
    }

    private fun sectionTitle(text: String) = TextView(context).apply {
        this.text = text
        textSize = 14f
        setTextColor(Palette.text)
        setPadding(0, dp(4), 0, dp(6))
    }

    private fun subTitle(text: String) = TextView(context).apply {
        this.text = text
        textSize = 12f
        setTextColor(Palette.muted)
        setPadding(0, dp(2), 0, dp(4))
    }

    private fun chipView(label: String, chipTag: String, onClick: () -> Unit) = TextView(context).apply {
        text = label
        tag = chipTag
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(7), dp(12), dp(7))
        setOnClickListener { onClick() }
    }

    private fun applyChipStyle(view: TextView, selected: Boolean) {
        view.setTextColor(if (selected) Palette.background else Palette.text)
        view.background = if (selected) {
            Palette.rounded(Palette.accent, dp(14).toFloat(), 0)
        } else {
            Palette.rounded(Palette.background, dp(14).toFloat(), 0x44D9B780)
        }
    }

    private fun styledEditText(hintText: String, initialValue: String, fieldTag: String) = EditText(context).apply {
        tag = fieldTag
        hint = hintText
        setSingleLine(true)
        textSize = 13f
        setTextColor(Palette.text)
        setHintTextColor(Palette.muted)
        background = Palette.rounded(Palette.background, dp(8).toFloat(), 0x33D9B780)
        setPadding(dp(10), dp(8), dp(10), dp(8))
        if (initialValue.isNotEmpty()) setText(initialValue)
    }

    private fun chipLayoutParams() = LayoutParams(-2, -2).apply { rightMargin = dp(8) }
    private fun editLayoutParams() = LayoutParams(-1, -2).apply { bottomMargin = dp(6) }
    private fun dp(n: Int): Int = (n * context.resources.displayMetrics.density).roundToInt()
}

/**
 * Reusable per-photo Contact Sheet framing control (`sheetVertical` + `SheetCrop` mode/zoom/pan)
 * for M6 photo inspector or contact-sheet preparation sheet.
 */
internal class PerPhotoSheetCropView(
    context: Context,
    initialCrop: SheetCrop = SheetCrop(),
    initialVertical: Boolean = false,
    private val onChanged: (SheetCrop, Boolean) -> Unit = { _, _ -> },
) : LinearLayout(context) {

    private var mode: SheetCropMode = initialCrop.mode
    private var zoom: Float = initialCrop.zoom.coerceIn(1f, 3f)
    private var panX: Float = initialCrop.x.coerceIn(-1f, 1f)
    private var panY: Float = initialCrop.y.coerceIn(-1f, 1f)
    private var keepVertical: Boolean = initialVertical

    private val modeChips = linkedMapOf<SheetCropMode, TextView>()
    private val verticalSwitch: Switch
    private val slidersGroup = LinearLayout(context).apply { orientation = VERTICAL }
    private val zoomLabel = TextView(context).apply { textSize = 12f; setTextColor(Palette.muted) }
    private val panXLabel = TextView(context).apply { textSize = 12f; setTextColor(Palette.muted) }
    private val panYLabel = TextView(context).apply { textSize = 12f; setTextColor(Palette.muted) }

    init {
        orientation = VERTICAL
        setPadding(0, dp(4), 0, dp(6))

        val vertRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        vertRow.addView(TextView(context).apply {
            text = "竖拍保持直立（不旋转 90°）"
            textSize = 13f
            setTextColor(Palette.text)
        }, LayoutParams(0, -2, 1f))
        verticalSwitch = Switch(context).apply {
            tag = "per_photo_sheet_vertical"
            isChecked = keepVertical
            thumbTintList = ColorStateList.valueOf(Palette.accent)
            setOnCheckedChangeListener { _, checked ->
                keepVertical = checked
                notifyChanged()
            }
        }
        vertRow.addView(verticalSwitch)
        addView(vertRow)

        val modeRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        for (m in SheetCropMode.entries) {
            val chip = TextView(context).apply {
                text = m.title
                tag = "sheet_crop_mode_${m.name}"
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener { selectMode(m) }
            }
            modeChips[m] = chip
            modeRow.addView(chip, LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        }
        addView(modeRow, LayoutParams(-1, -2).apply { bottomMargin = dp(6) })

        val zoomSeek = SeekBar(context).apply {
            tag = "sheet_crop_zoom"
            max = 200
            progress = ((zoom - 1f) * 100f).roundToInt().coerceIn(0, 200)
            progressTintList = ColorStateList.valueOf(Palette.accent)
            thumbTintList = progressTintList
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                    zoom = 1f + value / 100f
                    updateLabels()
                    if (fromUser) notifyChanged()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        val panXSeek = SeekBar(context).apply {
            tag = "sheet_crop_pan_x"
            max = 200
            progress = ((panX + 1f) * 100f).roundToInt().coerceIn(0, 200)
            progressTintList = ColorStateList.valueOf(Palette.accent)
            thumbTintList = progressTintList
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                    panX = (value - 100) / 100f
                    updateLabels()
                    if (fromUser) notifyChanged()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        val panYSeek = SeekBar(context).apply {
            tag = "sheet_crop_pan_y"
            max = 200
            progress = ((panY + 1f) * 100f).roundToInt().coerceIn(0, 200)
            progressTintList = ColorStateList.valueOf(Palette.accent)
            thumbTintList = progressTintList
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                    panY = (value - 100) / 100f
                    updateLabels()
                    if (fromUser) notifyChanged()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }

        slidersGroup.addView(zoomLabel)
        slidersGroup.addView(zoomSeek)
        slidersGroup.addView(panXLabel)
        slidersGroup.addView(panXSeek)
        slidersGroup.addView(panYLabel)
        slidersGroup.addView(panYSeek)
        addView(slidersGroup)

        updateLabels()
        refreshModeState()
    }

    fun selectMode(newMode: SheetCropMode) {
        mode = newMode
        refreshModeState()
        notifyChanged()
    }

    fun setVertical(vertical: Boolean) {
        keepVertical = vertical
        verticalSwitch.isChecked = vertical
        notifyChanged()
    }

    fun currentCrop(): SheetCrop = SheetCrop(
        x = if (mode == SheetCropMode.CENTER) 0f else panX,
        y = if (mode == SheetCropMode.CENTER) 0f else panY,
        zoom = if (mode == SheetCropMode.CENTER) 1f else zoom,
        mode = mode,
    )

    fun currentVertical(): Boolean = keepVertical

    private fun refreshModeState() {
        for ((m, chip) in modeChips) {
            val selected = m == mode
            chip.setTextColor(if (selected) Palette.background else Palette.text)
            chip.background = if (selected) {
                Palette.rounded(Palette.accent, dp(12).toFloat(), 0)
            } else {
                Palette.rounded(Palette.background, dp(12).toFloat(), 0x44D9B780)
            }
        }
        slidersGroup.visibility = if (mode == SheetCropMode.FREE) View.VISIBLE else View.GONE
    }

    private fun updateLabels() {
        zoomLabel.text = String.format(Locale.ROOT, "缩放 %.2fx", zoom)
        panXLabel.text = String.format(Locale.ROOT, "水平偏移 %.0f%%", panX * 100f)
        panYLabel.text = String.format(Locale.ROOT, "垂直偏移 %.0f%%", panY * 100f)
    }

    private fun notifyChanged() {
        onChanged(currentCrop(), keepVertical)
    }

    private fun dp(n: Int): Int = (n * context.resources.displayMetrics.density).roundToInt()
}
