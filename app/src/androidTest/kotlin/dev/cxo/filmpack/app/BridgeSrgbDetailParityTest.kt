package dev.cxo.filmpack.app

import android.graphics.Color
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.post.PostEditingSettings
import dev.cxo.filmpack.core.NativeGrain8Patch
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs

/**
 * 1:1 parity of the sRGB-bridge detail tile with a lossless export of the same photo.
 *
 * A RAW without a body profile falls to the generic sRGB bridge. Its tile
 * (renderDngDetail with the film transform as the row transform) and its Tier-1
 * export run the same film / entry / output-CMM stage, so at 1:1 the tile must be
 * the export's crop, pixel for pixel:
 *  - the tile keeps the entry's sampling0 lanes on its global column origin
 *    (x=0 used to drift it whenever the left edge was not a multiple of four),
 *    hence the sweep over all four lane offsets;
 *  - at intensity 0 both end through finishRgbOutput, with grain as an sRGB
 *    delta exactly like the preview, where the tile and the export used to push
 *    grain added straight to the sRGB values through the output CMM.
 *
 * Fixture: /data/local/tmp/unknown-camera.NEF (no profile => bridge route, EXIF 1).
 */
@Suppress("DEPRECATION")
class BridgeSrgbDetailParityTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext

    private fun stage(): File {
        val file = File(context.cacheDir, "bridge-detail-parity-source.NEF")
        if (!file.isFile || file.length() != 30_174_898L) {
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                "cat /data/local/tmp/unknown-camera.NEF")).use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
        }
        assertTrue("Stage unknown-camera.NEF in /data/local/tmp", file.length() == 30_174_898L)
        return file
    }

    private fun foreground() {
        // MIUI freezes a background instrumentation process; our own debug
        // activity in front keeps the threads runnable.
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "am start -W -n dev.cxo.filmpack.dbg/dev.cxo.filmpack.app.MainActivity")).use {
            it.bufferedReader().readLines()
        }
    }

    /** Native grain layer on the bridge source grid. */
    private fun grain(width: Int, height: Int) = PhotoGrainLayer(
        width, height, NativeGrain8Patch(
            ByteArray(7 * 7 * 3) { (70 + (it * 37 % 115)).toByte() }, 7, 7, 7, IntArray(256) { 6 + it / 8 }),
        sourceWidth = width, sourceHeight = height, sourceExifOrientation = 1)

    /** Uncompressed 8-bit RGB TIFF as ARGB ints, the same packing the export writes. */
    private fun readTiff(file: File, width: Int, height: Int): IntArray = RandomAccessFile(file, "r").use { input ->
        fun short(): Int = input.readUnsignedByte() or (input.readUnsignedByte() shl 8)
        fun long(): Long = short().toLong() or (short().toLong() shl 16)
        check(input.readUnsignedByte() == 73 && input.readUnsignedByte() == 73 && short() == 42)
        input.seek(long())
        val tags = HashMap<Int, Long>()
        repeat(short()) { val tag = short(); short(); long(); tags[tag] = long() }
        assertEquals(width.toLong(), requireNotNull(tags[256])); assertEquals(height.toLong(), requireNotNull(tags[257]))
        assertEquals(1L, requireNotNull(tags[259])); assertEquals(3L, requireNotNull(tags[277]))
        // One buffered read for the strip: a per-byte readUnsignedByte() loop costs
        // about a microsecond a byte on the phone, 138 s per 24 MP export.
        val strip = ByteArray((tags[279] ?: (width * height * 3).toLong()).also {
            assertEquals("strip byte count", (width * height * 3).toLong(), it)
        }.toInt())
        input.seek(requireNotNull(tags[273])); input.readFully(strip)
        IntArray(width * height) {
            Color.rgb(strip[it * 3].toInt() and 255, strip[it * 3 + 1].toInt() and 255, strip[it * 3 + 2].toInt() and 255)
        }
    }

    private fun channelDelta(a: Int, b: Int): Int = maxOf(
        abs(Color.red(a) - Color.red(b)), abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)))

    fun testTileEqualsLosslessExport() {
        foreground()
        val uri = Uri.fromFile(stage())
        var width = 0; var height = 0
        RawPhotoStore(context).use { store ->
            store.openIfRaw(uri)?.use { photo ->
                // The comparison below reads the export in sensor layout.
                assertEquals("fixture must be unrotated for this comparison", 1, photo.orientation)
                width = photo.width; height = photo.height
            }
        }
        assertTrue("bridge route must open the fixture", width > 0 && height > 0)
        val layer = grain(width, height)
        val tif = File(context.cacheDir, "bridge-detail-parity.tif")
        try {
            PhotoProcessor(context).use { engine ->
                val film = engine.films.single { it.token == "KodakPortra400" }
                val size = 64
                for ((intensity, grainLayer) in listOf(100 to null, 100 to layer, 0 to null, 0 to layer)) {
                    engine.export(uri, film, Uri.fromFile(tif), {}, { false }, intensity, grainLayer,
                        PostEditingSettings(), ExportSettings(ExportFormat.TIFF))
                    val expected = readTiff(tif, width, height)
                    for (lane in 0..3) {
                        // 501, 538, 575, 612: one window per sampling0 lane residue.
                        val left = (501 + lane * 37).coerceAtMost(width - size); val top = height / 3
                        val window = DetailWindow(left.toFloat(), top.toFloat(), (left + size).toFloat(),
                            (top + size).toFloat(), 1f, width, height)
                        val tile = engine.renderDetail(uri, film, intensity, grainLayer, PostEditingSettings(), window)
                        assertNotNull("tile intensity=$intensity lane=$lane", tile)
                        try {
                            assertEquals(size, tile!!.bitmap.width); assertEquals(size, tile.bitmap.height)
                            val actual = IntArray(size * size)
                            tile.bitmap.getPixels(actual, 0, size, 0, 0, size, size)
                            var mismatched = 0; var maxDelta = 0
                            for (dy in 0 until size) for (dx in 0 until size) {
                                val a = actual[dy * size + dx]
                                val b = expected[(top + dy) * width + left + dx]
                                if (a != b) { mismatched++; maxDelta = maxOf(maxDelta, channelDelta(a, b)) }
                            }
                            assertTrue("intensity=$intensity grain=${grainLayer != null} left=$left: " +
                                "$mismatched pixels differ from the export (max delta $maxDelta)", mismatched == 0)
                        } finally { tile!!.bitmap.recycle() }
                    }
                }
            }
        } finally { tif.delete() }
    }
}
