package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import android.util.Log
import java.io.OutputStream

/** Device-only throughput A/B for the area downscaler: Kotlin reference vs
 *  native kernel, plus the C++ scalar vs NEON kernels with a no-op source. */
@Suppress("DEPRECATION")
class NativeAreaResamplerPerfTest : InstrumentationTestCase() {
    fun testAreaResampleThroughputAB() {
        assertTrue("native area resampler must load: ${NativeAreaResampler.loadFailure}",
            NativeAreaResampler.supported)
        val width = 4000
        val height = 3000
        val edge = 2000
        val (outWidth, outHeight) = ExportSettings(ExportFormat.TIFF, maxLongEdge = edge)
            .dimensions(width, height)
        val pattern = IntArray(width * 8) { i -> (i * 2654435761L).toInt() or 0xff000000.toInt() }
        fun timed(native: Boolean): Long {
            val sink = object : OutputStream() {
                override fun write(b: Int) { }
                override fun write(b: ByteArray, off: Int, len: Int) { }
            }
            val start = System.nanoTime()
            ExportImageWriter.write(
                sink, width, height, 1,
                ExportSettings(ExportFormat.TIFF, maxLongEdge = edge),
                nativeJpegEnabled = false, nativeAreaEnabled = native,
            ) { top, count, argb ->
                System.arraycopy(pattern, 0, argb, 0, width * count)
            }
            return System.nanoTime() - start
        }
        timed(true) // load the native library and warm the bridge
        val kotlinFirst = timed(false)
        val kotlinSecond = timed(false)
        val nativeNanos = timed(true)
        assertEquals("ready", AreaResampleNativeStatus.reason)
        val scalarNanos = timeDirect(width, height, outWidth, outHeight, NativeAreaResampler.KERNEL_SCALAR)
        val neonNanos = timeDirect(width, height, outWidth, outHeight, NativeAreaResampler.KERNEL_NEON)
        Log.i("CXOPerf", "areaKernel ${width}x${height}->${outWidth}x$outHeight " +
            "kotlinFirstMs=${kotlinFirst / 1_000_000} kotlinMs=${kotlinSecond / 1_000_000} " +
            "nativeMs=${nativeNanos / 1_000_000} " +
            "speedup=${kotlinSecond.toDouble() / nativeNanos} " +
            "scalarMs=${scalarNanos / 1_000_000} neonMs=${neonNanos / 1_000_000} " +
            "neonVsScalar=${scalarNanos.toDouble() / neonNanos} " +
            "outPixels=${outWidth.toLong() * outHeight}")
    }

    private fun timeDirect(width: Int, height: Int, outWidth: Int, outHeight: Int, kernel: Int): Long {
        val buffer = IntArray(outWidth * 8)
        val start = System.nanoTime()
        val resampler = NativeAreaRows(width, height, outWidth, outHeight, kernel, { false }) { _, _, _ -> }
        try {
            var top = 0
            while (top < outHeight) {
                val count = minOf(8, outHeight - top)
                resampler.read(top, count, buffer)
                top += count
            }
        } finally {
            resampler.close()
        }
        return System.nanoTime() - start
    }
}
