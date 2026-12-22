package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import dev.cxo.filmpack.core.HsvFilmLut
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * E-batch-2 contracts (M10, M15, L17-adjacent).
 *
 * M10: a hue node outside +/-360 would index the native HSV grid with floor()
 * past the table; the constructor must reject it while valid assets still load.
 * M15: close() must never wait forever on a worker stuck in a stalled read.
 */
@Suppress("DEPRECATION")
class EBatch2ContractTest : InstrumentationTestCase() {
    fun testHsvGridRejectsOutOfRangeHueDelta() {
        val grid = FloatArray(HsvFilmLut.GRID_FLOATS)
        for (i in 0 until HsvFilmLut.GRID_FLOATS step 3) {
            grid[i] = 0f
            grid[i + 1] = 1f
            grid[i + 2] = 1f
        }
        val curve = FloatArray(HsvFilmLut.CURVE_SAMPLES) { (it % 100).toFloat() }
        // Baseline: neutral grid constructs.
        HsvFilmLut(grid, curve, curve, curve)
        grid[0] = 360f
        grid[3] = -360f
        HsvFilmLut(grid, curve, curve, curve)
        for (bad in floatArrayOf(360.5f, -360.5f, 720f, -1e30f)) {
            grid[0] = bad
            val failure = runCatching { HsvFilmLut(grid, curve, curve, curve) }.exceptionOrNull()
            assertTrue("hue $bad must be rejected, got $failure", failure is IllegalArgumentException)
            grid[0] = 0f
        }
        // The unrepaired sentinel still reports its own message first.
        grid[0] = -1000f
        val sentinel = runCatching { HsvFilmLut(grid, curve, curve, curve) }.exceptionOrNull()
        assertTrue("unrepaired node must still be rejected: $sentinel", sentinel is IllegalArgumentException)
    }

    fun testPrefetcherCloseAbandonsStalledWorkerWithinTimeout() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val prefetcher = JpegBatchPrefetcher(4, 64, 16, { false }) { _, count, argb ->
            calls.incrementAndGet()
            entered.countDown()
            // Simulate a stalled provider read: blocks until the test lets go.
            release.await(30, TimeUnit.SECONDS)
            java.util.Arrays.fill(argb, 0, 4 * count, 0)
        }
        try {
            val first = prefetcher.next()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val started = System.nanoTime()
            prefetcher.close()
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue("close must not wait for a stalled read (waited ${elapsedMs}ms)", elapsedMs < 20_000L)
            // The worker blocks on the first batch or the next one; either way
            // close() must have abandoned it instead of joining indefinitely.
            assertTrue("stalled read ran at least once", calls.get() in 1..2)
        } finally {
            release.countDown()
        }
    }
}
