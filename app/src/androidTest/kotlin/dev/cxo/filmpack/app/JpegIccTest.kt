package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import dev.cxo.filmpack.android.ExifOrientation
import dev.cxo.filmpack.core.StreamingJpegWriter
import java.io.ByteArrayOutputStream

/** JPEG exports carry the same sRGB ICC_PROFILE (APP2) as TIFF's tag 34675,
 *  on both the native libjpeg path and the core fallback writer, while EXIF
 *  orientation stays the first APP1 marker. */
@Suppress("DEPRECATION")
class JpegIccTest : InstrumentationTestCase() {
    fun testNativeAndCoreExportsEmbedSameSrgbIccAndKeepExif() {
        val profile = ExportImageWriter.srgbProfile
        assertEquals(3144, profile.size)
        for (orientation in 1..8) {
            val native = ByteArrayOutputStream()
            NativeJpegWriter.writeNative(native, 19, 17, 98, orientation) { top, count, argb ->
                fill(19, top, count, argb)
            }
            assertTrue("native reader must be supported", NativeJpegWriter.isSupported)
            val nativeBytes = native.toByteArray()
            assertEquals(orientation, ExifOrientation.readJpeg(nativeBytes.inputStream()))
            assertTrue("native ICC mismatch at orientation=$orientation",
                profile.contentEquals(extractIcc(nativeBytes)))
            assertEquals(1, segments(nativeBytes).count { it.first == 0xE1 })
            assertEquals(1, segments(nativeBytes).count { it.first == 0xE2 })
            assertTrue(markerOrderIsExifThenIcc(nativeBytes))

            val core = ByteArrayOutputStream()
            StreamingJpegWriter.write(core, 19, 17, 98, orientation, profile) { top, count, argb ->
                fill(19, top, count, argb)
            }
            val coreBytes = core.toByteArray()
            assertEquals(orientation, ExifOrientation.readJpeg(coreBytes.inputStream()))
            assertTrue("core ICC mismatch at orientation=$orientation",
                profile.contentEquals(extractIcc(coreBytes)))
            assertTrue(markerOrderIsExifThenIcc(coreBytes))
        }
    }

    fun testSelectionPathAlwaysCarriesIcc() {
        for (nativeEnabled in listOf(true, false)) {
            if (nativeEnabled && !NativeJpegWriter.isSupported) continue
            val output = ByteArrayOutputStream()
            ExportImageWriter.write(
                output, 21, 13, 6, ExportSettings(jpegQuality = 87),
                nativeJpegEnabled = nativeEnabled,
            ) { top, count, argb -> fill(21, top, count, argb) }
            val bytes = output.toByteArray()
            assertEquals(6, ExifOrientation.readJpeg(bytes.inputStream()))
            assertTrue("nativeEnabled=$nativeEnabled missing sRGB ICC",
                ExportImageWriter.srgbProfile.contentEquals(extractIcc(bytes)))
        }
    }

    fun testIccChunkingAcrossApp2SegmentsAndNullOmission() {
        val large = ByteArray(70_000) { ((it * 31 + 7) and 255).toByte() }
        val core = ByteArrayOutputStream()
        StreamingJpegWriter.write(core, 9, 5, 91, 4, large) { top, count, argb ->
            fill(9, top, count, argb)
        }
        val coreBytes = core.toByteArray()
        val coreIcc = segments(coreBytes).filter { it.first == 0xE2 }
        assertEquals(2, coreIcc.size)
        assertEquals(1, coreIcc[0].second[12].toInt())
        assertEquals(2, coreIcc[0].second[13].toInt())
        assertEquals(2, coreIcc[1].second[12].toInt())
        assertEquals(2, coreIcc[1].second[13].toInt())
        assertTrue(large.contentEquals(extractIcc(coreBytes)))
        assertEquals(4, ExifOrientation.readJpeg(coreBytes.inputStream()))

        if (NativeJpegWriter.isSupported) {
            val native = ByteArrayOutputStream()
            NativeJpegWriter.writeNative(native, 9, 5, 91, 4, large) { top, count, argb ->
                fill(9, top, count, argb)
            }
            val nativeBytes = native.toByteArray()
            assertEquals(2, segments(nativeBytes).count { it.first == 0xE2 })
            assertTrue(large.contentEquals(extractIcc(nativeBytes)))
            assertEquals(4, ExifOrientation.readJpeg(nativeBytes.inputStream()))
        }

        val plain = ByteArrayOutputStream()
        StreamingJpegWriter.write(plain, 9, 5, 91, 4, null) { top, count, argb ->
            fill(9, top, count, argb)
        }
        assertNull(extractIcc(plain.toByteArray()))
        if (NativeJpegWriter.isSupported) {
            val nativePlain = ByteArrayOutputStream()
            NativeJpegWriter.writeNative(nativePlain, 9, 5, 91, 4, iccProfile = null) { top, count, argb ->
                fill(9, top, count, argb)
            }
            assertNull(extractIcc(nativePlain.toByteArray()))
        }
    }

    private fun segments(bytes: ByteArray): List<Pair<Int, ByteArray>> {
        val result = ArrayList<Pair<Int, ByteArray>>()
        assertEquals(0xff, bytes[0].toInt() and 255)
        assertEquals(0xd8, bytes[1].toInt() and 255)
        var cursor = 2
        while (cursor + 4 <= bytes.size) {
            assertEquals("expected marker at $cursor", 0xff, bytes[cursor].toInt() and 255)
            var markerAt = cursor + 1
            while (markerAt < bytes.size && (bytes[markerAt].toInt() and 255) == 0xff) markerAt++
            val marker = bytes[markerAt].toInt() and 255
            cursor = markerAt + 1
            if (marker == 0xd9 || marker == 0xda) break
            assertTrue("truncated segment $marker", cursor + 2 <= bytes.size)
            val length = ((bytes[cursor].toInt() and 255) shl 8) or (bytes[cursor + 1].toInt() and 255)
            assertTrue("invalid segment length $length", length >= 2 && cursor + length <= bytes.size)
            result.add(marker to bytes.copyOfRange(cursor + 2, cursor + length))
            cursor += length
        }
        return result
    }

    private fun extractIcc(bytes: ByteArray): ByteArray? {
        val chunks = segments(bytes).filter { (marker, payload) ->
            marker == 0xe2 && payload.size >= 14 &&
                String(payload, 0, 12, Charsets.US_ASCII) == "ICC_PROFILE\u0000"
        }
        if (chunks.isEmpty()) return null
        val total = chunks.first().second[13].toInt() and 255
        assertEquals("chunk count mismatch", total, chunks.size)
        val ordered = chunks.sortedBy { it.second[12].toInt() and 255 }
        val out = ByteArrayOutputStream()
        for ((index, chunk) in ordered.withIndex()) {
            assertEquals(index + 1, chunk.second[12].toInt() and 255)
            assertEquals(total, chunk.second[13].toInt() and 255)
            out.write(chunk.second, 14, chunk.second.size - 14)
        }
        return out.toByteArray()
    }

    private fun markerOrderIsExifThenIcc(bytes: ByteArray): Boolean {
        val order = segments(bytes).map { it.first }
        val exif = order.indexOf(0xe1)
        val icc = order.indexOf(0xe2)
        return exif >= 0 && icc > exif
    }

    private fun fill(width: Int, top: Int, count: Int, argb: IntArray) {
        for (row in 0 until count) for (x in 0 until width) {
            argb[row * width + x] = 0xff000000.toInt() or
                (((x * 29 + top * 7 + row * 3) and 255) shl 16) or
                (((x * 11 + top * 5 + row * 13) and 255) shl 8) or
                ((x * 17 + top * 19 + row * 23) and 255)
        }
    }
}
