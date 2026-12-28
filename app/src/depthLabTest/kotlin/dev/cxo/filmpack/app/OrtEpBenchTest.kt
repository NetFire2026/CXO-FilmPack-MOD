package dev.cxo.filmpack.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import ai.onnxruntime.providers.NNAPIFlags
import android.os.SystemClock
import android.test.AndroidTestCase
import android.util.Log
import dev.cxo.filmpack.app.denoise.DenoiseEngine
import dev.cxo.filmpack.app.models.ModelStore
import dev.cxo.filmpack.app.superres.SuperResEngine
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.EnumSet

/**
 * On-device ONNX Runtime execution-provider benchmark for the depthLab models.
 * Logs one CXOORT line per (model, EP): session-create ms, ms/run, and the max
 * absolute difference against the CPU (4 threads) output for the same input.
 */
class OrtEpBenchTest : AndroidTestCase() {
    private val tag = "CXOORT"

    private data class Ep(val name: String, val configure: (OrtSession.SessionOptions) -> Unit)

    private fun eps(): List<Ep> = listOf(
        Ep("cpu4") { it.setIntraOpNumThreads(4) },
        Ep("cpu8") { it.setIntraOpNumThreads(8) },
        Ep("xnnpack4") { it.addXnnpack(mapOf("intra_op_num_threads" to "4")) },
        Ep("xnnpack8") { it.addXnnpack(mapOf("intra_op_num_threads" to "8")); it.setIntraOpNumThreads(8) },
        Ep("nnapi") { it.addNnapi() },
    )

    fun testExecutionProviders() {
        val env = OrtEnvironment.getEnvironment()
        val selected = listOf("sr_x2_512.onnx", "drunet_rgb_512.onnx")
        val selectedEps = eps().filter { it.name in setOf("cpu8", "xnnpack8") }
        Log.i(tag, "BEGIN eps=${selectedEps.map { it.name }} models=$selected")
        for (model in selected) {
            val bytes = context.assets.open(model).use { it.readBytes() }
            Log.i(tag, "MODEL $model bytes=${bytes.size}")
            var cpuOut: FloatArray? = null
            for (ep in selectedEps) {
                if (ep.name == "nnapi" && model.startsWith("drunet")) continue
                val opts = OrtSession.SessionOptions()
                val c0 = SystemClock.elapsedRealtime()
                try {
                    ep.configure(opts)
                    env.createSession(bytes, opts).use { session ->
                        val createMs = SystemClock.elapsedRealtime() - c0
                        val inEntry = session.inputInfo.entries.first()
                        val info = inEntry.value.info as TensorInfo
                        val shape = info.shape
                        val dims = LongArray(shape.size) { if (shape[it] > 0) shape[it] else 1L }
                        var count = 1L
                        for (d in dims) count *= d
                        val data = FloatArray(count.toInt()) { ((it % 251) - 125) / 250f }
                        fun runOnce(): Pair<FloatArray, Long> {
                            OnnxTensor.createTensor(env, FloatBuffer.wrap(data), dims).use { tensor ->
                                val t0 = System.nanoTime()
                                session.run(mapOf(inEntry.key to tensor)).use { result ->
                                    val out = result[0] as OnnxTensor
                                    var outCount = 1L
                                    for (d in out.info.shape) outCount *= d
                                    val buf = FloatArray(outCount.toInt())
                                    out.floatBuffer.get(buf)
                                    return buf to (System.nanoTime() - t0)
                                }
                            }
                        }
                        runOnce()
                        val runs = (0 until 3).map { runOnce() }
                        val ms = runs.map { it.second / 1_000_000.0 }
                        val out = runs.last().first
                        if (ep.name == "cpu4") cpuOut = out
                        val ref = cpuOut
                        val diff = if (ref != null && ref.size == out.size) {
                            var m = 0f
                            for (i in ref.indices) {
                                val d = kotlin.math.abs(ref[i] - out[i])
                                if (d.isNaN()) { m = Float.NaN; break }
                                if (d > m) m = d
                            }
                            m
                        } else Float.NaN
                        Log.i(tag, "RESULT model=$model ep=${ep.name} in=${dims.contentToString()} " +
                            "createMs=$createMs runMs=${ms.joinToString(",") { "%.1f".format(java.util.Locale.US, it) }} " +
                            "maxDiff=${"%.5f".format(java.util.Locale.US, diff)}")
                    }
                } catch (t: Throwable) {
                    Log.w(tag, "FAIL model=$model ep=${ep.name} afterMs=${SystemClock.elapsedRealtime() - c0} " +
                        "${t.javaClass.simpleName}: ${t.message}")
                } finally {
                    opts.close()
                }
            }
        }
        Log.i(tag, "END")
    }

    private data class ParallelConfig(val name: String, val sessions: Int, val mode: String, val threads: Int)

    private fun sessionOptions(mode: String, threads: Int): OrtSession.SessionOptions {
        val opts = OrtSession.SessionOptions()
        if (mode == "xnnpack") {
            opts.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
            opts.setIntraOpNumThreads(threads)
        } else {
            opts.setIntraOpNumThreads(threads)
        }
        return opts
    }

    private fun copyAssetToFile(asset: String): File {
        val out = File(context.cacheDir, "bench-$asset")
        if (!out.exists() || out.length() == 0L) {
            context.assets.open(asset).use { ins -> out.outputStream().use { os -> ins.copyTo(os, 1 shl 20) } }
        }
        return out
    }

    private fun copyAssetIfPresent(asset: String): File? =
        if (runCatching { context.assets.open(asset).close() }.isSuccess) copyAssetToFile(asset) else null

    /** Wall-clock throughput of N concurrent sessions × T threads vs 1 session × 8 threads. */
    fun testParallelTileThroughput() {
        Log.i(tag, "PAR_BEGIN cores=${Runtime.getRuntime().availableProcessors()}")
        val cases = listOf(
            Triple("sr_x2_512.onnx", 3, 12),
        )
        for ((asset, inCh, outCh) in cases) {
            val file = copyAssetToFile(asset)
            val configs = if (asset.startsWith("sr_")) listOf(
                ParallelConfig("seq_xnn8", 1, "xnnpack", 8),
                ParallelConfig("par2_xnn4", 2, "xnnpack", 4),
                ParallelConfig("par4_xnn2", 4, "xnnpack", 2),
            ) else listOf(
                ParallelConfig("seq_cpu8", 1, "cpu", 8),
                ParallelConfig("par2_cpu4", 2, "cpu", 4),
                ParallelConfig("par4_cpu2", 4, "cpu", 2),
            )
            for (cfg in configs) {
                val env = OrtEnvironment.getEnvironment()
                val c0 = SystemClock.elapsedRealtime()
                val sessions = ArrayList<OrtSession>()
                var inputName = ""
                try {
                    for (i in 0 until cfg.sessions) {
                        val opts = sessionOptions(cfg.mode, cfg.threads)
                        val s = env.createSession(file.absolutePath, opts)
                        opts.close()
                        if (i == 0) inputName = s.inputInfo.entries.first().key
                        sessions.add(s)
                    }
                    val createMs = SystemClock.elapsedRealtime() - c0
                    val area = 512 * 512
                    val pool = Executors.newFixedThreadPool(cfg.sessions)
                    fun wave(): Long {
                        val t0 = System.nanoTime()
                        val tasks = (0 until cfg.sessions).map { idx ->
                            Callable {
                                val data = FloatArray(area * inCh) { ((it + idx * 17) % 251) / 250f }
                                OnnxTensor.createTensor(env, FloatBuffer.wrap(data),
                                    longArrayOf(1, inCh.toLong(), 512L, 512L)).use { tensor ->
                                    sessions[idx].run(mapOf(inputName to tensor)).use { result ->
                                        val out = result[0] as OnnxTensor
                                        var count = 1L
                                        for (d in out.info.shape) count *= d
                                        check(count == (outCh * area).toLong()) { "bad out shape" }
                                        val buf = FloatArray(count.toInt())
                                        out.floatBuffer.get(buf)
                                    }
                                }
                            }
                        }
                        pool.invokeAll(tasks).forEach { it.get() }
                        return (System.nanoTime() - t0) / 1_000_000L
                    }
                    val warmMs = wave()
                    val runMs = wave()
                    pool.shutdownNow()
                    Log.i(tag, "PAR_RESULT model=$asset cfg=${cfg.name} createMs=$createMs " +
                        "warmMs=$warmMs waveMs=$runMs perTileMs=${runMs / cfg.sessions} " +
                        "totalWorkTiles=${cfg.sessions}")
                } catch (t: Throwable) {
                    Log.w(tag, "PAR_FAIL model=$asset cfg=${cfg.name} ${t.javaClass.simpleName}: ${t.message}")
                } finally {
                    sessions.forEach { runCatching { it.close() } }
                }
            }
        }
        Log.i(tag, "PAR_END")
    }

    /** NNAPI flag variants (HTP/NPU on Snapdragon) for denoise and super-resolution models. */
    fun testNnapiVariants() {
        Log.i(tag, "NNAPI_BEGIN")
        val env = OrtEnvironment.getEnvironment()
        val cases = listOf(
            Triple("drunet_rgb_512.onnx", 4, 3),
            Triple("sr_x2_512.onnx", 3, 12),
        )
        for ((asset, inCh, outCh) in cases) {
            val file = copyAssetToFile(asset)
            val area = 512 * 512
            val data = FloatArray(area * inCh) { (it % 251) / 250f }
            fun runOne(opts: OrtSession.SessionOptions, label: String, c0: Long, ref: FloatArray?): FloatArray? {
                return try {
                    env.createSession(file.absolutePath, opts).use { session ->
                        val createMs = SystemClock.elapsedRealtime() - c0
                        val inputName = session.inputInfo.entries.first().key
                        val t0 = System.nanoTime()
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(data),
                            longArrayOf(1, inCh.toLong(), 512L, 512L)).use { tensor ->
                            session.run(mapOf(inputName to tensor)).use { result ->
                                val out = result[0] as OnnxTensor
                                var count = 1L
                                for (d in out.info.shape) count *= d
                                check(count == (outCh * area).toLong()) { "bad out shape" }
                                val buf = FloatArray(count.toInt())
                                out.floatBuffer.get(buf)
                                val runMs = (System.nanoTime() - t0) / 1_000_000L
                                var maxDiff = Float.NaN
                                if (ref != null) {
                                    var m = 0f
                                    for (i in ref.indices) {
                                        val d = kotlin.math.abs(ref[i] - buf[i])
                                        if (d.isNaN()) { m = Float.NaN; break }
                                        if (d > m) m = d
                                    }
                                    maxDiff = m
                                }
                                Log.i(tag, "NNAPI_RESULT model=$asset cfg=$label createMs=$createMs runMs=$runMs maxDiff=$maxDiff")
                                buf
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(tag, "NNAPI_FAIL model=$asset cfg=$label afterMs=${SystemClock.elapsedRealtime() - c0} " +
                        "${t.javaClass.simpleName}: ${t.message}")
                    null
                } finally {
                    opts.close()
                }
            }
            val cpuOpts = OrtSession.SessionOptions().apply { setIntraOpNumThreads(8) }
            val ref = runOne(cpuOpts, "cpu8_ref", SystemClock.elapsedRealtime(), null)
            val combos = listOf(
                "nnapi" to null,
                "nnapi_fp16" to EnumSet.of(NNAPIFlags.USE_FP16),
                "nnapi_fp16_nchw" to EnumSet.of(NNAPIFlags.USE_FP16, NNAPIFlags.USE_NCHW),
                "nnapi_fp16_nocpu" to EnumSet.of(NNAPIFlags.USE_FP16, NNAPIFlags.CPU_DISABLED),
            )
            for ((label, flags) in combos) {
                val opts = OrtSession.SessionOptions()
                if (flags == null) opts.addNnapi() else opts.addNnapi(flags)
                runOne(opts, label, SystemClock.elapsedRealtime(), ref)
            }
        }
        Log.i(tag, "NNAPI_END")
    }

    /** Tile timings for PurePhoto-SPAN 4x / RealPLSKR 4x (dynamic input) and NAFNet denoise. */
    fun testExtraModels() {
        Log.i(tag, "EXTRA_BEGIN")
        val env = OrtEnvironment.getEnvironment()
        data class Case(val asset: String, val tile: Int, val mode: String, val threads: Int, val inCh: Int)
        val cases = listOf(
            Case("nafnet_rgb_512.onnx", 512, "cpu", 8, 3),
            Case("nafnet_rgb_512.onnx", 512, "xnnpack", 8, 3),
            Case("purephoto_span_x4.onnx", 512, "cpu", 8, 3),
            Case("purephoto_span_x4.onnx", 384, "cpu", 8, 3),
            Case("purephoto_span_x4.onnx", 256, "cpu", 8, 3),
            Case("purephoto_span_x4.onnx", 512, "xnnpack", 8, 3),
            Case("purephoto_realplksr_x4.onnx", 256, "cpu", 8, 3),
            Case("purephoto_realplksr_x4.onnx", 384, "cpu", 8, 3),
        )
        for (c in cases) {
            // Optional models (e.g. NAFNet, shipped as an offline package) are skipped
            // when the asset is not bundled in this build.
            if (runCatching { context.assets.open(c.asset).close() }.isFailure) {
                Log.i(tag, "EXTRA_SKIP ${c.asset} (not bundled)")
                continue
            }
            val file = copyAssetToFile(c.asset)
            val t = c.tile
            val area = t * t
            val data = FloatArray(area * c.inCh) { (it % 251) / 250f }
            val opts = sessionOptions(c.mode, c.threads)
            val c0 = SystemClock.elapsedRealtime()
            try {
                env.createSession(file.absolutePath, opts).use { session ->
                    val createMs = SystemClock.elapsedRealtime() - c0
                    val inputName = session.inputInfo.entries.first().key
                    fun runOnce(): Pair<Long, LongArray> {
                        val t0 = System.nanoTime()
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(data),
                            longArrayOf(1, c.inCh.toLong(), t.toLong(), t.toLong())).use { tensor ->
                            session.run(mapOf(inputName to tensor)).use { result ->
                                val out = result[0] as OnnxTensor
                                val shape = out.info.shape
                                var count = 1L
                                for (d in shape) count *= d
                                val fb = out.floatBuffer
                                val sample = longArrayOf(count, fb.get(0).toRawBits().toLong(),
                                    fb.get((count / 2).toInt()).toRawBits().toLong())
                                return ((System.nanoTime() - t0) / 1_000_000L) to sample
                            }
                        }
                    }
                    val warm = runOnce()
                    val run = runOnce()
                    Log.i(tag, "EXTRA_RESULT model=${c.asset} tile=$t mode=${c.mode}${c.threads} " +
                        "createMs=$createMs warmMs=${warm.first} runMs=${run.first} " +
                        "outCount=${run.second[0]} s0=${java.lang.Float.intBitsToFloat(run.second[1].toInt())} " +
                        "s1=${java.lang.Float.intBitsToFloat(run.second[2].toInt())}")
                }
            } catch (th: Throwable) {
                Log.w(tag, "EXTRA_FAIL model=${c.asset} tile=$t mode=${c.mode}${c.threads} afterMs=${SystemClock.elapsedRealtime() - c0} " +
                    "${th.javaClass.simpleName}: ${th.message}")
            } finally {
                opts.close()
            }
        }
        Log.i(tag, "EXTRA_END")
    }

    /** ncnn Vulkan GPU bridge vs ORT CPU: correctness sample and tile timing. */
    fun testNcnnVulkan() {
        Log.i(tag, "NCNN_BEGIN available=${NcnnBridge.isAvailable} loadError=${NcnnBridge.loadError?.message}")
        val env = OrtEnvironment.getEnvironment()
        data class Case(val name: String, val inCh: Int, val outCh: Int, val voxelScale: Int)
        val cases = listOf(
            Case("purephoto_span_x4", 3, 3, 4),
            Case("drunet_rgb_512", 4, 3, 1),
            Case("nafnet_rgb_512", 3, 3, 1),
        )
        for (c in cases) {
            val param = copyAssetIfPresent("${c.name}.ncnn.param")
            val bin = copyAssetIfPresent("${c.name}.ncnn.bin")
            if (param == null || bin == null) {
                Log.i(tag, "NCNN_SKIP ${c.name} (not bundled)")
                continue
            }
            val inW = 512
            val inH = 512
            val outW = inW * c.voxelScale
            val outH = inH * c.voxelScale
            val inCount = inW * inH * c.inCh
            val outCount = outW * outH * c.outCh
            // Deterministic input in [0, 1]; DRUNet channel 4 carries sigma = 0.5.
            val inData = FloatArray(inCount) { idx ->
                val cIdx = idx / (inW * inH)
                if (c.name == "drunet_rgb_512" && cIdx == 3) 0.5f else ((idx % 251) / 250f)
            }
            val sampleStep = maxOf(1, outCount / 20000)
            val sampleIndices = ArrayList<Int>()
            var si = 0
            while (si < outCount) {
                sampleIndices.add(si)
                si += sampleStep
            }
            var refSamples: FloatArray? = null
            var ortMs = -1L
            try {
                val ortOpts = OrtSession.SessionOptions().apply { setIntraOpNumThreads(8) }
                env.createSession(copyAssetToFile("${c.name}.onnx").absolutePath, ortOpts).use { s ->
                    val inputName = s.inputInfo.entries.first().key
                    val t0 = System.nanoTime()
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(inData),
                        longArrayOf(1, c.inCh.toLong(), inH.toLong(), inW.toLong())).use { tensor ->
                        s.run(mapOf(inputName to tensor)).use { result ->
                            val out = result[0] as OnnxTensor
                            val fb = out.floatBuffer
                            val arr = FloatArray(sampleIndices.size)
                            for (k in sampleIndices.indices) arr[k] = fb.get(sampleIndices[k])
                            refSamples = arr
                            ortMs = (System.nanoTime() - t0) / 1_000_000L
                        }
                    }
                }
                ortOpts.close()
            } catch (t: Throwable) {
                Log.w(tag, "NCNN_ORT_REF_FAIL model=${c.name} ${t.javaClass.simpleName}: ${t.message}")
            }
            val c0 = SystemClock.elapsedRealtime()
            val handle = NcnnBridge.create(param.absolutePath, bin.absolutePath, 8, true, true)
            val createMs = SystemClock.elapsedRealtime() - c0
            if (handle == 0L) {
                Log.w(tag, "NCNN_FAIL model=${c.name} create handle=0 createMs=$createMs")
                continue
            }
            try {
                val inBuf: FloatBuffer = ByteBuffer.allocateDirect(inCount * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer()
                inBuf.put(inData).position(0)
                val outBuf: FloatBuffer = ByteBuffer.allocateDirect(outCount * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer()
                val t0 = System.nanoTime()
                val retWarm = NcnnBridge.run(handle, inBuf, outBuf, inW, inH, c.inCh, outW, outH, c.outCh)
                val warmMs = (System.nanoTime() - t0) / 1_000_000L
                if (retWarm != 0) {
                    Log.w(tag, "NCNN_FAIL model=${c.name} warm ret=$retWarm createMs=$createMs")
                    continue
                }
                val t1 = System.nanoTime()
                val retRun = NcnnBridge.run(handle, inBuf, outBuf, inW, inH, c.inCh, outW, outH, c.outCh)
                val runMs = (System.nanoTime() - t1) / 1_000_000L
                if (retRun != 0) {
                    Log.w(tag, "NCNN_FAIL model=${c.name} run ret=$retRun createMs=$createMs warmMs=$warmMs")
                    continue
                }
                var maxDiff = Float.NaN
                var meanAbs = Float.NaN
                val ref = refSamples
                if (ref != null) {
                    var m = 0f
                    var sum = 0.0
                    var n = 0
                    for (k in sampleIndices.indices) {
                        val d = kotlin.math.abs(ref[k] - outBuf.get(sampleIndices[k]))
                        if (d.isNaN()) { m = Float.NaN; break }
                        if (d > m) m = d
                        sum += d
                        n++
                    }
                    if (!m.isNaN() && n > 0) {
                        maxDiff = m
                        meanAbs = (sum / n).toFloat()
                    }
                }
                Log.i(tag, "NCNN_RESULT model=${c.name} ortCpuMs=$ortMs createMs=$createMs " +
                    "warmMs=$warmMs runMs=$runMs out=${outW}x${outH} sampleMaxDiff=$maxDiff sampleMeanAbs=$meanAbs " +
                    "out0=${outBuf.get(0)} outMid=${outBuf.get(outCount / 2)}")
            } finally {
                NcnnBridge.close(handle)
            }
        }
        Log.i(tag, "NCNN_END")
    }
    /** End-to-end engine checks: PurePhoto-SPAN (ncnn Vulkan path) and GPU DRUNet. */
    fun testSpanAndDenoiseEngines() {
        Log.i(tag, "ENGINE_BEGIN")
        val ctx = context
        ExperimentalLinearFrame(900, 600, channels = 3, cacheDir = ctx.cacheDir).use { frame ->
            val row = FloatArray(900 * 3)
            for (y in 0 until 600) {
                for (x in 0 until 900) {
                    val p = x * 3
                    row[p] = 0.05f + 0.25f * x / 900f
                    row[p + 1] = 0.08f + 0.30f * y / 600f
                    row[p + 2] = 0.12f
                }
                frame.writeRow(y, row)
            }
            val t0 = SystemClock.elapsedRealtime()
            val res = SuperResEngine.apply(
                context = ctx,
                frame = frame,
                config = SuperResConfig(enabled = true, detail = 0.75f),
                interactive = false,
                cacheDir = ctx.cacheDir,
            )
            val ms = SystemClock.elapsedRealtime() - t0
            res.value.use { out ->
                val px = FloatArray(3)
                out.getPixel(1800, 1200, px)
                Log.i(tag, "ENGINE_SR in=900x600 out=${out.width}x${out.height} ms=$ms " +
                    "diags=${res.diagnostics.map { it.code }} center=${px.contentToString()}")
                check(out.width == 3600 && out.height == 2400)
                check(px.all { it.isFinite() && it >= 0f })
            }
        }
        ExperimentalLinearFrame(2000, 1600, channels = 3, cacheDir = ctx.cacheDir).use { frame ->
            frame.fill(0.18f)
            val t0 = SystemClock.elapsedRealtime()
            val res = SuperResEngine.apply(
                context = ctx,
                frame = frame,
                config = SuperResConfig(enabled = true, detail = 0.5f),
                interactive = false,
                cacheDir = ctx.cacheDir,
            )
            val ms = SystemClock.elapsedRealtime() - t0
            res.value.use { out ->
                val px = FloatArray(3)
                out.getPixel(2000, 1600, px)
                Log.i(tag, "ENGINE_SR in=2000x1600 out=${out.width}x${out.height} ms=$ms " +
                    "diags=${res.diagnostics.map { it.code }} center=${px.contentToString()}")
                check(out.width == 4000 && out.height == 3200)
                check(px.all { it.isFinite() })
            }
        }
        for (denoiseModel in listOf(DenoiseModel.DRUNET, DenoiseModel.NAFNET)) {
            // NAFNet is an optional import (offline package); skip when not installed.
            if (ModelStore.resolve(ctx, requireNotNull(ModelStore.specForId(denoiseModel.id))) == null) {
                Log.i(tag, "ENGINE_DENOISE_SKIP model=$denoiseModel (not installed)")
                continue
            }
            ExperimentalLinearFrame(1024, 1024, channels = 3, cacheDir = ctx.cacheDir).use { frame ->
                frame.fill(0.2f)
                val t0 = SystemClock.elapsedRealtime()
                val res = DenoiseEngine.apply(
                    context = ctx,
                    frame = frame,
                    config = DenoiseConfig(
                        enabled = true,
                        model = denoiseModel,
                        lumaStrength = 0.35f,
                        chromaStrength = 0.85f,
                    ),
                    isCameraBayerRaw = true,
                    interactive = false,
                    iso = 800f,
                    cacheDir = ctx.cacheDir,
                )
                val ms = SystemClock.elapsedRealtime() - t0
                res.value.use { out ->
                    val px = FloatArray(3)
                    out.getPixel(512, 512, px)
                    Log.i(tag, "ENGINE_DENOISE model=$denoiseModel in=1024x1024 out=${out.width}x${out.height} ms=$ms " +
                        "diags=${res.diagnostics.map { it.code }} center=${px.contentToString()}")
                    check(out.width == 1024 && out.height == 1024)
                    check(px.all { it.isFinite() })
                }
            }
        }
        Log.i(tag, "ENGINE_END")
    }
    /** DRUNet ncnn Vulkan: larger dynamic tile and two concurrent handles. */
    fun testNcnnTileSizes() {
        Log.i(tag, "TILES_BEGIN")
        val param = copyAssetToFile("drunet_rgb_512.ncnn.param")
        val bin = copyAssetToFile("drunet_rgb_512.ncnn.bin")
        fun buf(count: Int): FloatBuffer =
            ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val h1 = NcnnBridge.create(param.absolutePath, bin.absolutePath, 8, true, true)
        if (h1 == 0L) { Log.w(tag, "TILES_FAIL create=0"); return }
        try {
            fun runAt(tile: Int, label: String) {
                val inB = buf(tile * tile * 4).apply { for (i in 0 until capacity()) put(i, 0.2f) }
                val outB = buf(tile * tile * 3)
                val r0 = NcnnBridge.run(h1, inB, outB, tile, tile, 4, tile, tile, 3)
                if (r0 != 0) { Log.w(tag, "TILES_FAIL tile=$tile ret=$r0"); return }
                val t0 = System.nanoTime()
                val r1 = NcnnBridge.run(h1, inB, outB, tile, tile, 4, tile, tile, 3)
                val ms = (System.nanoTime() - t0) / 1_000_000L
                Log.i(tag, "TILES_RESULT cfg=$label tile=$tile ret=$r1 ms=$ms out0=${outB.get(0)}")
            }
            runAt(512, "single")
            runAt(768, "single")
            runAt(1024, "single")
            // Two concurrent handles on 512 tiles.
            val h2 = NcnnBridge.create(param.absolutePath, bin.absolutePath, 8, true, true)
            if (h2 != 0L) {
                try {
                    val inB = buf(512 * 512 * 4).apply { for (i in 0 until capacity()) put(i, 0.2f) }
                    val outB = buf(512 * 512 * 3)
                    val pool = Executors.newFixedThreadPool(2)
                    fun wave(): Long {
                        val t0 = System.nanoTime()
                        val tasks = listOf(h1, h2).map { h -> Callable {
                            NcnnBridge.run(h, inB, outB, 512, 512, 4, 512, 512, 3)
                        } }
                        pool.invokeAll(tasks).forEach { it.get() }
                        return (System.nanoTime() - t0) / 1_000_000L
                    }
                    val warm = wave()
                    val run = wave()
                    pool.shutdownNow()
                    Log.i(tag, "TILES_RESULT cfg=concurrent2 tile=512 warmMs=$warm waveMs=$run perTileMs=${run / 2}")
                } finally { NcnnBridge.close(h2) }
            }
        } finally {
            NcnnBridge.close(h1)
        }
        Log.i(tag, "TILES_END")
    }
}