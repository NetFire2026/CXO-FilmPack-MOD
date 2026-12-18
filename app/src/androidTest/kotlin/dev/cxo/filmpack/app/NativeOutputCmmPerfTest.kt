package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import android.util.Log
import dev.cxo.filmpack.core.LcmsOptimizedQ15Transform
import dev.cxo.filmpack.core.NativeOutputCmm
import dev.cxo.filmpack.core.OutputCmmNativeStatus
import kotlin.random.Random

/** Single-threaded throughput A/B of the output CMM tetrahedral kernel:
 *  the pure Kotlin reference against the optional native port, over a
 *  synthetic tile stream shaped like the export pipeline's batches. */
@Suppress("DEPRECATION")
class NativeOutputCmmPerfTest : InstrumentationTestCase() {
    fun testKernelThroughputAB() {
        // Host a foreground activity with a screen-on flag: the kernel A/B runs
        // for seconds, long enough for the cached-app freezer to suspend a
        // process without visible UI mid-test (observed as a silent hang).
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(
            android.content.Intent(context, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        instrumentation.runOnMainSync {
            activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        try {
            runKernelAB(context)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun runKernelAB(context: android.content.Context) {
        val bytes = context.assets
            .open("films/output-cmm/widegamut-to-srgb.lcmsbin").use { it.readBytes() }
        val transform = LcmsOptimizedQ15Transform.read(bytes)
        val grid = transform.gridSnapshot
        val table = transform.tableSnapshot
        val scalar = requireNotNull(
            NativeOutputCmm.create(grid, table, NativeOutputCmm.KERNEL_SCALAR)) {
            "native scalar output CMM unavailable: ${OutputCmmNativeStatus.reason}"
        }
        val neon = requireNotNull(
            NativeOutputCmm.create(grid, table, NativeOutputCmm.KERNEL_NEON)) {
            "native NEON output CMM unavailable: ${OutputCmmNativeStatus.reason}"
        }
        // 6000x4000 image worth of pixels, batched like the export pipeline.
        val width = 6000
        val batchRows = 16
        val tiles = 250
        val pixels = width * batchRows
        val random = Random(20261217)
        Log.i("CXOPerf", "cmmKernel prepare start pixels=$pixels tiles=$tiles")
        val tile = FloatArray(pixels * 3) { random.nextFloat() }
        // Warm every path before timing.
        transform.renderNormalizedQ15ToRgb16(tile, tile)
        scalar.render(tile, tile)
        neon.render(tile, tile)
        Log.i("CXOPerf", "cmmKernel warm done")
        fun timed(label: String, block: () -> Unit): Long {
            val start = System.nanoTime()
            block()
            val nanos = System.nanoTime() - start
            Log.i("CXOPerf", "cmmKernel $label done ms=${nanos / 1_000_000}")
            return nanos
        }
        val kotlinNanos = timed("kotlin") { repeat(tiles) { transform.renderNormalizedQ15ToRgb16(tile, tile) } }
        val scalarNanos = timed("scalar") { repeat(tiles) { scalar.render(tile, tile) } }
        val neonNanos = timed("neon") { repeat(tiles) { neon.render(tile, tile) } }
        val imagePixels = width * 4000L
        Log.i("CXOPerf", "cmmKernel pixels=$pixels tiles=$tiles " +
            "kotlinMs=${kotlinNanos / 1_000_000} scalarMs=${scalarNanos / 1_000_000} " +
            "neonMs=${neonNanos / 1_000_000} " +
            "kotlin24MpMs=${kotlinNanos * imagePixels / (tiles * pixels) / 1_000_000} " +
            "scalar24MpMs=${scalarNanos * imagePixels / (tiles * pixels) / 1_000_000} " +
            "neon24MpMs=${neonNanos * imagePixels / (tiles * pixels) / 1_000_000} " +
            "neonVsScalar=${scalarNanos.toDouble() / neonNanos.toDouble()} " +
            "nativePixelTotal=${NativeOutputCmm.stats.get()}")
    }
}
