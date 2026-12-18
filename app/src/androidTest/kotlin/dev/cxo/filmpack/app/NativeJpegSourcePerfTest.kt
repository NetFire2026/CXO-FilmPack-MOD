package dev.cxo.filmpack.app

import android.net.Uri
import android.test.InstrumentationTestCase
import android.util.Log
import java.io.File

/** Device-only decode throughput A/B: platform BitmapRegionDecoder strips vs
 *  the native sequential libjpeg-turbo reader on jpeg-source-large.jpg (6000x4000). */
@Suppress("DEPRECATION")
class NativeJpegSourcePerfTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext
    private val assets get() = instrumentation.context.assets

    private fun fixture(name: String): Uri {
        val file = File(context.cacheDir, "jpeg-source-perf-$name")
        assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
        return Uri.fromFile(file)
    }

    fun testJpegSourceDecodeThroughputAB() {
        val uri = fixture("jpeg-source-large.jpg")
        fun timedFull(native: Boolean): Long {
            RegionSrgbPhoto.open(context, uri, nativeEnabled = native).use { source ->
                assertNotNull(source)
                source!!
                assertEquals(6000, source.width)
                assertEquals(4000, source.height)
                assertEquals(if (native) "ready" else "disabled", JpegSourceNativeStatus.reason)
                val buffer = IntArray(source.width * 32)
                val started = System.nanoTime()
                var top = 0
                while (top < source.height) {
                    val count = minOf(32, source.height - top)
                    source.readRows(top, count, buffer)
                    top += count
                }
                return System.nanoTime() - started
            }
        }
        fun timedMiddleRow(native: Boolean): Long {
            RegionSrgbPhoto.open(context, uri, nativeEnabled = native).use { source ->
                assertNotNull(source)
                source!!
                val row = IntArray(source.width)
                val started = System.nanoTime()
                source.readRows(source.height / 2, 1, row)
                return System.nanoTime() - started
            }
        }
        timedFull(false) // warm the platform decoder and file cache
        timedFull(true)  // warm the native reader + JNI bridge
        val platform1 = timedFull(false)
        val native1 = timedFull(true)
        val platform2 = timedFull(false)
        val native2 = timedFull(true)
        val midPlatform = timedMiddleRow(false)
        val midNative = timedMiddleRow(true)
        val megapixels = 6000.0 * 4000.0 / 1_000_000.0
        Log.i("CXOPerf", "jpegSrcPerf asset=jpeg-source-large 6000x4000 " +
            "platformMs1=${platform1 / 1_000_000} nativeMs1=${native1 / 1_000_000} " +
            "platformMs2=${platform2 / 1_000_000} nativeMs2=${native2 / 1_000_000} " +
            "speedup=${platform2.toDouble() / native2} " +
            "platformMsPerMP=${platform2 / 1_000_000 / megapixels} " +
            "nativeMsPerMP=${native2 / 1_000_000 / megapixels} " +
            "midRowPlatformMs=${midPlatform / 1_000_000} midRowNativeMs=${midNative / 1_000_000}")
    }
}
