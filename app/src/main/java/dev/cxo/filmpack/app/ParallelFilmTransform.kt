package dev.cxo.filmpack.app

import java.io.Closeable
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Export-local bounded row parallelism. Only immutable film assets are shared;
 * every task owns its source, destination and pipeline scratch. Full rows retain
 * sampling0's x modulo-four lanes. JPEG emission remains ordered and serial.
 * The owner must call render serially and close before releasing source resources. */
internal class ParallelFilmTransform(
    private val apply: (ShortArray, FloatArray, Int, Int) -> Unit,
    private val cancelled: () -> Boolean,
    private val after: (FloatArray,Int,Int,Int) -> Unit = { _,_,_,_ -> },
    private val workers: Int = CxoThreads.renderDefault(),
    private val chunksPerWorker: Int = 2,
) : Closeable {
    private val executor = if (workers > 1) Executors.newFixedThreadPool(workers) else null
    private val slots = (workers * chunksPerWorker).coerceAtLeast(1)
    private val inputs = arrayOfNulls<ShortArray>(slots)
    private val outputs = arrayOfNulls<FloatArray>(slots)

    fun render(source: ShortArray, destination: FloatArray, width: Int, x: Int, y: Int = 0) {
        require(width > 0 && source.size == destination.size && source.size % (width*3) == 0)
        val rows = source.size/3/width
        val threads = minOf(workers,rows)
        if (executor == null || threads <= 1) {
            checkCancellation(); apply(source,destination,width,x); after(destination,width,x,y); checkCancellation(); return
        }
        // More slices than threads. A core that finishes early takes the next
        // slice instead of parking while the slow cores drain theirs, which is
        // the only way to bias work towards prime cores from managed code — a
        // thread cannot be pinned, so the scheduler decides and this only
        // controls how much is left to decide over. One invokeAll still pays a
        // single fan-out, so extra slices cost their Future objects and nothing
        // else; on a homogeneous phone this is just a slightly finer split.
        val count = minOf(threads*chunksPerWorker,rows)
        val jobs = (0 until count).map { index ->
            val start = (rows*index/count)*width*3
            val end = (rows*(index+1)/count)*width*3
            val length = end-start
            val input = inputs[index]?.takeIf { it.size == length } ?: ShortArray(length).also { inputs[index] = it }
            val output = outputs[index]?.takeIf { it.size == length } ?: FloatArray(length).also { outputs[index] = it }
            Callable {
                checkCancellation()
                // MP9: the input slice copy runs inside the worker, in parallel
                // across slices, instead of serially on the owner before fan-out.
                val copyStart = System.nanoTime()
                source.copyInto(input,0,start,end)
                RawStageProbe.copyIn.add(System.nanoTime() - copyStart)
                apply(input,output,width,x)
                after(output,width,x,y+start/3/width)
                checkCancellation()
                val backStart = System.nanoTime()
                output.copyInto(destination,start)
                RawStageProbe.copy.add(System.nanoTime() - backStart)
            }
        }
        // Ordinary worker failures are observed after every job finishes. Owner
        // interruption is terminal: close joins cancelled workers before unwind.
        try {
            val syncStart = System.nanoTime()
            for (future in executor.invokeAll(jobs)) {
                try { future.get() }
                catch (failure: ExecutionException) { throw failure.cause ?: failure }
            }
            RawStageProbe.sync.add(System.nanoTime() - syncStart)
        } catch (interrupted: InterruptedException) {
            close()
            Thread.currentThread().interrupt()
            throw interrupted
        }
    }

    private fun checkCancellation() {
        if (Thread.currentThread().isInterrupted || cancelled()) throw java.util.concurrent.CancellationException("已取消")
    }

    override fun close() {
        executor ?: return
        executor.shutdownNow()
        var interrupted = false
        try {
            while (true) {
                try { if (executor.awaitTermination(1,TimeUnit.SECONDS)) return }
                catch (_: InterruptedException) { interrupted = true }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }
}
