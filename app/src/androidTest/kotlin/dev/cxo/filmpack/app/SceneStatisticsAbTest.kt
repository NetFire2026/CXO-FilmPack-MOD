package dev.cxo.filmpack.app

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import dev.cxo.filmpack.app.post.PostEditingSettings
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * C3 A/B measurement (not a pass/fail product contract): how far do the scene
 * statistics drift between the three sources the pipeline can sample from?
 *
 * Camera RAW: full-frame decode (stride 2), 1280 preview grid, 320x320x4
 * interactive proxy. ProRAW: full-frame decode (stride 4) vs interactive proxy.
 *
 * For the camera the visible drift is isolated from resampling: every render
 * reads the *grid* pixels 1:1 and only the `statistics` argument changes, so
 * any difference is statistics alone (full pixels rendered at the same target
 * are included as a control: they must equal the grid render when both use the
 * full-frame stats).
 *
 * Output lines: `CXOPerf C3_AB <name> {...}` plus the pipeline's own
 * `RAW_SCENE_SAMPLE` / `RAW_PREVIEW` lines. Fixtures: /data/local/tmp/a6000-1.ARW
 * and /data/local/tmp/IMG_1800.DNG.
 */
@Suppress("DEPRECATION")
class SceneStatisticsAbTest : ForegroundEditorTest() {
    private val context get() = instrumentation.targetContext
    private val tag = "C3_AB"

    private fun round3(value: Double): Double = (value * 1000.0).roundToInt() / 1000.0

    private fun report(name: String, body: JSONObject) {
        Log.i("CXOPerf", "$tag $name $body")
        instrumentation.sendStatus(2, Bundle().apply { putString(tag, "$name $body") })
    }

    private fun fixture(name: String): File {
        activity
        val staged = File(context.cacheDir, "raw-fixtures/$name")
        if (staged.isFile && staged.length() > 1024) return staged
        staged.parentFile?.mkdirs()
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("cat /data/local/tmp/$name")
        ).use { input -> staged.outputStream().use { input.copyTo(it) } }
        assertTrue("Stage $name in /data/local/tmp", staged.length() > 1024)
        return staged
    }

    private fun pixels(bitmap: Bitmap): IntArray =
        IntArray(bitmap.width * bitmap.height).also {
            bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        }

    private fun diff(a: Bitmap, b: Bitmap): JSONObject {
        assertEquals(a.width, b.width); assertEquals(a.height, b.height)
        val left = pixels(a); val right = pixels(b)
        var sum = 0.0; var absSum = 0.0; var maxAbs = 0; var changed = 0
        for (i in left.indices) {
            var any = false
            for (c in 0..2) {
                val shift = 16 - c * 8
                val d = ((left[i] ushr shift) and 255) - ((right[i] ushr shift) and 255)
                sum += d; absSum += abs(d)
                if (abs(d) > maxAbs) maxAbs = abs(d)
                if (d != 0) any = true
            }
            if (any) changed++
        }
        return JSONObject()
            .put("meanDelta", round3(sum / (left.size * 3.0)))
            .put("meanAbs", round3(absSum / (left.size * 3.0)))
            .put("maxAbs", maxAbs)
            .put("changedPct", round3(changed * 100.0 / left.size))
    }

    private fun timing(block: () -> Bitmap): Pair<Bitmap, Long> {
        val start = SystemClock.elapsedRealtime()
        val bitmap = block()
        return bitmap to (SystemClock.elapsedRealtime() - start)
    }

    // ---------------------------------------------------------------- camera RAW

    fun testCameraSceneStatisticsDrift() {
        activity
        val uri = Uri.fromFile(fixture("a6000-1.ARW"))
        val out = JSONObject()
        PhotoProcessor(context).use { engine ->
            val pipeline = engine.rawPipeline
            val cache = RawPreview16Cache(context)
            try {
                engine.decodePreview(uri) // cold decode queues the 1280 grid build
                val grid = cache.awaitOpen(uri, 5_000)
                assertNotNull("preview16 grid not built", grid)
                grid!!.use { g ->
                    RawPhotoStore(context).use { store ->
                        requireNotNull(store.openCameraIfRaw(uri)).use { full ->
                            val films = listOf(
                                "KodakPortra400" to "plain",
                                "NegativeAmberD400" to "colorStage",
                            )
                            out.put("sensor", "${full.width}x${full.height}")
                                .put("grid", "${g.width}x${g.height}")
                                .put("orientation", full.orientation)
                                .put("fullDecodeId", full.decodeId.take(16))
                                .put("gridDecodeId", g.decodeId.take(24))
                            for ((token, kind) in films) {
                                val film = engine.films.single { it.token == token }
                                assertTrue("$token supported on a6000", pipeline.supports(full, film))
                                val entry = JSONObject().put("kind", kind)
                                // Scene intents per source (each source is its own bucket).
                                entry.put("renderingEv", JSONObject()
                                    .put("fullPrecise", round4(pipeline.renderingIntent(full) { false }))
                                    .put("gridPrecise", round4(pipeline.renderingIntent(g) { false }))
                                    .put("fullInteractive", round4(pipeline.renderingIntent(full, interactive = true) { false }))
                                    .put("gridInteractive", round4(pipeline.renderingIntent(g, interactive = true) { false })))
                                entry.put("colorScale", JSONObject()
                                    .put("fullPrecise", round4(pipeline.colorIntent(full, film, 100) { false }))
                                    .put("gridPrecise", round4(pipeline.colorIntent(g, film, 100) { false }))
                                    .put("fullInteractive", round4(pipeline.colorIntent(full, film, 100, interactive = true) { false }))
                                    .put("gridInteractive", round4(pipeline.colorIntent(g, film, 100, interactive = true) { false })))
                                // Same explicit display target for every render, so
                                // grid and full decode produce identical bitmaps
                                // when they carry the same statistics.
                                val tw = g.displayWidth; val th = g.displayHeight
                                fun render(source: RawCameraLinear16Photo, stats: RawCameraLinear16Photo?,
                                           interactive: Boolean): Bitmap =
                                    pipeline.renderPreview(source, film, maxOf(tw, th),
                                        tw.toLong() * th, { false }, 100,
                                        targetDisplaySize = tw to th,
                                        development = dev.cxo.filmpack.core.PostProcessSettings(),
                                        interactive = interactive, statistics = stats)
                                val (fromGrid, gridMs) = timing { render(g, null, false) }
                                val (gridFullStats, _) = timing { render(g, full, false) }
                                val (fromFull, fullMs) = timing { render(full, full, false) }
                                val (fullGridStats, _) = timing { render(full, g, false) }
                                val (gridInteractive, interactiveMs) = timing { render(g, null, true) }
                                val (fullInteractive, _) = timing { render(full, null, true) }
                                try {
                                    entry.put("target", "${tw}x$th")
                                    entry.put("gridStatsVsFullStats", diff(fromGrid, gridFullStats))
                                    entry.put("gridPixelsControl", diff(gridFullStats, fromFull))
                                    entry.put("fullPixelsGridStats", diff(fullGridStats, fromGrid))
                                    entry.put("interactiveVsPrecise", diff(gridInteractive, fromGrid))
                                    entry.put("interactiveFullVsPreciseGrid", diff(fullInteractive, fromGrid))
                                    entry.put("ms", JSONObject().put("gridPrecise", gridMs)
                                        .put("fullPrecise", fullMs).put("gridInteractive", interactiveMs))
                                } finally {
                                    fromGrid.recycle(); gridFullStats.recycle(); fromFull.recycle()
                                    fullGridStats.recycle()
                                    gridInteractive.recycle(); fullInteractive.recycle()
                                }
                                out.put(token, entry)
                            }
                        }
                    }
                }
            } finally { cache.close() }
        }
        report("camera", out)
    }

    // ---------------------------------------------------------------- ProRAW

    fun testProRawSceneStatisticsDrift() {
        activity
        val uri = Uri.fromFile(fixture("IMG_1800.DNG"))
        val out = JSONObject()
        PhotoProcessor(context).use { engine ->
            val gp = engine.decodeGrainPreview(uri)
            val preview = gp.bitmap
            out.put("preview", "${preview.width}x${preview.height}")
                .put("sensor", "${gp.sourceWidth}x${gp.sourceHeight}")
                .put("orientation", gp.sourceExifOrientation)
            try {
                for (token in listOf("KodakPortra400", "NegativeAmberD400")) {
                    val film = engine.films.single { it.token == token }
                    val entry = JSONObject()
                    val (precise, preciseMs) = timing {
                        engine.render(preview, film, {}, { false }, 100, rawUri = uri)
                    }
                    val (interactive1, interactiveMs) = timing {
                        engine.render(preview, film, {}, { false }, 100, rawUri = uri, interactive = true)
                    }
                    val (preciseAgain, _) = timing {
                        engine.render(preview, film, {}, { false }, 100, rawUri = uri)
                    }
                    try {
                        entry.put("interactiveVsPrecise", diff(interactive1, precise))
                        entry.put("preciseRepeat", diff(preciseAgain, precise))
                        entry.put("ms", JSONObject().put("precise", preciseMs)
                            .put("interactive", interactiveMs))
                    } finally {
                        precise.recycle(); interactive1.recycle(); preciseAgain.recycle()
                    }
                    out.put(token, entry)
                }
            } finally { gp.bitmap.recycle() }
        }
        report("proraw", out)
    }

    private fun round4(value: Float): Double = (value * 10000.0).roundToInt() / 10000.0
}
