package dev.cxo.filmpack.app

import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.post.PostEditingSettings
import dev.cxo.filmpack.core.NativeGrain8Patch
import java.io.File

/**
 * Bit-exactness of the parallel detail tile against the serial reference.
 * The worker count is an in-process override so no system property leaks
 * between test methods; the fixture is /data/local/tmp/indigo.dng.
 */
@Suppress("DEPRECATION")
class RenderDngDetailParityTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext

    private fun stage(tag: String): File {
        val file = File(context.cacheDir, "detail-parity-$tag.dng")
        if (!file.isFile) {
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                "cat /data/local/tmp/indigo.dng")).use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
        }
        assertTrue("Stage indigo.dng in /data/local/tmp", file.length() > 1_000_000L)
        return file
    }

    /** Native grain layer on the staged DNG sensor grid (4032x3024, EXIF 6). */
    private fun grain(): PhotoGrainLayer {
        val patch = ByteArray(7 * 7 * 3) { (70 + (it * 37 % 115)).toByte() }
        return PhotoGrainLayer(
            3024, 4032, NativeGrain8Patch(patch, 7, 7, 7, IntArray(256) { 32 }),
            sourceWidth = 4032, sourceHeight = 3024, sourceExifOrientation = 6,
        )
    }

    private fun mark(message: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("detailParity", message) })
    }

    private fun foreground() {
        // MIUI freezes a background instrumentation process between tiles;
        // raising our own debug activity keeps the threads runnable.
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "am start -W -n dev.cxo.filmpack.dbg/dev.cxo.filmpack.app.MainActivity")).use {
            it.bufferedReader().readLines()
        }
    }

    private fun parity(tag: String, forceSrgb: Boolean, withGrain: Boolean) {
        foreground()
        val uri = Uri.fromFile(stage(tag))
        mark("tag=$tag staged")
        PhotoProcessor(context).use { engine ->
            val film = engine.films.single { it.token == "KodakPortra400" }
            val post = PostEditingSettings()
            val drawableWidth: Int
            val drawableHeight: Int
            if (forceSrgb) {
                // No decodePreview(): it would re-prime the store as ProRAW.
                RawPhotoStore(context).use { store -> store.openIfRaw(uri)?.close() }
                drawableWidth = 960
                drawableHeight = 1280
            } else {
                mark("tag=$tag decoding preview")
                val preview = engine.decodePreview(uri)
                drawableWidth = preview.width
                drawableHeight = preview.height
                preview.recycle()
            }
            // 61 px at 7x => odd 428 px tile; the sampled sensor columns are
            // sparse because 7x magnification takes every ~7th sensor sample.
            val view = 61f
            val window = DetailWindow(
                (drawableWidth - view) / 2f, (drawableHeight - view) / 2f,
                (drawableWidth + view) / 2f, (drawableHeight + view) / 2f,
                7f, drawableWidth, drawableHeight,
            )
            val layer = if (withGrain) grain() else null
            mark("tag=$tag primed ${drawableWidth}x${drawableHeight} window=$view@7 grain=${layer != null}")
            engine.rawPipeline.detailWorkerOverride = 1
            mark("tag=$tag rendering serial")
            val expected = engine.renderDetail(uri, film, 100, layer, post, window)
            mark("tag=$tag serial done")
            assertNotNull("serial tile $tag", expected)
            val serialAgain = engine.renderDetail(uri, film, 100, layer, post, window)
            mark("tag=$tag serialAgain sameAs=${expected!!.bitmap.sameAs(serialAgain!!.bitmap)}")
            serialAgain.bitmap.recycle()
            try {
                for (workers in listOf(2, 4, 8)) {
                    engine.rawPipeline.detailWorkerOverride = workers
                    mark("tag=$tag rendering workers=$workers")
                    val actual = engine.renderDetail(uri, film, 100, layer, post, window)
                    mark("tag=$tag workers=$workers done")
                    val again = engine.renderDetail(uri, film, 100, layer, post, window)
                    mark("tag=$tag workers=${workers}Again sameAs=${actual!!.bitmap.sameAs(again!!.bitmap)}")
                    again.bitmap.recycle()
                    assertNotNull("workers=$workers tile $tag", actual)
                    try {
                        val same = expected!!.bitmap.sameAs(actual!!.bitmap)
                        if (!same) {
                            val a = IntArray(expected.bitmap.width * expected.bitmap.height)
                            val b = IntArray(actual.bitmap.width * actual.bitmap.height)
                            expected.bitmap.getPixels(a, 0, expected.bitmap.width, 0, 0,
                                expected.bitmap.width, expected.bitmap.height)
                            actual.bitmap.getPixels(b, 0, actual.bitmap.width, 0, 0,
                                actual.bitmap.width, actual.bitmap.height)
                            var count = 0
                            var first = -1
                            var maxDelta = 0
                            var rows = HashSet<Int>()
                            for (i in a.indices) if (a[i] != b[i]) {
                                count++
                                if (first < 0) first = i
                                rows.add(i / expected.bitmap.width)
                                for (c in 0..2) maxDelta = maxOf(maxDelta,
                                    kotlin.math.abs(((a[i] ushr (16 - c * 8)) and 255) -
                                        ((b[i] ushr (16 - c * 8)) and 255)))
                            }
                            mark("tag=$tag workers=$workers diffCount=$count first=$first " +
                                "maxDelta=$maxDelta rows=${rows.size} a=${Integer.toHexString(a[first])} " +
                                "b=${Integer.toHexString(b[first])}")
                        }
                        assertTrue("workers=$workers tag=$tag tile ${expected.bitmap.width}x${expected.bitmap.height} " +
                            "differs from serial", same)
                        instrumentation.sendStatus(2, Bundle().apply {
                            putString("detailParity", "tag=$tag workers=$workers " +
                                "tile=${actual.bitmap.width}x${actual.bitmap.height} sameAs=true")
                        })
                    } finally {
                        actual!!.bitmap.recycle()
                    }
                }
            } finally {
                expected!!.bitmap.recycle()
                engine.rawPipeline.detailWorkerOverride = 0
            }
        }
    }

    fun testProRawParity() = parity("proraw", forceSrgb = false, withGrain = false)
    fun testSrgbParity() = parity("srgb", forceSrgb = true, withGrain = false)
    fun testProRawGrainParity() = parity("proraw-grain", forceSrgb = false, withGrain = true)
}
