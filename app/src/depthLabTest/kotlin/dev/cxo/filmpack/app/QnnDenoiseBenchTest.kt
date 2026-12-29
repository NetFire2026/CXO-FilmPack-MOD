package dev.cxo.filmpack.app

import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.util.Log
import dev.cxo.filmpack.app.denoise.DenoiseEngine
import dev.cxo.filmpack.app.denoise.DenoiseMath
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ln1p
import kotlin.math.log10

/**
 * Device verification for QNN HTP DRUNet backend vs ncnn Vulkan.
 * Run with:
 *   am instrument -w -e class dev.cxo.filmpack.app.QnnDenoiseBenchTest <test-pkg>/android.test.InstrumentationTestRunner
 * Tag: CXOQNNBENCH
 */
@Suppress("DEPRECATION")
class QnnDenoiseBenchTest : InstrumentationTestCase() {
    private val tag = "CXOQNNBENCH"

    fun testQnnVsNcnnTileParity() {
        Log.i(tag, "QNN_PARITY_BEGIN available=${QnnBridge.isAvailable}")
        val ctx = instrumentation.targetContext
        assertTrue("QNN bridge must be available", QnnBridge.isAvailable)

        val tile = DenoiseMath.TILE_SIZE
        val area = tile * tile
        val input = FloatArray(4 * area)
        val scale = ln1p(10.0)
        for (c in 0 until 3) {
            for (y in 0 until tile) {
                for (x in 0 until tile) {
                    val gx = x / tile.toFloat()
                    val gy = y / tile.toFloat()
                    val pattern = 0.5f + 0.3f * kotlin.math.sin((x * 0.07f + c * 1.3f)).toFloat() *
                        kotlin.math.cos((y * 0.05f).toFloat()) + 0.2f * gx - 0.1f * gy
                    // Deterministic pseudo-noise (~ISO 800 level).
                    val h = ((x * 73856093) xor (y * 19349663) xor (c * 83492791)) and 0xFFFF
                    val noise = ((h / 65535.0) - 0.5) * 0.09
                    val linear = (pattern.coerceIn(0.01f, 0.95f) + noise.toFloat()).coerceIn(0.0001f, 1f)
                    input[c * area + y * tile + x] =
                        (ln1p(10.0 * linear) / scale).toFloat()
                }
            }
        }
        // 4th channel: sigma (encoded domain convention used by engine: raw sigma constant)
        val sigma = DenoiseMath.autoSigma(800f)
        for (i in 0 until area) input[3 * area + i] = sigma

        val qnnHandle = QnnBridge.create(ctx, 4)
        Log.i(tag, "QNN_CREATE handle=$qnnHandle")
        assertTrue("QNN create failed", qnnHandle != 0L)

        val pair = NcnnBridge.modelPair(ctx, "drunet_rgb_512")
        assertNotNull("ncnn model pair missing", pair)
        val ncnnHandle = NcnnBridge.createEx(
            pair!!.first.absolutePath, pair.second.absolutePath, 8, true,
            fp16Packed = true, fp16Storage = true, fp16Arithmetic = true,
        )
        assertTrue("ncnn create failed", ncnnHandle != 0L)

        try {
            val qOut = FloatArray(3 * area)
            val nOut = FloatArray(3 * area)
            val qInBuf = ByteBuffer.allocateDirect(input.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val nOutBuf = ByteBuffer.allocateDirect(3 * area * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

            // Warmup
            assertEquals(0, QnnBridge.run(qnnHandle, input, qOut))
            qInBuf.position(0); qInBuf.put(input)
            NcnnBridge.run(ncnnHandle, qInBuf, nOutBuf, tile, tile, 4, tile, tile, 3)
            nOutBuf.position(0); nOutBuf.get(nOut)

            var maxAbs = 0f
            var sumSq = 0.0
            var sumAbs = 0.0
            for (i in qOut.indices) {
                val d = abs(qOut[i] - nOut[i])
                if (d > maxAbs) maxAbs = d
                sumSq += (d * d).toDouble()
                sumAbs += d.toDouble()
            }
            val mse = sumSq / qOut.size
            val psnr = 10.0 * log10(1.0 / mse)
            val mae = sumAbs / qOut.size
            Log.i(tag, String.format("QNN_VS_NCNN PSNR=%.2f dB MAE=%.6f maxAbs=%.6f", psnr, mae, maxAbs))

            val qTimes = LongArray(15)
            for (i in qTimes.indices) {
                val t0 = SystemClock.elapsedRealtimeNanos()
                val rc = QnnBridge.run(qnnHandle, input, qOut)
                qTimes[i] = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L
                check(rc == 0) { "QNN run rc=$rc" }
            }
            val nTimes = LongArray(8)
            for (i in nTimes.indices) {
                qInBuf.position(0); qInBuf.put(input)
                val t0 = SystemClock.elapsedRealtimeNanos()
                val rc = NcnnBridge.run(ncnnHandle, qInBuf, nOutBuf, tile, tile, 4, tile, tile, 3)
                nTimes[i] = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L
                check(rc == 0) { "ncnn run rc=$rc" }
            }
            Log.i(tag, "QNN_SPEED ms_per_tile=${qTimes.sorted().joinToString(",")}")
            Log.i(tag, "NCNN_SPEED ms_per_tile=${nTimes.sorted().joinToString(",")}")
            assertTrue("Parity PSNR too low: $psnr dB", psnr > 40.0)
        } finally {
            QnnBridge.close(qnnHandle)
            NcnnBridge.close(ncnnHandle)
        }
    }

    fun testDenoiseEngineAuto6000x4000() {
        val ctx = instrumentation.targetContext
        val w = 6000
        val h = 4000
        Log.i(tag, "ENGINE_24MP_BEGIN ${w}x${h} qnnAvail=${QnnBridge.isAvailable}")
        ExperimentalLinearFrame(w, h, channels = 3, cacheDir = ctx.cacheDir).use { frame ->
            frame.fill(0.25f)
            val t0 = SystemClock.elapsedRealtime()
            val res = DenoiseEngine.apply(
                context = ctx,
                frame = frame,
                config = DenoiseConfig(
                    enabled = true,
                    model = DenoiseModel.DRUNET,
                    lumaStrength = 0.6f,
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
                out.getPixel(3000, 2000, px)
                Log.i(tag, "ENGINE_24MP_DONE ms=$ms center=${px.contentToString()} diags=${res.diagnostics.map { it.code }}")
                assertTrue(px.all { it.isFinite() })
            }
        }
    }
}
