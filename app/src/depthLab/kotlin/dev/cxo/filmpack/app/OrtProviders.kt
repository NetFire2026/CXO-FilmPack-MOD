package dev.cxo.filmpack.app

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import android.util.Log
import java.util.EnumSet

/**
 * Shared ONNX Runtime execution-provider policy for the depthLab models.
 *
 * A/B override without a rebuild:
 *   adb shell setprop debug.cxo.ort xnnpack        (all models)
 *   adb shell setprop debug.cxo.ort.sr_x2_512 nnapi (one model)
 * Modes: cpu | xnnpack | nnapi | nnapi_fp16.
 *
 * Any EP failure during session creation is logged and falls back to the CPU
 * EP with the same thread count, so a driver or op-support problem can never
 * break a feature.
 */
internal object OrtProviders {
    private const val TAG = "CXOORT"
    private val MODES = setOf("cpu", "xnnpack", "nnapi", "nnapi_fp16")

    /** Heavy 512-tile models profit from 8 ORT threads (measured 1.23-1.31x vs 4). */
    private val HEAVY_MODELS = setOf("drunet_rgb_512", "nafnet_rgb_512", "sr_x2_512", "purephoto_span_x4")

    fun createSession(
        env: OrtEnvironment,
        model: String,
        path: String?,
        bytes: ByteArray?,
        threads: Int,
    ): OrtSession {
        val preferred = modeFor(model)
        val effectiveThreads = threadsFor(model, threads)
        var lastError: Throwable? = null
        for (mode in listOf(preferred, "cpu").distinct()) {
            val options = OrtSession.SessionOptions()
            try {
                apply(options, mode, effectiveThreads)
                val session = if (path != null) env.createSession(path, options) else env.createSession(requireNotNull(bytes), options)
                if (mode != preferred) {
                    Log.w(TAG, "ORT_EP model=$model fallback=cpu requested=$preferred reason=${lastError?.message}")
                } else {
                    Log.i(TAG, "ORT_EP model=$model mode=$mode threads=$effectiveThreads")
                }
                return session
            } catch (t: Throwable) {
                lastError = t
            } finally {
                runCatching { options.close() }
            }
        }
        throw lastError ?: IllegalStateException("ONNX Runtime session unavailable: $model")
    }

    private fun threadsFor(model: String, requested: Int): Int {
        if (model !in HEAVY_MODELS) return requested
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        return maxOf(requested, minOf(8, cores))
    }

    private fun apply(options: OrtSession.SessionOptions, mode: String, threads: Int) {
        when (mode) {
            "xnnpack" -> {
                options.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                options.setIntraOpNumThreads(threads)
            }
            "nnapi" -> {
                options.addNnapi()
                options.setIntraOpNumThreads(threads)
            }
            "nnapi_fp16" -> {
                options.addNnapi(EnumSet.of(NNAPIFlags.USE_FP16))
                options.setIntraOpNumThreads(threads)
            }
            else -> options.setIntraOpNumThreads(threads)
        }
    }

    private fun modeFor(model: String): String {
        val prop = DebugFlags.text("debug.cxo.ort.$model")?.trim()?.lowercase()
            ?: DebugFlags.text("debug.cxo.ort")?.trim()?.lowercase()
        return prop?.takeIf { it in MODES } ?: defaultMode(model)
    }

    /**
     * Chosen from the on-device ORT EP benchmark (OrtEpBenchTest, Redmi K80 Pro):
     * - sr_x2_512: xnnpack8 13.1 s vs cpu8 15.4 s vs cpu4 19.6 s per 512 tile
     * - drunet_rgb_512: cpu8 5.7 s vs xnnpack4 7.1 s vs cpu4 7.5 s
     * - NNAPI: SR failed (ANEURALNETWORKS_OP_FAILED), face_landmarks 5-8x slower
     * - face_landmarks: XNNPACK rejects the graph, CPU already 8 ms
     */
    private fun defaultMode(model: String): String = when (model) {
        "sr_x2_512" -> "xnnpack"
        else -> "cpu"
    }
}
