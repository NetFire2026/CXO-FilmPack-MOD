package dev.cxo.filmpack.app

import android.content.Context
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.UUID

/** EXIF carry-over for exports.
 *
 * Exports are encoded from pixels, so without an explicit step the output has
 * only the orientation written by the JPEG/TIFF writer. This reads a bounded
 * set of standard tags from the source (JPEG, DNG and camera RAW included) and
 * writes them back after the image bytes are complete. No metadata means no
 * extra I/O and byte-for-byte identical output to the old path.
 *
 * RAW containers are not guaranteed to put their IFDs at the front: Google
 * DNG keeps IFD0 near the end of the file. A seekable descriptor is preferred;
 * the fallback stages a sparse file with the head and tail of the source so
 * ExifInterface can read trailing IFDs without loading the whole photo.
 */
@Suppress("DEPRECATION")
internal object ExportExif {
    private const val WINDOW = 512 * 1024
    private const val MAX_SPARSE = 512L * 1024 * 1024

    private val TAGS = listOf(
        // Capture identity and time.
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_ARTIST,
        ExifInterface.TAG_COPYRIGHT,
        ExifInterface.TAG_IMAGE_DESCRIPTION,
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_OFFSET_TIME,
        ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_SUBSEC_TIME,
        ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        // Exposure and lens.
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_ISO,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_FLASH,
        ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_METERING_MODE,
        ExifInterface.TAG_EXPOSURE_PROGRAM,
        ExifInterface.TAG_SCENE_CAPTURE_TYPE,
        ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
        // Geolocation.
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_PROCESSING_METHOD,
        ExifInterface.TAG_GPS_IMG_DIRECTION,
        ExifInterface.TAG_GPS_IMG_DIRECTION_REF,
        ExifInterface.TAG_GPS_MAP_DATUM,
        ExifInterface.TAG_GPS_SATELLITES,
        ExifInterface.TAG_GPS_STATUS,
        ExifInterface.TAG_GPS_MEASURE_MODE,
        ExifInterface.TAG_GPS_DOP,
        // TAG_GPS_VERSION_ID is deliberately excluded. In DNG files this field
        // is a raw BYTE[4] (e.g. 02 02 00 00); ExifInterface reads it back as a
        // string containing NUL bytes. Re-setting that value on a JPEG makes
        // saveAttributes write a corrupt GPS IFD — the version tag becomes all
        // zeroes, GPSLatitudeRef/Ref entries are dropped and the rational values
        // are overwritten with garbage, silently wiping the geotag.
    )

    /** Returns standard EXIF attributes worth carrying into the export.
     * Failures are non-fatal: an unreadable metadata block must not block an
     * export that can still produce correct pixels.
     */
    fun read(context: Context, uri: Uri): Map<String, String> {
        val exif = readExif(context, uri) ?: return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (tag in TAGS) {
            val value = runCatching { exif.getAttribute(tag) }.getOrNull()
            if (value.isNullOrBlank() || value.length > 4096) continue
            // Binary fields (e.g. GPSVersionID on DNG) are surfaced by
            // ExifInterface as strings containing NUL/control bytes. Writing
            // those back corrupts the target IFD, so never carry them over.
            if (value.any { it == '\u0000' || it < ' ' && it != '\t' && it != '\n' && it != '\r' }) continue
            result[tag] = value
        }
        // Platform ExifInterface exposes two names for the same ISO entry.
        // Setting both makes saveAttributes write conflicting tags.
        if (result.containsKey(ExifInterface.TAG_ISO_SPEED_RATINGS)) result.remove(ExifInterface.TAG_ISO)
        DiagTrace.log("CXOExport", "EXIF_READ tags=${result.size} " +
            "gps=${if (result.containsKey(ExifInterface.TAG_GPS_LATITUDE)) "present" else "absent"}")
        return result
    }

    /** Writes carried tags plus the orientation actually used by the encoder.
     * Call only after the destination stream has been closed. A failure here
     * leaves a valid image without metadata; it never fails the export and never
     * corrupts the already-written image.
     *
     * Never hand a MediaStore "rw" descriptor to ExifInterface.saveAttributes():
     * that call copies the file to a temp, deletes the original and renames the
     * temp back. On a MediaStore row (still IS_PENDING=1 at this point) the
     * delete+rename breaks the row, so the export is reported successful but the
     * file vanishes from the gallery. Stage everything in a plain cache file and
     * copy back with "wt" — the same write mode the main encoder uses — leaving
     * the MediaStore row intact.
     */
    fun apply(context: Context, outputUri: Uri, attributes: Map<String, String>, orientation: Int) {
        if (attributes.isEmpty()) return
        val resolver = context.contentResolver
        val temp = File.createTempFile("cxo-exif-", ".img", context.cacheDir)
        try {
            // Stage the exported bytes locally; the output is untouched so far.
            resolver.openInputStream(outputUri)?.use { input ->
                temp.outputStream().use { input.copyTo(it) }
            } ?: throw IOException("无法读取已导出的照片")
            if (temp.length() <= 0L) throw IOException("导出的照片为空")

            // Rewrite metadata on a plain cache file. Unsupported sources (e.g.
            // TIFF/DNG on some builds) throw here and the original stays intact.
            write(ExifInterface(temp.path), attributes, orientation)

            // Cheap magic-number guard: a failed metadata write must never be
            // copied back over a good image.
            if (!looksLikeImage(temp)) throw IOException("写入元数据后图像损坏")
            val bytes = temp.length()

            resolver.openOutputStream(outputUri, "wt")?.use { output ->
                temp.inputStream().use { it.copyTo(output) }
            } ?: throw IOException("无法写回照片元数据")
            DiagTrace.log("CXOExport", "EXIF_APPLIED uri=$outputUri bytes=$bytes")
        } catch (failure: Exception) {
            // Best effort only. No "wt" has happened unless it was the final
            // copy, so the original image is normally still intact.
            DiagTrace.log("CXOExport", "EXIF_WRITE_FAILED uri=$outputUri ${failure.message}")
        } finally {
            temp.delete()
        }
    }

    /** Magic-number check so a broken metadata write cannot replace a good image. */
    private fun looksLikeImage(file: File): Boolean {
        if (file.length() < 4L) return false
        return file.inputStream().use { input ->
            val head = ByteArray(4)
            if (input.read(head) != 4) return false
            val jpeg = head[0] == 0xff.toByte() && head[1] == 0xd8.toByte()
            val tiff = (head[0] == 0x49.toByte() && head[1] == 0x49.toByte() &&
                    head[2] == 0x2a.toByte() && head[3] == 0x00.toByte()) ||
                    (head[0] == 0x4d.toByte() && head[1] == 0x4d.toByte() &&
                            head[2] == 0x00.toByte() && head[3] == 0x2a.toByte())
            jpeg || tiff
        }
    }

    private fun write(exif: ExifInterface, attributes: Map<String, String>, orientation: Int) {
        exif.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
        for ((tag, value) in attributes) {
            if (tag == ExifInterface.TAG_ORIENTATION) continue
            runCatching { exif.setAttribute(tag, value) }
        }
        exif.saveAttributes()
    }

    private fun readExif(context: Context, uri: Uri): ExifInterface? {
        val resolver = context.contentResolver
        // MediaProvider redacts location EXIF from media contributed by other
        // apps unless the caller holds ACCESS_MEDIA_LOCATION and explicitly
        // asks for the original. Without this every camera DNG reads back with
        // zeroed GPS rationals and no N/E reference — the geotag is gone
        // before our own code even runs.
        val original = requireOriginalIfAllowed(context, uri)
        runCatching {
            resolver.openFileDescriptor(original, "r")?.use { descriptor ->
                return ExifInterface(descriptor.fileDescriptor)
            }
        }
        val size = sourceSize(context, uri)
        val head = ByteArray(WINDOW)
        var headSize = 0
        resolver.openInputStream(original)?.use { input ->
            while (headSize < head.size) {
                val read = input.read(head, headSize, head.size - headSize)
                if (read < 0) break
                headSize += read
            }
        } ?: return null
        val temp = File.createTempFile("cxo-exif-src-", ".bin", context.cacheDir)
        try {
            val logical = if (size in headSize..MAX_SPARSE) size else headSize.toLong()
            RandomAccessFile(temp, "rw").use { file ->
                file.setLength(logical)
                file.write(head, 0, headSize)
                val tail = minOf(WINDOW.toLong(), logical - headSize).toInt()
                if (tail > 0 && size in (logical - tail)..MAX_SPARSE) {
                    val bytes = ByteArray(tail)
                    resolver.openInputStream(original)?.use { input ->
                        skipFully(input, logical - tail)
                        if (!readFully(input, bytes)) return@use
                        file.seek(logical - tail)
                        file.write(bytes)
                    }
                }
            }
            return ExifInterface(temp.path)
        } catch (failure: Exception) {
            DiagTrace.log("CXOExport", "EXIF_READ_FAILED uri=$uri ${failure.message}")
            return null
        } finally {
            temp.delete()
        }
    }

    /** Wraps the source with MediaStore.setRequireOriginal() when the caller
     * is allowed to see unredacted media. Only real MediaStore rows qualify:
     * HyperOS's photo picker hands out cache URIs from its own provider
     * (com.hyper.photopickerfileprovider), and appending ?requireOriginal=1
     * there changes the URI string, breaking the picker's grant — every read
     * then dies with Permission Denial. SAF and file URIs pass through
     * untouched; any rejection falls back to the plain Uri. */
    private fun requireOriginalIfAllowed(context: Context, uri: Uri): Uri {
        if (android.os.Build.VERSION.SDK_INT < 29) return uri
        if (!"content".equals(uri.scheme, true)) return uri
        val authority = uri.authority ?: return uri
        if (!authority.equals("media", true) && !authority.endsWith(".media", true)) return uri
        val granted = runCatching {
            context.checkSelfPermission(android.Manifest.permission.ACCESS_MEDIA_LOCATION) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!granted) return uri
        return runCatching {
            android.provider.MediaStore.setRequireOriginal(uri)
        }.onFailure {
            DiagTrace.log("CXOExport", "EXIF_REQUIRE_ORIGINAL_SKIPPED ${it.message}")
        }.getOrDefault(uri)
    }

    private fun sourceSize(context: Context, uri: Uri): Long {
        if ("file".equals(uri.scheme, true)) {
            return uri.path?.let(::File)?.takeIf { it.isFile }?.length() ?: -1L
        }
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index) else -1L
                } else -1L
            }
        }.getOrNull() ?: -1L
    }

    private fun skipFully(input: InputStream, count: Long) {
        var left = count
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped > 0) {
                left -= skipped
                continue
            }
            if (input.read() < 0) return
            left--
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read < 0) return false
            offset += read
        }
        return true
    }
}
