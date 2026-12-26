package dev.cxo.filmpack.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM tests for the diagnostic location redaction applied to logcat and
 * diag.log. The sanitizer must keep debugging value (metrics, extensions,
 * error classes) while removing gallery structure and absolute paths. */
class DiagSanitizerTest {
    @Test
    fun contentUrisAreRedactedKeepingExtension() {
        assertEquals(
            "thumb done uri=content://[uri.jpg] size=12345",
            DiagSanitizer.sanitize(
                "thumb done uri=content://media/external/images/media/12345.JPG size=12345"),
        )
        assertEquals(
            "open failed content://[uri]",
            DiagSanitizer.sanitize("open failed content://com.android.providers.media/documents/19"),
        )
    }

    @Test
    fun fileUrisAndAbsolutePathsAreRedacted() {
        assertEquals(
            "file://[path.png]",
            DiagSanitizer.sanitize("file:///storage/emulated/0/DCIM/IMG_0001.png"),
        )
        assertEquals(
            "cache=[path.arw]",
            DiagSanitizer.sanitize("cache=/data/user/0/dev.cxo.filmpack.dbg/cache/raw-fixtures/PreviewCpuPerf.ARW"),
        )
        assertEquals(
            "copy from [path.dng] failed",
            DiagSanitizer.sanitize("copy from C:\\Users\\me\\Pictures\\shot.dng failed"),
        )
    }

    @Test
    fun posixPathsWithSpacesAreRedactedToTheExtension() {
        // C-2: an album name with a space used to stop the match at "My".
        assertEquals(
            "open [path.jpg] failed",
            DiagSanitizer.sanitize("open /storage/emulated/0/DCIM/My Album/IMG_1.jpg failed"),
        )
        assertEquals(
            "[path.png]",
            DiagSanitizer.sanitize("/data/user/0/dev.cxo.filmpack.dbg/cache/raw fixtures/a b c.png"),
        )
    }

    @Test
    fun metricsAndPlainMessagesPassThrough() {
        val plain = "render row y=1280 of 3024 elapsedMs=97 area=4096 scale=1/2"
        assertEquals(plain, DiagSanitizer.sanitize(plain))
        val dots = "progress 1280x960 -> 640x480 quality=98"
        assertEquals(dots, DiagSanitizer.sanitize(dots))
    }

    @Test
    fun multipleLocationsInOneMessageAreAllRedacted() {
        assertEquals(
            "move content://[uri.jpg] -> [path.jpg]",
            DiagSanitizer.sanitize("move content://media/external/images/9.jpg -> /data/local/tmp/x.jpg"),
        )
    }

    @Test
    fun extensionHelperHandlesEdgeCases() {
        assertEquals(".dng", DiagSanitizer.extension("x/y/shot.DNG"))
        assertEquals("", DiagSanitizer.extension("x/y/12345"))
        assertEquals("", DiagSanitizer.extension("x/y/trailing."))
        assertEquals(".arw", DiagSanitizer.extension("x/y/a.b.arw"))
    }

    @Test
    fun throwableMessagesWouldBeSanitizedTheSameWay() {
        val ioMessage = "openInputStream content://media/external/images/media/42 failed"
        val sanitized = "openInputStream content://[uri] failed"
        assertEquals(sanitized, DiagSanitizer.sanitize(ioMessage))
    }

    @Test
    fun throwableTextKeepsCategoryAndFramesButRedactsLocations() {
        // The logcat sink used to hand the Throwable object to Log.w, which
        // prints its message and the whole "Caused by" chain unredacted.
        val cause = java.io.IOException("decode content://media/external/photo/4751.NEF failed")
        val failure = IllegalStateException(
            "open /data/user/0/dev.cxo.filmpack.dbg/cache/raw-sandbox/source.raw failed", cause)
        val text = DiagSanitizer.sanitizeThrowable(failure)
        assertTrue(text, text.startsWith(
            "java.lang.IllegalStateException: open [path.raw] failed"))
        assertTrue(text, text.contains("Caused by: java.io.IOException: decode content://[uri.nef] failed"))
        assertTrue(text, text.contains("at dev.cxo.filmpack.app.DiagSanitizerTest"))
        assertFalse(text, text.contains("4751.NEF"))
        assertFalse(text, text.contains("/data/user/0"))
        assertFalse(text, text.contains("raw-sandbox"))
    }
}
