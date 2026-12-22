package dev.cxo.filmpack.app

import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import android.util.Log
import dev.cxo.filmpack.core.NativeGrain8Patch
import dev.cxo.filmpack.core.NativeGrainNativeStatus
import kotlin.random.Random

/** Single-threaded throughput A/B of the grain patch kernel: the Kotlin
 *  reference against the native port on a tile stream shaped like the export
 *  pipeline's row batches. */
@Suppress("DEPRECATION")
class NativeGrainKernelPerfTest : InstrumentationTestCase() {

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes() }
    }

    private fun <T> withMode(mode: String, block: () -> T): T {
        shell("setprop debug.cxo.grain $mode")
        try { return block() } finally { shell("setprop debug.cxo.grain ''") }
    }

    fun testKernelThroughputAB() {
        // Foreground activity with keep-screen-on: MIUI freezes a background
        // instrumentation process mid-run and the test appears to hang.
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(
            android.content.Intent(context, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        instrumentation.runOnMainSync {
            activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        try {
            runKernelAB()
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun runKernelAB() {
        val width = 4000
        val batchRows = 16
        val tiles = 200
        val pixels = width * batchRows
        val random = Random(20261219)
        val patch = ByteArray(1000 * 1000 * 3) { random.nextInt(0, 256).toByte() }
        val amplitude = IntArray(256) { i -> if (i == 0) 0 else (i * 37 + 13) % 2000 }
        val tile = ShortArray(pixels * 3) { random.nextInt(0, 32768).toShort() }
        val floatTile = FloatArray(pixels * 3) { random.nextFloat() }
        val kotlinKernel = withMode("kotlin") {
            NativeGrain8Patch(patch, 1000, 1000, 1000, amplitude, true, false)
        }
        val scalarKernel = withMode("scalar") {
            NativeGrain8Patch(patch, 1000, 1000, 1000, amplitude, true, false).also {
                assertEquals("ready-scalar", NativeGrainNativeStatus.reason)
            }
        }
        val neonKernel = NativeGrain8Patch(patch, 1000, 1000, 1000, amplitude, true, false)
        assertEquals("ready", NativeGrainNativeStatus.reason)
        // Warm every path before timing.
        kotlinKernel.renderRgbQ15(tile.copyOf(), ShortArray(tile.size), width, 0, 0)
        scalarKernel.renderRgbQ15(tile.copyOf(), ShortArray(tile.size), width, 0, 0)
        neonKernel.renderRgbQ15(tile.copyOf(), ShortArray(tile.size), width, 0, 0)
        fun timed(label: String, block: () -> Unit): Long {
            val start = System.nanoTime()
            block()
            val nanos = System.nanoTime() - start
            Log.i("CXOPerf", "grainKernel $label done ms=${nanos / 1_000_000}")
            return nanos
        }
        // Q15 path (camera RAW / ProRAW exports)
        val kotlinQ15 = timed("kotlinQ15") { repeat(tiles) { kotlinKernel.renderRgbQ15(tile, tile, width, 0, 0) } }
        val scalarQ15 = timed("scalarQ15") { repeat(tiles) { scalarKernel.renderRgbQ15(tile, tile, width, 0, 0) } }
        val neonQ15 = timed("neonQ15") { repeat(tiles) { neonKernel.renderRgbQ15(tile, tile, width, 0, 0) } }
        // Normalized path (sRGB / JPEG exports)
        val kotlinNorm = timed("kotlinNorm") { repeat(tiles) { kotlinKernel.renderNormalizedRgb(floatTile, floatTile, width, 0, 0) } }
        val neonNorm = timed("neonNorm") { repeat(tiles) { neonKernel.renderNormalizedRgb(floatTile, floatTile, width, 0, 0) } }
        val imagePixels = width * 3000L
        fun per24M(nanos: Long) = nanos * imagePixels / (tiles * pixels) / 1_000_000
        Log.i("CXOPerf", "grainKernel pixels=$pixels tiles=$tiles " +
            "kotlinQ15Ms=${kotlinQ15 / 1_000_000} scalarQ15Ms=${scalarQ15 / 1_000_000} neonQ15Ms=${neonQ15 / 1_000_000} " +
            "kotlinQ15_12MpMs=${per24M(kotlinQ15)} scalarQ15_12MpMs=${per24M(scalarQ15)} neonQ15_12MpMs=${per24M(neonQ15)} " +
            "neonVsKotlinQ15=${kotlinQ15.toDouble() / neonQ15.toDouble()} " +
            "kotlinNormMs=${kotlinNorm / 1_000_000} neonNormMs=${neonNorm / 1_000_000} " +
            "neonVsKotlinNorm=${kotlinNorm.toDouble() / neonNorm.toDouble()} " +
            "nativePixelTotal=${dev.cxo.filmpack.core.nativeGrainPixels}")
    }
}
