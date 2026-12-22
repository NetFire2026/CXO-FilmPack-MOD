package dev.cxo.filmpack.app

import java.io.Closeable
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.CancellationException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One-batch-ahead reader + short-RGB packer for the streaming export path.
 *
 * Reads sequential source batches (top = 0, batchRows, 2*batchRows, ...) on a
 * dedicated worker thread and packs decoded ARGB into the packed unsigned16
 * RGB carrier used by the film pipeline. The exporter's pull callback takes a
 * completed batch, runs film/CMM/quantize on the current batch while the
 * worker reads and packs the next one, and releases the previous batch back to
 * the two-slot pool.
 *
 * Contract preserved from the serial loop this replaces:
 * - the exact same `readRows(top, rows, pixels)` calls are issued in the same
 *   order with the same batch partition, so pixels and output bytes cannot
 *   change;
 * - a read failure is surfaced on the consumer thread as the same Throwable
 *   instance;
 * - cancellation stops the prefetch at the next batch boundary; [close] always
 *   joins the worker before returning so the source handle can be released.
 */
internal class JpegBatchPrefetcher(
    private val width: Int,
    private val height: Int,
    private val batchRows: Int,
    private val cancelled: () -> Boolean,
    private val readRows: (Int, Int, IntArray) -> Unit,
) : Closeable {
    internal class Batch {
        var top: Int = 0
            internal set
        var rows: Int = 0
            internal set
        var pixels: IntArray = IntArray(0)
            internal set
        var input: ShortArray = ShortArray(0)
            internal set
    }

    private companion object {
        /** Upper bound on waiting for the prefetch worker in [close] (M15). */
        const val WORKER_JOIN_TIMEOUT_MS = 15_000L
    }

    private val lock = ReentrantLock()
    private val hasReady = lock.newCondition()
    private val hasFree = lock.newCondition()
    private val free = ArrayDeque<Batch>().apply { add(Batch()); add(Batch()) }
    private val ready = ArrayDeque<Batch>()
    private var failure: Throwable? = null
    private var done = false
    private var closed = false

    @Volatile private var readTotalNanos = 0L
    @Volatile private var packTotalNanos = 0L

    /** Worker-thread wall time spent inside the source reader (and packing). */
    val readNanos: Long get() = readTotalNanos
    val packNanos: Long get() = packTotalNanos

    private val worker = Thread({ runLoop() }, "cxo-jpeg-prefetch").apply {
        isDaemon = true
        start()
    }

    /** Next completed batch in order. Called only from the consuming thread. */
    fun next(): Batch {
        lock.withLock {
            while (true) {
                val batch = ready.pollFirst()
                if (batch != null) return batch
                failure?.let { throw it }
                if (done) {
                    if (cancelled() || Thread.currentThread().isInterrupted) {
                        throw CancellationException("已取消")
                    }
                    throw IOException("JPEG prefetch ended before all rows were consumed")
                }
                try {
                    hasReady.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw CancellationException("已取消")
                }
            }
        }
    }

    /** Returns a consumed batch to the pool so the worker can reuse its arrays. */
    fun release(batch: Batch) {
        lock.withLock {
            if (closed) return
            free.addLast(batch)
            hasFree.signalAll()
        }
    }

    /** Stops the worker and waits for it. Safe to call more than once. */
    override fun close() {
        lock.withLock {
            closed = true
            hasFree.signalAll()
            hasReady.signalAll()
        }
        var interrupted = false
        val deadline = System.nanoTime() + WORKER_JOIN_TIMEOUT_MS * 1_000_000L
        while (worker.isAlive) {
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0L) break
            try {
                worker.join(maxOf(1L, remainingNanos / 1_000_000L))
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (worker.isAlive) {
            // M15: the worker can be stuck inside a stalled source read. Do not
            // wait forever: interrupt it, warn, and let the daemon thread end
            // whenever the read returns.
            worker.interrupt()
            DiagTrace.log("CXOPerf", "JPEG_PREFETCH_JOIN_TIMEOUT width=$width height=$height")
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun runLoop() {
        var top = 0
        try {
            while (true) {
                if (cancelled()) return
                if (top >= height) break
                val rows = minOf(batchRows, height - top)
                val batch = acquireFree() ?: return
                if (batch.pixels.size != width * rows) {
                    batch.pixels = IntArray(width * rows)
                    batch.input = ShortArray(width * rows * 3)
                }
                val readStart = System.nanoTime()
                readRows(top, rows, batch.pixels)
                readTotalNanos += System.nanoTime() - readStart
                val packStart = System.nanoTime()
                packShortRgb(batch.pixels, batch.input, width * rows)
                packTotalNanos += System.nanoTime() - packStart
                if (cancelled()) return
                lock.withLock {
                    if (closed) return
                    batch.top = top
                    batch.rows = rows
                    ready.addLast(batch)
                    hasReady.signalAll()
                }
                top += rows
            }
        } catch (failure: Throwable) {
            lock.withLock { this.failure = failure }
        } finally {
            lock.withLock {
                done = true
                hasReady.signalAll()
            }
        }
    }

    private fun acquireFree(): Batch? {
        lock.withLock {
            while (free.isEmpty()) {
                if (closed || cancelled()) return null
                try {
                    hasFree.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
            if (closed || cancelled()) return null
            return free.removeFirst()
        }
    }

    private fun packShortRgb(pixels: IntArray, input: ShortArray, count: Int) {
        for (i in 0 until count) {
            val pixel = pixels[i]
            val offset = i * 3
            input[offset] = (((pixel ushr 16) and 0xFF) * 257).toShort()
            input[offset + 1] = (((pixel ushr 8) and 0xFF) * 257).toShort()
            input[offset + 2] = ((pixel and 0xFF) * 257).toShort()
        }
    }
}
