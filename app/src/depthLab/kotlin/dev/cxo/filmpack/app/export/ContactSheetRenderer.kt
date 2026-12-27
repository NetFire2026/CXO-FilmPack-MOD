package dev.cxo.filmpack.app.export

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import dev.cxo.filmpack.app.ContactSheetOptions
import dev.cxo.filmpack.app.DiagnosticCodes
import dev.cxo.filmpack.app.DiagnosticSeverity
import dev.cxo.filmpack.app.ExperimentalDiagnostic
import dev.cxo.filmpack.app.ExperimentalDiagnosticItem
import dev.cxo.filmpack.app.SheetCrop
import dev.cxo.filmpack.app.SheetFormat
import dev.cxo.filmpack.app.StageResult
import java.util.concurrent.CancellationException
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/** One photo slot on a contact sheet (`Encoder.swift` L117). */
internal data class ContactSheetFrame(
    val bitmap: Bitmap,
    val name: String = "",
    val category: String = "",
    val params: String = "",
    val vertical: Boolean = false,
    val crop: SheetCrop = SheetCrop(),
    val recycleAfterDraw: Boolean = false,
)

/** Resolved sheet geometry after clamping to `MAX_SHEET_EDGE` (8192px). */
internal data class ContactSheetLayout(
    val columns: Int,
    val rows: Int,
    val cellEdge: Int,
    val margin: Double,
    val rowGap: Double,
    val spec: FilmStripArt.Spec,
    val stripCanvasW: Int,
    val stripCanvasH: Int,
    val width: Int,
    val height: Int,
    val clamped: Boolean,
    val unclampedWidth: Int,
    val unclampedHeight: Int,
)

/**
 * Contact sheet renderer (`F135` & `F120`, default `sheetColumns = 4`) matching iOS `Encoder.contactSheet`.
 * Clamps sheet dimensions safely at `<= 8192px` long edge, emits `CONTACT_SHEET_CLAMPED` when clamped,
 * and recycles intermediate row bitmaps promptly when `recycleAfterDraw` is enabled.
 */
internal object ContactSheetRenderer {

    const val MAX_SHEET_EDGE = 8192
    const val DEFAULT_CELL_EDGE = 1200

    fun computeLayout(
        frameCount: Int,
        options: ContactSheetOptions,
        requestedCellEdge: Int = DEFAULT_CELL_EDGE,
        maxEdgeLimit: Int = MAX_SHEET_EDGE,
    ): ContactSheetLayout {
        val safeCount = frameCount.coerceAtLeast(1)
        val cols = options.sheetColumns.coerceIn(1, safeCount)
        val rows = (safeCount + cols - 1) / cols
        val is135 = options.format == SheetFormat.F135
        val limit = maxEdgeLimit.coerceAtLeast(64)

        fun buildForEdge(edge: Int): Pair<FilmStripArt.Spec, Triple<Double, Double, Pair<Int, Int>>> {
            val slotW = edge.toDouble()
            val slotH = if (is135) round(slotW / 1.5) else slotW
            val spec = FilmStripArt.Spec(is120 = !is135, slotW = slotW, slotH = slotH)
            val margin = round(slotW * 0.12)
            val rowGap = round(slotW * 0.12)
            val sheetW = spec.stripWidth(cols) + 2.0 * margin
            val sheetH = rows * spec.stripH + (rows - 1) * rowGap + 2.0 * margin
            val sw = round(sheetW).toInt().coerceAtLeast(1)
            val sh = round(sheetH).toInt().coerceAtLeast(1)
            return spec to Triple(margin, rowGap, sw to sh)
        }

        val initialEdge = requestedCellEdge.coerceAtLeast(16)
        val (origSpec, origGeom) = buildForEdge(initialEdge)
        val (origSw, origSh) = origGeom.third
        val origFw = if (options.sheetVertical) origSh else origSw
        val origFh = if (options.sheetVertical) origSw else origSh
        val origLong = max(origFw, origFh)

        if (origLong <= limit) {
            return ContactSheetLayout(
                columns = cols,
                rows = rows,
                cellEdge = initialEdge,
                margin = origGeom.first,
                rowGap = origGeom.second,
                spec = origSpec,
                stripCanvasW = origSw,
                stripCanvasH = origSh,
                width = origFw,
                height = origFh,
                clamped = false,
                unclampedWidth = origFw,
                unclampedHeight = origFh,
            )
        }

        var edge = floor(initialEdge * (limit.toDouble() / origLong.toDouble())).toInt().coerceAtLeast(16)
        var resolved = buildForEdge(edge)
        while (edge > 16) {
            val (sw, sh) = resolved.second.third
            val fw = if (options.sheetVertical) sh else sw
            val fh = if (options.sheetVertical) sw else sh
            if (max(fw, fh) <= limit) break
            edge -= 1
            resolved = buildForEdge(edge)
        }

        val (sw, sh) = resolved.second.third
        val fw = if (options.sheetVertical) sh else sw
        val fh = if (options.sheetVertical) sw else sh
        return ContactSheetLayout(
            columns = cols,
            rows = rows,
            cellEdge = edge,
            margin = resolved.second.first,
            rowGap = resolved.second.second,
            spec = resolved.first,
            stripCanvasW = sw,
            stripCanvasH = sh,
            width = fw,
            height = fh,
            clamped = true,
            unclampedWidth = origFw,
            unclampedHeight = origFh,
        )
    }

    fun render(
        context: Context,
        frames: List<ContactSheetFrame>,
        options: ContactSheetOptions = ContactSheetOptions(),
        cellEdge: Int = DEFAULT_CELL_EDGE,
        maxEdgeLimit: Int = MAX_SHEET_EDGE,
        cancelled: () -> Boolean = { false },
    ): StageResult<Bitmap?> {
        if (frames.isEmpty()) {
            return StageResult(null)
        }
        return renderStreaming(
            context = context,
            frameCount = frames.size,
            options = options,
            cellEdge = cellEdge,
            maxEdgeLimit = maxEdgeLimit,
            cancelled = cancelled,
            loadFrame = { index -> frames[index] },
        )
    }

    fun renderStreaming(
        context: Context,
        frameCount: Int,
        options: ContactSheetOptions = ContactSheetOptions(),
        cellEdge: Int = DEFAULT_CELL_EDGE,
        maxEdgeLimit: Int = MAX_SHEET_EDGE,
        cancelled: () -> Boolean = { false },
        loadFrame: (index: Int) -> ContactSheetFrame?,
    ): StageResult<Bitmap?> {
        checkCancelled(cancelled)
        if (frameCount <= 0) return StageResult(null)

        val diagnostics = mutableListOf<ExperimentalDiagnosticItem>()
        var layout = computeLayout(frameCount, options, cellEdge, maxEdgeLimit)
        if (layout.clamped) {
            diagnostics += ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.CONTACT_SHEET_CLAMPED,
                    stage = "contact_sheet",
                    severity = DiagnosticSeverity.WARNING,
                    userMessage = "索引图输出尺寸超过 ${maxEdgeLimit}px 上限，已自动缩放单格分辨率",
                    detail = "${layout.unclampedWidth}x${layout.unclampedHeight} -> ${layout.width}x${layout.height} (cellEdge=${layout.cellEdge})",
                ),
            )
        }

        var sheetBitmap: Bitmap? = null
        try {
            sheetBitmap = try {
                Bitmap.createBitmap(layout.width, layout.height, Bitmap.Config.ARGB_8888)
            } catch (oom: OutOfMemoryError) {
                checkCancelled(cancelled)
                val reducedEdge = (layout.cellEdge / 2).coerceAtLeast(64)
                layout = computeLayout(frameCount, options, reducedEdge, maxEdgeLimit)
                diagnostics += ExperimentalDiagnostic.emit(
                    ExperimentalDiagnosticItem(
                        code = DiagnosticCodes.STAGE_OOM_RECOVERED,
                        stage = "contact_sheet",
                        severity = DiagnosticSeverity.WARNING,
                        userMessage = "索引图画布内存不足，已降低单格分辨率重试",
                        detail = "reduced=${layout.width}x${layout.height} (cellEdge=${layout.cellEdge})",
                    ),
                    cause = oom,
                )
                Bitmap.createBitmap(layout.width, layout.height, Bitmap.Config.ARGB_8888)
            }

            val canvas = Canvas(sheetBitmap)
            canvas.drawColor(FilmStripArt.PAPER_COLOR)
            if (options.sheetVertical) {
                // Matches CGAffineTransform(a: 0, b: -1, c: 1, d: 0, tx: 0, ty: sw)
                canvas.translate(0f, layout.stripCanvasW.toFloat())
                canvas.rotate(-90f)
            }

            val spec = layout.spec
            for (r in 0 until layout.rows) {
                checkCancelled(cancelled)
                val first = r * layout.columns
                val end = min(first + layout.columns, frameCount)
                val loadedRow = mutableListOf<ContactSheetFrame>()
                try {
                    val stripFrames = mutableListOf<FilmStripArt.Frame>()
                    for (idx in first until end) {
                        checkCancelled(cancelled)
                        val loaded = loadFrame(idx) ?: continue
                        loadedRow += loaded
                        if (loaded.bitmap.isRecycled || loaded.bitmap.width <= 0 || loaded.bitmap.height <= 0) {
                            continue
                        }
                        val shouldRotate = loaded.bitmap.height > loaded.bitmap.width && !loaded.vertical
                        stripFrames += FilmStripArt.Frame(
                            bitmap = loaded.bitmap,
                            name = loaded.name,
                            params = loaded.params,
                            number = idx + 1,
                            rotate = shouldRotate,
                            crop = loaded.crop,
                        )
                    }
                    if (stripFrames.isNotEmpty()) {
                        val rowCategory = loadedRow.firstOrNull()?.category.orEmpty()
                        FilmStripArt.drawStrip(
                            canvas = canvas,
                            spec = spec,
                            x = layout.margin,
                            y = layout.margin + r * (spec.stripH + layout.rowGap),
                            process = FilmStripArt.Process(rowCategory),
                            rowIndex = r,
                            centeredHoles = false,
                            frames = stripFrames,
                        )
                    }
                } finally {
                    for (item in loadedRow) {
                        if (item.recycleAfterDraw && !item.bitmap.isRecycled) {
                            item.bitmap.recycle()
                        }
                    }
                }
            }

            checkCancelled(cancelled)
            return StageResult(sheetBitmap, diagnostics)
        } catch (t: Throwable) {
            if (sheetBitmap != null && !sheetBitmap.isRecycled) {
                sheetBitmap.recycle()
            }
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            val code = if (t is OutOfMemoryError) {
                DiagnosticCodes.STAGE_OOM_ABORTED
            } else {
                DiagnosticCodes.EXPORT_WRITE_FAILED
            }
            diagnostics += ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = code,
                    stage = "contact_sheet",
                    severity = DiagnosticSeverity.ERROR,
                    userMessage = "胶片索引图生成失败，请减少单页照片数量或降低分辨率",
                    detail = ExperimentalDiagnostic.describeError(t),
                ),
                cause = t,
            )
            return StageResult(null, diagnostics)
        }
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) {
            throw CancellationException("胶片索引图渲染已取消")
        }
    }
}
