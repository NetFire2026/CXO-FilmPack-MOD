package dev.cxo.filmpack.app

import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Splits independent rows of an image pass across up to [maxThreads] workers.
 *
 * Used by the post-processing passes that touch disjoint output rows of an
 * off-heap/mapped [ExperimentalLinearFrame] (Lanczos-3 both passes, SPAN
 * luminance detail blend): each row is a pure function of its inputs, so the
 * split produces the same pixels as the serial loop. Exceptions thrown by a
 * worker are rethrown on the calling thread; a [CancellationException] from
 * [block] therefore cancels the caller as before.
 *
 * Every submitted worker is drained before returning, even when one throws:
 * [block] does not poll interrupt, so `shutdownNow()` alone is not a barrier,
 * and the caller must not close/unmap the frames while a worker is still
 * writing into them.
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
    val futures = ArrayList<Future<*>>(threads)
    var firstError: Throwable? = null
    try {
        val chunk = (height + threads - 1) / threads
        for (t in 0 until threads) {
            val start = t * chunk
            val end = min(height, start + chunk)
            if (start >= end) break
            futures.add(pool.submit { block(start, end) })
        }
    } catch (t: Throwable) {
        firstError = t
    } finally {
        // Graceful shutdown: workers are not interrupt-driven, and interrupting
        // them here would abort healthy chunks on the normal success path.
        pool.shutdown()
        for (f in futures) {
            try {
                f.get()
            } catch (e: ExecutionException) {
                if (firstError == null) firstError = e.cause ?: e
            } catch (e: CancellationException) {
                if (firstError == null) firstError = e
            } catch (e: InterruptedException) {
                if (firstError == null) firstError = e
                // Keep waiting until every worker exits before releasing frames.
                // Clear the interrupt flag while awaiting termination: with the
                // flag set, awaitTermination() throws immediately and would spin.
                Thread.interrupted()
                var terminated = false
                while (!terminated) {
                    try {
                        terminated = pool.awaitTermination(30, TimeUnit.SECONDS)
                    } catch (ignored: InterruptedException) {
                        Thread.interrupted()
                    }
                }
                Thread.currentThread().interrupt()
                break
            }
        }
    }
    firstError?.let { throw it }
}
