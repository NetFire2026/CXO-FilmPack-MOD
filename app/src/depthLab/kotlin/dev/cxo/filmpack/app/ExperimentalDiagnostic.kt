package dev.cxo.filmpack.app

import android.util.Log
import java.util.concurrent.CancellationException as JavaCancellationException
import kotlinx.coroutines.CancellationException as CoroutineCancellationException

/** Canonical diagnostic codes & R3 non-silent error/fallback reporter. */
internal object DiagnosticCodes {
    const val ORT_INIT_FAILED = "ORT_INIT_FAILED"
    const val DEPTH_MODEL_FALLBACK = "DEPTH_MODEL_FALLBACK"
    const val PORTRAIT_FACE_AOSP_FALLBACK = "PORTRAIT_FACE_AOSP_FALLBACK"
    const val PORTRAIT_SEG_DEPTH_FALLBACK = "PORTRAIT_SEG_DEPTH_FALLBACK"
    const val PORTRAIT_SKIN_MODEL_FALLBACK = "PORTRAIT_SKIN_MODEL_FALLBACK"
    const val PORTRAIT_BODY_MODEL_REQUIRED = "PORTRAIT_BODY_MODEL_REQUIRED"
    const val PORTRAIT_NO_SUBJECT_DETECTED = "PORTRAIT_NO_SUBJECT_DETECTED"
    const val GPU_COMPUTE_FAILED = "GPU_COMPUTE_FAILED"
    const val STAGE_OOM_RECOVERED = "STAGE_OOM_RECOVERED"
    const val STAGE_OOM_ABORTED = "STAGE_OOM_ABORTED"
    const val PERSPECTIVE_LOW_LINE_CONFIDENCE = "PERSPECTIVE_LOW_LINE_CONFIDENCE"
    const val PERSPECTIVE_DEGENERATE_WARP = "PERSPECTIVE_DEGENERATE_WARP"
    const val SUPERRES_MODEL_MISSING = "SUPERRES_MODEL_MISSING"
    const val SUPERRES_50MP_CAP_CLAMPED = "SUPERRES_50MP_CAP_CLAMPED"
    const val SUPERRES_EXPORT_DOWNSCALE_SKIPPED = "SUPERRES_EXPORT_DOWNSCALE_SKIPPED"
    const val TRUE_LINEAR_FALLBACK = "TRUE_LINEAR_FALLBACK"
    const val TRUE_LINEAR_FAILED = "TRUE_LINEAR_FAILED"
    const val DENOISE_MODEL_MISSING = "DENOISE_MODEL_MISSING"
    const val DENOISE_NON_RAW_SKIPPED = "DENOISE_NON_RAW_SKIPPED"
    const val GPU_BACKEND_FALLBACK = "GPU_BACKEND_FALLBACK"
    const val MODEL_IMPORT_INVALID = "MODEL_IMPORT_INVALID"
    const val INDIGO_GAINMAP_FALLBACK = "INDIGO_GAINMAP_FALLBACK"
    const val RAW_DECODE_FAILED = "RAW_DECODE_FAILED"
    const val CONTACT_SHEET_CLAMPED = "CONTACT_SHEET_CLAMPED"
    const val EXPORT_WRITE_FAILED = "EXPORT_WRITE_FAILED"
}

/** Thread-safe bounded diagnostic collector so errors/fallbacks never fail silently or leak memory. */
internal class DiagnosticCollector(private val maxItems: Int = 128) {
    private val lock = Any()
    private val items = ArrayDeque<ExperimentalDiagnosticItem>()

    fun record(item: ExperimentalDiagnosticItem) {
        synchronized(lock) {
            if (items.size >= maxItems) {
                items.removeFirst()
            }
            items.addLast(item)
        }
    }

    fun recordAll(list: Iterable<ExperimentalDiagnosticItem>) {
        synchronized(lock) {
            for (item in list) {
                if (items.size >= maxItems) {
                    items.removeFirst()
                }
                items.addLast(item)
            }
        }
    }

    fun snapshot(): List<ExperimentalDiagnosticItem> = synchronized(lock) { items.toList() }

    fun drain(): List<ExperimentalDiagnosticItem> = synchronized(lock) {
        val out = items.toList()
        items.clear()
        out
    }

    fun clear() {
        synchronized(lock) { items.clear() }
    }
}

internal object ExperimentalDiagnostic {
    private const val TAG = "CXOExperimental"

    val collector = DiagnosticCollector()

    fun isCancellation(error: Throwable): Boolean =
        error is CoroutineCancellationException || error is JavaCancellationException

    fun rethrowIfCancellation(error: Throwable) {
        if (isCancellation(error)) throw error
    }

    fun logDiagnostic(item: ExperimentalDiagnosticItem, cause: Throwable? = null) {
        val msg = "[${item.stage}/${item.code}] ${item.userMessage}" +
            if (item.detail.isNotBlank()) " (${item.detail})" else ""
        when (item.severity) {
            DiagnosticSeverity.INFO -> Log.i(TAG, msg, cause)
            DiagnosticSeverity.WARNING -> Log.w(TAG, msg, cause)
            DiagnosticSeverity.ERROR -> Log.e(TAG, msg, cause)
        }
    }

    fun emit(
        item: ExperimentalDiagnosticItem,
        collector: DiagnosticCollector? = this.collector,
        cause: Throwable? = null,
    ): ExperimentalDiagnosticItem {
        logDiagnostic(item, cause)
        collector?.record(item)
        return item
    }

    fun stageDisplayName(stage: String): String = when (stage) {
        "capture" -> "读取 RAW"
        "denoise" -> "AI 降噪"
        "depth" -> "深度估计"
        "bokeh" -> "光学虚化"
        "film" -> "胶片显影"
        "analysis" -> "透视分析"
        "geometry", "perspective" -> "几何透视"
        "portrait_detect" -> "人脸识别"
        "portrait" -> "人像精修"
        "super_res" -> "AI 超分"
        "indigo" -> "Indigo DNG"
        "watermark" -> "水印边框"
        "contact_sheet" -> "胶片索引图"
        "model_store" -> "模型管理"
        "output" -> "渲染与输出"
        else -> stage
    }

    fun describeError(error: Throwable): String {
        if (isCancellation(error)) return "已取消"
        val message = error.message?.takeIf { it.isNotBlank() }
        return when (error) {
            is OutOfMemoryError -> "内存不足，已保护性回退（${message ?: "OOM"}）"
            is SecurityException -> "无文件访问权限（${message ?: "SecurityException"}）"
            else -> message ?: error::class.java.simpleName
        }
    }

    inline fun <T> guardStage(
        stage: String,
        code: String,
        userMessage: String,
        severity: DiagnosticSeverity = DiagnosticSeverity.ERROR,
        collector: DiagnosticCollector? = this.collector,
        fallback: () -> T,
        block: () -> T,
    ): StageResult<T> {
        return try {
            StageResult(block())
        } catch (t: Throwable) {
            rethrowIfCancellation(t)
            val detail = describeError(t)
            val item = emit(
                ExperimentalDiagnosticItem(
                    code = code,
                    stage = stage,
                    severity = severity,
                    userMessage = userMessage,
                    detail = detail,
                ),
                collector = collector,
                cause = t,
            )
            StageResult(fallback(), listOf(item))
        }
    }

    inline fun <T> guardStageResult(
        stage: String,
        code: String,
        userMessage: String,
        severity: DiagnosticSeverity = DiagnosticSeverity.ERROR,
        collector: DiagnosticCollector? = this.collector,
        fallback: () -> T,
        block: () -> StageResult<T>,
    ): StageResult<T> {
        return try {
            val result = block()
            if (result.diagnostics.isNotEmpty()) {
                for (d in result.diagnostics) {
                    logDiagnostic(d)
                }
                collector?.recordAll(result.diagnostics)
            }
            result
        } catch (t: Throwable) {
            rethrowIfCancellation(t)
            val detail = describeError(t)
            val item = emit(
                ExperimentalDiagnosticItem(
                    code = code,
                    stage = stage,
                    severity = severity,
                    userMessage = userMessage,
                    detail = detail,
                ),
                collector = collector,
                cause = t,
            )
            StageResult(fallback(), listOf(item))
        }
    }
}
