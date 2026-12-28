package dev.cxo.filmpack.app.superres

import dev.cxo.filmpack.app.OrtProviders
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.util.Log
import dev.cxo.filmpack.app.DebugFlags
import dev.cxo.filmpack.app.DiagnosticCodes
import dev.cxo.filmpack.app.DiagnosticSeverity
import dev.cxo.filmpack.app.ExperimentalDiagnostic
import dev.cxo.filmpack.app.ExperimentalDiagnosticItem
import dev.cxo.filmpack.app.ExperimentalLinearFrame
import dev.cxo.filmpack.app.StageResult
import dev.cxo.filmpack.app.SuperResConfig
import dev.cxo.filmpack.app.models.ModelStore
import dev.cxo.filmpack.app.models.ResolvedModel
import dev.cxo.filmpack.app.PerformanceTiming
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

internal data class SuperResPlan(
    val inputWidth: Int,
    val inputHeight: Int,
    val outputWidth: Int,
    val outputHeight: Int,
    val passes: Int,
    val bypassedBecauseAlreadyHighRes: Boolean,
) {
    val inputPixels: Long get() = inputWidth.toLong() * inputHeight.toLong()
    val outputPixels: Long get() = outputWidth.toLong() * outputHeight.toLong()
    val inputMP: Double get() = inputPixels.toDouble() / 1_000_000.0
    val outputMP: Double get() = outputPixels.toDouble() / 1_000_000.0
    val needsDownscaleCap: Boolean
        get() {
            if (passes <= 0) return false
            val factor = if (passes == 2) 4 else 2
            return outputWidth < inputWidth * factor || outputHeight < inputHeight * factor
        }

    companion object {
        const val MAX_SUPER_RES_PIXELS: Long = 50_000_000L
        const val DOUBLE_PASS_THRESHOLD_PIXELS: Long = 3_100_000L

        fun plan(width: Int, height: Int): SuperResPlan {
            val w = max(2, width)
            val h = max(2, height)
            val pixels = w.toLong() * h.toLong()
            if (pixels >= MAX_SUPER_RES_PIXELS) {
                return SuperResPlan(
                    inputWidth = w,
                    inputHeight = h,
                    outputWidth = w,
                    outputHeight = h,
                    passes = 0,
                    bypassedBecauseAlreadyHighRes = true,
                )
            }

            val passes = if (pixels <= DOUBLE_PASS_THRESHOLD_PIXELS) 2 else 1
            val rawFactor = if (passes == 2) 4L else 2L
            val rawW = w.toLong() * rawFactor
            val rawH = h.toLong() * rawFactor
            val rawPixels = rawW * rawH

            val outW: Int
            val outH: Int
            if (rawPixels <= MAX_SUPER_RES_PIXELS) {
                outW = max(2, ((rawW / 2L) * 2L).toInt())
                outH = max(2, ((rawH / 2L) * 2L).toInt())
            } else {
                val scale = sqrt(MAX_SUPER_RES_PIXELS.toDouble() / rawPixels.toDouble())
                var cw = max(2, floor(rawW.toDouble() * scale / 2.0).toInt() * 2)
                var ch = max(2, floor(rawH.toDouble() * scale / 2.0).toInt() * 2)
                while (cw.toLong() * ch.toLong() > MAX_SUPER_RES_PIXELS && cw > 2 && ch > 2) {
                    if (cw >= ch) cw -= 2 else ch -= 2
                }
                outW = cw
                outH = ch
            }

            return SuperResPlan(
                inputWidth = w,
                inputHeight = h,
                outputWidth = outW,
                outputHeight = outH,
                passes = passes,
                bypassedBecauseAlreadyHighRes = false,
            )
        }

        fun formattedSummary(width: Int, height: Int): String {
            val p = plan(width, height)
            return if (p.bypassedBecauseAlreadyHighRes) {
                String.format(Locale.US, "%d×%d · %.1f MP（已旁路）", p.inputWidth, p.inputHeight, p.inputMP)
            } else {
                String.format(
                    Locale.US,
                    "%d×%d → %d×%d · %.1f MP",
                    p.inputWidth,
                    p.inputHeight,
                    p.outputWidth,
                    p.outputHeight,
                    p.outputMP,
                )
            }
        }
    }
}

internal data class SuperResAxis(
    val starts: IntArray,
    val window: FloatArray,
    val weightSums: FloatArray,
)

internal object SuperResTiling {
    fun tileAxis(length: Int, tile: Int = 512, overlap: Int = 32): SuperResAxis {
        require(length > 0 && tile >= 64) { "Invalid tile axis arguments: length=$length tile=$tile" }
        val step = max(32, tile - overlap * 2)
        val startsList = ArrayList<Int>()
        if (length <= tile) {
            startsList.add(0)
        } else {
            var s = -overlap
            while (s < length - overlap) {
                startsList.add(s)
                if (s + tile >= length + overlap) break
                s += step
            }
            if (startsList.isEmpty()) startsList.add(0)
        }

        val outLen = length * 2
        val outTile = tile * 2
        val win = FloatArray(outTile) { i ->
            val t = sin(PI * (i + 0.5) / outTile.toDouble()).toFloat()
            max(1e-5f, t * t)
        }
        val sums = FloatArray(outLen)
        for (a in startsList) {
            val oa = a * 2
            val start = max(0, oa)
            val end = min(outLen, oa + outTile)
            for (i in start until end) {
                sums[i] += win[i - oa]
            }
        }
        return SuperResAxis(startsList.toIntArray(), win, sums)
    }
}

internal interface SuperResTileModel : Closeable {
    val tileSize: Int
    val overlap: Int
    fun inferX2(inputNchw: FloatArray): FloatArray
}

internal class OrtSuperResTileModel(modelPath: String) : SuperResTileModel {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputName: String
    private val outputName: String
    override val tileSize: Int
    override val overlap: Int

    init {
        session = OrtProviders.createSession(env, "sr_x2_512", modelPath, null, 4)
        val inEntry = session.inputInfo.entries.firstOrNull()
            ?: error("SuperRes ONNX model has no inputs")
        inputName = inEntry.key
        outputName = session.outputNames.firstOrNull()
            ?: error("SuperRes ONNX model has no outputs")
        val shape = (inEntry.value.info as? TensorInfo)?.shape
        val h = shape?.getOrNull(2)?.toInt()?.takeIf { it > 0 } ?: 512
        val w = shape?.getOrNull(3)?.toInt()?.takeIf { it > 0 } ?: 512
        tileSize = if (h == w) h else 512
        overlap = if (tileSize <= 256) 24 else 32
    }

    override fun inferX2(inputNchw: FloatArray): FloatArray {
        val area = tileSize * tileSize
        val outTile = tileSize * 2
        val outArea = outTile * outTile
        require(inputNchw.size == 3 * area)
        val rawOut = FloatArray(3 * outArea)
        OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(inputNchw),
            longArrayOf(1L, 3L, tileSize.toLong(), tileSize.toLong()),
        ).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                val outTensor = result[outputName].orElse(null) as? OnnxTensor
                    ?: (result[0] as OnnxTensor)
                val outShape = outTensor.info.shape
                require(
                    outShape.size == 4 &&
                        outShape[1] == 3L &&
                        outShape[2] == outTile.toLong() &&
                        outShape[3] == outTile.toLong(),
                ) { "Unexpected SuperRes output shape: ${outShape.contentToString()}" }
                outTensor.floatBuffer.get(rawOut)
            }
        }
        var maxVal = 0f
        for (v in rawOut) {
            if (v.isFinite() && v > maxVal) maxVal = v
        }
        val scale = if (maxVal > 2.0f) (1.0f / 255.0f) else 1.0f
        val hwc = FloatArray(outArea * 3)
        for (y in 0 until outTile) {
            for (x in 0 until outTile) {
                val p = y * outTile + x
                val o = p * 3
                hwc[o] = (rawOut[p] * scale).coerceIn(0f, 1f)
                hwc[o + 1] = (rawOut[outArea + p] * scale).coerceIn(0f, 1f)
                hwc[o + 2] = (rawOut[2 * outArea + p] * scale).coerceIn(0f, 1f)
            }
        }
        return hwc
    }

    override fun close() {
        runCatching { session.close() }
    }
}

/**
 * Port of iOS `SuperRes.swift`:
 * - Export-only, 50MP ceiling (`<= 3.1MP` -> two 2x passes; `> 3.1MP && < 50MP` -> one 2x pass; `>= 50MP` -> bypass).
 * - Tiled 512x512 ORT `sr_x2_512.onnx` with `sin^2(pi*(i+0.5)/outTile)` raised-cosine blending.
 * - Detail blend `lanczos + detail * (ai - lanczos)` over off-heap `ExperimentalLinearFrame`.
 * - Safe Separable Lanczos-3 fallback + `SUPERRES_MODEL_MISSING` if model is absent/invalid.
 */
internal object SuperResEngine {
    const val STAGE_NAME = "super_res"
    const val MODEL_ID = "sr_x2_512"

    fun isModelAvailable(context: Context): Boolean =
        ModelStore.isInstalled(context, PurePhotoSpanEngine.MODEL_ID) || ModelStore.isInstalled(context, MODEL_ID)

    fun apply(
        context: Context,
        frame: ExperimentalLinearFrame,
        config: SuperResConfig,
        interactive: Boolean,
        cacheDir: File? = context.cacheDir,
        cancelled: () -> Boolean = { false },
        progress: (Double) -> Unit = {},
        resolveModel: (Context, dev.cxo.filmpack.app.models.ModelSpec) -> ResolvedModel? = ModelStore::resolve,
        tileModelOverride: SuperResTileModel? = null,
        exportMaxEdge: Int = Int.MAX_VALUE,
    ): StageResult<ExperimentalLinearFrame> {
        if (cancelled()) throw CancellationException("AI 超分已取消")
        val clamped = config.clamped()
        if (interactive || !clamped.isActive) {
            return StageResult(frame)
        }
        // Size-limited exports cannot benefit from an upscaling-only stage:
        // plan.output would exceed the requested long edge and get discarded.
        if (exportMaxEdge < Int.MAX_VALUE && exportMaxEdge <= max(frame.width, frame.height)) {
            val diag = ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.SUPERRES_EXPORT_DOWNSCALE_SKIPPED,
                    stage = STAGE_NAME,
                    severity = DiagnosticSeverity.INFO,
                    userMessage = "限尺寸导出已跳过 AI 超分（目标长边 ${exportMaxEdge}px ≤ 当前 ${max(frame.width, frame.height)}px）",
                    detail = "exportMaxEdge=$exportMaxEdge frame=${frame.width}x${frame.height}",
                ),
            )
            return StageResult(frame, listOf(diag))
        }

        val plan = SuperResPlan.plan(frame.width, frame.height)
        if (plan.bypassedBecauseAlreadyHighRes || plan.passes <= 0) {
            val diag = ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.SUPERRES_50MP_CAP_CLAMPED,
                    stage = STAGE_NAME,
                    severity = DiagnosticSeverity.INFO,
                    userMessage = "原图已达 50MP 以上分辨率上限，已自动旁路 AI 超分",
                    detail = "${frame.width}x${frame.height}",
                ),
            )
            return StageResult(frame, listOf(diag))
        }

        val diagnostics = ArrayList<ExperimentalDiagnosticItem>()
        if (plan.needsDownscaleCap) {
            diagnostics += ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.SUPERRES_50MP_CAP_CLAMPED,
                    stage = STAGE_NAME,
                    severity = DiagnosticSeverity.INFO,
                    userMessage = "AI 超分输出已按 50MP 上限等比约束至 ${plan.outputWidth}×${plan.outputHeight}",
                    detail = "${plan.inputWidth}x${plan.inputHeight}->${plan.outputWidth}x${plan.outputHeight}",
                ),
            )
        }

        // Preferred path (iOS 1.2.0 parity): PurePhoto-SPAN 4x with 16-bit linear
        // luminance detail transfer. Tests that inject a legacy 2x tile model keep
        // using the legacy path below.
        if (tileModelOverride == null) {
            val spanSpec = ModelStore.specForId(PurePhotoSpanEngine.MODEL_ID)
            val spanResolved = spanSpec?.let { resolveModel(context, it) }
            if (spanResolved != null) {
                val spanModel = try {
                    PurePhotoSpanEngine.acquireModel(context, spanResolved, diagnostics)
                } catch (t: Throwable) {
                    ExperimentalDiagnostic.rethrowIfCancellation(t)
                    diagnostics += ExperimentalDiagnostic.emit(
                        ExperimentalDiagnosticItem(
                            code = DiagnosticCodes.SUPERRES_MODEL_MISSING,
                            stage = STAGE_NAME,
                            severity = DiagnosticSeverity.WARNING,
                            userMessage = "PurePhoto-SPAN 模型加载失败，已回退 Lanczos-3 放大",
                            detail = ExperimentalDiagnostic.describeError(t),
                        ),
                        cause = t,
                    )
                    null
                }
                if (spanModel != null) {
                    var modelInput = frame
                    var ownsModelInput = false
                    try {
                        // Target-aware SPAN: the 4x model multiplies pixels by 16, so when
                        // the plan caps output at 50MP the model only needs ~plan.output/4
                        // input pixels (≈3.1MP for 24MP->50MP), not the full 24MP grid.
                        // The Lanczos detail base still comes from the original [frame].
                        if (DebugFlags.flag("debug.cxo.sr.target_aware", true) && plan.needsDownscaleCap) {
                            val srW = max(2, (plan.outputWidth + 3) / 4)
                            val srH = max(2, (plan.outputHeight + 3) / 4)
                            if (srW < frame.width && srH < frame.height) {
                                val tDown = System.nanoTime()
                                modelInput = Lanczos3Resampler.resize(frame, srW, srH, cacheDir, cancelled)
                                ownsModelInput = true
                                val tiles = ((srW + 479) / 480) * ((srH + 479) / 480)
                                PerformanceTiming.log(
                                    "SR_TARGET_AWARE src=${frame.width}x${frame.height} " +
                                        "srInput=${srW}x${srH} planOut=${plan.outputWidth}x${plan.outputHeight} " +
                                        "tiles=$tiles downscale=${(System.nanoTime() - tDown) / 1_000_000L}ms",
                                )
                                Log.i(
                                    "CXOSR",
                                    "SR_TARGET_AWARE enabled (setprop debug.cxo.sr.target_aware 0 to A/B)",
                                )
                            }
                        }
                        val spanResult = PurePhotoSpanEngine.apply(
                            frame = modelInput,
                            config = clamped,
                            plan = plan,
                            model = spanModel,
                            cacheDir = cacheDir,
                            cancelled = cancelled,
                            progress = progress,
                            baseFrame = frame,
                        )
                        return if (diagnostics.isEmpty()) {
                            spanResult
                        } else {
                            StageResult(spanResult.value, diagnostics + spanResult.diagnostics)
                        }
                    } catch (t: Throwable) {
                        ExperimentalDiagnostic.rethrowIfCancellation(t)
                        diagnostics += ExperimentalDiagnostic.emit(
                            ExperimentalDiagnosticItem(
                                code = DiagnosticCodes.GPU_COMPUTE_FAILED,
                                stage = STAGE_NAME,
                                severity = DiagnosticSeverity.ERROR,
                                userMessage = "AI 超分执行异常，已安全保留原图",
                                detail = ExperimentalDiagnostic.describeError(t),
                            ),
                            cause = t,
                        )
                        return StageResult(frame, diagnostics)
                    } finally {
                        if (ownsModelInput) runCatching { modelInput.close() }
                        // Cached session stays alive across exports.
                    }
                }
            }
        }

        val model: SuperResTileModel? = if (tileModelOverride != null) {
            tileModelOverride
        } else {
            val spec = ModelStore.specForId(MODEL_ID)
            val resolved = spec?.let { resolveModel(context, it) }
            if (resolved == null) {
                null
            } else {
                try {
                    OrtSuperResTileModel(ModelStore.modelFile(context, resolved).absolutePath)
                } catch (t: Throwable) {
                    ExperimentalDiagnostic.rethrowIfCancellation(t)
                    diagnostics += ExperimentalDiagnostic.emit(
                        ExperimentalDiagnosticItem(
                            code = DiagnosticCodes.SUPERRES_MODEL_MISSING,
                            stage = STAGE_NAME,
                            severity = DiagnosticSeverity.WARNING,
                            userMessage = "AI 超分模型加载失败，已回退 Lanczos-3 放大",
                            detail = ExperimentalDiagnostic.describeError(t),
                        ),
                        cause = t,
                    )
                    null
                }
            }
        }

        if (model == null) {
            if (diagnostics.none { it.code == DiagnosticCodes.SUPERRES_MODEL_MISSING }) {
                diagnostics += ExperimentalDiagnostic.emit(
                    ExperimentalDiagnosticItem(
                        code = DiagnosticCodes.SUPERRES_MODEL_MISSING,
                        stage = STAGE_NAME,
                        severity = DiagnosticSeverity.WARNING,
                        userMessage = "未安装超分模型（PurePhoto-SPAN 4×），已安全回退 Lanczos-3 放大",
                        detail = "purephoto_span_x4.onnx missing",
                    ),
                )
            }
            return try {
                val lanczos = Lanczos3Resampler.resize(
                    src = frame,
                    targetW = plan.outputWidth,
                    targetH = plan.outputHeight,
                    cacheDir = cacheDir,
                    cancelled = cancelled,
                )
                progress(1.0)
                StageResult(lanczos, diagnostics)
            } catch (t: Throwable) {
                ExperimentalDiagnostic.rethrowIfCancellation(t)
                diagnostics += ExperimentalDiagnostic.emit(
                    ExperimentalDiagnosticItem(
                        code = DiagnosticCodes.STAGE_OOM_RECOVERED,
                        stage = STAGE_NAME,
                        severity = DiagnosticSeverity.ERROR,
                        userMessage = "Lanczos-3 回退放大失败，已保留原尺寸输出",
                        detail = ExperimentalDiagnostic.describeError(t),
                    ),
                    cause = t,
                )
                StageResult(frame, diagnostics)
            }
        }

        val ownsModel = tileModelOverride == null
        var current = frame
        var ownsCurrent = false
        try {
            for (passIdx in 0 until plan.passes) {
                val passStart = passIdx.toDouble() / plan.passes.toDouble() * 0.88
                val passSpan = (1.0 / plan.passes.toDouble()) * 0.88
                val next = runSingleX2Pass(
                    src = current,
                    model = model,
                    cacheDir = cacheDir,
                    cancelled = cancelled,
                    progress = { frac -> progress(passStart + frac * passSpan) },
                )
                if (ownsCurrent) current.close()
                current = next
                ownsCurrent = true
            }

            if (current.width != plan.outputWidth || current.height != plan.outputHeight) {
                progress(0.90)
                val resized = Lanczos3Resampler.resize(
                    src = current,
                    targetW = plan.outputWidth,
                    targetH = plan.outputHeight,
                    cacheDir = cacheDir,
                    cancelled = cancelled,
                )
                if (ownsCurrent) current.close()
                current = resized
                ownsCurrent = true
            }

            val detail = clamped.detail.coerceIn(0f, 1f)
            if (detail < 0.999f) {
                progress(0.95)
                Lanczos3Resampler.resize(
                    src = frame,
                    targetW = plan.outputWidth,
                    targetH = plan.outputHeight,
                    cacheDir = cacheDir,
                    cancelled = cancelled,
                ).use { lanczosRef ->
                    val aiRow = FloatArray(plan.outputWidth * 3)
                    val lRow = FloatArray(plan.outputWidth * 3)
                    for (y in 0 until plan.outputHeight) {
                        if (cancelled()) throw CancellationException("AI 超分已取消")
                        current.readRow(y, aiRow)
                        lanczosRef.readRow(y, lRow)
                        for (i in aiRow.indices) {
                            val blended = lRow[i] + detail * (aiRow[i] - lRow[i])
                            aiRow[i] = blended.coerceIn(0f, 1f)
                        }
                        current.writeRow(y, aiRow)
                    }
                }
            }

            progress(1.0)
            ownsCurrent = false
            return StageResult(current, diagnostics)
        } catch (t: Throwable) {
            if (ownsCurrent) runCatching { current.close() }
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            diagnostics += ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.GPU_COMPUTE_FAILED,
                    stage = STAGE_NAME,
                    severity = DiagnosticSeverity.ERROR,
                    userMessage = "AI 超分执行异常，已安全保留原图",
                    detail = ExperimentalDiagnostic.describeError(t),
                ),
                cause = t,
            )
            return StageResult(frame, diagnostics)
        } finally {
            if (ownsModel) runCatching { model.close() }
        }
    }

    private fun runSingleX2Pass(
        src: ExperimentalLinearFrame,
        model: SuperResTileModel,
        cacheDir: File?,
        cancelled: () -> Boolean,
        progress: (Double) -> Unit,
    ): ExperimentalLinearFrame {
        val tileSize = model.tileSize
        val overlap = model.overlap
        val outW = src.width * 2
        val outH = src.height * 2
        val outTile = tileSize * 2
        val dst = ExperimentalLinearFrame(outW, outH, channels = 3, cacheDir = cacheDir)
        try {
            val ax = SuperResTiling.tileAxis(src.width, tileSize, overlap)
            val ay = SuperResTiling.tileAxis(src.height, tileSize, overlap)
            val area = tileSize * tileSize
            val tileSrc = FloatArray(area * 3)
            val inputNchw = FloatArray(area * 3)
            val dstRow = FloatArray(outW * 3)
            val totalTiles = max(1, ax.starts.size * ay.starts.size)
            var doneTiles = 0

            for (ty in ay.starts) {
                val oy = ty * 2
                val yStart = max(0, oy)
                val yEnd = min(outH, oy + outTile)
                for (tx in ax.starts) {
                    if (cancelled()) throw CancellationException("AI 超分已取消")
                    progress(doneTiles.toDouble() / totalTiles.toDouble())
                    src.readTile(tx, ty, tileSize, tileSize, tileSrc)
                    for (p in 0 until area) {
                        val s = p * 3
                        inputNchw[p] = tileSrc[s].coerceIn(0f, 1f)
                        inputNchw[area + p] = tileSrc[s + 1].coerceIn(0f, 1f)
                        inputNchw[2 * area + p] = tileSrc[s + 2].coerceIn(0f, 1f)
                    }
                    val outTileRgb = model.inferX2(inputNchw)
                    require(outTileRgb.size == outTile * outTile * 3) {
                        "Unexpected SuperRes tile output length: ${outTileRgb.size}"
                    }
                    val ox = tx * 2
                    val xStart = max(0, ox)
                    val xEnd = min(outW, ox + outTile)
                    for (j in yStart until yEnd) {
                        dst.readRow(j, dstRow)
                        val wy = ay.window[j - oy] / max(1e-6f, ay.weightSums[j])
                        val tileRowOffset = (j - oy) * outTile
                        for (i in xStart until xEnd) {
                            val w = (ax.window[i - ox] / max(1e-6f, ax.weightSums[i])) * wy
                            val tIdx = (tileRowOffset + (i - ox)) * 3
                            val dIdx = i * 3
                            dstRow[dIdx] += outTileRgb[tIdx] * w
                            dstRow[dIdx + 1] += outTileRgb[tIdx + 1] * w
                            dstRow[dIdx + 2] += outTileRgb[tIdx + 2] * w
                        }
                        dst.writeRow(j, dstRow)
                    }
                    doneTiles += 1
                }
            }

            for (y in 0 until outH) {
                if (cancelled()) throw CancellationException("AI 超分已取消")
                dst.readRow(y, dstRow)
                for (i in dstRow.indices) {
                    dstRow[i] = dstRow[i].coerceIn(0f, 1f)
                }
                dst.writeRow(y, dstRow)
            }
            return dst
        } catch (t: Throwable) {
            runCatching { dst.close() }
            throw t
        }
    }
}
