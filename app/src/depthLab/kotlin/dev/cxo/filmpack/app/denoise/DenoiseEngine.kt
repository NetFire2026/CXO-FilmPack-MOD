package dev.cxo.filmpack.app.denoise

import dev.cxo.filmpack.app.DebugFlags
import dev.cxo.filmpack.app.NcnnBridge
import dev.cxo.filmpack.app.OrtProviders
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.util.Log
import dev.cxo.filmpack.app.DenoiseConfig
import dev.cxo.filmpack.app.DiagnosticCodes
import dev.cxo.filmpack.app.DiagnosticSeverity
import dev.cxo.filmpack.app.ExperimentalDiagnostic
import dev.cxo.filmpack.app.ExperimentalDiagnosticItem
import dev.cxo.filmpack.app.ExperimentalLinearFrame
import dev.cxo.filmpack.app.StageResult
import dev.cxo.filmpack.app.models.ModelStore
import dev.cxo.filmpack.app.models.ResolvedModel
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer
import java.util.concurrent.CancellationException
import kotlin.math.PI
import kotlin.math.expm1
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

internal data class DenoiseAxis(
    val starts: IntArray,
    val window: FloatArray,
    val weightSums: FloatArray,
)

internal object DenoiseMath {
    const val TILE_SIZE = 512
    const val TILE_STRIDE = 448
    const val TILE_START_OFFSET = -32
    const val OVERLAP = 64

    fun finiteSample(value: Float): Float = if (value.isFinite()) value else 0f

    fun encode(x: Float, k: Float, peak: Float): Float {
        if (peak <= 0f || k <= 0f || !x.isFinite()) return 0f
        val denom = ln1p((k * peak).toDouble())
        if (denom <= 0.0) return 0f
        return (ln1p((k * max(x, 0f)).toDouble()) / denom).toFloat()
    }

    fun decode(y: Float, k: Float, peak: Float): Float {
        if (peak <= 0f || k <= 0f) return 0f
        val scale = ln1p((k * peak).toDouble())
        return (expm1(y.toDouble() * scale) / k.toDouble()).toFloat()
    }

    fun autoSigma(iso: Float): Float {
        val clampedIso = max(1f, if (iso.isFinite()) iso else 100f)
        return min(1f, 0.01f * sqrt(clampedIso / 100f))
    }

    fun axis(n: Int): DenoiseAxis {
        require(n > 0) { "Axis length must be > 0, got $n" }
        val limit = max(0, n - OVERLAP)
        val startsList = ArrayList<Int>()
        var s = TILE_START_OFFSET
        while (s < limit) {
            startsList.add(s)
            s += TILE_STRIDE
        }
        if (startsList.isEmpty()) {
            startsList.add(TILE_START_OFFSET)
        }
        val win = FloatArray(TILE_SIZE) { i ->
            val t = sin(PI * (i + 0.5) / TILE_SIZE.toDouble()).toFloat()
            t * t
        }
        val sums = FloatArray(n)
        for (a in startsList) {
            val start = max(0, a)
            val end = min(n, a + TILE_SIZE)
            for (i in start until end) {
                sums[i] += win[i - a]
            }
        }
        return DenoiseAxis(startsList.toIntArray(), win, sums)
    }
}

internal interface DenoiseTileModel : Closeable {
    val channels: Int
    fun run(inputNchw: FloatArray): FloatArray
}

internal class OrtDenoiseTileModel(
    modelPath: String,
    expectedChannels: Int,
    modelId: String = "drunet_rgb_512",
) : DenoiseTileModel {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputName: String
    private val outputName: String
    override val channels: Int

    init {
        session = OrtProviders.createSession(env, modelId, modelPath, null, 4)
        val inEntry = session.inputInfo.entries.firstOrNull()
            ?: error("Denoise ONNX model has no inputs")
        inputName = inEntry.key
        outputName = session.outputNames.firstOrNull()
            ?: error("Denoise ONNX model has no outputs")
        val tensorInfo = inEntry.value.info as? TensorInfo
        val detectedChannels = tensorInfo?.shape?.getOrNull(1)?.toInt()
        channels = if (detectedChannels == 3 || detectedChannels == 4) detectedChannels else expectedChannels
        require(channels == 3 || channels == 4) { "Unsupported denoise channel count: $channels" }
    }

    override fun run(inputNchw: FloatArray): FloatArray {
        val tile = DenoiseMath.TILE_SIZE
        val area = tile * tile
        require(inputNchw.size == channels * area) {
            "Expected ${channels * area} floats, got ${inputNchw.size}"
        }
        val out = FloatArray(3 * area)
        OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(inputNchw),
            longArrayOf(1L, channels.toLong(), tile.toLong(), tile.toLong()),
        ).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                val outTensor = result[outputName].orElse(null) as? OnnxTensor
                    ?: (result[0] as OnnxTensor)
                val shape = outTensor.info.shape
                require(
                    shape.size == 4 &&
                        shape[1] == 3L &&
                        shape[2] == tile.toLong() &&
                        shape[3] == tile.toLong(),
                ) { "Unexpected denoise output shape: ${shape.contentToString()}" }
                outTensor.floatBuffer.get(out)
            }
        }
        return out
    }

    override fun close() {
        runCatching { session.close() }
    }
}

internal class NcnnDenoiseTileModel(
    paramPath: String,
    binPath: String,
    override val channels: Int,
) : DenoiseTileModel {
    private val tile = DenoiseMath.TILE_SIZE
    private val area = tile * tile
    private val handle = NcnnBridge.create(paramPath, binPath, 8, true, true)
    private val inBuf = NcnnBridge.allocateFloats(area * channels)
    private val outBuf = NcnnBridge.allocateFloats(area * 3)

    init {
        check(handle != 0L) { "ncnn denoise session unavailable" }
    }

    override fun run(inputNchw: FloatArray): FloatArray {
        require(inputNchw.size == channels * area) {
            "Expected ${channels * area} floats, got ${inputNchw.size}"
        }
        inBuf.position(0)
        inBuf.put(inputNchw)
        val rc = NcnnBridge.run(handle, inBuf, outBuf, tile, tile, channels, tile, tile, 3)
        check(rc == 0) { "ncnn denoise run failed: $rc" }
        val out = FloatArray(3 * area)
        outBuf.position(0)
        outBuf.get(out)
        return out
    }

    override fun close() {
        NcnnBridge.close(handle)
    }
}

/**
 * Port of iOS `Noise.swift` + `Noise.metal`:
 * - Camera Bayer RAW only (explicitly bypasses Apple ProRAW & Project Indigo Linear DNG).
 * - `ln1p` / `expm1` log-domain normalization (`k = 10f`), 512x512 stride-448 Hann-feathered tiling.
 * - Mean-shift bias compensation + BT.709 YCbCr `lumaStrength` / `chromaStrength` separation.
 * - Off-heap `ExperimentalLinearFrame` I/O so 50MP+ exports never OOM heap.
 */
internal object DenoiseEngine {
    const val STAGE_NAME = "denoise"

    fun apply(
        context: Context,
        frame: ExperimentalLinearFrame,
        config: DenoiseConfig,
        isCameraBayerRaw: Boolean,
        interactive: Boolean,
        iso: Float = 100f,
        cacheDir: File? = context.cacheDir,
        cancelled: () -> Boolean = { false },
        progress: (Double) -> Unit = {},
        resolveModel: (Context, dev.cxo.filmpack.app.models.ModelSpec) -> ResolvedModel? = ModelStore::resolve,
        tileModelOverride: DenoiseTileModel? = null,
    ): StageResult<ExperimentalLinearFrame> {
        if (cancelled()) throw CancellationException("AI 降噪已取消")
        val clamped = config.clamped()
        if (!clamped.enabled || interactive || (clamped.lumaStrength == 0f && clamped.chromaStrength == 0f)) {
            return StageResult(frame)
        }
        if (!isCameraBayerRaw) {
            val diag = ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.DENOISE_NON_RAW_SKIPPED,
                    stage = STAGE_NAME,
                    severity = DiagnosticSeverity.INFO,
                    userMessage = "AI 降噪仅支持相机 Bayer RAW，已跳过当前文件",
                    detail = "non_bayer_raw_bypassed",
                ),
            )
            return StageResult(frame, listOf(diag))
        }

        val sigma = clamped.sigma ?: DenoiseMath.autoSigma(iso)
        val model: DenoiseTileModel = if (tileModelOverride != null) {
            tileModelOverride
        } else {
            val spec = ModelStore.specForId(clamped.model.id)
            val resolved = spec?.let { resolveModel(context, it) }
            if (resolved == null) {
                val diag = ExperimentalDiagnostic.emit(
                    ExperimentalDiagnosticItem(
                        code = DiagnosticCodes.DENOISE_MODEL_MISSING,
                        stage = STAGE_NAME,
                        severity = DiagnosticSeverity.WARNING,
                        userMessage = "未安装 AI 降噪模型（${clamped.model.displayName}），已跳过降噪",
                        detail = "${clamped.model.id}.onnx missing",
                    ),
                )
                return StageResult(frame, listOf(diag))
            }
            try {
                createDenoiseModel(context, resolved, spec.channels, clamped.model.id)
            } catch (t: Throwable) {
                ExperimentalDiagnostic.rethrowIfCancellation(t)
                val diag = ExperimentalDiagnostic.emit(
                    ExperimentalDiagnosticItem(
                        code = DiagnosticCodes.DENOISE_MODEL_MISSING,
                        stage = STAGE_NAME,
                        severity = DiagnosticSeverity.WARNING,
                        userMessage = "AI 降噪模型加载失败，已安全跳过降噪",
                        detail = ExperimentalDiagnostic.describeError(t),
                    ),
                    cause = t,
                )
                return StageResult(frame, listOf(diag))
            }
        }

        val ownsModel = tileModelOverride == null
        var dst: ExperimentalLinearFrame? = null
        try {
            val peak = frame.maxFiniteValue()
            if (peak <= 0f) {
                return StageResult(frame)
            }
            val w = frame.width
            val h = frame.height
            val outFrame = ExperimentalLinearFrame(w, h, channels = 3, cacheDir = cacheDir)
            dst = outFrame

            val ax = DenoiseMath.axis(w)
            val ay = DenoiseMath.axis(h)
            val tile = DenoiseMath.TILE_SIZE
            val area = tile * tile
            val tileSrc = FloatArray(area * 3)
            val inputNchw = FloatArray(area * model.channels)
            if (model.channels == 4) {
                inputNchw.fill(sigma, fromIndex = 3 * area, toIndex = 4 * area)
            }

            val totalTiles = max(1, ax.starts.size * ay.starts.size)
            var doneTiles = 0
            val k = clamped.k

            // Stream accumulation buffer for each tile height slice on dst.
            val rowScratch = FloatArray(w * 3)

            for (ty in ay.starts) {
                val y0 = max(0, ty)
                val y1 = min(h, ty + tile)
                for (tx in ax.starts) {
                    if (cancelled()) throw CancellationException("AI 降噪已取消")
                    progress(doneTiles.toDouble() / totalTiles.toDouble() * 0.90)

                    frame.readTile(tx, ty, tile, tile, tileSrc)
                    for (p in 0 until area) {
                        val s = p * 3
                        inputNchw[p] = DenoiseMath.encode(tileSrc[s], k, peak)
                        inputNchw[area + p] = DenoiseMath.encode(tileSrc[s + 1], k, peak)
                        inputNchw[2 * area + p] = DenoiseMath.encode(tileSrc[s + 2], k, peak)
                    }

                    val outNchw = model.run(inputNchw)
                    require(outNchw.size == area * 3) {
                        "Unexpected denoise tile output length: ${outNchw.size}"
                    }

                    val x0 = max(0, tx)
                    val x1 = min(w, tx + tile)
                    for (j in y0 until y1) {
                        outFrame.readRow(j, rowScratch)
                        val wy = ay.window[j - ty] / ay.weightSums[j]
                        for (i in x0 until x1) {
                            val tIdx = (j - ty) * tile + (i - tx)
                            val weight = (ax.window[i - tx] / ax.weightSums[i]) * wy
                            val dstIdx = i * 3
                            for (c in 0..2) {
                                val decoded = DenoiseMath.decode(outNchw[c * area + tIdx], k, peak)
                                require(decoded.isFinite()) { "Denoise produced non-finite value" }
                                rowScratch[dstIdx + c] += decoded * weight
                            }
                        }
                        outFrame.writeRow(j, rowScratch)
                    }
                    doneTiles += 1
                }
            }

            // Compute global mean-bias shift across all pixels, then apply YCbCr luma/chroma blend.
            val srcRow = FloatArray(w * 3)
            val dstRow = FloatArray(w * 3)
            val bias = DoubleArray(3)
            val pixelCount = w.toDouble() * h.toDouble()

            for (y in 0 until h) {
                if (cancelled()) throw CancellationException("AI 降噪已取消")
                frame.readRow(y, srcRow)
                outFrame.readRow(y, dstRow)
                for (x in 0 until w) {
                    val p = x * 3
                    bias[0] += (dstRow[p] - DenoiseMath.finiteSample(srcRow[p])).toDouble()
                    bias[1] += (dstRow[p + 1] - DenoiseMath.finiteSample(srcRow[p + 1])).toDouble()
                    bias[2] += (dstRow[p + 2] - DenoiseMath.finiteSample(srcRow[p + 2])).toDouble()
                }
            }

            val shiftR = (bias[0] / pixelCount).toFloat()
            val shiftG = (bias[1] / pixelCount).toFloat()
            val shiftB = (bias[2] / pixelCount).toFloat()
            val lumaStrength = clamped.lumaStrength
            val chromaStrength = clamped.chromaStrength
            val lumaDeltaWeight = lumaStrength - chromaStrength

            for (y in 0 until h) {
                if (cancelled()) throw CancellationException("AI 降噪已取消")
                frame.readRow(y, srcRow)
                outFrame.readRow(y, dstRow)
                for (x in 0 until w) {
                    val p = x * 3
                    val baseR = DenoiseMath.finiteSample(srcRow[p])
                    val baseG = DenoiseMath.finiteSample(srcRow[p + 1])
                    val baseB = DenoiseMath.finiteSample(srcRow[p + 2])
                    val dR = dstRow[p] - baseR - shiftR
                    val dG = dstRow[p + 1] - baseG - shiftG
                    val dB = dstRow[p + 2] - baseB - shiftB
                    val yDiff = 0.2126f * dR + 0.7152f * dG + 0.0722f * dB
                    val lumaAdd = yDiff * lumaDeltaWeight
                    dstRow[p] = max(0f, baseR + dR * chromaStrength + lumaAdd)
                    dstRow[p + 1] = max(0f, baseG + dG * chromaStrength + lumaAdd)
                    dstRow[p + 2] = max(0f, baseB + dB * chromaStrength + lumaAdd)
                }
                outFrame.writeRow(y, dstRow)
            }

            progress(1.0)
            dst = null
            return StageResult(outFrame)
        } catch (t: Throwable) {
            runCatching { dst?.close() }
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            val diag = ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.GPU_COMPUTE_FAILED,
                    stage = STAGE_NAME,
                    severity = DiagnosticSeverity.ERROR,
                    userMessage = "AI 降噪执行失败，已保留原始 RAW 画面",
                    detail = ExperimentalDiagnostic.describeError(t),
                ),
                cause = t,
            )
            return StageResult(frame, listOf(diag))
        } finally {
            if (ownsModel) {
                runCatching { model.close() }
            }
        }
    }

    private const val TAG = "CXODENOISE"

    private fun createDenoiseModel(
        context: Context,
        resolved: ResolvedModel,
        channels: Int,
        modelId: String,
    ): DenoiseTileModel {
        val backend = DebugFlags.text("debug.cxo.denoise.backend")?.trim()?.lowercase() ?: "auto"
        if (backend != "onnx") {
            val pair = NcnnBridge.bundledModel(context, modelId)
            if (pair != null) {
                try {
                    val model = NcnnDenoiseTileModel(pair.first.absolutePath, pair.second.absolutePath, channels)
                    Log.i(TAG, "DENOISE_BACKEND model=$modelId backend=ncnn_vulkan")
                    return model
                } catch (t: Throwable) {
                    Log.w(TAG, "DENOISE_BACKEND ncnn_vulkan failed (${t.message}), trying ORT CPU")
                }
            }
        }
        val model = OrtDenoiseTileModel(ModelStore.modelFile(context, resolved).absolutePath, channels, modelId)
        Log.i(TAG, "DENOISE_BACKEND model=$modelId backend=ort_cpu")
        return model
    }
}
