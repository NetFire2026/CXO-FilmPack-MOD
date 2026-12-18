package dev.cxo.filmpack.app

import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.post.PostEditingSettings
import java.io.File

/**
 * Measurement only: time the 1:1 detail tile in the two renderDngDetail
 * domains on real hardware, three runs each. Fixture /data/local/tmp/indigo.dng.
 * Distinct URIs per domain avoid the RAW store reusing the resident decode.
 */
@Suppress("DEPRECATION")
class RenderDngDetailPerfTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext

    private fun foreground() {
        // MIUI freezes a background instrumentation process between tiles.
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "am start -W -n dev.cxo.filmpack.dbg/dev.cxo.filmpack.app.MainActivity")).use {
            it.bufferedReader().readLines()
        }
    }

    private fun stage(name: String, suffix: String): File {
        return File(context.cacheDir, "detail-perf-$name-$suffix.dng").also { file ->
            if (!file.isFile) {
                ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                    "cat /data/local/tmp/$name")).use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
            }
            assertTrue("Stage $name in /data/local/tmp", file.length() > 1_000_000L)
        }
    }

    private fun measure(domain: String, suffix: String, name: String, forceSrgb: Boolean) {
        foreground()
        val file = stage(name, suffix)
        PhotoProcessor(context).use { engine ->
            val uri = Uri.fromFile(file)
            val film = engine.films.single { it.token == "KodakPortra400" }
            val post = PostEditingSettings()
            // Prime the RAW store so renderDetail takes the intended route,
            // and obtain the exact drawable geometry the preview uses.
            val drawableWidth: Int
            val drawableHeight: Int
            if (forceSrgb) {
                // openIfRaw decodes into srgb_encoded; isAppleProRaw(uri) then
                // reports false and renderDetail falls through to openIfRaw.
                // Do NOT call decodePreview here: it re-primes the store into
                // prophoto_linear_q15 and the tile silently goes ProRAW again.
                RawPhotoStore(context).use { store ->
                    store.openIfRaw(uri)?.close()
                }
                // indigo.dng: sensor 8064x6048, orientation 6 -> display
                // 6048x8064 -> 1280-long-edge drawable 960x1280.
                drawableWidth = 960
                drawableHeight = 1280
            } else {
                val preview = engine.decodePreview(uri)
                drawableWidth = preview.width
                drawableHeight = preview.height
                preview.recycle()
            }
            val view = 100f
            val window = DetailWindow(
                (drawableWidth - view) / 2f, (drawableHeight - view) / 2f,
                (drawableWidth + view) / 2f, (drawableHeight + view) / 2f,
                8f, drawableWidth, drawableHeight,
            )
            repeat(3) { attempt ->
                val start = SystemClock.elapsedRealtime()
                val tile = engine.renderDetail(uri, film, 100, null, post, window)
                val wall = SystemClock.elapsedRealtime() - start
                val rawDetail = ParcelFileDescriptor.AutoCloseInputStream(
                    instrumentation.uiAutomation.executeShellCommand("logcat -d -t 200 -s CXOPerf:I")).use {
                    it.bufferedReader().readLines().lastOrNull { line -> line.contains("RAW_DETAIL ") }
                }
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("detailPerf", "domain=$domain attempt=$attempt wallMs=$wall " +
                        "tile=${tile?.bitmap?.width}x${tile?.bitmap?.height} " +
                        "rawDetail=${rawDetail?.substringAfter("RAW_DETAIL ")}")
                })
                tile?.bitmap?.recycle()
            }
        }
    }

    fun testProRawDetailTiles() {
        measure("prophoto_linear_q15", "proraw", "indigo.dng", forceSrgb = false)
    }

    fun testSrgb16DetailTiles() {
        measure("srgb_encoded", "srgb", "indigo.dng", forceSrgb = true)
    }

    /** Same-process A/B: worker count vs tile elapsed, both domains. */
    fun testWorkerScaling() {
        foreground()
        for (forceSrgb in listOf(false, true)) {
            val tag = if (forceSrgb) "srgb" else "proraw"
            val file = stage("indigo.dng", "scale-$tag")
            val uri = Uri.fromFile(file)
            PhotoProcessor(context).use { engine ->
                val film = engine.films.single { it.token == "KodakPortra400" }
                val dw: Int
                val dh: Int
                if (forceSrgb) {
                    RawPhotoStore(context).use { store -> store.openIfRaw(uri)?.close() }
                    dw = 960; dh = 1280
                } else {
                    val preview = engine.decodePreview(uri)
                    dw = preview.width; dh = preview.height
                    preview.recycle()
                }
                val view = 100f
                val window = DetailWindow((dw - view) / 2f, (dh - view) / 2f,
                    (dw + view) / 2f, (dh + view) / 2f, 8f, dw, dh)
                // Warm the transform cache identically for every worker count.
                engine.rawPipeline.detailWorkerOverride = 1
                engine.renderDetail(uri, film, 100, null, PostEditingSettings(), window)?.bitmap?.recycle()
                for (workers in listOf(1, 2, 4, 8)) {
                    engine.rawPipeline.detailWorkerOverride = workers
                    val samples = ArrayList<Long>()
                    repeat(3) {
                        val start = SystemClock.elapsedRealtime()
                        engine.renderDetail(uri, film, 100, null, PostEditingSettings(), window)?.bitmap?.recycle()
                        samples.add(SystemClock.elapsedRealtime() - start)
                    }
                    instrumentation.sendStatus(2, Bundle().apply {
                        putString("detailPerf", "scale domain=$tag workers=$workers samples=${samples.joinToString("/")}")
                    })
                }
                engine.rawPipeline.detailWorkerOverride = 0
            }
        }
    }
}
