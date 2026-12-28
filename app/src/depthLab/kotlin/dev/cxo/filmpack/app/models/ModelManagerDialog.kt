package dev.cxo.filmpack.app.models

import android.app.AlertDialog
import android.app.Dialog
import dev.cxo.filmpack.app.faceParsingEvaluation
import android.net.Uri
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import dev.cxo.filmpack.app.ui.EditorPalette as Palette
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * External AI Model Manager Dialog matching CXO FilmPack's dark-umber palette.
 * Allows inspecting status (`已内置`/`已导入`/`未安装`), size in MB, importing `.onnx`/`.zip`
 * via SAF, optional user-supplied HTTP/HTTPS URL download with cancel, and deleting imported models.
 */
internal class ModelManagerDialog(
    private val host: ComponentActivity,
    private val onPickDocument: ((ModelSpec?) -> Unit)? = null,
    private val onModelsChanged: () -> Unit = {},
) : Dialog(host, android.R.style.Theme_Material_NoActionBar) {

    private val worker = Executors.newSingleThreadExecutor()
    private val downloadCancelled = AtomicBoolean(false)
    @Volatile
    private var busy = false
    @Volatile
    private var pendingImportSpec: ModelSpec? = null

    private var documentLauncher: ActivityResultLauncher<Array<String>>? = null

    private val listContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }
    private val bannerText = TextView(context).apply {
        textSize = 13f
        setTextColor(Palette.muted)
        text = denoiseBanner()
    }

    /** Banner reflects which denoise models are bundled in this build (DRUNet may be). */
    private fun denoiseBanner(): String {
        val denoise = ModelStore.inventory(host.applicationContext).filter { it.spec.isDenoiseModel }
        val bundled = denoise.filter { it.source == ModelSource.BUNDLED }.map { it.spec.displayName }
        val missingZips = denoise.filter { it.source == ModelSource.MISSING }
            .map { it.spec.file.removeSuffix(".onnx") + ".zip" }
        val importHint = "离线包需含 onnx 与 ncnn GPU 文件，512 MB 上限，自动校验"
        return when {
            missingZips.isEmpty() && bundled.isEmpty() ->
                "AI 降噪模型已就绪；可在对应条目点「导入」替换为离线包（$importHint）"
            missingZips.isEmpty() ->
                "AI 降噪模型已内置（${bundled.joinToString(" / ")}）；也可在对应条目点「导入」替换为离线包（$importHint）"
            bundled.isEmpty() ->
                "AI 降噪模型未内置：请在对应条目点「导入」，选择 ${missingZips.joinToString(" 或 ")}（$importHint）"
            else ->
                "AI 降噪模型 ${bundled.joinToString(" / ")} 已内置；${missingZips.joinToString(" / ")} 未内置，请在对应条目点「导入」（$importHint）"
        }
    }
    private val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        visibility = View.GONE
    }
    private val cancelDownloadButton = Button(context).apply {
        text = "取消"
        visibility = View.GONE
        setTextColor(Palette.accent)
        setBackgroundColor(Palette.surface)
        setOnClickListener {
            downloadCancelled.set(true)
            bannerText.text = "正在取消下载…"
        }
    }

    init {
        if (onPickDocument == null) {
            runCatching {
                documentLauncher = host.activityResultRegistry.register(
                    "cxo-model-import-${System.identityHashCode(this)}",
                    ActivityResultContracts.OpenDocument(),
                ) { uri: Uri? ->
                    val target = pendingImportSpec
                    pendingImportSpec = null
                    if (uri != null) {
                        importFromUri(uri, target)
                    }
                }
            }
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.background)
            setOnApplyWindowInsetsListener { view, insets ->
                @Suppress("DEPRECATION")
                view.setPadding(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom,
                )
                insets
            }
        }

        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Palette.surface)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val closeBtn = TextView(context).apply {
            text = "关闭"
            textSize = 15f
            setTextColor(Palette.accent)
            setPadding(dp(8), dp(8), dp(16), dp(8))
            tag = "model_manager_close"
            setOnClickListener { dismiss() }
        }
        val titleView = TextView(context).apply {
            text = "AI 模型管理"
            textSize = 17f
            setTextColor(Palette.text)
            gravity = Gravity.CENTER
        }
        val importAnyBtn = TextView(context).apply {
            text = "导入文件"
            textSize = 14f
            setTextColor(Palette.accent)
            setPadding(dp(12), dp(8), dp(8), dp(8))
            tag = "model_manager_import_any"
            setOnClickListener { triggerImport(null) }
        }
        header.addView(closeBtn)
        header.addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(importAnyBtn)
        root.addView(header, -1, dp(52))

        val statusBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        bannerText.tag = "model_manager_banner"
        statusBox.addView(bannerText)
        val progressRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        progressRow.addView(progressBar, LinearLayout.LayoutParams(0, -2, 1f))
        progressRow.addView(cancelDownloadButton, LinearLayout.LayoutParams(-2, dp(34)).apply {
            leftMargin = dp(8)
        })
        statusBox.addView(progressRow)
        root.addView(statusBox, -1, -2)

        val scroll = ScrollView(context).apply {
            setPadding(dp(14), dp(4), dp(14), dp(18))
            addView(listContainer, -1, -2)
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        setContentView(root)
        window?.setLayout(-1, -1)
        refreshInventory()
    }

    fun refreshInventory() {
        val entries = ModelStore.inventory(host.applicationContext)
        listContainer.removeAllViews()
        for (entry in entries) {
            listContainer.addView(buildRow(entry), LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(10)
            })
        }
    }

    fun importFromUri(uri: Uri, targetSpec: ModelSpec? = null) {
        if (busy) {
            setBanner("请等待当前模型操作完成", isError = true)
            return
        }
        busy = true
        setBanner("正在校验并导入模型…", isError = false)
        worker.execute {
            val result = ModelStore.importFromUri(host.applicationContext, uri, targetSpec)
            host.runOnUiThread {
                busy = false
                if (result.value.isNotEmpty()) {
                    setBanner("已导入模型：${result.value.joinToString("、")}", isError = false)
                    refreshInventory()
                    onModelsChanged()
                } else {
                    val msg = result.diagnostics.firstOrNull()?.userMessage ?: "导入模型失败"
                    setBanner(msg, isError = true)
                }
            }
        }
    }

    private fun buildRow(entry: ModelInventoryEntry): View {
        val spec = entry.spec
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = Palette.rounded(Palette.surface, dp(12).toFloat(), 0x33D9B780)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            tag = "model_row_${spec.id}"
        }

        val top = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val nameView = TextView(context).apply {
            text = spec.displayName
            textSize = 15f
            setTextColor(Palette.text)
        }
        val badgeColor = when (entry.source) {
            ModelSource.EXTERNAL -> Palette.accent
            ModelSource.BUNDLED -> 0xFF8CC49B.toInt()
            ModelSource.MISSING -> Palette.muted
        }
        val sizeText = entry.sizeBytes?.let { formatMegabytes(it) }
        val statusView = TextView(context).apply {
            text = if (sizeText != null) "${entry.source.displayLabel} · $sizeText" else entry.source.displayLabel
            textSize = 12f
            setTextColor(badgeColor)
            tag = "model_status_${spec.id}"
        }
        top.addView(nameView, LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(statusView)
        card.addView(top)

        val subtitle = TextView(context).apply {
            text = "${spec.file} · ${spec.purpose}"
            textSize = 12f
            setTextColor(Palette.muted)
            setPadding(0, dp(4), 0, dp(8))
        }
        card.addView(subtitle)
        if (spec.isDenoiseModel && entry.source == ModelSource.MISSING) {
            card.addView(TextView(context).apply {
                text = "未内置：请点下方「导入」选择 ${spec.file.removeSuffix(".onnx")}.zip"
                textSize = 12f
                setTextColor(Palette.accent)
                setPadding(0, 0, 0, dp(8))
                tag = "model_hint_${spec.id}"
            })
        }
        if (spec.isFaceParsingModel) {
            card.addView(android.widget.CheckBox(context).apply {
                text = "启用精细人脸分割（仅限研究或评估）"
                tag = "segformer_evaluation"
                setTextColor(Palette.text)
                isChecked = host.faceParsingEvaluation
                setOnCheckedChangeListener { _, enabled ->
                    host.faceParsingEvaluation = enabled
                    onModelsChanged()
                }
            })
        }

        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val importBtn = actionButton("导入") { triggerImport(spec) }.apply {
            tag = "model_import_${spec.id}"
        }
        val urlBtn = actionButton("链接下载") { promptUrlDownload(spec) }.apply {
            tag = "model_url_${spec.id}"
        }
        actions.addView(importBtn)
        actions.addView(urlBtn, LinearLayout.LayoutParams(-2, dp(34)).apply { leftMargin = dp(8) })

        if (entry.source == ModelSource.EXTERNAL) {
            val deleteBtn = actionButton("删除", textColor = 0xFFE58A7E.toInt()) {
                deleteModel(spec)
            }.apply {
                tag = "model_delete_${spec.id}"
            }
            actions.addView(deleteBtn, LinearLayout.LayoutParams(-2, dp(34)).apply { leftMargin = dp(8) })
        }
        card.addView(actions)
        return card
    }

    private fun actionButton(label: String, textColor: Int = Palette.accent, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(textColor)
            background = Palette.rounded(Palette.background, dp(8).toFloat(), 0x44D9B780)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { onClick() }
        }

    private fun triggerImport(spec: ModelSpec?) {
        if (busy) {
            setBanner("请等待当前模型操作完成", isError = true)
            return
        }
        if (onPickDocument != null) {
            onPickDocument.invoke(spec)
            return
        }
        val launcher = documentLauncher
        if (launcher == null) {
            setBanner("当前页面无法打开系统文件选择器，请从设置页导入", isError = true)
            return
        }
        pendingImportSpec = spec
        launcher.launch(arrayOf("*/*"))
    }

    private fun promptUrlDownload(spec: ModelSpec) {
        if (busy) {
            setBanner("请等待当前模型操作完成", isError = true)
            return
        }
        val input = EditText(context).apply {
            hint = "https://.../model.onnx 或 .zip"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(Palette.text)
            setHintTextColor(Palette.muted)
        }
        AlertDialog.Builder(context)
            .setTitle("输入模型下载地址 (${spec.file})")
            .setMessage("请粘贴您信任的 HTTP/HTTPS .onnx 或 .zip 直链：")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("开始下载") { _, _ ->
                val url = input.text?.toString().orEmpty().trim()
                if (url.isNotEmpty()) {
                    startUrlDownload(url, spec)
                }
            }
            .show()
    }

    private fun startUrlDownload(url: String, spec: ModelSpec) {
        busy = true
        downloadCancelled.set(false)
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 0
        cancelDownloadButton.visibility = View.VISIBLE
        setBanner("正在下载 ${spec.file}…", isError = false)

        worker.execute {
            val result = try {
                ModelStore.downloadFromUrl(
                    context = host.applicationContext,
                    urlString = url,
                    targetSpec = spec,
                    cancelled = { downloadCancelled.get() },
                    onProgress = { fraction, downloaded, total ->
                        host.runOnUiThread {
                            progressBar.progress = (fraction * 100f).roundToInt().coerceIn(0, 100)
                            val detail = if (total > 0L) {
                                "${formatMegabytes(downloaded)} / ${formatMegabytes(total)}"
                            } else {
                                formatMegabytes(downloaded)
                            }
                            bannerText.text = "正在下载 ${spec.file} ($detail)"
                        }
                    },
                )
            } catch (_: java.util.concurrent.CancellationException) {
                null
            } catch (_: kotlinx.coroutines.CancellationException) {
                null
            }
            host.runOnUiThread {
                busy = false
                progressBar.visibility = View.GONE
                cancelDownloadButton.visibility = View.GONE
                if (result == null) {
                    setBanner("已取消下载", isError = false)
                } else if (result.value.isNotEmpty()) {
                    setBanner("已下载并校验：${result.value.joinToString("、")}", isError = false)
                    refreshInventory()
                    onModelsChanged()
                } else {
                    val msg = result.diagnostics.firstOrNull()?.userMessage ?: "下载模型失败"
                    setBanner(msg, isError = true)
                }
            }
        }
    }

    private fun deleteModel(spec: ModelSpec) {
        if (busy) return
        val result = ModelStore.deleteExternalModel(host.applicationContext, spec)
        if (result.value) {
            setBanner("已删除外置模型：${spec.displayName}", isError = false)
            refreshInventory()
            onModelsChanged()
        } else {
            val msg = result.diagnostics.firstOrNull()?.userMessage ?: "未找到可删除的外置模型"
            setBanner(msg, isError = true)
        }
    }

    private fun setBanner(message: String, isError: Boolean) {
        bannerText.text = message
        bannerText.setTextColor(if (isError) 0xFFE58A7E.toInt() else Palette.muted)
    }

    private fun formatMegabytes(bytes: Long): String {
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return String.format(Locale.ROOT, "%.1f MB", mb)
    }

    private fun dp(n: Int): Int = (n * context.resources.displayMetrics.density).roundToInt()

    override fun dismiss() {
        downloadCancelled.set(true)
        runCatching { documentLauncher?.unregister() }
        documentLauncher = null
        worker.shutdownNow()
        super.dismiss()
    }
}
