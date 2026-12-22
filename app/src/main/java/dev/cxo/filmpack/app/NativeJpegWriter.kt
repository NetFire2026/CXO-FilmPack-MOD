package dev.cxo.filmpack.app

import dev.cxo.filmpack.core.StreamingJpegWriter
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Optional streaming JPEG codec. Colour, alpha compositing and orientation of
 * the supplied pixels remain the caller's responsibility, just as in the core
 * writer. EXIF orientation is metadata; this codec never rotates pixels.
 */
internal object NativeJpegWriter {
    private const val STRIP_ROWS = 8
    private const val MAX_RING_BYTES = 4L * 1024 * 1024
    /** Upper bound on waiting for the encoder thread to finish after the last
     *  strip (M15). A healthy encoder drains within milliseconds; this only
     *  trips when the output stream stalls. */
    private const val ENCODER_JOIN_TIMEOUT_MS = 15_000L

    private class Strip(val buffer: IntArray?, val count: Int)
    private val EOF = Strip(null, -1)

    val isSupported: Boolean get() = NativeJpegBridge.supported

    fun write(
        output: OutputStream,
        width: Int,
        height: Int,
        quality: Int = 98,
        exifOrientation: Int = 1,
        nativeEnabled: Boolean = true,
        readRows: (top: Int, count: Int, argb: IntArray) -> Unit,
    ) {
        validate(width, height, quality, exifOrientation)
        // Select before touching the stream. Never retry an interrupted or
        // partially written native export using another encoder.
        if (nativeEnabled && width <= 65500 && height <= 65500 && isSupported) {
            writeNative(output, width, height, quality, exifOrientation, readRows = readRows)
        } else {
            // The core writer embeds the same sRGB ICC (APP2) as the native
            // codec so format selection never changes colour metadata.
            StreamingJpegWriter.write(
                output, width, height, quality, exifOrientation,
                ExportImageWriter.srgbProfile, readRows,
            )
        }
    }

    /** Native-only entry for differential tests; unavailable codecs fail before I/O. */
    fun writeNative(
        output: OutputStream,
        width: Int,
        height: Int,
        quality: Int = 98,
        exifOrientation: Int = 1,
        iccProfile: ByteArray? = ExportImageWriter.srgbProfile,
        readRows: (top: Int, count: Int, argb: IntArray) -> Unit,
    ) {
        validate(width, height, quality, exifOrientation)
        require(width <= 65500 && height <= 65500) { "Native JPEG dimensions must be 1..65500" }
        check(isSupported) { "Native JPEG encoder is unavailable in this process" }
        // Two-role pipeline: the calling thread renders eight-row strips into a
        // small ring of buffers while the encoder thread feeds completed strips
        // to libjpeg. The push-mode JNI keeps one compressor state across calls,
        // so the scanline sequence (and therefore the encoded bytes) is exactly
        // what the old synchronous pull encoder produced; only entropy coding
        // now overlaps the next strips' colour work.
        val stripBytes = width.toLong() * STRIP_ROWS * Int.SIZE_BYTES
        val slots = if (stripBytes * 4 <= MAX_RING_BYTES) 4 else 2
        val free = ArrayBlockingQueue<IntArray>(slots)
        repeat(slots) { free.add(IntArray(width * STRIP_ROWS)) }
        val ready = LinkedBlockingQueue<Strip>()
        val error = AtomicReference<Throwable?>(null)
        val encoder = Thread({
            var handle = 0L
            try {
                handle = NativeJpegBridge.open(output, width, height, quality, exifOrientation, iccProfile)
                while (true) {
                    val strip = ready.take()
                    if (strip.count < 0 || error.get() != null) break
                    val buffer = strip.buffer ?: break
                    NativeJpegBridge.writeRows(handle, buffer, strip.count)
                    free.offer(buffer)
                }
                if (handle != 0L) {
                    if (error.get() == null) {
                        val finishing = handle
                        handle = 0L // finish() always frees the handle, even on throw.
                        NativeJpegBridge.finish(finishing)
                    } else {
                        NativeJpegBridge.free(handle)
                        handle = 0L
                    }
                }
            } catch (caught: Throwable) {
                error.compareAndSet(null, caught)
                if (handle != 0L) {
                    NativeJpegBridge.free(handle)
                    handle = 0L
                }
            }
        }, "cxo-jpeg-encode").apply { isDaemon = true }

        var nextTop = 0
        try {
            encoder.start()
            while (nextTop < height) {
                if (error.get() != null) break
                var buffer: IntArray? = null
                while (buffer == null && error.get() == null) {
                    buffer = try {
                        free.poll(20, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        error.compareAndSet(null, CancellationException("已取消"))
                        null
                    }
                }
                if (buffer == null) break
                val count = minOf(STRIP_ROWS, height - nextTop)
                try {
                    readRows(nextTop, count, buffer)
                } catch (caught: Throwable) {
                    // Preserve the original callback/cancellation exception identity.
                    error.compareAndSet(null, caught)
                    free.offer(buffer)
                    break
                }
                if (error.get() != null) {
                    free.offer(buffer)
                    break
                }
                nextTop += count
                ready.put(Strip(buffer, count))
            }
        } finally {
            ready.offer(EOF)
            var interrupted = false
            val deadline = System.nanoTime() + ENCODER_JOIN_TIMEOUT_MS * 1_000_000L
            while (encoder.isAlive) {
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0L) break
                try {
                    encoder.join(maxOf(1L, remainingNanos / 1_000_000L))
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (encoder.isAlive) {
                // M15: a stalled output stream must not hang the caller (the
                // export UI stays on "正在取消…" forever). Abandon the wait and
                // surface the stall as an I/O failure so the output is deleted.
                DiagTrace.log("CXOPerf", "JPEG_ENCODER_JOIN_TIMEOUT width=$width height=$height")
                error.compareAndSet(null, java.io.IOException("JPEG 编码线程未在限定时间内结束"))
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
        val failure = error.get()
        if (failure != null) throw failure
        check(nextTop == height) { "Native JPEG encoder did not consume all rows" }
        // The caller owns the stream. Flush only after a complete native image;
        // callback, I/O and cancellation exceptions retain their original identity.
        output.flush()
    }

    private fun validate(width: Int, height: Int, quality: Int, orientation: Int) {
        require(width in 1..65535 && height in 1..65535) { "JPEG dimensions must be 1..65535" }
        require(quality in 1..100) { "JPEG quality must be 1..100" }
        require(orientation in 1..8) { "EXIF orientation must be 1..8" }
    }
}

private object NativeJpegBridge {
    val supported: Boolean = try {
        System.loadLibrary("cxo_jpeg")
        isAArch64()
    } catch (_: LinkageError) {
        false
    } catch (_: SecurityException) {
        false
    }

    private external fun isAArch64(): Boolean
    external fun open(
        output: OutputStream, width: Int, height: Int, quality: Int, orientation: Int, iccProfile: ByteArray?,
    ): Long
    external fun writeRows(handle: Long, rows: IntArray, count: Int)
    external fun finish(handle: Long)
    external fun free(handle: Long)
}
