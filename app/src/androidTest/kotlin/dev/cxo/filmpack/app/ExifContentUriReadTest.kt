package dev.cxo.filmpack.app

import android.content.ContentValues
import android.content.Context
import android.media.ExifInterface
import android.net.Uri
import android.provider.MediaStore
import android.test.InstrumentationTestCase
import java.io.File

/** Gap test between the file-path round-trip and the real app path: the app
 * reads sources through MediaStore content:// Uris (openFileDescriptor),
 * while the earlier regression test used file:// Uris. Same bytes, different
 * read route — both must yield the same GPS attributes. */
@Suppress("DEPRECATION")
class ExifContentUriReadTest : InstrumentationTestCase() {
    private val context: Context get() = instrumentation.targetContext
    private val resolver get() = context.contentResolver

    fun testGpsReadFromMediaStoreContentUri() {
        val fixture = File(context.getExternalFilesDir(null), "src_gps.dng")
        if (!fixture.exists()) fail("fixture missing: ${fixture.path}")

        // Publish the real DNG bytes as our own MediaStore image row.
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "cxo-gap-${System.currentTimeMillis()}.dng")
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/CXO GapTest")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        if (uri == null) {
            fail("insert failed")
            return
        }
        try {
            resolver.openOutputStream(uri)!!.use { out ->
                fixture.inputStream().use { it.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)

            val attrs = ExportExif.read(context, uri)
            val dump = attrs.entries.joinToString("\n") { "${it.key}=${it.value}" }
            assertTrue("read returned nothing via content uri:\n$dump", attrs.isNotEmpty())
            assertNull("GPSVersionID must be filtered (binary field):\n$dump",
                attrs[ExifInterface.TAG_GPS_VERSION_ID])
            assertEquals("content-uri read differs on latitude:\n$dump",
                "21/1,27/1,1242075/32768", attrs[ExifInterface.TAG_GPS_LATITUDE])
            assertEquals("content-uri read differs on longitude:\n$dump",
                "109/1,2/1,1878963/32768", attrs[ExifInterface.TAG_GPS_LONGITUDE])
            assertEquals("N", attrs[ExifInterface.TAG_GPS_LATITUDE_REF])
            assertEquals("E", attrs[ExifInterface.TAG_GPS_LONGITUDE_REF])
        } finally {
            runCatching { resolver.delete(uri, null, null) }
        }
    }
}
