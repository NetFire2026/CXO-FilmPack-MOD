package dev.cxo.filmpack.app.superres

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import dev.cxo.filmpack.app.DebugFlags
import dev.cxo.filmpack.app.DiagnosticCodes
import dev.cxo.filmpack.app.DiagnosticSeverity
import dev.cxo.filmpack.app.ExperimentalDiagnostic
import dev.cxo.filmpack.app.ExperimentalDiagnosticItem
import dev.cxo.filmpack.app.ExperimentalLinearFrame
import dev.cxo.filmpack.app.FastKernels
import dev.cxo.filmpack.app.ModelLease
import dev.cxo.filmpack.app.ModelSessionCache
import dev.cxo.filmpack.app.NcnnBridge
import dev.cxo.filmpack.app.OrtProviders
import dev.cxo.filmpack.app.PerformanceTiming
import dev.cxo.filmpack.app.QnnBridge
import dev.cxo.filmpack.app.StageResult
import dev.cxo.filmpack.app.SuperResConfig
import dev.cxo.filmpack.app.forEachRowChunk
import dev.cxo.filmpack.app.models.ModelStore
import dev.cxo.filmpack.app.models.ResolvedModel
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.CancellationException
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * 16-bit linear luminance detail-transfer super-resolution, ported from iOS
 * 1.2.0 `SuperRes.swift` (PurePhoto-SPAN 4x):
 *
 * 1. Splits the linear source into 512px tiles with 16px edge-clamped padding
 *    (step 480) and feeds sRGB-encoded [0,1] pixels to the 4x SPAN model.
 * 2. Converts each tile's 4x RGB output back to linear luminance and stores it
 *    as a perceptual sRGB-encoded L16 buffer at the final target size (bilinear
 *    resample when the 50MP cap / 2x plan is smaller than 4x).
 * 3. Lanczos-upscales the original linear frame as the base and transfers only
 *    the luminance ratio (with black-floor and HDR highlight guards) onto it,
 *    preserving wide-gamut and >1.0 highlights.
 */
internal interface SpanTileModel : Closeable {
    val tileSize: Int
    val pad: Int
    /** Input NCHW [3][tileSize][tileSize], output NCHW [3][4*tile][4*tile]. */
    fun inferX4(inputNchw: FloatBuffer, output: FloatBuffer)
}

internal class OrtSpanTileModel(modelPath: String) : SpanTileModel {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputName: String
    private val outputName: String
    override val tileSize: Int = PurePhotoSpanEngine.TILE
    override val pad: Int = PurePhotoSpanEngine.PAD

    init {
        session = OrtProviders.createSession(env, PurePhotoSpanEngine.MODEL_ID, modelPath, null, 4)
        inputName = session.inputInfo.entries.firstOrNull()?.key
            ?: error("PurePhoto-SPAN ONNX model has no inputs")
        outputName = session.outputNames.firstOrNull()
            ?: error("PurePhoto-SPAN ONNX model has no outputs")
    }

    override fun inferX4(inputNchw: FloatBuffer, output: FloatBuffer) {
        val t = tileSize
        val outT = t * 4
        require(inputNchw.capacity() >= 3 * t * t) { "PurePhoto-SPAN input buffer too small" }
        require(output.capacity() >= 3 * outT * outT) { "PurePhoto-SPAN output buffer too small" }
        inputNchw.position(0)
        OnnxTensor.createTensor(
            env,
            inputNchw,
            longArrayOf(1L, 3L, t.toLong(), t.toLong()),
        ).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                val outTensor = result[outputName].orElse(null) as? OnnxTensor
                    ?: (result[0] as OnnxTensor)
                val shape = outTensor.info.shape
                require(
                    shape.size == 4 &&
                        shape[1] == 3L &&
                        shape[2] == outT.toLong() &&
                        shape[3] == outT.toLong(),
                ) { "Unexpected PurePhoto-SPAN output shape: ${shape.contentToString()}" }
                val src = outTensor.floatBuffer
                src.position(0)
                output.position(0)
                output.put(src)
                output.position(0)
            }
        }
        inputNchw.position(0)
    }

    override fun close() {
        runCatching { session.close() }
    }
}

internal class NcnnSpanTileModel(paramPath: String, binPath: String) : SpanTileModel {
    override val tileSize: Int = PurePhotoSpanEngine.TILE
    override val pad: Int = PurePhotoSpanEngine.PAD
    private val handle: Long = NcnnBridge.create(paramPath, binPath, 8, true, true)

    init {
        check(handle != 0L) { "ncnn PurePhoto-SPAN session unavailable" }
    }

    override fun inferX4(inputNchw: FloatBuffer, output: FloatBuffer) {
        val outT = tileSize * 4
        val rc = NcnnBridge.run(handle, inputNchw, output, tileSize, tileSize, 3, outT, outT, 3)
        check(rc == 0) { "ncnn PurePhoto-SPAN run failed: $rc" }
    }

    override fun close() {
        NcnnBridge.close(handle)
    }
}

internal class QnnSpanTileModel(context: Context) : SpanTileModel {
    override val tileSize: Int = PurePhotoSpanEngine.TILE
    override val pad: Int = PurePhotoSpanEngine.PAD
    private val handle: Long = QnnBridge.create(context, 3, PurePhotoSpanEngine.MODEL_ID)

    init {
        check(handle != 0L) { "QNN PurePhoto-SPAN session unavailable" }
    }

    override fun inferX4(inputNchw: FloatBuffer, output: FloatBuffer) {
        inputNchw.position(0)
        output.position(0)
        val rc = QnnBridge.runBuffer(handle, inputNchw, output)
        check(rc == 0) { "qnn PurePhoto-SPAN run failed: $rc" }
    }

    override fun close() {
        QnnBridge.close(handle)
    }
}

internal object PurePhotoSpanEngine {
    const val MODEL_ID = "purephoto_span_x4"
    const val TILE = 512
    const val PAD = 16
    private const val TAG = "CXOSR"
    private const val DIRECT_LIMIT_BYTES = 64L * 1024L * 1024L

    private val sessionCache = ModelSessionCache<SpanTileModel>("CXOSR")
    private val fallbackReported = HashSet<String>()

    /** sRGB transfer tables indexed by 16-bit code (65536 entries, ~0.5 MB). */
    private object SrgbLut {
        const val SIZE = 65536
        val linearToSrgb = FloatArray(SIZE) { i -> encodeLinear(i / 65535f) }
        val srgbToLinear = FloatArray(SIZE) { i -> decodeSrgb(i / 65535f) }

        fun encodeLinear(c: Float): Float {
            val v = c.coerceIn(0f, 1f)
            return if (v <= 0.0031308f) v * 12.92f
            else (1.055 * Math.pow(v.toDouble(), 1.0 / 2.4) - 0.055).toFloat()
        }

        fun decodeSrgb(c: Float): Float {
            val v = c.coerceIn(0f, 1f)
            return if (v <= 0.04045f) v / 12.92f
            else Math.pow((v.toDouble() + 0.055) / 1.055, 2.4).toFloat()
        }

        fun quantize(v: Float): Int = (v.coerceIn(0f, 1f) * 65535f + 0.5f).toInt().coerceIn(0, SIZE - 1)

        fun linearToSrgbFast(v: Float): Float = linearToSrgb[quantize(v)]

        fun srgbToLinearFast(v: Float): Float = srgbToLinear[quantize(v)]
    }

    /**
     * L16 perceptual luminance buffer: direct memory below 64 MiB, otherwise an
     * unlinked temp-file mapping so 50MP exports never sit on the Java heap.
     */
    private class Luma16Buffer(val width: Int, val height: Int, cacheDir: File?) : Closeable {
        private val bytes = width.toLong() * height.toLong() * 2L
        private val byteBuffer: ByteBuffer
        private var tempFile: File? = null
        val shorts: ShortBuffer

        init {
            if (bytes <= DIRECT_LIMIT_BYTES) {
                byteBuffer = ByteBuffer.allocateDirect(bytes.toInt()).order(ByteOrder.nativeOrder())
            } else {
                val dir = (cacheDir ?: File(System.getProperty("java.io.tmpdir") ?: "/data/local/tmp")).apply {
                    if (!exists()) mkdirs()
                }
                val file = File.createTempFile("cxo-sr-luma-", ".mmap", dir)
                tempFile = file
                var mapped: ByteBuffer? = null
                RandomAccessFile(file, "rw").use { raf ->
                    raf.setLength(bytes)
                    mapped = raf.channel.map(FileChannel.MapMode.READ_WRITE, 0, bytes)
                }
                byteBuffer = requireNotNull(mapped).order(ByteOrder.nativeOrder())
                // Unlink now so the mapping disappears with the process even on crash.
                if (file.delete()) tempFile = null
            }
            shorts = byteBuffer.asShortBuffer()
        }

        fun putRow(x: Int, y: Int, src: ShortArray, srcOffset: Int, count: Int) {
            val dup = shorts.duplicate()
            dup.position(y * width + x)
            dup.put(src, srcOffset, count)
        }

        fun putShort(x: Int, y: Int, value: Int) {
            shorts.put(y * width + x, value.toShort())
        }

        override fun close() {
            releaseDirect(byteBuffer)
            tempFile?.let { f -> runCatching { if (f.exists()) f.delete() } }
            tempFile = null
        }

        private fun releaseDirect(buffer: ByteBuffer) {
            runCatching {
                val cleanerMethod = buffer.javaClass.getMethod("cleaner")
                cleanerMethod.isAccessible = true
                val cleaner = cleanerMethod.invoke(buffer)
                if (cleaner != null) cleaner.javaClass.getMethod("clean").invoke(cleaner)
            }
        }
    }

    /** Retires cached sessions; live leases close on release. */
    fun clearModelCache() = sessionCache.clear()

    fun openModel(
        context: Context,
        resolved: ResolvedModel,
        diagnostics: MutableList<ExperimentalDiagnosticItem>? = null,
    ): SpanTileModel {
        val rawMode = DebugFlags.text("debug.cxo.sr.backend")?.trim()?.lowercase()
        val mode = if (rawMode.isNullOrEmpty()) "auto" else rawMode
        if (mode == "qnn" || mode == "auto") {
            val qnnSkip = QnnBridge.unsupportedReason(context, MODEL_ID, 3)
                ?: if (resolved !is ResolvedModel.BundledAsset) "external_model" else null
            if (qnnSkip == null) {
                try {
                    val model = QnnSpanTileModel(context)
                    Log.i(TAG, "SR_BACKEND model=$MODEL_ID backend=qnn_htp_fp16")
                    return model
                } catch (t: Throwable) {
                    Log.w(TAG, "SR_BACKEND qnn_htp_fp16 failed (${t.message}), trying ncnn/ort")
                    reportFallback("qnn_create_failed:${t.message}", diagnostics)
                }
            } else {
                Log.i(TAG, "SR_BACKEND qnn skipped model=$MODEL_ID backend=$mode reason=$qnnSkip")
                if (mode == "qnn") reportFallback("qnn_unsupported:$qnnSkip", diagnostics)
            }
        }
        if (mode != "onnx") {
            val pair = NcnnBridge.modelPair(context, MODEL_ID)
            if (pair != null) {
                try {
                    val model = NcnnSpanTileModel(pair.first.absolutePath, pair.second.absolutePath)
                    Log.i(TAG, "SR_BACKEND model=$MODEL_ID backend=ncnn_vulkan")
                    return model
                } catch (t: Throwable) {
                    Log.w(TAG, "SR_BACKEND ncnn_vulkan failed (${t.message}), trying ORT CPU")
                    reportFallback("ncnn_create_failed:${t.message}", diagnostics)
                }
            } else {
                val reason = if (!NcnnBridge.isAvailable) "ncnn_bridge_unavailable" else "ncnn_assets_missing"
                Log.w(TAG, "SR_BACKEND model=$MODEL_ID backend=ort_cpu reason=$reason")
                if (mode == "ncnn") {
                    Log.w(TAG, "SR_BACKEND ncnn requested but bridge/assets unavailable (loadError=${NcnnBridge.loadError?.message})")
                }
                reportFallback(reason, diagnostics)
            }
        }
        val modelFile = ModelStore.modelFile(context, resolved)
        val model = OrtSpanTileModel(modelFile.absolutePath)
        Log.i(TAG, "SR_BACKEND model=$MODEL_ID backend=ort_cpu")
        return model
    }

    /**
     * Leases a cached session across exports; keyed by backend override, ORT file
     * timestamp and ncnn asset version. Caller closes the returned lease.
     */
    fun acquireModel(
        context: Context,
        resolved: ResolvedModel,
        diagnostics: MutableList<ExperimentalDiagnosticItem>,
    ): ModelLease<SpanTileModel> {
        val rawMode = DebugFlags.text("debug.cxo.sr.backend")?.trim()?.lowercase()
        val mode = if (rawMode.isNullOrEmpty()) "auto" else rawMode
        val onnxStamp = runCatching { ModelStore.modelFile(context, resolved).lastModified() }.getOrDefault(0L)
        val ncnnStamp = NcnnBridge.modelPair(context, MODEL_ID)?.let { (param, bin) ->
            "${param.lastModified()}:${param.length()}:${bin.lastModified()}:${bin.length()}"
        } ?: "none"
        val key = "$MODEL_ID|backend=$mode|resolved=$resolved|onnx=$onnxStamp|ncnn=$ncnnStamp"
        sessionCache.registerTrim(context)
        return sessionCache.acquire(key) { openModel(context, resolved, diagnostics) }
    }

    private fun reportFallback(
        reason: String,
        diagnostics: MutableList<ExperimentalDiagnosticItem>?,
    ) {
        synchronized(fallbackReported) {
            if (!fallbackReported.add(MODEL_ID)) return
        }
        val item = ExperimentalDiagnostic.emit(
            ExperimentalDiagnosticItem(
                code = DiagnosticCodes.GPU_BACKEND_FALLBACK,
                stage = SuperResEngine.STAGE_NAME,
                severity = DiagnosticSeverity.WARNING,
                userMessage = "AI 超分 GPU 后端不可用，已回退 ONNX Runtime CPU（导出可能明显变慢）",
                detail = "model=$MODEL_ID reason=$reason",
            ),
        )
        diagnostics?.add(item)
    }

    /**
     * Runs the SPAN 4x model over [frame] and writes the detail-transferred output
     * into [plan.outputWidth] x [plan.outputHeight]. The caller owns [model].
     */
    fun apply(
        frame: ExperimentalLinearFrame,
        config: SuperResConfig,
        plan: SuperResPlan,
        model: SpanTileModel,
        cacheDir: File?,
        cancelled: () -> Boolean,
        progress: (Double) -> Unit,
        baseFrame: ExperimentalLinearFrame = frame,
    ): StageResult<ExperimentalLinearFrame> {
        val srcW = frame.width
        val srcH = frame.height
        val outW = plan.outputWidth
        val outH = plan.outputHeight
        val fullW = srcW * 4
        val fullH = srcH * 4
        val detail = config.clamped().detail

        val tile = model.tileSize
        val pad = model.pad
        val outTile = tile * 4
        val area = tile * tile
        val outArea = outTile * outTile
        val step = max(16, tile - pad * 2)
        val cols = (srcW + step - 1) / step
        val rows = (srcH + step - 1) / step
        val totalTiles = max(1, cols * rows)

        val inBuf: FloatBuffer = ByteBuffer.allocateDirect(3 * area * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        val outBuf: FloatBuffer = ByteBuffer.allocateDirect(3 * outArea * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        val tileRgb = FloatArray(area * 3)
        // Converted L16 luminance for the padded 4x tile, reused across tiles so
        // every source sample is converted exactly once instead of up to 4 times
        // by bilinear interpolation (scale~1: ~4x fewer LUT+sRGB conversions).
        val lumaStride = outTile + 2
        val lumaTileCache = ShortArray(lumaStride * lumaStride)
        val directScale = outW == fullW && outH == fullH
        val scaleX = outW.toDouble() / fullW.toDouble()
        val scaleY = outH.toDouble() / fullH.toDouble()
        val originLocalX = pad * 4 - 1
        val originLocalY = pad * 4 - 1

        val nativeKernels = FastKernels.available
        val timing = PerformanceTiming.Accumulator()
        var luma: Luma16Buffer? = null
        try {
            val tLumaAlloc = System.nanoTime()
            val lumaBuf = Luma16Buffer(outW, outH, cacheDir)
            luma = lumaBuf
            timing.add("alloc", System.nanoTime() - tLumaAlloc)
            var done = 0
            for (ty in 0 until rows) {
                val coreY0 = ty * step
                val coreY1 = min(srcH, coreY0 + step)
                val inY0 = coreY0 - pad
                for (tx in 0 until cols) {
                    if (cancelled()) throw CancellationException("AI 超分已取消")
                    val coreX0 = tx * step
                    val coreX1 = min(srcW, coreX0 + step)
                    val inX0 = coreX0 - pad

                    // 1. Edge-clamped tile -> sRGB NCHW input.
                    val tIn = System.nanoTime()
                    frame.readTile(inX0, inY0, tile, tile, tileRgb)
                    val preppedNatively = nativeKernels &&
                        FastKernels.spanPrep(tileRgb, inBuf, SrgbLut.linearToSrgb, area)
                    if (!preppedNatively) {
                        inBuf.position(0)
                        for (p in 0 until area) {
                            val s = p * 3
                            inBuf.put(p, SrgbLut.linearToSrgbFast(tileRgb[s]))
                            inBuf.put(area + p, SrgbLut.linearToSrgbFast(tileRgb[s + 1]))
                            inBuf.put(2 * area + p, SrgbLut.linearToSrgbFast(tileRgb[s + 2]))
                        }
                    }
                    timing.add("prep", System.nanoTime() - tIn)

                    // 2. 4x inference.
                    val tInfer = System.nanoTime()
                    model.inferX4(inBuf, outBuf)
                    timing.add("infer", System.nanoTime() - tInfer)

                    // 3+4. Convert the padded 4x tile's L16 luminance once, then
                    // target-driven bilinear downsample from that plane (identical
                    // samples, no repeated sRGB->linear->L16 conversion).
                    val tLuma = System.nanoTime()
                    val coreOutW = (coreX1 - coreX0) * 4
                    val coreOutH = (coreY1 - coreY0) * 4
                    val gx0 = coreX0 * 4
                    val gy0 = coreY0 * 4
                    val lumaH = coreOutH + 2
                    val lumaW = coreOutW + 2
                    var lumaNatively = false
                    if (nativeKernels) {
                        lumaNatively = FastKernels.spanLumaTile(
                            outBuf, lumaTileCache, outArea, lumaStride, originLocalX, originLocalY,
                            lumaW, lumaH, outTile, SrgbLut.srgbToLinear, SrgbLut.linearToSrgb,
                        )
                        if (lumaNatively) {
                            lumaNatively = if (directScale) {
                                FastKernels.spanLumaBlit(
                                    lumaTileCache, lumaStride, lumaBuf.shorts, outW,
                                    coreOutW, coreOutH, gx0, gy0, 1.0, 1.0, 0, 0, 0, 0, true,
                                )
                            } else {
                                val txStart = if (gx0 == 0) 0 else max(0, ceil((gx0 + 0.5) * scaleX - 0.5).toInt())
                                val txEnd = min(outW, ceil((gx0 + coreOutW + 0.5) * scaleX - 0.5).toInt())
                                val tyStart = if (gy0 == 0) 0 else max(0, ceil((gy0 + 0.5) * scaleY - 0.5).toInt())
                                val tyEnd = min(outH, ceil((gy0 + coreOutH + 0.5) * scaleY - 0.5).toInt())
                                FastKernels.spanLumaBlit(
                                    lumaTileCache, lumaStride, lumaBuf.shorts, outW,
                                    coreOutW, coreOutH, gx0, gy0, scaleX, scaleY,
                                    txStart, txEnd, tyStart, tyEnd, false,
                                )
                            }
                        }
                    }
                    if (!lumaNatively) {
                        for (ly in 0 until lumaH) {
                            val rowBase = (originLocalY + ly) * outTile
                            val dstRow = ly * lumaStride
                            for (lx in 0 until lumaW) {
                                lumaTileCache[dstRow + lx] = luma16At(
                                    outBuf, rowBase + originLocalX + lx, outArea,
                                ).toShort()
                            }
                        }
                        if (directScale) {
                            for (yy in gy0 until gy0 + coreOutH) {
                                val srcRow = (yy - gy0 + 1) * lumaStride
                                for (xx in gx0 until gx0 + coreOutW) {
                                    lumaBuf.putShort(xx, yy, lumaTileCache[srcRow + (xx - gx0 + 1)].toInt() and 0xFFFF)
                                }
                            }
                        } else {
                            val txStart = if (gx0 == 0) 0 else max(0, ceil((gx0 + 0.5) * scaleX - 0.5).toInt())
                            val txEnd = min(outW, ceil((gx0 + coreOutW + 0.5) * scaleX - 0.5).toInt())
                            val tyStart = if (gy0 == 0) 0 else max(0, ceil((gy0 + 0.5) * scaleY - 0.5).toInt())
                            val tyEnd = min(outH, ceil((gy0 + coreOutH + 0.5) * scaleY - 0.5).toInt())
                            val maxY = (coreOutH + 1).toFloat()
                            val maxX = (coreOutW + 1).toFloat()
                            for (yy in tyStart until tyEnd) {
                                val sy = ((yy + 0.5) / scaleY - 0.5 - gy0 + 1.0).toFloat().coerceIn(0f, maxY)
                                val y0 = floor(sy.toDouble()).toInt().coerceIn(0, coreOutH + 1)
                                val y1 = min(coreOutH + 1, y0 + 1)
                                val fy = sy - y0
                                val ly0 = y0 * lumaStride
                                val ly1 = y1 * lumaStride
                                for (xx in txStart until txEnd) {
                                    val sx = ((xx + 0.5) / scaleX - 0.5 - gx0 + 1.0).toFloat().coerceIn(0f, maxX)
                                    val x0 = floor(sx.toDouble()).toInt().coerceIn(0, coreOutW + 1)
                                    val x1 = min(coreOutW + 1, x0 + 1)
                                    val fx = sx - x0
                                    val v00 = lumaTileCache[ly0 + x0].toInt() and 0xFFFF
                                    val v10 = lumaTileCache[ly0 + x1].toInt() and 0xFFFF
                                    val v01 = lumaTileCache[ly1 + x0].toInt() and 0xFFFF
                                    val v11 = lumaTileCache[ly1 + x1].toInt() and 0xFFFF
                                    val top = v00 + (v10 - v00) * fx
                                    val bot = v01 + (v11 - v01) * fx
                                    val v = (top + (bot - top) * fy + 0.5f).toInt().coerceIn(0, 65535)
                                    lumaBuf.putShort(xx, yy, v)
                                }
                            }
                        }
                    }
                    timing.add("luma", System.nanoTime() - tLuma)
                    done++
                    progress(done.toDouble() / totalTiles * 0.78)
                }
            }

            // 5. Linear base upscale, then luminance detail transfer.
            progress(0.80)
            val tBase = System.nanoTime()
            val base = Lanczos3Resampler.resize(baseFrame, outW, outH, cacheDir, cancelled)
            timing.add("lanczos", System.nanoTime() - tBase)
            try {
                progress(0.88)
                val tBlend = System.nanoTime()
                val lumaShorts = lumaBuf.shorts
                val k = detail.coerceIn(0f, 1f)
                val srgbToLinear = SrgbLut.srgbToLinear
                // Rows are pure functions of base row + luminance row, so the
                // detail transfer is split across workers; each worker streams
                // its own row buffer into disjoint frame rows.
                forEachRowChunk(outH) { startRow, endRow ->
                    val row = FloatArray(outW * 3)
                    for (y in startRow until endRow) {
                        if (cancelled()) throw CancellationException("AI 超分已取消")
                        base.readRow(y, row)
                        val lumaBase = y * outW
                        for (x in 0 until outW) {
                            val p = x * 3
                            val lr = row[p]
                            val lg = row[p + 1]
                            val lb = row[p + 2]
                            val baseY = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb
                            if (!baseY.isFinite() || baseY <= 1e-4f) continue
                            val code = lumaShorts.get(lumaBase + x).toInt() and 0xFFFF
                            val srLinY = srgbToLinear[code]
                            val blackGuard = smoothstep(0.0005f, 0.005f, baseY)
                            val hdrGuard = 1f - smoothstep(0.88f, 1.12f, baseY)
                            val eff = k * blackGuard * hdrGuard
                            if (eff <= 1e-6f) continue
                            val ratio = (srLinY / baseY).coerceIn(0.35f, 2.80f)
                            val gain = 1f + (ratio - 1f) * eff
                            // The Android display/output colour pipeline requires the
                            // working frame to stay inside [0,1] (same contract as the
                            // legacy engine's final clamp), so clamp the gained RGB.
                            row[p] = (lr * gain).coerceIn(0f, 1f)
                            row[p + 1] = (lg * gain).coerceIn(0f, 1f)
                            row[p + 2] = (lb * gain).coerceIn(0f, 1f)
                        }
                        base.writeRow(y, row)
                    }
                }
                timing.add("blend", System.nanoTime() - tBlend)
                PerformanceTiming.log(
                    "SR_TIMING in=${srcW}x${srcH} baseIn=${baseFrame.width}x${baseFrame.height} " +
                        "out=${outW}x${outH} tiles=$totalTiles directScale=$directScale ${timing.format()}",
                )
                progress(1.0)
                return StageResult(base)
            } catch (t: Throwable) {
                runCatching { base.close() }
                throw t
            }
        } finally {
            runCatching { luma?.close() }
        }
    }

    /** Perceptual sRGB-encoded L16 luminance of one 4x tile pixel. */
    private fun luma16At(buf: FloatBuffer, p: Int, outArea: Int): Int {
        val r = SrgbLut.srgbToLinear[SrgbLut.quantize(buf.get(p))]
        val g = SrgbLut.srgbToLinear[SrgbLut.quantize(buf.get(outArea + p))]
        val b = SrgbLut.srgbToLinear[SrgbLut.quantize(buf.get(2 * outArea + p))]
        val linY = 0.2126f * r + 0.7152f * g + 0.0722f * b
        val encY = SrgbLut.linearToSrgbFast(linY)
        return (encY * 65535f + 0.5f).toInt().coerceIn(0, 65535)
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / max(1e-6f, edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
