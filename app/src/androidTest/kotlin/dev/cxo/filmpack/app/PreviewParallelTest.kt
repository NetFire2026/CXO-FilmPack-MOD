package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import dev.cxo.filmpack.core.PostProcessSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger

/** A camera-linear synthetic source small enough to keep the preview parity
 * contract fast, but with odd dimensions so parallel row chunks split. */
@Suppress("DEPRECATION")
class PreviewParallelTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext

    private fun synthetic(name: String, width: Int, height: Int): RawCameraLinear16Photo {
        val file = File(context.cacheDir, "preview-parallel-$name.rgb16le")
        val bytes = ByteArray(width * height * 6)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until height) for (x in 0 until width) {
            val r = 600 + ((x * 37 + y * 17) % 3000)
            val g = 500 + ((x * 13 + y * 29) % 2500)
            val b = 900 + ((x * 7 + y * 41) % 2000)
            buffer.putShort(r.toShort())
            buffer.putShort(g.toShort())
            buffer.putShort(b.toShort())
        }
        file.writeBytes(bytes)
        val metadata = JSONObject().apply {
            put("width", width); put("height", height); put("orientation", 1)
            put("rawBps", 12); put("black", 0)
            put("maximumAfterProcess", 4095); put("dataMaximumAfterProcess", 4095)
            put("camMul", JSONArray().put(1.9).put(1.0).put(1.5).put(1.0))
            put("preMul", JSONArray().put(1.0).put(1.0).put(1.0).put(1.0))
            put("colorDomain", "camera_linear_rgb16")
            put("model", "DC-S9"); put("make", "Panasonic")
            put("decodeId", "preview-parallel-$name")
        }
        return RawCameraLinear16Photo.open(file, metadata)
    }

    fun testParallelPreviewMatchesSerialBitForBit() {
        synthetic("parity", 97, 73).use { raw ->
            PhotoProcessor(context).use { engine ->
                val pipeline = RawRenderPipeline(context)
                val film = engine.films.first { pipeline.supports(raw, it) }
                for (choice in listOf(null, film)) {
                    pipeline.previewWorkerOverride = 1
                    val expected = pipeline.renderPreview(raw, choice, 256, 1_000_000L, { false }, 100)
                    try {
                        for (workers in listOf(2, 4, 8)) {
                            pipeline.previewWorkerOverride = workers
                            val actual = pipeline.renderPreview(raw, choice, 256, 1_000_000L, { false }, 100)
                            try {
                                assertTrue("workers=$workers film=${choice?.token} pixels differ",
                                    expected.sameAs(actual))
                            } finally {
                                actual.recycle()
                            }
                        }
                        // Default (no override / empty property) picks the auto worker count.
                        pipeline.previewWorkerOverride = 0
                        val defaulted = pipeline.renderPreview(raw, choice, 256, 1_000_000L, { false }, 100)
                        try {
                            assertTrue("default workers film=${choice?.token} pixels differ",
                                expected.sameAs(defaulted))
                        } finally {
                            defaulted.recycle()
                        }
                    } finally {
                        expected.recycle()
                    }
                }
            }
        }
    }

    fun testParallelPreviewSmallSizesAndRowCallback() {
        PhotoProcessor(context).use { engine ->
            for ((index, size) in listOf(100 to 1, 2 to 9, 9 to 2, 13 to 3, 7 to 3, 17 to 7, 31 to 16, 37 to 17)
                .withIndex()) {
                val (width, height) = size
                synthetic("small-$index", width, height).use { raw ->
                    val pipeline = RawRenderPipeline(context)
                    val film = engine.films.firstOrNull { pipeline.supports(raw, it) }
                    val callback = { row: FloatArray, _: Int, y: Int ->
                        // Deterministic pointwise edit so worker ordering cannot
                        // change the outcome; runs before the output CMM.
                        for (i in row.indices) {
                            row[i] = ((row[i] + y * .001f) * .75f).coerceIn(0f, 1f)
                        }
                    }
                    for (choice in listOf(null, film)) {
                        pipeline.previewWorkerOverride = 1
                        val expected = pipeline.renderPreview(raw, choice, 128, 1_000_000L, { false }, 100,
                            development = PostProcessSettings(), beforeOutputCmm = callback)
                        try {
                            pipeline.previewWorkerOverride = 8
                            val actual = pipeline.renderPreview(raw, choice, 128, 1_000_000L, { false }, 100,
                                development = PostProcessSettings(), beforeOutputCmm = callback)
                            try {
                                assertTrue("${width}x$height film=${choice?.token} pixels differ",
                                    expected.sameAs(actual))
                            } finally {
                                actual.recycle()
                            }
                        } finally {
                            expected.recycle()
                        }
                    }
                }
            }
        }
    }

    fun testParallelWindowMatchesSerialBitForBit() {
        synthetic("window", 97, 73).use { raw ->
            PhotoProcessor(context).use { engine ->
                val pipeline = RawRenderPipeline(context)
                val film = engine.films.first { pipeline.supports(raw, it) }
                val columns = IntArray(33) { 4 + it * 2 }
                val rows = IntArray(27) { 3 + it * 2 }
                val grain = { row: FloatArray, _: Int, _: Int, y: Int ->
                    for (i in row.indices) row[i] = ((row[i] * .8f + (i % 7) * .01f + y * .001f) % 1f)
                }
                for (choice in listOf(null, film)) {
                    for (grainRow in listOf(null, grain)) {
                        pipeline.previewWorkerOverride = 1
                        val expected = pipeline.renderWindow(raw, null, choice, 100,
                            columns = columns, rows = rows, cancelled = { false }, grainRow = grainRow)
                        try {
                            pipeline.previewWorkerOverride = 4
                            val actual = pipeline.renderWindow(raw, null, choice, 100,
                                columns = columns, rows = rows, cancelled = { false }, grainRow = grainRow)
                            try {
                                assertTrue("window film=${choice?.token} grain=${grainRow != null} pixels differ",
                                    expected.sameAs(actual))
                            } finally {
                                actual.recycle()
                            }
                        } finally {
                            expected.recycle()
                        }
                    }
                }
                val boom = IllegalStateException("window grain failed")
                for (workers in listOf(1, 4)) {
                    pipeline.previewWorkerOverride = workers
                    try {
                        pipeline.renderWindow(raw, null, null, 100, columns = columns, rows = rows,
                            cancelled = { false }, grainRow = { _, _, _, y -> if (y == rows[5]) throw boom })
                        fail("Expected grain failure with workers=$workers")
                    } catch (actual: IllegalStateException) {
                        assertSame("failure identity with workers=$workers", boom, actual)
                    }
                }
            }
        }
    }

    fun testParallelPreviewCancellationAndFailureIdentity() {
        synthetic("failure", 64, 32).use { raw ->
            val pipeline = RawRenderPipeline(context)
            pipeline.previewWorkerOverride = 4
            val calls = AtomicInteger()
            try {
                pipeline.renderPreview(raw, null, 128, 1_000_000L, { calls.incrementAndGet() > 12 })
                fail("Expected cancellation")
            } catch (expected: CancellationException) {
                assertEquals("RAW 操作已取消", expected.message)
            }
            val boom = IllegalStateException("preview callback failed")
            for (workers in listOf(1, 4)) {
                pipeline.previewWorkerOverride = workers
                try {
                    pipeline.renderPreview(raw, null, 128, 1_000_000L, { false }, 100,
                        development = PostProcessSettings(),
                        beforeOutputCmm = { _, _, y -> if (y == 3) throw boom })
                    fail("Expected callback failure with workers=$workers")
                } catch (actual: IllegalStateException) {
                    assertSame("failure identity with workers=$workers", boom, actual)
                }
            }
            // A failed/cancelled parallel call must leave the shared pool usable.
            pipeline.previewWorkerOverride = 4
            pipeline.renderPreview(raw, null, 128, 1_000_000L, { false }, 100).recycle()
        }
    }
}
