package dev.cxo.filmpack.app

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import android.util.Log
import dev.cxo.filmpack.core.PostProcessSettings
import dev.cxo.filmpack.core.RawColorIntentEstimator
import org.json.JSONObject
import java.io.File

/** Opt-in measurement of the preview hot paths (batch 2 / p-core-cpu).
 * Needs /data/local/tmp/PreviewCpuPerf.ARW staged on the device; results are
 * logged as CXOPerf PREVIEW_CPU / PREVIEW_PAR / RAW_PREVIEW. */
@Suppress("DEPRECATION")
class PreviewCpuPerfTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext

    private fun staged(name: String): File {
        val target = File(context.cacheDir, "raw-fixtures/$name")
        if (target.isFile && target.length() > 1024) return target
        target.parentFile?.mkdirs()
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("cat /data/local/tmp/$name")
        ).use { input -> target.outputStream().use { input.copyTo(it) } }
        assertTrue("Stage $name", target.length() > 1024)
        return target
    }

    fun testPreviewStageBreakdownAndMeanDownsample() {
        val file = staged("PreviewCpuPerf.ARW")
        val uri = Uri.fromFile(file)
        val results = JSONObject()
        // MIUI freezes background instrumentation within seconds and blocks
        // instrumentation.startActivitySync from here. Launch our own editor via
        // the authorized test shell, the same way ForegroundEditorTest does.
        val shell = instrumentation.uiAutomation.executeShellCommand(
            "am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
                "-n ${context.packageName}/dev.cxo.filmpack.app.MainActivity")
        val launch = ParcelFileDescriptor.AutoCloseInputStream(shell).use {
            String(it.readBytes(), Charsets.UTF_8).replace('\n', ' ')
        }
        Log.i("CXOPerf", "PREVIEW_CPU launch=$launch")
        Thread.sleep(2_000)
        try {
            PhotoProcessor(context).use { engine ->
                val tick = System.nanoTime()
                engine.decodePreview(uri).recycle()
                results.put("decodePreviewMs", (System.nanoTime() - tick) / 1_000_000)
                Thread.sleep(1_500)
                val film = engine.films.single { it.token == "KodakPortra400" }
                val cache = RawPreview16Cache(context)
                val grid = requireNotNull(cache.awaitOpen(uri, 3_000)) { "preview16 grid missing" }
                try {
                    val pipeline = RawRenderPipeline(context)
                    for (choice in listOf(null, film)) {
                        var baseline: android.graphics.Bitmap? = null
                        for (workers in listOf(1, 4, 8)) {
                            pipeline.previewWorkerOverride = workers
                            pipeline.renderPreview(grid, choice, 1280, 2_000_000L, { false }, 100).recycle()
                            val times = LongArray(3)
                            for (pass in 0 until 3) {
                                val t = System.nanoTime()
                                val rendered = pipeline.renderPreview(grid, choice, 1280, 2_000_000L, { false }, 100)
                                times[pass] = (System.nanoTime() - t) / 1_000_000
                                if (workers == 1 && baseline == null) {
                                    baseline = rendered
                                } else if (workers == 1) {
                                    rendered.recycle()
                                } else {
                                    try {
                                        Log.i("CXOPerf", "PREVIEW_PAR film=${choice?.token ?: "Original"} " +
                                            "workers=$workers sameAsSerial=${baseline?.sameAs(rendered)} " +
                                            "timesMs=${times.joinToString(",")}")
                                    } finally {
                                        rendered.recycle()
                                    }
                                }
                            }
                            if (workers == 1) {
                                Log.i("CXOPerf", "PREVIEW_PAR film=${choice?.token ?: "Original"} " +
                                    "workers=1 timesMs=${times.joinToString(",")}")
                            }
                        }
                        baseline?.recycle()
                    }
                } finally {
                    grid.close()
                    cache.close()
                }
            }
            // Estimator loop cost alone (no row fill): stride matches a 4000-row source.
            val width = 6000; val height = 4000; val stride = 2
            val source = ShortArray(width * 3) { 1000 }
            fun sample(reader: (Int, ShortArray) -> Unit): Pair<Long, Int> {
                val start = System.nanoTime()
                val sampled = RawColorIntentEstimator.meanDownsampleQ15(width, height, reader, { false }, stride)
                return (System.nanoTime() - start) to sampled.pixels.size
            }
            sample { _, _ -> }
            repeat(2) {
                val (loop, size) = sample { _, row -> java.util.Arrays.fill(row, 0) }
                Log.i("CXOPerf", "PREVIEW_CPU meanLoopOnlyMs=${loop / 1_000_000} outBytes=$size")
                val (copyMs, _) = sample { _, row -> source.copyInto(row) }
                Log.i("CXOPerf", "PREVIEW_CPU meanWithCopyMs=${copyMs / 1_000_000} width=$width height=$height stride=$stride")
            }
            // Tile renderer stages (RAW_WINDOW log comes from the call itself).
            RawPhotoStore(context).use { store ->
                requireNotNull(store.openCameraIfRaw(uri)).use { raw ->
                    val pipeline = RawRenderPipeline(context)
                    val film = PhotoProcessor(context).use { it.films.single { f -> f.token == "KodakPortra400" } }
                    val columns = IntArray(600) { it + 1000 }
                    val rows = IntArray(600) { it + 500 }
                    // Warm the raw decoder/transform caches once in the serial reference.
                    pipeline.previewWorkerOverride = 1
                    pipeline.renderWindow(raw, null, film, 100,
                        PostProcessSettings(), false, columns, rows, { false }).recycle()
                    var windowBaseline: android.graphics.Bitmap? = null
                    results.put("windowTimesMs", JSONObject())
                    val windowTimes = results.getJSONObject("windowTimesMs")
                    for (workers in listOf(1, 4)) {
                        pipeline.previewWorkerOverride = workers
                        val times = LongArray(3)
                        for (pass in 0 until 3) {
                            val t = System.nanoTime()
                            val tile = pipeline.renderWindow(raw, null, film, 100,
                                PostProcessSettings(), false, columns, rows, { false })
                            times[pass] = (System.nanoTime() - t) / 1_000_000
                            if (workers == 1) {
                                if (windowBaseline == null) windowBaseline = tile else tile.recycle()
                            } else {
                                val same = windowBaseline?.sameAs(tile)
                                tile.recycle()
                                assertTrue("window workers=$workers differs from serial", same == true)
                            }
                        }
                        windowTimes.put("w$workers", times.joinToString(","))
                    }
                    windowBaseline?.recycle()
                }
            }
        } finally {
            instrumentation.sendStatus(2, android.os.Bundle().apply { putString("cxoPerf", results.toString()) })
        }
        Log.i("CXOPerf", "PREVIEW_CPU $results")
    }
}
