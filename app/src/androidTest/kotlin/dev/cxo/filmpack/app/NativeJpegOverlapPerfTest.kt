package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import android.util.Log
import java.io.OutputStream

/** Push-encoder pipeline probe: with a cheap or 2 ms-per-strip producer it
 * reports elapsed wall time for a full 8064x6048 quality-100 encode, showing
 * how much of libjpeg's time the separate encoder thread hides. Synthetic
 * noise rows approximate real entropy volume; not a regression assertion. */
@Suppress("DEPRECATION")
class NativeJpegOverlapPerfTest : InstrumentationTestCase() {
    private class NullStream : OutputStream() {
        var size = 0L
        override fun write(value: Int) { size++ }
        override fun write(bytes: ByteArray, offset: Int, length: Int) { size += length }
    }

    fun testPushPipelineIsEncoderBoundAndOverlapsProducer() {
        if (!NativeJpegWriter.isSupported) return
        val width = 8064
        val height = 6048
        fun run(name: String, produceNanos: Long, noise: Boolean = false) {
            val output = NullStream()
            var callbackNanos = 0L
            var strips = 0
            val start = System.nanoTime()
            NativeJpegWriter.writeNative(output, width, height, 100, 1) { _, _, argb ->
                val tick = System.nanoTime()
                strips++
                if (noise) {
                    var state = 0x12345678 + strips * 0x9E3779B9.toInt()
                    for (i in argb.indices) {
                        state = state * 1664525 + 1013904223
                        argb[i] = 0xff000000.toInt() or (state ushr 8)
                    }
                } else {
                    argb[0] = strips
                }
                if (produceNanos > 0) {
                    @Suppress("UNUSED_VARIABLE") var spin = 0
                    while (System.nanoTime() - tick < produceNanos) spin++
                }
                callbackNanos += System.nanoTime() - tick
            }
            val elapsed = System.nanoTime() - start
            Log.i("CXOPerf", "JPEGOverlap $name elapsedMs=${elapsed / 1_000_000} " +
                "callbackMs=${callbackNanos / 1_000_000} strips=$strips bytes=${output.size}")
        }
        run("warmup", 0)
        run("trivial", 0)
        run("noise", 0, noise = true)
        run("produce2ms", 2_000_000)
        run("produce2ms-noise", 2_000_000, noise = true)
    }
}
