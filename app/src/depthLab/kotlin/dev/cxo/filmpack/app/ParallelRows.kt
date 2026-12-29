package dev.cxo.filmpack.app

import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import kotlin.math.min

/**
 * Splits independent rows of an image pass across up to [maxThreads] workers.
 *
 * Used by the post-processing passes that touch disjoint output rows of an
 * off-heap/mapped [ExperimentalLinearFrame] (Lanczos-3 both passes, SPAN
 * luminance detail blend): each row is a pure function of its inputs, so the
 * split produces the same pixels as the serial loop. Exceptions thrown by a
 * worker are rethrown on the calling thread; a [java.util.concurrent.CancellationException]
 * from [block] therefore cancels the caller as before.
 */
internal fun forEachRowChunk(
    height: Int,
    maxThreads: Int = 4,
    block: (startRow: Int, endRowExclusive: Int) -> Unit,
) {
    if (height <= 0) return
    val threads = min(maxThreads, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
    if (threads <= 1 || height < 256) {
        block(0, height)
        return
    }
    val pool = Executors.newFixedThreadPool(threads) { r ->
        Thread(r, "cxo-rows").apply { isDaemon = true }
    }
    try {
        val chunk = (height + threads - 1) / threads
        val futures = ArrayList<java.util.concurrent.Future<*>>(threads)
        for (t in 0 until threads) {
            val start = t * chunk
            val end = min(height, start + chunk)
            if (start >= end) break
            futures.add(pool.submit { block(start, end) })
        }
        for (f in futures) f.get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    } finally {
        pool.shutdownNow()
    }
}
