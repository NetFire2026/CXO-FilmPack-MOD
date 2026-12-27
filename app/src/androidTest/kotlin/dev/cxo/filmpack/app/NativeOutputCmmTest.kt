package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import dev.cxo.filmpack.core.LcmsOptimizedQ15Transform
import dev.cxo.filmpack.core.NativeOutputCmm
import dev.cxo.filmpack.core.OutputCmmNativeStatus
import java.io.DataInputStream
import kotlin.random.Random

/** Bit-exact equivalence between the native output CMM kernel and the pure
 *  Kotlin LCMS TetrahedralInterp16 reference, over the independent golden
 *  fixture, the full Q15 input domain, and rejection boundaries. */
class NativeOutputCmmTest : InstrumentationTestCase() {

    private fun readGolden(rows: Int): Pair<FloatArray, FloatArray> =
        DataInputStream(instrumentation.context.assets.open("output-cmm-rgb16.golden").buffered()).use { input ->
            fun bytes(n: Int) = ByteArray(n).also(input::readFully)
            fun i32() = Integer.reverseBytes(input.readInt())
            fun s16() = java.lang.Short.reverseBytes(input.readShort()).toInt()
            fun u16() = s16() and 65535
            check(String(bytes(8), Charsets.US_ASCII) == "CXOO16V1")
            check(i32() == 1)
            check(i32() == rows)
            val source = FloatArray(rows * 3)
            val expected = FloatArray(rows * 3)
            repeat(rows) { row ->
                repeat(3) { c -> source[row * 3 + c] = s16().coerceAtLeast(0).toFloat() / 32767f }
                val codes = IntArray(3) { u16() }
                repeat(3) { c ->
                    expected[row * 3 + c] = Float.fromBits(i32())
                    check(expected[row * 3 + c].toRawBits() == (codes[c].toFloat() / 65535f).toRawBits())
                }
            }
            check(input.read() == -1)
            source to expected
        }

    private fun createNative(transform: LcmsOptimizedQ15Transform): NativeOutputCmm =
        requireNotNull(NativeOutputCmm.create(transform.gridSnapshot, transform.tableSnapshot)) {
            "native output CMM unavailable: ${OutputCmmNativeStatus.reason}"
        }

    private fun createNative(transform: LcmsOptimizedQ15Transform, kernel: Int): NativeOutputCmm =
        requireNotNull(NativeOutputCmm.create(transform.gridSnapshot, transform.tableSnapshot, kernel)) {
            "native output CMM kernel $kernel unavailable: ${OutputCmmNativeStatus.reason}"
        }

    private fun checkBitExact(native: NativeOutputCmm, transform: LcmsOptimizedQ15Transform,
                              source: FloatArray, expected: FloatArray?, label: String) {
        val reference = FloatArray(source.size)
        transform.renderNormalizedQ15ToRgb16(source, reference)
        expected?.indices?.forEach { i ->
            assertEquals("$label expected Kotlin-gold mismatch at $i",
                expected[i].toRawBits(), reference[i].toRawBits())
        }
        val outOfPlace = FloatArray(source.size)
        native.render(source, outOfPlace)
        for (i in reference.indices) {
            assertEquals("$label native mismatch at $i",
                reference[i].toRawBits(), outOfPlace[i].toRawBits())
        }
        val inPlace = source.copyOf()
        native.render(inPlace, inPlace)
        for (i in reference.indices) {
            assertEquals("$label native in-place mismatch at $i",
                reference[i].toRawBits(), inPlace[i].toRawBits())
        }
    }

    fun testGoldenRowsBitExact() {
        val bytes = instrumentation.targetContext.assets
            .open("films/output-cmm/widegamut-to-srgb.lcmsbin").use { it.readBytes() }
        val transform = LcmsOptimizedQ15Transform.read(bytes)
        val native = createNative(transform)
        val (source, expected) = readGolden(132768)
        checkBitExact(native, transform, source, expected, "golden")
    }

    fun testFullQ15DomainAndRandomsBitExact() {
        val bytes = instrumentation.targetContext.assets
            .open("films/output-cmm/widegamut-to-srgb.lcmsbin").use { it.readBytes() }
        val transform = LcmsOptimizedQ15Transform.read(bytes)
        val native = createNative(transform)
        // Every representable working-Q15 value, on the diagonal and with
        // per-channel offsets, covers every grid fraction and both shr14 bands.
        val sweep = FloatArray(32768 * 3)
        val mixed = FloatArray(32768 * 3)
        for (i in 0 until 32768) {
            sweep[i * 3] = i.toFloat() / 32767f
            sweep[i * 3 + 1] = i.toFloat() / 32767f
            sweep[i * 3 + 2] = i.toFloat() / 32767f
            mixed[i * 3] = i.toFloat() / 32767f
            mixed[i * 3 + 1] = ((i * 7) and 32767).toFloat() / 32767f
            mixed[i * 3 + 2] = ((i * 13) and 32767).toFloat() / 32767f
        }
        checkBitExact(native, transform, sweep, null, "q15-sweep")
        checkBitExact(native, transform, mixed, null, "q15-mixed")
        val random = Random(20261216)
        val randoms = FloatArray(3 * 50000) { random.nextFloat() }
        checkBitExact(native, transform, randoms, null, "random")
        val corners = FloatArray(3 * 64)
        for (i in corners.indices) corners[i] = if (i % 2 == 0) 0f else 1f
        checkBitExact(native, transform, corners, null, "corners")
    }

    fun testRejectsInvalidInputLikeReference() {
        val bytes = instrumentation.targetContext.assets
            .open("films/output-cmm/widegamut-to-srgb.lcmsbin").use { it.readBytes() }
        val transform = LcmsOptimizedQ15Transform.read(bytes)
        val native = createNative(transform)
        val sentinel = floatArrayOf(.1f, .2f, .3f)
        listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -.01f, 1.01f).forEach { bad ->
            val snapshot = sentinel.copyOf()
            val kotlinFailure = runCatching { transform.renderNormalizedQ15ToRgb16(floatArrayOf(.5f, bad, .5f), sentinel) }
            val nativeFailure = runCatching { native.render(floatArrayOf(.5f, bad, .5f), sentinel) }
            assertTrue("kotlin rejected $bad", kotlinFailure.isFailure)
            assertTrue("native rejected $bad", nativeFailure.isFailure)
            assertTrue("$bad touched the destination", sentinel.contentEquals(snapshot))
        }
        assertTrue(runCatching { native.render(FloatArray(4), FloatArray(4)) }.isFailure)
        assertTrue(runCatching { native.render(FloatArray(3), FloatArray(6)) }.isFailure)
    }

    fun testNeonAndScalarKernelsAgreeOnGoldenAndOddLengths() {
        val bytes = instrumentation.targetContext.assets
            .open("films/output-cmm/widegamut-to-srgb.lcmsbin").use { it.readBytes() }
        val transform = LcmsOptimizedQ15Transform.read(bytes)
        val neon = createNative(transform, NativeOutputCmm.KERNEL_NEON)
        val scalar = createNative(transform, NativeOutputCmm.KERNEL_SCALAR)
        // Both native kernels against the independent golden fixture and the
        // Kotlin reference.
        val (goldenSource, goldenExpected) = readGolden(132768)
        checkBitExact(neon, transform, goldenSource, goldenExpected, "neon-golden")
        checkBitExact(scalar, transform, goldenSource, goldenExpected, "scalar-golden")
        // Pixel counts leaving a scalar tail: zero and non-zero remainders of
        // the 4-pixel NEON body, including single-pixel tiles.
        val random = Random(20261217)
        for (pixels in intArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 13, 17, 101, 1001)) {
            val source = FloatArray(pixels * 3) { random.nextFloat() }
            val reference = FloatArray(source.size)
            transform.renderNormalizedQ15ToRgb16(source, reference)
            val neonOut = FloatArray(source.size)
            neon.render(source, neonOut)
            val scalarOut = FloatArray(source.size)
            scalar.render(source, scalarOut)
            for (i in reference.indices) {
                assertEquals("tail $pixels neon mismatch at $i",
                    reference[i].toRawBits(), neonOut[i].toRawBits())
                assertEquals("tail $pixels scalar mismatch at $i",
                    reference[i].toRawBits(), scalarOut[i].toRawBits())
            }
        }
        // Invalid input contract identical on both kernels.
        val sentinel = floatArrayOf(.1f, .2f, .3f)
        for (kernel in listOf(neon, scalar)) {
            val snapshot = sentinel.copyOf()
            assertTrue(runCatching { kernel.render(floatArrayOf(.5f, Float.NaN, .5f), sentinel) }.isFailure)
            assertTrue(sentinel.contentEquals(snapshot))
        }
    }

    /** The fused preview band entry (CMM + ARGB pack in one pass) must be
     *  bit-identical to render() followed by NativeArgbPacker.quantize on both
     *  kernels, including NEON tails, band sizes and non-zero offsets. */
    fun testFusedArgbPackMatchesRenderPlusPacker() {
        val bytes = instrumentation.targetContext.assets
            .open("films/output-cmm/widegamut-to-srgb.lcmsbin").use { it.readBytes() }
        val transform = LcmsOptimizedQ15Transform.read(bytes)
        val kernels = listOf(
            createNative(transform, NativeOutputCmm.KERNEL_NEON),
            createNative(transform, NativeOutputCmm.KERNEL_SCALAR),
        )
        val random = Random(20261227)
        val edges = floatArrayOf(0f, -0f, 1f, 0.5f, 0.5f / 255f, 1.5f / 255f, 1f / 255f,
            254.5f / 255f, 255f / 255f, 1e-7f, 1f - 1e-7f)
        val sizes = intArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 13, 17, 101, 1001, 48000)
        for (kernel in kernels) {
            for (pixels in sizes) {
                val source = FloatArray(pixels * 3)
                for (i in source.indices) {
                    source[i] = when {
                        i < edges.size * 3 -> edges[i % edges.size]
                        i % 17 == 0 -> random.nextInt(0, 32768) / 32767f
                        else -> random.nextFloat()
                    }
                }
                val rendered = FloatArray(source.size)
                transform.renderNormalizedQ15ToRgb16(source, rendered)
                val expected = IntArray(pixels)
                NativeArgbPacker.quantize(rendered, expected, pixels)
                val actual = IntArray(pixels) { 0x12345678 }
                kernel.renderArgb(source, actual, pixels)
                for (i in 0 until pixels) {
                    assertEquals("fused pixels=$pixels index=$i", expected[i], actual[i])
                }
                // Non-zero offsets: only the span is read and written.
                val pad = 7
                val wide = FloatArray((pixels + pad) * 3) { index ->
                    if (index < pad * 3) 0.25f else source[index - pad * 3]
                }
                val destination = IntArray(pixels + pad) { 0x5A5A5A5A }
                kernel.renderArgb(wide, destination, pixels, pad, pad)
                for (i in 0 until pad) assertEquals("guard head $i", 0x5A5A5A5A, destination[i])
                for (i in 0 until pixels) {
                    assertEquals("offset pixels=$pixels index=$i", expected[i], destination[pad + i])
                }
            }
        }
        // Invalid input leaves the destination untouched and throws.
        val neon = kernels[0]
        val sentinel = IntArray(4) { 0x11111111 }
        assertTrue(runCatching { neon.renderArgb(floatArrayOf(.5f, Float.NaN, .5f), sentinel, 1) }.isFailure)
        assertTrue(sentinel.all { it == 0x11111111 })
        assertTrue(runCatching { neon.renderArgb(FloatArray(3), IntArray(0), 1) }.isFailure)
        assertTrue(runCatching { neon.renderArgb(FloatArray(3), IntArray(1), -1) }.isFailure)
    }
}
