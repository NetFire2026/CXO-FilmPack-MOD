package dev.cxo.filmpack.app

import android.net.Uri
import android.test.InstrumentationTestCase
import android.util.Log
import java.io.DataInputStream
import java.io.File
import kotlin.math.abs
import kotlin.random.Random

@Suppress("DEPRECATION")
class NativeJpegSourceTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext
    private val assets get() = instrumentation.context.assets

    private data class Golden(
        val name: String, val width: Int, val height: Int, val orientation: Int, val pixels: IntArray,
    )

    private data class Stats(
        val maxChannel: Int, val totalAbs: Long, val affected: Int, val nonOpaque: Int, val pixels: Int,
    ) {
        val mean: Double get() = totalAbs.toDouble() / (pixels.toLong() * 3)
    }

    private fun fixture(name: String): Uri {
        val file = File(context.cacheDir, "jpeg-source-input-$name")
        assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
        return Uri.fromFile(file)
    }

    private fun loadGolden(): Map<String, Golden> {
        val result = LinkedHashMap<String, Golden>()
        DataInputStream(assets.open("jpeg-source.golden").buffered()).use { input ->
            val magic = ByteArray(8)
            input.readFully(magic)
            assertEquals("CXOJPGD1", String(magic, Charsets.US_ASCII))
            val count = input.readInt()
            repeat(count) {
                val name = input.readUTF()
                val width = input.readInt()
                val height = input.readInt()
                val orientation = input.readInt()
                val pixels = IntArray(width * height) { input.readInt() }
                result[name] = Golden(name, width, height, orientation, pixels)
            }
        }
        assertEquals(7, result.size)
        return result
    }

    private fun inspect(
        actual: IntArray, actualOffset: Int, expected: IntArray, expectedOffset: Int, pixels: Int,
    ): Stats {
        var max = 0
        var total = 0L
        var affected = 0
        var nonOpaque = 0
        for (i in 0 until pixels) {
            val a = actual[actualOffset + i]
            val b = expected[expectedOffset + i]
            if ((a ushr 24) != 0xFF) nonOpaque++
            val dr = abs(((a ushr 16) and 255) - ((b ushr 16) and 255))
            val dg = abs(((a ushr 8) and 255) - ((b ushr 8) and 255))
            val db = abs((a and 255) - (b and 255))
            val d = maxOf(dr, dg, db)
            if (d > 0) affected++
            if (d > max) max = d
            total += dr + dg + db
        }
        return Stats(max, total, affected, nonOpaque, pixels)
    }

    private fun assertNativeMatchesGolden(name: String, golden: Golden) {
        val uri = fixture(name)
        RegionSrgbPhoto.open(context, uri).use { source ->
            assertNotNull(source)
            source!!
            assertEquals("$name native path status", "ready", JpegSourceNativeStatus.reason)
            assertEquals(golden.width, source.width)
            assertEquals(golden.height, source.height)
            assertEquals(golden.orientation, source.orientation)
            val actual = IntArray(source.width * source.height)
            source.readRows(0, source.height, actual)
            val stats = inspect(actual, 0, golden.pixels, 0, actual.size)
            Log.i("CXOPerf", "jpegSrcDiff name=$name max=${stats.maxChannel} " +
                "mean=${"%.4f".format(stats.mean)} affected=${stats.affected}/${stats.pixels} " +
                "nonOpaque=${stats.nonOpaque}")
            assertEquals("$name must be opaque", 0, stats.nonOpaque)
            assertEquals("$name must match platform golden bit for bit", 0, stats.maxChannel)
            assertEquals("$name mean channel diff must be zero", 0.0, stats.mean, 0.0)
        }
    }

    fun testPlatformReferenceMatchesGoldenBitForBit() {
        for ((name, golden) in loadGolden()) {
            val source = RegionSrgbPhoto.open(context, fixture(name), nativeEnabled = false)
            assertNotNull("$name platform open", source)
            source!!.use {
                assertEquals("$name path", "disabled", JpegSourceNativeStatus.reason)
                assertEquals(golden.width, source.width)
                assertEquals(golden.height, source.height)
                assertEquals(golden.orientation, source.orientation)
                val row = IntArray(source.width * 7)
                var top = 0
                while (top < source.height) {
                    val count = minOf(7, source.height - top)
                    source.readRows(top, count, row)
                    val stats = inspect(row, 0, golden.pixels, top * source.width, source.width * count)
                    assertEquals("$name platform max channel diff", 0, stats.maxChannel)
                    assertEquals("$name platform opaque", 0, stats.nonOpaque)
                    top += count
                }
            }
        }
    }

    fun testNativeMatchesPlatformGoldenBitForBit() {
        val golden = loadGolden()
        for ((name, entry) in golden) {
            if (name == "adobe-photo.jpg" || name == "jpeg-source-progressive.jpg") continue
            assertNativeMatchesGolden(name, entry)
        }
    }

    fun testLargeFixtureNativeMatchesPlatformBitForBit() {
        val name = "jpeg-source-large.jpg"
        val uri = fixture(name)
        val native = RegionSrgbPhoto.open(context, uri)
        val nativeStatus = JpegSourceNativeStatus.reason
        val platform = RegionSrgbPhoto.open(context, uri, nativeEnabled = false)
        assertNotNull(native)
        assertNotNull(platform)
        native!!.use { source ->
            platform!!.use { reference ->
                assertEquals("ready", nativeStatus)
                assertEquals(6000, source.width)
                assertEquals(4000, source.height)
                assertEquals(reference.width, source.width)
                assertEquals(reference.height, source.height)
                val nativeRows = IntArray(source.width * 64)
                val platformRows = IntArray(reference.width * 64)
                var top = 0
                while (top < source.height) {
                    val count = minOf(64, source.height - top)
                    source.readRows(top, count, nativeRows)
                    reference.readRows(top, count, platformRows)
                    val pixels = source.width * count
                    for (i in 0 until pixels) {
                        if (nativeRows[i] != platformRows[i]) {
                            fail("$name differs at row ${top + i / source.width} pixel ${i % source.width}: " +
                                "${Integer.toHexString(nativeRows[i])} vs ${Integer.toHexString(platformRows[i])}")
                        }
                    }
                    top += count
                }
            }
        }
    }

    fun testIccProfileFallsBackToPlatformAndStaysBitExact() {
        val golden = loadGolden()
        val entry = golden.getValue("adobe-photo.jpg")
        val uri = fixture("adobe-photo.jpg")
        RegionSrgbPhoto.open(context, uri).use { source ->
            assertNotNull(source)
            source!!
            assertEquals("fallback:icc", JpegSourceNativeStatus.reason)
            assertEquals(entry.width, source.width)
            assertEquals(entry.height, source.height)
            val actual = IntArray(source.width * source.height)
            source.readRows(0, source.height, actual)
            val stats = inspect(actual, 0, entry.pixels, 0, actual.size)
            assertEquals("ICC fallback must keep platform pixels", 0, stats.maxChannel)
        }
        assertEquals("disabled", RegionSrgbPhoto.open(context, uri, nativeEnabled = false).use {
            JpegSourceNativeStatus.reason
        })
    }

    fun testProgressiveFallsBackToPlatformAndStaysBitExact() {
        val golden = loadGolden().getValue("jpeg-source-progressive.jpg")
        val uri = fixture("jpeg-source-progressive.jpg")
        RegionSrgbPhoto.open(context, uri).use { source ->
            assertNotNull(source)
            source!!
            assertEquals("fallback:progressive", JpegSourceNativeStatus.reason)
            assertEquals(golden.width, source.width)
            assertEquals(golden.height, source.height)
            val actual = IntArray(source.width * source.height)
            source.readRows(0, source.height, actual)
            val stats = inspect(actual, 0, golden.pixels, 0, actual.size)
            assertEquals("progressive fallback must keep platform pixels", 0, stats.maxChannel)
        }
    }

    fun testNativeSupportsRandomAndCrossBandReads() {
        val golden = loadGolden().getValue("jpeg-source-tall.jpg")
        val uri = fixture("jpeg-source-tall.jpg")
        RegionSrgbPhoto.open(context, uri).use { source ->
            assertNotNull(source)
            source!!
            assertEquals("ready", JpegSourceNativeStatus.reason)
            val width = source.width
            val height = source.height
            fun check(top: Int, count: Int) {
                val buffer = IntArray(width * count) { 0x12345678 }
                source.readRows(top, count, buffer)
                val stats = inspect(buffer, 0, golden.pixels, top * width, buffer.size)
                assertEquals("tall read top=$top count=$count max=${stats.maxChannel}",
                    0, stats.maxChannel)
                assertEquals("tall read opaque top=$top count=$count", 0, stats.nonOpaque)
            }
            // Mid-band jump, backward restart, exact last band, band crossing,
            // single last row, then the whole image in one call twice.
            check(300, 1)
            check(10, 5)
            check(512, height - 512)
            check(250, 20)
            check(height - 1, 1)
            val first = IntArray(width * height)
            source.readRows(0, height, first)
            val second = IntArray(width * height)
            source.readRows(0, height, second)
            assertTrue("whole-image read must be deterministic", first.contentEquals(second))
            val stats = inspect(first, 0, golden.pixels, 0, first.size)
            assertEquals("tall whole max=${stats.maxChannel}", 0, stats.maxChannel)
            // Random ranges over the tall fixture exercise every band transition.
            val random = Random(20241217)
            repeat(60) {
                val top = random.nextInt(height)
                val count = random.nextInt(1, minOf(width + 8, height - top) + 1)
                check(top, count)
            }
        }
    }

    fun testNativeRejectsInvalidReadsWithoutTouchingOutput() {
        val uri = fixture("jpeg-source-pattern.jpg")
        RegionSrgbPhoto.open(context, uri).use { source ->
            assertNotNull(source)
            source!!
            assertEquals("ready", JpegSourceNativeStatus.reason)
            val sentinel = intArrayOf(1, 2, 3, 4)
            val cases = listOf(
                Triple(-1, 1, 4), Triple(0, 0, 4), Triple(source.height, 1, 4),
                Triple(0, source.height + 1, 4), Triple(0, 1, source.width - 1),
            )
            for ((top, count, size) in cases) {
                val buffer = IntArray(size) { sentinel[it % sentinel.size] }
                try {
                    source.readRows(top, count, buffer)
                    fail("readRows($top,$count) should be rejected")
                } catch (_: IllegalArgumentException) { }
                for (i in buffer.indices) assertEquals("buffer touched", sentinel[i % sentinel.size], buffer[i])
            }
        }
        val handle = NativeJpegSource.open(context, uri, 333, 217, true)
        assertNotNull(handle)
        handle!!.close()
        handle.close()
        try {
            handle.readRows(0, 1, IntArray(333))
            fail("closed handle should be rejected")
        } catch (_: IllegalStateException) { }
    }

    fun testPngStaysOnPlatformPath() {
        val uri = fixture("photo-mosaic.png")
        RegionSrgbPhoto.open(context, uri).use { source ->
            assertNotNull(source)
            source!!
            assertEquals("unused", JpegSourceNativeStatus.reason)
            val row = IntArray(source.width)
            source.readRows(source.height / 2, 1, row)
            for (pixel in row) assertEquals(0xFF, pixel ushr 24)
        }
    }
}
