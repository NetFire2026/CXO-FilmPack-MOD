package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.denoise.DenoiseEngine
import dev.cxo.filmpack.app.denoise.DenoiseLut
import dev.cxo.filmpack.app.denoise.DenoiseMath
import dev.cxo.filmpack.app.denoise.DenoiseTileModel
import dev.cxo.filmpack.app.superres.PurePhotoSpanEngine
import dev.cxo.filmpack.app.superres.SpanTileModel
import dev.cxo.filmpack.app.superres.SuperResPlan
import java.nio.FloatBuffer
import kotlin.math.abs

@Suppress("DEPRECATION")
class DenoiseAndSpanPerfTest : InstrumentationTestCase() {

    fun testDenoiseLutMatchesAnalyticWithinFloatEpsilon() {
        val k = 10f
        val peak = 0.87f
        val lut = DenoiseLut(k, peak)
        var maxEnc = 0f
        var maxDec = 0f
        for (i in 0..65535 step 7) {
            val code = i / 65535f
            maxEnc = maxOf(maxEnc, abs(lut.encode(code) - DenoiseMath.encode(code, k, peak)))
            maxDec = maxOf(maxDec, abs(lut.decode(code) - DenoiseMath.decode(code, k, peak)))
        }
        check(maxEnc < 1e-6f) { "Encode LUT error too large: $maxEnc" }
        check(maxDec < 1e-6f) { "Decode LUT error too large: $maxDec" }
        // Non-quantized input must fall back to the exact analytic path.
        check(lut.encode(0.1234567f) == DenoiseMath.encode(0.1234567f, k, peak))
    }

    fun testDenoiseRollingBandCoversEveryRowAndTileBoundary() {
        val context = instrumentation.targetContext
        val w = 1000
        val h = 1000
        ExperimentalLinearFrame(
            width = w,
            height = h,
            channels = 3,
            cacheDir = context.cacheDir,
            mmapThresholdBytes = ExperimentalLinearFrame.DEFAULT_MMAP_THRESHOLD_BYTES,
        ).use { frame ->
            frame.fill(0.42f)
            val mockModel = object : DenoiseTileModel {
                override val channels: Int = 4
                override fun run(inputNchw: FloatArray): FloatArray = error("expected runInto")
                override fun runInto(inputNchw: FloatArray, output: FloatArray) {
                    val encodedClean = DenoiseMath.encode(0.42f, 10f, 0.42f) + 0.02f
                    output.fill(encodedClean)
                }
                override fun close() {}
            }
            val cfg = DenoiseConfig(
                enabled = true,
                model = DenoiseModel.DRUNET,
                lumaStrength = 0f,
                chromaStrength = 1f,
            )
            val res = DenoiseEngine.apply(
                context = context,
                frame = frame,
                config = cfg,
                isCameraBayerRaw = true,
                interactive = false,
                iso = 100f,
                cacheDir = context.cacheDir,
                tileModelOverride = mockModel,
            )
            check(res.diagnostics.isEmpty()) { "Unexpected diagnostics: ${res.diagnostics}" }
            res.value.use { out ->
                val px = FloatArray(3)
                // Uniform model output + normalized Hann weights + bias compensation
                // must yield the original constant at every row, including band/tile seams.
                for (y in 0 until h) {
                    out.getPixel(500, y, px)
                    check(abs(px[0] - 0.42f) < 5e-4f) {
                        "Band accumulation mismatch at row $y: ${px.contentToString()}"
                    }
                }
                for ((x, y) in listOf(0 to 0, 999 to 0, 0 to 999, 999 to 999, 416 to 416, 864 to 864)) {
                    out.getPixel(x, y, px)
                    check(abs(px[0] - 0.42f) < 5e-4f) {
                        "Band accumulation mismatch at ($x,$y): ${px.contentToString()}"
                    }
                }
            }
        }
    }

    fun testPurePhotoSpanFusedLumaDownsampleKeepsConstantGrid() {
        val context = instrumentation.targetContext
        val srcW = 64
        val srcH = 48
        val outW = 200
        val outH = 150
        ExperimentalLinearFrame(
            width = srcW,
            height = srcH,
            channels = 3,
            cacheDir = context.cacheDir,
            mmapThresholdBytes = ExperimentalLinearFrame.DEFAULT_MMAP_THRESHOLD_BYTES,
        ).use { frame ->
            frame.fill(0.5f)
            val model = object : SpanTileModel {
                override val tileSize: Int = PurePhotoSpanEngine.TILE
                override val pad: Int = PurePhotoSpanEngine.PAD
                override fun inferX4(inputNchw: FloatBuffer, output: FloatBuffer) {
                    val total = 3 * (PurePhotoSpanEngine.TILE * 4) * (PurePhotoSpanEngine.TILE * 4)
                    // sRGB code of linear 0.5 so the luminance ratio is ~1.0.
                    val chunk = FloatArray(65536) { 0.7354f }
                    output.position(0)
                    var written = 0
                    while (written < total) {
                        val count = minOf(chunk.size, total - written)
                        output.put(chunk, 0, count)
                        written += count
                    }
                    output.position(0)
                }
                override fun close() {}
            }
            val plan = SuperResPlan(srcW, srcH, outW, outH, 2, false)
            PurePhotoSpanEngine.apply(
                frame = frame,
                config = SuperResConfig(enabled = true, detail = 0.75f),
                plan = plan,
                model = model,
                cacheDir = context.cacheDir,
                cancelled = { false },
                progress = {},
            ).value.use { out ->
                check(out.width == outW && out.height == outH)
                val px = FloatArray(3)
                for ((x, y) in listOf(0 to 0, outW - 1 to 0, 0 to outH - 1, outW / 2 to outH / 2)) {
                    out.getPixel(x, y, px)
                    check(abs(px[0] - 0.5f) < 0.02f) {
                        "Fused luma downsample mismatch at ($x,$y): ${px.contentToString()}"
                    }
                }
            }
        }
    }
}
