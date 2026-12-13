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
import android.test.InstrumentationTestCase
import java.io.File
import java.util.UUID

/** End-to-end geotag carry-over from a real Google-style RAW (GPS in EXIF with
 * a binary GPSVersionID) into an exported JPEG. Regression for the corrupt GPS
 * IFD that wiped latitude/longitude on Google RAW exports. */
@Suppress("DEPRECATION")
class ExifGpsRoundTripTest : InstrumentationTestCase() {
    private val context: Context get() = instrumentation.targetContext
    private val resolver get() = context.contentResolver

    fun testGoogleRawGpsSurvivesCarryOver() {
        val dir = File(context.getExternalFilesDir(null), "")
        val source = File(dir, "src_gps.dng")
        if (!source.exists()) fail("fixture missing: ${source.path}")

        val attrs = ExportExif.read(context, Uri.fromFile(source))
        // The binary GPSVersionID must be filtered out.
        assertNull("GPSVersionID must not be carried (binary field)", attrs[ExifInterface.TAG_GPS_VERSION_ID])
        assertEquals("21/1,27/1,1242075/32768", attrs[ExifInterface.TAG_GPS_LATITUDE])
        assertEquals("109/1,2/1,1878963/32768", attrs[ExifInterface.TAG_GPS_LONGITUDE])

        // Fresh JPEG destination, then carry the attributes over.
        val dest = File(context.cacheDir, "cxo-gps-${UUID.randomUUID()}.jpg")
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        try {
            for (y in 0 until 16) for (x in 0 until 16) bitmap.setPixel(x, y, Color.rgb(x * 15, y * 15, 90))
            dest.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        } finally {
            bitmap.recycle()
        }
        try {
            ExportExif.apply(context, Uri.fromFile(dest), attrs, 1)
            val result = ExifInterface(dest.path)
            assertEquals("N", result.getAttribute(ExifInterface.TAG_GPS_LATITUDE_REF))
            assertEquals("21/1,27/1,1242075/32768", result.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
            assertEquals("E", result.getAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF))
            assertEquals("109/1,2/1,1878963/32768", result.getAttribute(ExifInterface.TAG_GPS_LONGITUDE))
        } finally {
            dest.delete()
        }
    }
}
