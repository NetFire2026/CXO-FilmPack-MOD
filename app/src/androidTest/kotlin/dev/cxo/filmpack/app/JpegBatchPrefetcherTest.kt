package dev.cxo.filmpack.app

import android.graphics.Color
import android.test.InstrumentationTestCase
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Contract tests for the one-batch-ahead JPEG row prefetcher. */
@Suppress("DEPRECATION")
class JpegBatchPrefetcherTest : InstrumentationTestCase() {
    fun testBatchesMatchSerialReadPixelsAndPacking() {
        val width = 13
        val height = 71
        val batchRows = 16
        fun sample(top: Int, count: Int, argb: IntArray) {
            for (i in 0 until width * count) {
                val row = top + i / width
                val x = i % width
                argb[i] = (0xFF shl 24) or (((row * 7 + x) and 0xFF) shl 16) or
                    (((row * 13 + x * 3) and 0xFF) shl 8) or ((row * 29 + x * 5) and 0xFF)
            }
        }
        val prefetcher = JpegBatchPrefetcher(width, height, batchRows, { false }, ::sample)
        try {
            var expectedTop = 0
            while (expectedTop < height) {
                val batch = prefetcher.next()
                val rows = minOf(batchRows, height - expectedTop)
                assertEquals("batch top", expectedTop, batch.top)
                assertEquals("batch rows", rows, batch.rows)
                assertEquals("pixel buffer size", width * rows, batch.pixels.size)
                assertEquals("input buffer size", width * rows * 3, batch.input.size)
                val reference = IntArray(width * rows)
                sample(expectedTop, rows, reference)
                for (i in reference.indices) {
                    assertEquals("pixel $i at top $expectedTop", reference[i], batch.pixels[i])
                    val pixel = reference[i]
                    assertEquals("r $i", (Color.red(pixel) * 257).toShort(), batch.input[i * 3])
                    assertEquals("g $i", (Color.green(pixel) * 257).toShort(), batch.input[i * 3 + 1])
                    assertEquals("b $i", (Color.blue(pixel) * 257).toShort(), batch.input[i * 3 + 2])
                }
                prefetcher.release(batch)
                expectedTop += rows
            }
        } finally {
            prefetcher.close()
        }
        assertFalse("worker thread must be joined by close", workerAlive())
    }

    fun testWorkerReadsNextBatchBeforeCurrentIsConsumed() {
        val width = 4
        val height = 64
        val batchRows = 16
        val secondReadStarted = CountDownLatch(1)
        val allowSecondRead = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val readRows: (Int, Int, IntArray) -> Unit = { top, count, argb ->
            val call = calls.getAndIncrement()
            if (call == 1) {
                secondReadStarted.countDown()
                assertTrue("second read gate must release",
                    allowSecondRead.await(5, TimeUnit.SECONDS))
            }
            java.util.Arrays.fill(argb, 0, width * count, top)
        }
        val prefetcher = JpegBatchPrefetcher(width, height, batchRows, { false }, readRows)
        try {
            val first = prefetcher.next()
            assertEquals(0, first.top)
            assertTrue("worker should start batch 1 while batch 0 is held by the consumer",
                secondReadStarted.await(5, TimeUnit.SECONDS))
            prefetcher.release(first)
            allowSecondRead.countDown()
            val second = prefetcher.next()
            assertEquals(batchRows, second.top)
            prefetcher.release(second)
        } finally {
            allowSecondRead.countDown()
            prefetcher.close()
        }
        assertFalse("worker thread must be joined by close", workerAlive())
    }

    fun testFailureIsPropagatedWithIdentity() {
        val failure = IOException("synthetic read failure")
        val calls = AtomicInteger(0)
        val readRows: (Int, Int, IntArray) -> Unit = { top, count, argb ->
            if (calls.getAndIncrement() == 1) throw failure
            java.util.Arrays.fill(argb, 0, 4 * count, top)
        }
        val prefetcher = JpegBatchPrefetcher(4, 48, 16, { false }, readRows)
        try {
            val first = prefetcher.next()
            assertEquals(0, first.top)
            prefetcher.release(first)
            val thrown = runCatching { prefetcher.next() }.exceptionOrNull()
            assertSame("read failure identity must be preserved", failure, thrown)
        } finally {
            prefetcher.close()
        }
        assertFalse("worker thread must be joined by close", workerAlive())
    }

    fun testCancelledPrefetcherAndCloseAlwaysTerminateWorker() {
        val cancelled = JpegBatchPrefetcher(4, 64, 16, { true }) { _, count, argb ->
            java.util.Arrays.fill(argb, 0, 4 * count, 0)
        }
        val thrown = runCatching { cancelled.next() }.exceptionOrNull()
        assertTrue("expected cancellation, got $thrown", thrown is CancellationException)
        cancelled.close()
        cancelled.close() // idempotent
        assertFalse("worker thread must be joined by close", workerAlive())

        // Closing while the worker waits for a free slot must wake and join it.
        val blocked = JpegBatchPrefetcher(4, 64, 16, { false }) { top, count, argb ->
            java.util.Arrays.fill(argb, 0, 4 * count, top)
        }
        val first = blocked.next()
        assertEquals(0, first.top)
        Thread.sleep(100)
        blocked.close() // do not release `first`
        assertFalse("blocked worker must stop on close", workerAlive())
    }

    private fun workerAlive(): Boolean =
        Thread.getAllStackTraces().keys.any { it.name == "cxo-jpeg-prefetch" && it.isAlive }
}
