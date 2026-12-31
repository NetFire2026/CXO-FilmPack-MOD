package dev.cxo.filmpack.app.denoise

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.util.Log
import dev.cxo.filmpack.app.DebugFlags
import dev.cxo.filmpack.app.DenoiseConfig
import dev.cxo.filmpack.app.DiagnosticCodes
import dev.cxo.filmpack.app.DiagnosticSeverity
import dev.cxo.filmpack.app.ExperimentalDiagnostic
import dev.cxo.filmpack.app.ExperimentalDiagnosticItem
import dev.cxo.filmpack.app.ExperimentalLinearFrame
import dev.cxo.filmpack.app.FastKernels
import dev.cxo.filmpack.app.forEachRowChunk
import dev.cxo.filmpack.app.ModelLease
import dev.cxo.filmpack.app.ModelSessionCache
import dev.cxo.filmpack.app.NcnnBridge
import dev.cxo.filmpack.app.OrtProviders
import dev.cxo.filmpack.app.PerformanceTiming
import dev.cxo.filmpack.app.QnnBridge
import dev.cxo.filmpack.app.StageResult
import dev.cxo.filmpack.app.models.ModelStore
import dev.cxo.filmpack.app.models.ResolvedModel
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer
import java.util.Arrays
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
    private const val DEFAULT_TILE_STRIDE = 480
    private const val DEFAULT_TILE_START_OFFSET = -32
    const val LUT_SIZE = 65536

    /** Override via `debug.cxo.denoise.stride` / `debug.cxo.denoise.offset` for A/B. */
    val tileStride: Int
        get() = DebugFlags.integer("debug.cxo.denoise.stride", DEFAULT_TILE_STRIDE, 416..496)

    val tileStartOffset: Int
        get() = DebugFlags.integer("debug.cxo.denoise.offset", DEFAULT_TILE_START_OFFSET, -64..0)

    val overlap: Int get() = TILE_SIZE - tileStride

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

    fun axis(n: Int): DenoiseAxis = axis(n, tileStride, tileStartOffset)

    fun axis(n: Int, stride: Int, offset: Int): DenoiseAxis {
        require(n > 0) { "Axis length must be > 0, got $n" }
        require(stride in 1..TILE_SIZE) { "Invalid tile stride: $stride" }
        val limit = max(0, n - (TILE_SIZE - stride))
        val startsList = ArrayList<Int>()
        var s = offset
        while (s < limit) {
            startsList.add(s)
            s += stride
        }
        if (startsList.isEmpty()) {
            startsList.add(offset)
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

/**
 * Exact-for-16-bit encode LUT plus interpolated expm1 decode LUT for one (k, peak) pair.
 *
 * Production inputs originate from 16-bit sensor shorts (`code / 65535f`), so the
 * 65536-entry `ln1p` table replaces ~200M double-precision `ln1p` calls per 24MP
 * export with an array lookup; non-quantized inputs fall back to the analytic path.
 * Linear interpolation of the 65536-entry decode table has < 2e-10 absolute error
 * for the working [0,1] range and removes ~72M redundant `ln1p` calls.
 */
internal class DenoiseLut(val k: Float, val peak: Float) {
    val scale: Double = ln1p((k * peak).toDouble())
    val invDenom: Float = (1.0 / scale).toFloat()
    private val invK: Double = 1.0 / k.toDouble()
    val encodeLn = FloatArray(DenoiseMath.LUT_SIZE) { i ->
        ln1p((k * (i / 65535f)).toDouble()).toFloat()
    }
    val decodeValues = FloatArray(DenoiseMath.LUT_SIZE) { i ->
        (expm1((i / 65535f) * scale) * invK).toFloat()
    }

    fun encode(x: Float): Float {
        if (peak <= 0f || k <= 0f || !x.isFinite()) return 0f
        if (x < 0f) return 0f
        if (x <= 1f) {
            val idx = (x * 65535f + 0.5f).toInt()
            if (idx in 0 until DenoiseMath.LUT_SIZE && x == idx / 65535f) {
                return encodeLn[idx] * invDenom
            }
        }
        return DenoiseMath.encode(x, k, peak)
    }

    fun decode(y: Float): Float {
        if (peak <= 0f || k <= 0f || !y.isFinite()) return 0f
        // Model outputs live in the log-normalized [0,1] image domain; anything
        // outside is extrapolation and expm1 would blow it up (huge positives
        // turn full exports blank white), so clamp before the lookup.
        val pos = y.coerceIn(0f, 1f) * 65535f
        val i0 = pos.toInt()
        val i1 = min(DenoiseMath.LUT_SIZE - 1, i0 + 1)
        val f = pos - i0
        return decodeValues[i0] + (decodeValues[i1] - decodeValues[i0]) * f
    }

    companion object {
        // Retained for callers that need the analytic formula with arbitrary (k, peak).
        fun analyticEncode(x: Float, k: Float, peak: Float): Float = DenoiseMath.encode(x, k, peak)
        fun analyticDecode(y: Float, k: Float, peak: Float): Float = DenoiseMath.decode(y, k, peak)
    }
}

internal interface DenoiseTileModel : Closeable {
    val channels: Int

    /**
     * NAFNet's log-domain input normalization is unstable when its inputs are near
     * zero (deep shadows): it makes up periodic chroma patterns and wildly
     * out-of-range values there. Models that need a shadow guard have their
     * correction faded out at very dark pixels.
     */
    val shadowGuard: Boolean get() = false
    fun run(inputNchw: FloatArray): FloatArray

    /** Reusable-output variant; production engines override it to avoid 3 MiB garbage per tile. */
    fun runInto(inputNchw: FloatArray, output: FloatArray) {
        val result = run(inputNchw)
        System.arraycopy(result, 0, output, 0, result.size)
    }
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
    override val shadowGuard: Boolean = modelId.startsWith("nafnet")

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
        val out = FloatArray(3 * DenoiseMath.TILE_SIZE * DenoiseMath.TILE_SIZE)
        runInto(inputNchw, out)
        return out
    }

    override fun runInto(inputNchw: FloatArray, output: FloatArray) {
        val tile = DenoiseMath.TILE_SIZE
        val area = tile * tile
        require(inputNchw.size == channels * area) {
            "Expected ${channels * area} floats, got ${inputNchw.size}"
        }
        require(output.size == 3 * area) {
            "Expected ${3 * area} output floats, got ${output.size}"
        }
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
                outTensor.floatBuffer.get(output)
            }
        }
    }

    override fun close() {
        runCatching { session.close() }
    }
}

internal class NcnnDenoiseTileModel(
    paramPath: String,
    binPath: String,
    override val channels: Int,
    useFp16: Boolean = false,
    override val shadowGuard: Boolean = false,
) : DenoiseTileModel {
    private val tile = DenoiseMath.TILE_SIZE
    private val area = tile * tile
    // NAFNet's 36 residual blocks amplify the rounding of ncnn's fp16 Vulkan path:
    // tile outputs drift far outside [0,1], so the log-domain decode produces
    // garbage (mosaic in the preview, blank white exports). Only models verified
    // stable in fp16 (DRUNet) keep the fast fp16 path; the default is exact fp32.
    private val handle = if (useFp16) {
        NcnnBridge.create(paramPath, binPath, 8, true, true)
    } else {
        NcnnBridge.createEx(
            paramPath, binPath, 8, true, fp16Packed = false, fp16Storage = false, fp16Arithmetic = false,
        )
    }
    private val inBuf = NcnnBridge.allocateFloats(area * channels)
    private val outBuf = NcnnBridge.allocateFloats(area * 3)

    init {
        check(handle != 0L) { "ncnn denoise session unavailable" }
    }

    override fun run(inputNchw: FloatArray): FloatArray {
        val out = FloatArray(3 * area)
        runInto(inputNchw, out)
        return out
    }

    @Synchronized
    override fun runInto(inputNchw: FloatArray, output: FloatArray) {
        require(inputNchw.size == channels * area) {
            "Expected ${channels * area} floats, got ${inputNchw.size}"
        }
        require(output.size == 3 * area) {
            "Expected ${3 * area} output floats, got ${output.size}"
        }
        inBuf.position(0)
        inBuf.put(inputNchw)
        val rc = NcnnBridge.run(handle, inBuf, outBuf, tile, tile, channels, tile, tile, 3)
        check(rc == 0) { "ncnn denoise run failed: $rc" }
        outBuf.position(0)
        outBuf.get(output)
    }

    @Synchronized
    override fun close() {
        NcnnBridge.close(handle)
    }
}

/**
 * Qualcomm HTP NPU backend for DRUNet 512 tiles using a pre-compiled FP16 QNN
 * context (SM8750 / Hexagon V79). Interface tensors match ONNX NCHW float32
 * `[1,4,512,512]` -> `[1,3,512,512]` so no layout conversion is needed.
 */
internal class QnnDenoiseTileModel(
    context: Context,
    override val channels: Int,
    private val resolved: ResolvedModel? = null,
    private val modelId: String = "drunet_rgb_512",
) : DenoiseTileModel {
    private val tile = DenoiseMath.TILE_SIZE
    private val area = tile * tile
    private val handle = QnnBridge.create(context, channels, modelId, resolved)

    init {
        check(handle != 0L) { "QNN HTP denoise session unavailable" }
    }

    override fun run(inputNchw: FloatArray): FloatArray {
        val out = FloatArray(3 * area)
        runInto(inputNchw, out)
        return out
    }

    @Synchronized
    override fun runInto(inputNchw: FloatArray, output: FloatArray) {
        require(inputNchw.size == channels * area) {
            "Expected ${channels * area} floats, got ${inputNchw.size}"
        }
        require(output.size == 3 * area) {
            "Expected ${3 * area} output floats, got ${output.size}"
        }
        val rc = QnnBridge.run(handle, inputNchw, output)
        check(rc == 0) { "QNN HTP denoise run failed: $rc" }
    }

    @Synchronized
    override fun close() {
        QnnBridge.close(handle)
    }
}

/**
 * Port of iOS `Noise.swift` + `Noise.metal`:
 * - Camera Bayer RAW only (explicitly bypasses Apple ProRAW & Project Indigo Linear DNG).
 * - `ln1p` / `expm1` log-domain normalization (`k = 10f`), 512x512 stride-480 (32px overlap) Hann-feathered tiling.
 * - Mean-shift bias compensation + BT.709 YCbCr `lumaStrength` / `chromaStrength` separation.
 * - Off-heap `ExperimentalLinearFrame` I/O so 50MP+ exports never OOM heap.
 */
internal object DenoiseEngine {
    const val STAGE_NAME = "denoise"
    private const val TAG = "CXODENOISE"
    private const val FALLBACK_MODEL_ID = "drunet_rgb_512"

    private val sessionCache = ModelSessionCache<DenoiseTileModel>("CXODENOISE")
    private val fallbackReported = HashSet<String>()

    /** Retires cached native/ORT sessions; live leases close on release. */
    fun clearModelCache() = sessionCache.clear()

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

        val modelStartNs = System.nanoTime()
        val sigma = clamped.sigma ?: DenoiseMath.autoSigma(iso)
        val diagnostics = ArrayList<ExperimentalDiagnosticItem>()
        var lease: ModelLease<DenoiseTileModel>? = null
        var fallbackLease: ModelLease<DenoiseTileModel>? = null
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
                acquireModel(context, resolved, spec.channels, clamped.model.id, diagnostics)
                    .also { lease = it }.value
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
        val modelLoadMs = (System.nanoTime() - modelStartNs) / 1_000_000L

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
            val outNchw = FloatArray(area * 3)
            // NAFNet's instability guards (tile gate, DRUNet retry, shadow fade) are
            // opt-in via DenoiseConfig.safetyGate; without them NAFNet tiles are used
            // as-is (only the decode clamp still applies).
            val guarded = model.shadowGuard && clamped.safetyGate
            val tileGain = if (guarded) FloatArray(area) else null
            if (model.channels == 4) {
                inputNchw.fill(sigma, fromIndex = 3 * area, toIndex = 4 * area)
            }

            // With the safety gate on, tiles the fragile model fails are retried with
            // the bundled DRUNet, which is numerically stable in shadows, so rejected
            // tiles do not show up as un-denoised rectangles. Loaded on first use only.
            val allowFallback = guarded && clamped.model.id != FALLBACK_MODEL_ID
            var fallbackChecked = false
            var fallbackInput: FloatArray? = null
            var fallbackOut: FloatArray? = null
            var fallbackTiles = 0

            val lut = DenoiseLut(clamped.k, peak)
            val totalTiles = max(1, ax.starts.size * ay.starts.size)
            var doneTiles = 0

            // Rolling band accumulator: each full-width row is written to the mmap
            // frame once per band instead of read+write once per overlapping tile.
            // Band j = [max(0, ay.starts[j]), max(0, ay.starts[j+1])); a tile row
            // contributes to its own band plus the overlap (32) rows of the next band.
            val rowFloats = w * 3
            val bandCapacity = tile // 480-row band + 32-row lookahead
            // Cap rolling-band heap at 64 MiB; ultra-wide frames use the row-by-row path.
            val useBand = bandCapacity.toLong() * rowFloats <= 16_000_000L
            val band = if (useBand) FloatArray(bandCapacity * rowFloats) else null
            val rowScratch = if (useBand) null else FloatArray(rowFloats)
            // Native tile kernels (libcxo_depthkernels): same arithmetic as the
            // Kotlin loops below, which remain as the fallback and reference.
            val nativeTiles = band != null && lut.k > 0f && peak > 0f && FastKernels.available
            var bandStart = 0
            var lookaheadRows = 0
            val timing = PerformanceTiming.Accumulator()
            var encodeNs = 0L
            var inferNs = 0L
            var accumulateNs = 0L
            var rejectedTiles = 0

            for (kIdx in ay.starts.indices) {
                val ty = ay.starts[kIdx]
                if (band != null) {
                    check(bandStart == max(0, ty)) { "Denoise band/tile row mismatch" }
                    if (lookaheadRows < bandCapacity) {
                        Arrays.fill(band, lookaheadRows * rowFloats, bandCapacity * rowFloats, 0f)
                    }
                }
                val y0 = max(0, ty)
                val y1 = min(h, ty + tile)
                val tileRowsInBand = y1 - y0

                for (tx in ax.starts) {
                    if (cancelled()) throw CancellationException("AI 降噪已取消")
                    progress(doneTiles.toDouble() / totalTiles.toDouble() * 0.90)
                    val tRead = System.nanoTime()
                    frame.readTile(tx, ty, tile, tile, tileSrc)
                    val encodedNatively = nativeTiles && FastKernels.encodeTile(
                        tileSrc, inputNchw, lut.encodeLn, lut.k, lut.scale, lut.invDenom,
                        area, model.channels, sigma,
                    )
                    if (!encodedNatively) {
                        for (p in 0 until area) {
                            val s = p * 3
                            inputNchw[p] = lut.encode(tileSrc[s])
                            inputNchw[area + p] = lut.encode(tileSrc[s + 1])
                            inputNchw[2 * area + p] = lut.encode(tileSrc[s + 2])
                        }
                    }
                    encodeNs += System.nanoTime() - tRead

                    val tInfer = System.nanoTime()
                    model.runInto(inputNchw, outNchw)
                    require(outNchw.size == area * 3) {
                        "Unexpected denoise tile output length: ${outNchw.size}"
                    }
                    inferNs += System.nanoTime() - tInfer

                    // A guarded NAFNet diverges on some dark tiles (outputs far outside
                    // the log-normalized [0,1] image domain). Retry such tiles with
                    // DRUNet; if that is unavailable or also implausible, keep the
                    // source tile. Without the gate the tile output is trusted as-is.
                    var modelOut: FloatArray? = null
                    var modelGain: FloatArray? = null
                    val trusted = when {
                        // Stable models (DRUNet) always get the loose sanity check.
                        !model.shadowGuard -> tileOutputTrustworthy(inputNchw, outNchw, area, strict = false)
                        guarded -> tileOutputTrustworthy(inputNchw, outNchw, area, strict = true)
                        // NAFNet with the safety gate switched off: no gate at all.
                        else -> true
                    }
                    if (trusted) {
                        modelOut = outNchw
                        if (tileGain != null) {
                            for (p in 0 until area) {
                                val level = max(
                                    inputNchw[p],
                                    max(inputNchw[area + p], inputNchw[2 * area + p]),
                                )
                                tileGain[p] = shadowGain(level)
                            }
                            modelGain = tileGain
                        }
                    } else {
                        rejectedTiles++
                        if (allowFallback && !fallbackChecked) {
                            fallbackChecked = true
                            fallbackLease = openFallbackModel(context, resolveModel)
                            fallbackLease?.value?.let { fm ->
                                fallbackInput = FloatArray(area * fm.channels)
                                fallbackOut = FloatArray(area * 3)
                            }
                        }
                        val fb = fallbackLease?.value
                        val fbIn = fallbackInput
                        val fbOut = fallbackOut
                        if (fb != null && fbIn != null && fbOut != null) {
                            System.arraycopy(inputNchw, 0, fbIn, 0, area * 3)
                            if (fb.channels == 4) fbIn.fill(sigma, 3 * area, 4 * area)
                            fb.runInto(fbIn, fbOut)
                            if (tileOutputTrustworthy(fbIn, fbOut, area, strict = false)) {
                                modelOut = fbOut
                                fallbackTiles++
                            }
                        }
                    }
                    val mo = modelOut
                    val mg = modelGain
                    val tAcc = System.nanoTime()
                    val x0 = max(0, tx)
                    val x1 = min(w, tx + tile)
                    val nativeStatus = if (nativeTiles && band != null) {
                        FastKernels.accumulateBand(
                            band, rowFloats, tileSrc, mo, mg, lut.decodeValues,
                            ax.window, ax.weightSums, ay.window, ay.weightSums,
                            area, tile, tx, ty, x0, x1, y0, y1,
                        )
                    } else {
                        -2
                    }
                    if (nativeStatus == -1) error("Denoise produced non-finite value")
                    if (nativeStatus != 0 && band != null) {
                        for (j in y0 until y1) {
                            val wy = ay.window[j - ty] / ay.weightSums[j]
                            val bandRow = (j - y0) * rowFloats
                            val tileRowBase = (j - ty) * tile
                            for (i in x0 until x1) {
                                val tIdx = tileRowBase + (i - tx)
                                val weight = (ax.window[i - tx] / ax.weightSums[i]) * wy
                                val dstIdx = bandRow + i * 3
                                val s0 = DenoiseMath.finiteSample(tileSrc[tIdx * 3])
                                val s1 = DenoiseMath.finiteSample(tileSrc[tIdx * 3 + 1])
                                val s2 = DenoiseMath.finiteSample(tileSrc[tIdx * 3 + 2])
                                val d0: Float
                                val d1: Float
                                val d2: Float
                                if (mo != null) {
                                    val g = if (mg != null) mg[tIdx] else 1f
                                    d0 = s0 + (lut.decode(mo[tIdx]) - s0) * g
                                    d1 = s1 + (lut.decode(mo[area + tIdx]) - s1) * g
                                    d2 = s2 + (lut.decode(mo[2 * area + tIdx]) - s2) * g
                                } else {
                                    d0 = s0
                                    d1 = s1
                                    d2 = s2
                                }
                                if (!d0.isFinite() || !d1.isFinite() || !d2.isFinite()) {
                                    error("Denoise produced non-finite value")
                                }
                                band[dstIdx] += d0 * weight
                                band[dstIdx + 1] += d1 * weight
                                band[dstIdx + 2] += d2 * weight
                            }
                        }
                    } else if (band == null) {
                        val row = rowScratch!!
                        for (j in y0 until y1) {
                            outFrame.readRow(j, row)
                            val wy = ay.window[j - ty] / ay.weightSums[j]
                            val tileRowBase = (j - ty) * tile
                            for (i in x0 until x1) {
                                val tIdx = tileRowBase + (i - tx)
                                val weight = (ax.window[i - tx] / ax.weightSums[i]) * wy
                                val dstIdx = i * 3
                                val s0 = DenoiseMath.finiteSample(tileSrc[tIdx * 3])
                                val s1 = DenoiseMath.finiteSample(tileSrc[tIdx * 3 + 1])
                                val s2 = DenoiseMath.finiteSample(tileSrc[tIdx * 3 + 2])
                                val d0: Float
                                val d1: Float
                                val d2: Float
                                if (mo != null) {
                                    val g = if (mg != null) mg[tIdx] else 1f
                                    d0 = s0 + (lut.decode(mo[tIdx]) - s0) * g
                                    d1 = s1 + (lut.decode(mo[area + tIdx]) - s1) * g
                                    d2 = s2 + (lut.decode(mo[2 * area + tIdx]) - s2) * g
                                } else {
                                    d0 = s0
                                    d1 = s1
                                    d2 = s2
                                }
                                if (!d0.isFinite() || !d1.isFinite() || !d2.isFinite()) {
                                    error("Denoise produced non-finite value")
                                }
                                row[dstIdx] += d0 * weight
                                row[dstIdx + 1] += d1 * weight
                                row[dstIdx + 2] += d2 * weight
                            }
                            outFrame.writeRow(j, row)
                        }
                    }
                    accumulateNs += System.nanoTime() - tAcc
                    doneTiles += 1
                }

                if (band != null) {
                    val nextBandStart = if (kIdx + 1 < ay.starts.size) max(0, ay.starts[kIdx + 1]) else h
                    val flushRows = min(h, nextBandStart) - bandStart
                    if (flushRows > 0) {
                        outFrame.writeRows(bandStart, flushRows, band, 0)
                    }
                    val remaining = tileRowsInBand - flushRows
                    if (remaining > 0) {
                        System.arraycopy(band, flushRows * rowFloats, band, 0, remaining * rowFloats)
                        lookaheadRows = remaining
                    } else {
                        lookaheadRows = 0
                    }
                    bandStart = nextBandStart
                }
            }
            timing.add("encode", encodeNs)
            timing.add("infer", inferNs)
            timing.add("accumulate", accumulateNs)

            // Compute global mean-bias shift across all pixels, then apply YCbCr luma/chroma blend.
            val bias = DoubleArray(3)
            val tBias = System.nanoTime()
            runRowChunks(h) { startRow, endRow ->
                val srcRow = FloatArray(w * 3)
                val dstRow = FloatArray(w * 3)
                val local = DoubleArray(3)
                for (y in startRow until endRow) {
                    if (cancelled()) throw CancellationException("AI 降噪已取消")
                    frame.readRow(y, srcRow)
                    outFrame.readRow(y, dstRow)
                    for (x in 0 until w) {
                        val p = x * 3
                        local[0] += (dstRow[p] - DenoiseMath.finiteSample(srcRow[p])).toDouble()
                        local[1] += (dstRow[p + 1] - DenoiseMath.finiteSample(srcRow[p + 1])).toDouble()
                        local[2] += (dstRow[p + 2] - DenoiseMath.finiteSample(srcRow[p + 2])).toDouble()
                    }
                }
                synchronized(bias) {
                    bias[0] += local[0]
                    bias[1] += local[1]
                    bias[2] += local[2]
                }
            }
            val biasMs = (System.nanoTime() - tBias) / 1_000_000L

            val tBlend = System.nanoTime()
            val pixelCount = w.toDouble() * h.toDouble()
            val shiftR = (bias[0] / pixelCount).toFloat()
            val shiftG = (bias[1] / pixelCount).toFloat()
            val shiftB = (bias[2] / pixelCount).toFloat()
            val lumaStrength = clamped.lumaStrength
            val chromaStrength = clamped.chromaStrength
            val lumaDeltaWeight = lumaStrength - chromaStrength

            runRowChunks(h) { startRow, endRow ->
                val srcRow = FloatArray(w * 3)
                val dstRow = FloatArray(w * 3)
                for (y in startRow until endRow) {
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
            }
            val blendMs = (System.nanoTime() - tBlend) / 1_000_000L

            timing.add("bias", biasMs * 1_000_000L)
            timing.add("blend", blendMs * 1_000_000L)
            PerformanceTiming.log(
                "DENOISE_TIMING ${w}x${h} tiles=$totalTiles gate=${if (guarded) "on" else "off"} " +
                    "fallback=$rejectedTiles fallbackModel=$fallbackTiles modelLoad=${modelLoadMs}ms " +
                    timing.format(),
            )
            progress(1.0)
            dst = null
            return StageResult(outFrame, diagnostics)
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
            runCatching { fallbackLease?.close() }
            lease?.close()
        }
    }

    /** Splits independent rows across up to 4 threads for the final CPU-bound passes. */
    private fun runRowChunks(height: Int, block: (startRow: Int, endRow: Int) -> Unit) {
        forEachRowChunk(height, 4, block)
    }

    /**
     * Clamp for NAFNet's output in shadows. Measured on device, the model is
     * stable for normal scene levels but produces a periodic (pixel-grid aligned)
     * chroma/luma lattice and eventually wild out-of-range values when the
     * log-domain input is low. Its correction is faded out below ~4% of the
     * encoded range and fully trusted above ~16%.
     */
    private fun shadowGain(level: Float): Float = ((level - 0.04f) * (1f / 0.12f)).coerceIn(0f, 1f)

    /**
     * Sanity gate for one tile of model output in the log-normalized [0,1] domain,
     * compared against the encoded input of the same tile. Healthy denoising
     * perturbs pixels by a few percent at most (preview tiles: mean |dy| <= 0.025);
     * a diverging tile drifts far outside the input range, changes levels by more
     * than 5% of the encoded range on average or shifts the tile's tone/colour
     * systematically. Such a tile keeps its source pixels instead.
     */
    private fun tileOutputTrustworthy(
        inputNchw: FloatArray,
        outNchw: FloatArray,
        area: Int,
        strict: Boolean,
    ): Boolean {
        for (c in 0 until 3) {
            val off = c * area
            var inMin = Float.MAX_VALUE
            var inMax = -Float.MAX_VALUE
            for (p in 0 until area) {
                val iv = inputNchw[off + p]
                if (iv < inMin) inMin = iv
                if (iv > inMax) inMax = iv
            }
            val lo = inMin - 0.06f
            val hi = inMax + 0.06f
            var outOfRange = 0
            var absSum = 0.0
            var signedSum = 0.0
            for (p in 0 until area) {
                val v = outNchw[off + p]
                if (!v.isFinite() || v < -0.35f || v > 1.35f) return false
                if (v < lo || v > hi) outOfRange++
                if (strict) {
                    val d = v - inputNchw[off + p]
                    absSum += kotlin.math.abs(d)
                    signedSum += d
                }
            }
            if (outOfRange > area / 50) return false
            if (strict) {
                if (absSum > 0.05 * area) return false
                if (kotlin.math.abs(signedSum) > 0.02 * area) return false
            }
        }
        return true
    }

    /** Lazily resolves the DRUNet fallback used for tiles the fragile primary model fails on. */
    private fun openFallbackModel(
        context: Context,
        resolveModel: (Context, dev.cxo.filmpack.app.models.ModelSpec) -> ResolvedModel?,
    ): ModelLease<DenoiseTileModel>? {
        val spec = ModelStore.specForId(FALLBACK_MODEL_ID) ?: return null
        val resolved = resolveModel(context, spec) ?: return null
        return try {
            acquireModel(context, resolved, spec.channels, FALLBACK_MODEL_ID, mutableListOf())
        } catch (t: Throwable) {
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            Log.w(TAG, "DENOISE_FALLBACK unavailable: ${t.message}")
            null
        }
    }

    private fun acquireModel(
        context: Context,
        resolved: ResolvedModel,
        channels: Int,
        modelId: String,
        diagnostics: MutableList<ExperimentalDiagnosticItem>,
    ): ModelLease<DenoiseTileModel> {
        // SystemProperties.get returns "" (not null) for unset keys; treat blank as default auto.
        val rawBackend = DebugFlags.text("debug.cxo.denoise.backend")?.trim()?.lowercase()
        val backend = if (rawBackend.isNullOrEmpty()) "auto" else rawBackend
        val onnxStamp = runCatching { ModelStore.modelFile(context, resolved).lastModified() }.getOrDefault(0L)
        val ncnnStamp = NcnnBridge.modelPair(context, modelId)?.let { (param, bin) ->
            "${param.lastModified()}:${param.length()}:${bin.lastModified()}:${bin.length()}"
        } ?: "none"
        val qnnStamp = QnnBridge.cacheStamp(context, modelId, channels, resolved)
        val key = "$modelId|backend=$backend|ch=$channels|resolved=$resolved|" +
            "onnx=$onnxStamp|ncnn=$ncnnStamp|qnn=$qnnStamp"
        sessionCache.registerTrim(context)
        return sessionCache.acquire(key) {
            createDenoiseModel(context, resolved, channels, modelId, backend, diagnostics)
        }
    }

    private fun createDenoiseModel(
        context: Context,
        resolved: ResolvedModel,
        channels: Int,
        modelId: String,
        backend: String,
        diagnostics: MutableList<ExperimentalDiagnosticItem>,
    ): DenoiseTileModel {
        // QNN HTP NPU (FP16 pre-compiled context, SM8750) runs ahead of ncnn Vulkan
        // in auto mode; force with debug.cxo.denoise.backend=qnn or ncnn/onnx.
        if (backend == "qnn" || backend == "auto") {
            // Bundled QNN context carries bundled weights: it only serves bundled DRUNet.
            // External DRUNet uses QNN only when imported from our QNN offline zip, which
            // carries its own context binary and matching runtime libs.
            val qnnSkipReason = QnnBridge.unsupportedReason(context, modelId, channels, resolved)
            if (qnnSkipReason == null) {
                try {
                    val model = QnnDenoiseTileModel(context, channels, resolved, modelId)
                    Log.i(TAG, "DENOISE_BACKEND model=$modelId backend=qnn_htp_fp16")
                    return model
                } catch (t: Throwable) {
                    Log.w(TAG, "DENOISE_BACKEND qnn_htp_fp16 failed (${t.message}), trying ncnn/ort")
                    reportFallback(modelId, "qnn_create_failed:${t.message}", diagnostics)
                }
            } else {
                Log.i(TAG, "DENOISE_BACKEND qnn skipped model=$modelId backend=$backend reason=$qnnSkipReason")
                if (backend == "qnn") {
                    reportFallback(modelId, "qnn_unsupported:$qnnSkipReason", diagnostics)
                }
            }
        }
        if (backend != "onnx") {
            val pair = NcnnBridge.modelPair(context, modelId)
            if (pair != null) {
                try {
                    val model = NcnnDenoiseTileModel(
                        pair.first.absolutePath,
                        pair.second.absolutePath,
                        channels,
                        useFp16 = modelId.startsWith("drunet"),
                        shadowGuard = modelId.startsWith("nafnet"),
                    )
                    Log.i(TAG, "DENOISE_BACKEND model=$modelId backend=ncnn_vulkan")
                    return model
                } catch (t: Throwable) {
                    Log.w(TAG, "DENOISE_BACKEND ncnn_vulkan failed (${t.message}), trying ORT CPU")
                    reportFallback(modelId, "ncnn_create_failed:${t.message}", diagnostics)
                }
            } else {
                val reason = if (!NcnnBridge.isAvailable) "ncnn_bridge_unavailable" else "ncnn_assets_missing"
                Log.w(TAG, "DENOISE_BACKEND model=$modelId backend=ort_cpu reason=$reason")
                reportFallback(modelId, reason, diagnostics)
            }
        }
        val model = OrtDenoiseTileModel(ModelStore.modelFile(context, resolved).absolutePath, channels, modelId)
        Log.i(TAG, "DENOISE_BACKEND model=$modelId backend=ort_cpu")
        return model
    }

    private fun reportFallback(
        modelId: String,
        reason: String,
        diagnostics: MutableList<ExperimentalDiagnosticItem>,
    ) {
        synchronized(fallbackReported) {
            if (!fallbackReported.add(modelId)) return
        }
        diagnostics += ExperimentalDiagnostic.emit(
            ExperimentalDiagnosticItem(
                code = DiagnosticCodes.GPU_BACKEND_FALLBACK,
                stage = STAGE_NAME,
                severity = DiagnosticSeverity.WARNING,
                userMessage = "AI 降噪 GPU 后端不可用，已回退 ONNX Runtime CPU（导出可能明显变慢）",
                detail = "model=$modelId reason=$reason",
            ),
        )
    }
}
