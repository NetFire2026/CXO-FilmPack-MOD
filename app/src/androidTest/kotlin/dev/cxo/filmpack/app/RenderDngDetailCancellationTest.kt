package dev.cxo.filmpack.app

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.post.PostEditingSettings
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Cancellation / failure propagation through the parallel detail-tile row
 * chunks (runDetailChunks). The preview path had this covered by
 * PreviewParallelTest; the detail path reused the scheduler without a
 * dedicated test. Each case runs with several worker counts, then confirms the
 * shared daemon pool is still usable afterwards.
 *
 * Uses the staged Indigo DNG via the ProRAW detail route (decodePreview primes
 * the store as prophoto_linear_q15, so renderDetail calls renderDngDetail).
 * Fixture: /data/local/tmp/indigo.dng.
 */
@Suppress("DEPRECATION")
class RenderDngDetailCancellationTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext

    private fun staged(): File {
        val file = File(context.cacheDir, "detail-cancel-fixture.dng")
        if (!file.isFile || file.length() < 1024) {
            ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("cat /data/local/tmp/indigo.dng")
            ).use { input -> file.outputStream().use { input.copyTo(it) } }
        }
        assertTrue("Stage indigo.dng in /data/local/tmp", file.length() > 1_000_000L)
        return file
    }

    private fun foreground() {
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(
                "am start -W -n dev.cxo.filmpack.dbg/dev.cxo.filmpack.app.MainActivity")
        ).use { it.bufferedReader().readLines() }
    }

    fun testDetailCancellationPropagatesAndPoolReuses() {
        foreground()
        val uri = Uri.fromFile(staged())
        PhotoProcessor(context).use { engine ->
            val film = engine.films.single { it.token == "KodakPortra400" }
            val post = PostEditingSettings()
            val preview = engine.decodePreview(uri)
            val dw = preview.width
            val dh = preview.height
            preview.recycle()
            val win = DetailWindow((dw - 61f) / 2, (dh - 61f) / 2,
                (dw + 61f) / 2, (dh + 61f) / 2, 7f, dw, dh)
            // Prime the decoded DNG so the cancelled call only exercises the
            // detail chunk rows, not stage/decode cancellation.
            engine.rawPipeline.detailWorkerOverride = 4
            engine.renderDetail(uri, film, 100, null, post, win)?.bitmap?.recycle()
            try {
                for (workers in listOf(2, 4, 8)) {
                    engine.rawPipeline.detailWorkerOverride = workers
                    val calls = AtomicInteger()
                    try {
                        engine.renderDetail(uri, film, 100, null, post, win,
                            cancelled = { calls.incrementAndGet() > 12 })
                        fail("Expected cancellation with workers=$workers (calls=${calls.get()})")
                    } catch (expected: CancellationException) {
                        android.util.Log.i("CXODetailCancel", "workers=$workers cancelled at calls=${calls.get()}: ${expected.message}")
                        assertTrue("cancellation observed (workers=$workers)", calls.get() > 3)
                    }
                    assertTrue("cancel flag must reach detail render (workers=$workers)", calls.get() > 12)
                }
                // A cancelled parallel call leaves the shared pool usable.
                engine.rawPipeline.detailWorkerOverride = 4
                engine.renderDetail(uri, film, 0, null, post, win)?.bitmap?.recycle()
            } finally {
                engine.rawPipeline.detailWorkerOverride = 0
            }
        }
    }

    fun testDetailFailureIdentityAcrossChunks() {
        foreground()
        val uri = Uri.fromFile(staged())
        PhotoProcessor(context).use { engine ->
            val film = engine.films.single { it.token == "KodakPortra400" }
            val post = PostEditingSettings()
            val preview = engine.decodePreview(uri)
            val dw = preview.width
            val dh = preview.height
            preview.recycle()
            val win = DetailWindow((dw - 61f) / 2, (dh - 61f) / 2,
                (dw + 61f) / 2, (dh + 61f) / 2, 7f, dw, dh)
            val boom = IllegalStateException("detail chunk failed")
            engine.rawPipeline.detailWorkerOverride = 4
            engine.renderDetail(uri, film, 100, null, post, win)?.bitmap?.recycle()
            try {
                for (workers in listOf(2, 4, 8)) {
                    engine.rawPipeline.detailWorkerOverride = workers
                    val calls = AtomicInteger()
                    try {
                        engine.renderDetail(uri, film, 100, null, post, win,
                            cancelled = {
                                if (calls.incrementAndGet() > 12) throw boom
                                false
                            })
                        fail("Expected failure with workers=$workers (calls=${calls.get()})")
                    } catch (actual: IllegalStateException) {
                        assertSame("failure identity with workers=$workers", boom, actual)
                    }
                }
                engine.rawPipeline.detailWorkerOverride = 4
                engine.renderDetail(uri, film, 0, null, post, win)?.bitmap?.recycle()
            } finally {
                engine.rawPipeline.detailWorkerOverride = 0
            }
        }
    }
}
