package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException

/** Differential checks for the native AreaRows port: the Kotlin reference
 *  remains the gold source, so every shape below must match it bit for bit. */
@Suppress("DEPRECATION")
class NativeAreaResamplerTest : InstrumentationTestCase() {
    fun testNativeMatchesKotlinReferenceBitForBitAcrossShapes() {
        assertTrue("native area resampler must load: ${NativeAreaResampler.loadFailure}",
            NativeAreaResampler.supported)
        // width/height/edge cover: odd and prime dimensions, one-pixel rows and
        // columns, exact ratios, fractional ratios, single-tap horizontal maps
        // (width == outWidth when width is 1), NEON tails below 16 columns and
        // the constant-weight interior path on larger downscales.
        val shapes = listOf(
            Triple(19, 17, 11), Triple(33, 25, 3), Triple(1, 19, 9), Triple(19, 1, 9),
            Triple(17, 25, 3), Triple(257, 193, 100), Triple(400, 300, 127),
            Triple(64, 64, 7), Triple(300, 200, 299), Triple(301, 199, 300),
            Triple(500, 333, 499), Triple(123, 97, 63), Triple(129, 97, 63),
            Triple(1000, 667, 333), Triple(7, 1000, 13), Triple(1000, 7, 13),
            Triple(17, 17, 16), Triple(31, 47, 16), Triple(15, 15, 8), Triple(3, 2, 1),
        )
        for ((width, height, edge) in shapes) {
            val native = encodeTiff(width, height, edge, nativeArea = true)
            assertEquals("native kernel should be selected", "ready", AreaResampleNativeStatus.reason)
            val reference = encodeTiff(width, height, edge, nativeArea = false)
            assertTrue("native differs from Kotlin reference at ${width}x$height edge=$edge",
                reference.contentEquals(native))
        }
    }

    fun testScalarAndNeonKernelsAgreeBitForBit() {
        assertTrue("native area resampler must load: ${NativeAreaResampler.loadFailure}",
            NativeAreaResampler.supported)
        val shapes = listOf(
            Triple(19, 17, 11), Triple(17, 25, 3), Triple(1, 19, 9), Triple(33, 25, 3),
            Triple(300, 200, 299), Triple(500, 333, 499), Triple(31, 47, 16), Triple(257, 193, 100),
        )
        for ((width, height, edge) in shapes) {
            val (outWidth, outHeight) = ExportSettings(ExportFormat.TIFF, maxLongEdge = edge)
                .dimensions(width, height)
            val scalar = resampleDirect(width, height, outWidth, outHeight, NativeAreaResampler.KERNEL_SCALAR)
            val neon = resampleDirect(width, height, outWidth, outHeight, NativeAreaResampler.KERNEL_NEON)
            assertTrue("scalar/NEON mismatch at ${width}x$height edge=$edge",
                scalar.contentEquals(neon))
        }
    }

    fun testNativePropagatesCancellationAndFailureIdentity() {
        assertTrue("native area resampler must load: ${NativeAreaResampler.loadFailure}",
            NativeAreaResampler.supported)
        var cancel = false
        var calls = 0
        try {
            encodeTiff(17, 25, 3, nativeArea = true, cancelled = { cancel }) { top, count, argb ->
                calls++
                fill(17, top, count, argb)
                if (calls == 2) cancel = true
            }
            fail()
        } catch (_: CancellationException) {}
        assertEquals(2, calls)
        val failure = IOException("rows")
        try {
            encodeTiff(17, 25, 3, nativeArea = true) { _, _, _ -> throw failure }
            fail()
        } catch (actual: IOException) { assertSame(failure, actual) }
    }

    fun testNativeRejectsInvalidBufferAndBatchWithoutTouchingOutput() {
        assertTrue("native area resampler must load: ${NativeAreaResampler.loadFailure}",
            NativeAreaResampler.supported)
        val resampler = NativeAreaRows(19, 17, 11, 10, NativeAreaResampler.KERNEL_NEON, { false }) { _, _, _ -> }
        try {
            val output = IntArray(11 * 8) { 0x12345678 }
            val small = IntArray(11 - 1) { 0x12345678 }
            assertTrue(runCatching { resampler.read(10, 1, output) }.isFailure)
            assertEquals(0x12345678, output[0])
            assertTrue(runCatching { resampler.read(0, 9, output) }.isFailure)
            assertEquals(0x12345678, output[0])
            assertTrue(runCatching { resampler.read(0, 1, small) }.isFailure)
            assertEquals(0x12345678, small[0])
        } finally {
            resampler.close()
        }
    }

    private fun resampleDirect(
        width: Int, height: Int, outWidth: Int, outHeight: Int, kernel: Int,
    ): IntArray {
        val pixels = IntArray(outWidth * outHeight)
        val buffer = IntArray(outWidth * 8)
        val resampler = NativeAreaRows(width, height, outWidth, outHeight, kernel, { false }) { top, count, argb ->
            fill(width, top, count, argb)
        }
        try {
            var top = 0
            while (top < outHeight) {
                val count = minOf(8, outHeight - top)
                resampler.read(top, count, buffer)
                for (row in 0 until count) {
                    System.arraycopy(buffer, row * outWidth, pixels, (top + row) * outWidth, outWidth)
                }
                top += count
            }
        } finally {
            resampler.close()
        }
        return pixels
    }

    private fun encodeTiff(
        width: Int, height: Int, edge: Int, nativeArea: Boolean,
        cancelled: () -> Boolean = { false },
        rows: ((Int, Int, IntArray) -> Unit)? = null,
    ): ByteArray {
        val output = ByteArrayOutputStream()
        val source: (Int, Int, IntArray) -> Unit = rows ?: { top, count, argb ->
            fill(width, top, count, argb)
        }
        ExportImageWriter.write(
            output, width, height, 1,
            ExportSettings(ExportFormat.TIFF, maxLongEdge = edge),
            nativeJpegEnabled = false, nativeAreaEnabled = nativeArea,
            cancelled = cancelled, readRows = source,
        )
        return output.toByteArray()
    }

    private fun fill(width: Int, top: Int, count: Int, argb: IntArray) {
        for (y in 0 until count) {
            for (x in 0 until width) {
                argb[y * width + x] = pixel(x, top + y)
            }
        }
    }

    private fun pixel(x: Int, y: Int): Int {
        val alpha = (x * 5 + y * 7 + 17) and 255
        val red = (x * 71 + y * 113 + 29) and 255
        val green = (x * 13 + y * 19 + 41) and 255
        val blue = (x * 37 + y * 53 + 7) and 255
        return (alpha shl 24) or (red shl 16) or (green shl 8) or blue
    }
}
