package dev.cxo.filmpack.app

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import android.util.Log
import java.io.File

/** Real camera RAW routes after the LibRaw admission refactor: each route
 * still decodes once, rejects malformed input with the same IOException
 * contract, and produces readable pixel rows. Needs PreviewCpuPerf.ARW staged
 * in /data/local/tmp (the same a6000 ARW used by PreviewCpuPerfTest). */
@Suppress("DEPRECATION")
class RawMultipassTest : InstrumentationTestCase() {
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

    fun testCameraSrgbAndEmbeddedRoutesDecodeRealRaw() {
        val file = staged("PreviewCpuPerf.ARW")
        val uri = Uri.fromFile(file)
        RawPhotoStore(context).use { store ->
            requireNotNull(store.openCameraIfRaw(uri)).use { raw ->
                assertEquals(6000, raw.width); assertEquals(4000, raw.height)
                assertTrue(raw.orientation in 1..8)
                assertTrue(raw.rawBps in 1..16)
                assertTrue(raw.maximumAfterProcess > 0)
                val row = ShortArray(raw.width * 3)
                for (y in listOf(0, raw.height / 2, raw.height - 1)) {
                    raw.readRows(y, 1, row)
                    assertTrue("row $y is all zero", row.any { it.toInt() != 0 })
                    assertTrue("row $y has no variation", row.any { it.toInt() != row[0].toInt() })
                }
                val window = ShortArray(600 * 3)
                raw.readRowWindow(raw.height / 2, 1000, 600, window)
                assertTrue("column window is all zero", window.any { it.toInt() != 0 })
                Log.i("CXOPerf", "RAW_MULTIPASS camera=${raw.width}x${raw.height} " +
                    "model=${raw.model} make=${raw.make} bps=${raw.rawBps}")
            }
            // Cached reopen must still return a live independent reader.
            requireNotNull(store.openCameraIfRaw(uri)).use { raw ->
                assertEquals(6000, raw.width)
                val row = ShortArray(raw.width * 3)
                raw.readRows(raw.height - 1, 1, row)
                assertTrue(row.any { it.toInt() != 0 })
            }
            // sRGB bridge route (decodeFallbackSrgb admission path).
            requireNotNull(store.openIfRaw(uri)).use { photo ->
                assertEquals(6000, photo.width); assertEquals(4000, photo.height)
                Log.i("CXOPerf", "RAW_MULTIPASS srgb=${photo.width}x${photo.height}")
            }
            // Embedded preview uses its own single LibRaw open.
            val embedded = requireNotNull(store.openEmbeddedJpeg(uri))
            assertTrue(embedded.second.size > 1000)
            assertTrue(embedded.first in 0..8)
            Log.i("CXOPerf", "RAW_MULTIPASS embeddedFlip=${embedded.first} bytes=${embedded.second.size}")
        }
    }

    fun testTruncatedRawKeepsIOExceptionContract() {
        // A truncated RAW extension reaches the native decoder and reports the
        // same IOException contract as before the admission refactor (not a
        // crash or a silent success).
        val directory = File(context.cacheDir, "multipass-reject").also { it.mkdirs() }
        try {
            val truncated = File(directory, "truncated.ARW").apply {
                writeBytes(byteArrayOf(0x49, 0x49, 0x2a, 0, 8, 0, 0, 0))
            }
            RawPhotoStore(context).use { store ->
                try {
                    store.openCameraIfRaw(Uri.fromFile(truncated))
                    fail("Truncated RAW must fail")
                } catch (_: java.io.IOException) { }
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
