package dev.cxo.filmpack.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.test.InstrumentationTestCase
import java.io.File
import java.util.UUID

/** End-to-end regression for the "export reports success but the file vanishes"
 * bug. The old ExportExif.apply handed a MediaStore "rw" descriptor straight to
 * ExifInterface.saveAttributes, whose delete+rename broke the MediaStore row.
 * These tests exercise a real MediaStore pending entry, the same target the
 * batch exporter writes to on Android 10+. */
@Suppress("DEPRECATION")
class ExifMediaStoreRegressionTest : InstrumentationTestCase() {
    private val context: Context get() = instrumentation.targetContext
    private val resolver get() = context.contentResolver

    /** Control probe for the v1 technique. Older Android releases corrupted the
     * MediaStore entry when ExifInterface.saveAttributes ran on a "rw" fd
     * (delete+rename). Newer releases keep the entry intact, so this records
     * the platform's behaviour instead of requiring the legacy corruption.
     * The shipped fix is verified by [testV2ApplyKeepsMediaStoreFileAndExif]. */
    fun testV1DirectFdSaveAttributesOutcomeIsRecorded() {
        val uri = createPendingJpeg()
        try {
            val (source, attrs) = sourceWithExif()
            writeJpeg(uri, source)
            // IS_PENDING=1 makes MediaStore's SIZE column unreliable; read the
            // real bytes instead of trusting the metadata query.
            val before = readAll(uri)
            assertTrue("precondition: ${before.size} bytes", before.size > 2 && before[0] == 0xff.toByte() && before[1] == 0xd8.toByte())

            // Exactly what v1 did: rw fd handed to ExifInterface.saveAttributes.
            runCatching {
                resolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                    ExifInterface(pfd.fileDescriptor).apply {
                        setAttribute(ExifInterface.TAG_MAKE, "ShouldCorrupt")
                        saveAttributes()
                    }
                }
            }

            val after = readAll(uri)
            val intactJpeg = after.size > 2 && after[0] == 0xff.toByte() && after[1] == 0xd8.toByte()
            if (!intactJpeg) {
                // Legacy platform: the rw fd technique broke the entry, which is
                // exactly the failure the staged "wt" apply exists to avoid.
                android.util.Log.i("CXOExif", "v1 direct fd reproduced legacy MediaStore corruption: ${after.size} bytes")
            } else {
                // API 37 keeps the row readable. The entry must still be a valid
                // JPEG with the EXIF block rewritten by the same code path.
                val check = File(context.cacheDir, "cxo-v1-check-${UUID.randomUUID()}.jpg")
                try {
                    check.writeBytes(after)
                    val result = ExifInterface(check.path)
                    android.util.Log.i("CXOExif", "v1 direct fd left entry intact: ${after.size} bytes, " +
                        "make=${result.getAttribute(ExifInterface.TAG_MAKE)}")
                    assertEquals("ShouldCorrupt", result.getAttribute(ExifInterface.TAG_MAKE))
                } finally { check.delete() }
            }
            source.delete()
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    /** The fix: staged temp file + "wt" copy keeps the file visible and intact,
     * with the carried EXIF tags present after finalize. */
    fun testV2ApplyKeepsMediaStoreFileAndExif() {
        val uri = createPendingJpeg()
        try {
            val (source, attrs) = sourceWithExif()
            writeJpeg(uri, source)

            ExportExif.apply(context, uri, attrs, 6)

            // BatchPhotoExporter.finalize equivalent.
            if (Build.VERSION.SDK_INT >= 29) {
                resolver.update(uri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null)
            }

            val size = sizeOf(uri)
            assertTrue("exported file must stay on disk, size=$size", size > 0L)

            val check = File(context.cacheDir, "cxo-check-${UUID.randomUUID()}.jpg")
            resolver.openInputStream(uri)!!.use { check.outputStream().use(it::copyTo) }
            val result = ExifInterface(check.path)
            assertEquals("6", result.getAttribute(ExifInterface.TAG_ORIENTATION))
            assertEquals("Google", result.getAttribute(ExifInterface.TAG_MAKE))
            assertEquals("Pixel 11 Pro", result.getAttribute(ExifInterface.TAG_MODEL))
            assertEquals("37/1,46/1,1234/100", result.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
            assertEquals("122/1,25/1,678/100", result.getAttribute(ExifInterface.TAG_GPS_LONGITUDE))

            source.delete(); check.delete()
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    private fun createPendingJpeg(): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "cxo-exif-reg-${UUID.randomUUID()}.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/CXO FilmPack")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val collection = if (Build.VERSION.SDK_INT >= 29) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        return resolver.insert(collection, values) ?: throw AssertionError("MediaStore insert failed")
    }

    private fun sourceWithExif(): Pair<File, Map<String, String>> {
        val file = File(context.cacheDir, "cxo-src-${UUID.randomUUID()}.jpg")
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        try {
            for (y in 0 until 16) for (x in 0 until 16) bitmap.setPixel(x, y, Color.rgb(x * 15, y * 15, 120))
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        } finally {
            bitmap.recycle()
        }
        val attrs = mapOf(
            ExifInterface.TAG_MAKE to "Google",
            ExifInterface.TAG_MODEL to "Pixel 11 Pro",
            ExifInterface.TAG_GPS_LATITUDE_REF to "N",
            ExifInterface.TAG_GPS_LATITUDE to "37/1,46/1,1234/100",
            ExifInterface.TAG_GPS_LONGITUDE_REF to "W",
            ExifInterface.TAG_GPS_LONGITUDE to "122/1,25/1,678/100",
        )
        ExifInterface(file.path).apply {
            for ((tag, value) in attrs) setAttribute(tag, value)
            saveAttributes()
        }
        return file to attrs
    }

    private fun writeJpeg(uri: Uri, source: File) {
        resolver.openOutputStream(uri, "wt")!!.use { output ->
            source.inputStream().use { it.copyTo(output) }
        }
    }

    private fun sizeOf(uri: Uri): Long = resolver.query(
        uri, arrayOf(OpenableColumns.SIZE), null, null, null
    )?.use { c -> if (c.moveToFirst()) c.getLong(0) else -1L } ?: -1L

    private fun readAll(uri: Uri): ByteArray = resolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)

    private fun readHead(uri: Uri, count: Int): ByteArray {
        val out = ByteArray(count)
        resolver.openInputStream(uri)?.use { input ->
            var off = 0
            while (off < count) {
                val n = input.read(out, off, count - off)
                if (n < 0) break
                off += n
            }
            return if (off == count) out else out.copyOf(off)
        }
        return ByteArray(0)
    }
}
