package dev.cxo.filmpack.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.ExifInterface
import android.net.Uri
import android.test.InstrumentationTestCase
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

@Suppress("DEPRECATION")
class ExportExifTest : InstrumentationTestCase() {
    private val context: Context get() = instrumentation.targetContext

    fun testReadAndApplyPreservesGpsAndCameraTags() {
        val source = temporaryJpeg()
        val output = temporaryJpeg()
        try {
            ExifInterface(source.path).apply {
                setAttribute(ExifInterface.TAG_MAKE, "Google")
                setAttribute(ExifInterface.TAG_MODEL, "Pixel 11 Pro")
                setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:08:18 01:38:23")
                setAttribute(ExifInterface.TAG_F_NUMBER, "18/10")
                setAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS, "56")
                setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
                setAttribute(ExifInterface.TAG_GPS_LATITUDE, "37/1,46/1,1234/100")
                setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, "W")
                setAttribute(ExifInterface.TAG_GPS_LONGITUDE, "122/1,25/1,678/100")
                saveAttributes()
            }
            val attributes = ExportExif.read(context, Uri.fromFile(source))
            assertEquals("Google", attributes[ExifInterface.TAG_MAKE])
            assertEquals("37/1,46/1,1234/100", attributes[ExifInterface.TAG_GPS_LATITUDE])
            assertEquals("122/1,25/1,678/100", attributes[ExifInterface.TAG_GPS_LONGITUDE])

            ExportExif.apply(context, Uri.fromFile(output), attributes, 6)
            val result = ExifInterface(output.path)
            assertEquals("6", result.getAttribute(ExifInterface.TAG_ORIENTATION))
            assertEquals("Google", result.getAttribute(ExifInterface.TAG_MAKE))
            assertEquals("Pixel 11 Pro", result.getAttribute(ExifInterface.TAG_MODEL))
            assertEquals("2026:08:18 01:38:23", result.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
            // ExifInterface stores FNumber as a double and re-normalizes "18/10"
            // to "1.8" on read; compare numerically instead of byte-for-byte.
            assertEquals(
                attributes[ExifInterface.TAG_F_NUMBER]?.toDoubleOrNull(),
                result.getAttribute(ExifInterface.TAG_F_NUMBER)?.toDoubleOrNull(),
            )
            assertEquals("N", result.getAttribute(ExifInterface.TAG_GPS_LATITUDE_REF))
            assertEquals("37/1,46/1,1234/100", result.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
            assertEquals("W", result.getAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF))
            assertEquals("122/1,25/1,678/100", result.getAttribute(ExifInterface.TAG_GPS_LONGITUDE))
        } finally {
            source.delete(); output.delete()
        }
    }

    /** Google DNG keeps IFD0 near EOF; the reader must seek to the tail instead
     * of assuming metadata lives in the first bytes. */
    fun testTrailingTiffIfdIsReadWithoutLoadingWholeFile() {
        val source = File(context.cacheDir, "cxo-exif-dng-${UUID.randomUUID()}.dng")
        try {
            val size = 2 * 1024 * 1024
            val ifd0 = size - 512
            val gpsIfd = size - 400
            val rationals = size - 200
            val header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            header.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(ifd0)
            val tail = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
            tail.putShort(2) // IFD0 entries
            entry(tail, 0x0112, 3, 1, 1L) // orientation
            entry(tail, 0x8825, 4, 1, gpsIfd.toLong()) // GPS IFD pointer
            tail.putInt(0) // next IFD
            tail.position(gpsIfd - ifd0)
            tail.putShort(4) // GPS entries
            entry(tail, 0x0001, 2, 2, 0x004e) // "N\0" inline
            entry(tail, 0x0002, 5, 3, rationals.toLong())
            entry(tail, 0x0003, 2, 2, 0x0057) // "W\0" inline
            entry(tail, 0x0004, 5, 3, (rationals + 24).toLong())
            tail.putInt(0)
            tail.position(rationals - ifd0)
            listOf(37L to 1L, 46L to 1L, 1234L to 100L, 122L to 1L, 25L to 1L, 678L to 100L)
                .forEach { (n, d) -> tail.putInt(n.toInt()).putInt(d.toInt()) }
            RandomAccessFile(source, "rw").use { file ->
                file.setLength(size.toLong())
                file.write(header.array())
                file.seek(ifd0.toLong())
                file.write(tail.array())
            }
            val attributes = ExportExif.read(context, Uri.fromFile(source))
            assertEquals("N", attributes[ExifInterface.TAG_GPS_LATITUDE_REF])
            assertEquals("37/1,46/1,1234/100", attributes[ExifInterface.TAG_GPS_LATITUDE])
            assertEquals("W", attributes[ExifInterface.TAG_GPS_LONGITUDE_REF])
            assertEquals("122/1,25/1,678/100", attributes[ExifInterface.TAG_GPS_LONGITUDE])
        } finally {
            source.delete()
        }
    }

    fun testEmptyAttributesDoNotTouchOutput() {
        val output = temporaryJpeg()
        try {
            val before = output.readBytes()
            ExportExif.apply(context, Uri.fromFile(output), emptyMap(), 1)
            assertTrue(output.readBytes().contentEquals(before))
        } finally {
            output.delete()
        }
    }

    /** M14: cancellation must abort the EXIF read and copy-back instead of
     *  finishing the whole stage; the caller then deletes the output. */
    fun testCancelledExifApplyAndReadThrowCancellation() {
        val output = temporaryJpeg()
        try {
            ExifInterface(output.path).apply {
                setAttribute(ExifInterface.TAG_MAKE, "Google")
                saveAttributes()
            }
            val attributes = ExportExif.read(context, Uri.fromFile(output))
            assertTrue(attributes.containsKey(ExifInterface.TAG_MAKE))
            val cancelledRead = runCatching {
                ExportExif.read(context, Uri.fromFile(output)) { true }
            }.exceptionOrNull()
            assertTrue("cancelled read must throw CancellationException: $cancelledRead",
                cancelledRead is java.util.concurrent.CancellationException)
            val cancelledApply = runCatching {
                ExportExif.apply(context, Uri.fromFile(output), attributes, 1) { true }
            }.exceptionOrNull()
            assertTrue("cancelled apply must throw CancellationException: $cancelledApply",
                cancelledApply is java.util.concurrent.CancellationException)
            // The output is untouched because cancellation happened before staging.
            assertEquals("Google", ExifInterface(output.path).getAttribute(ExifInterface.TAG_MAKE))
        } finally {
            output.delete()
        }
    }

    /** B-4: the production path encodes straight into a staged cache file
     * and [ExportExif.commit] adds the tags there and copies to the
     * destination once. `apply` is now a thin wrapper over that same path. */
    fun testStageCommitWritesMetadataInOneDestinationPass() {
        val output = temporaryJpeg()
        val staged = ExportExif.stage(context.cacheDir)
        try {
            val attributes = mapOf(
                ExifInterface.TAG_MAKE to "Google",
                ExifInterface.TAG_MODEL to "Pixel 11 Pro",
                ExifInterface.TAG_GPS_LATITUDE_REF to "N",
                ExifInterface.TAG_GPS_LATITUDE to "37/1,46/1,1234/100",
                ExifInterface.TAG_GPS_LONGITUDE_REF to "W",
                ExifInterface.TAG_GPS_LONGITUDE to "122/1,25/1,678/100",
            )
            // The encoder writes fresh pixels into the staged file, exactly as
            // PhotoProcessor.writeExport does before commit.
            val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            try {
                for (y in 0 until 8) for (x in 0 until 8) bitmap.setPixel(x, y, Color.rgb(200, 40, 90))
                java.io.FileOutputStream(staged.file).use {
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)
                }
            } finally {
                bitmap.recycle()
            }
            ExportExif.commit(context, Uri.fromFile(output), staged, attributes, 6)
            assertFalse("staged file must be deleted after commit", staged.file.exists())
            val result = ExifInterface(output.path)
            assertEquals("6", result.getAttribute(ExifInterface.TAG_ORIENTATION))
            assertEquals("Google", result.getAttribute(ExifInterface.TAG_MAKE))
            assertEquals("Pixel 11 Pro", result.getAttribute(ExifInterface.TAG_MODEL))
            assertEquals("N", result.getAttribute(ExifInterface.TAG_GPS_LATITUDE_REF))
            assertEquals("37/1,46/1,1234/100", result.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
            assertEquals("W", result.getAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF))
            assertEquals("122/1,25/1,678/100", result.getAttribute(ExifInterface.TAG_GPS_LONGITUDE))
        } finally {
            staged.file.delete()
            output.delete()
        }
    }

    private fun temporaryJpeg(): File {
        val file = File(context.cacheDir, "cxo-exif-${UUID.randomUUID()}.jpg")
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        try {
            for (y in 0 until 8) for (x in 0 until 8) bitmap.setPixel(x, y, Color.rgb(x * 30, y * 30, 120))
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        } finally {
            bitmap.recycle()
        }
        return file
    }

    private fun entry(buffer: ByteBuffer, tag: Int, type: Int, count: Int, value: Long) {
        buffer.putShort(tag.toShort()).putShort(type.toShort()).putInt(count)
        if (type == 3 && count == 1) buffer.putShort(value.toShort()).putShort(0)
        else buffer.putInt(value.toInt())
    }
}
