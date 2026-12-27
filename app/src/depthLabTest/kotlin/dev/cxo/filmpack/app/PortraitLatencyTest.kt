package dev.cxo.filmpack.app

import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.util.Log
import dev.cxo.filmpack.app.post.PostEditingSettings
import dev.cxo.filmpack.core.PostProcessSettings
import java.io.File

class PortraitLatencyTest : InstrumentationTestCase() {
    fun testLensCacheKeepsOnlyCompleteMatchingFrames() {
        PhotoProcessor(instrumentation.targetContext).use { processor ->
            var reads = 0
            fun read(key:String?, cancel:Boolean = false):Short {
                val reader = ExperimentalPipeline.cachedLensReader(processor,key,2,2,emptyList(),{cancel}) {
                    { y, _, dst -> reads++; dst.fill((y+reads).toShort()) }
                }
                return ShortArray(6).also { reader(1,1,it) }[0]
            }
            ExperimentalLab.facade.takeRecentDiagnostics()
            val a = read("Aa")
            assertEquals(a,read("Aa"))
            assertEquals(2,reads)
            assertFalse(a==read("BB"))
            assertEquals(4,reads)
            try { read("cancel",true); fail("Cancelled frame") }
            catch (_: java.util.concurrent.CancellationException) { assertEquals(4,reads) }
            read("cancel")
            assertEquals(6,reads)
            processor.beginImport()
            read("cancel")
            assertEquals(8,reads)
        }
    }

    fun testPreviewSensorRowsKeepLinearCodesAndSampleOnlyRequestedRows() {
        val rows = mutableListOf<Int>()
        var cancel = false
        val read = ExperimentalPipeline.previewSensorRows(13, 11, 5, 4, { y, n, dst ->
            assertEquals(1, n)
            rows.add(y)
            for (i in dst.indices) dst[i] = (40000 + 100 * y + i).toShort()
        }, { cancel })
        val result = ShortArray(30)
        read(1, 2, result)
        assertEquals(listOf(2, 5), rows)
        for (r in 0..1) for (x in 0..4) for (c in 0..2) {
            val expected = 40000 + rows[r] * 100 + (x * 13 / 5) * 3 + c
            assertEquals(expected, result[r*15 + x*3 + c].toInt() and 65535)
        }
        cancel = true
        try { read(0, 1, result); fail("Cancellation ignored") }
        catch (_: java.util.concurrent.CancellationException) { assertEquals(2, rows.size) }
    }

    fun testOptionalCameraPreview() = runPreview(false)
    fun testOptionalCombinedPreview() = runPreview(true)

    private fun runPreview(combined: Boolean) {
        val context = instrumentation.targetContext
        val file = File.createTempFile("portrait-", ".RW2", context.cacheDir)
        try {
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                "cat /data/local/tmp/P1055542.RW2")).use { input -> file.outputStream().use { input.copyTo(it) } }
            if (file.length() < 1024) return
            val uri = Uri.fromFile(file)
            PhotoProcessor(context).use { engine ->
                val source = engine.decodePreview(uri)
                val fast = Bitmap.createScaledBitmap(source, source.width / 2, source.height / 2, true)
                val film = engine.films.firstOrNull { combined && it.token == "FujiPro400H" } ?: engine.films.first()
                if (combined) {
                    val lens = LensRecipe("ZEISS_BIOTAR", 1.4f, .5f, .4f)
                    for (i in 0..5) {
                        val quick = i != 3 && i != 5
                        val input = if (quick) fast else source
                        val post = PostEditingSettings(
                            lens = lens.copy(enabled = i >= 2),
                            development = PostProcessSettings(brightness = 10+i),
                            experimental = ExperimentalSettings(portrait = PortraitConfig(enabled = i != 0, smooth = 40)))
                        val start = SystemClock.elapsedRealtime()
                        val result = engine.render(input, film, {}, {false}, rawUri=uri, post=post, interactive=quick)
                        val elapsed = SystemClock.elapsedRealtime()-start
                        val diag = ExperimentalLab.facade.takeRecentDiagnostics()
                        Log.i("CXOCombo", "step=$i fast=$quick ms=$elapsed diag=${diag.map { it.userMessage }}")
                        assertEquals(input.width,result.width)
                        assertEquals(input.height,result.height)
                        result.recycle()
                    }
                    fast.recycle()
                    source.recycle()
                    return
                }
                for ((i, amount) in listOf(0, 40, 50, 60, 70, 70, 70, 80).withIndex()) {
                    val quick = i != 1 && i < 5
                    val input = if (quick) fast else source
                    val post = PostEditingSettings(
                        development = PostProcessSettings(exposureEv = if (i >= 4) 0.25f else 0f),
                        experimental = ExperimentalSettings(portrait = PortraitConfig(enabled = amount > 0, smooth = amount, acne = if (i >= 6) 40 else 0)))
                    val start = SystemClock.elapsedRealtime()
                    val result = engine.render(input, film, {}, { false }, rawUri = uri, post = post, interactive = quick)
                    Log.i("CXOBench", "step=$i fast=$quick ms=${SystemClock.elapsedRealtime()-start} diag=${ExperimentalLab.facade.takeRecentDiagnostics().map { it.userMessage }}")
                    assertEquals(input.width, result.width)
                    result.recycle()
                }
                fast.recycle()
                source.recycle()
            }
        } finally { file.delete() }
    }
}
