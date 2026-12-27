package dev.cxo.filmpack.app

import android.content.Context
import android.util.Log
import dev.cxo.filmpack.core.FixedWideGamutToSrgb
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import kotlin.math.roundToInt

/** Immutable color table, bounded reusable scratch and an optional compute context.
 * pack/close belong to the render owner; export workers may use packNativeOnly
 * concurrently while the owner keeps this transform alive. */
internal class OutputColorTransform(
    private val bytes: ByteArray,
    private val enableNative: Boolean = true,
    private val enableGpu: Boolean = false,
    private val assessGpuSpeed: Boolean = true,
) : AutoCloseable {
    private val reference = FixedWideGamutToSrgb.read(bytes)
    private val grid = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).apply { put(bytes); rewind() }
    private var gpu: GlesOutputTransform? = null
    private var gpuTried = false
    private var gpuChecked = false
    private var speedChecks = 0
    private var gpuNanos = 0L
    private var cpuNanos = 0L
    private var scratch = FloatArray(0)
    private var comparison = IntArray(0)
    private var closed = false
    private var successfulGpuTiles = 0
    internal var failGpuAfterTiles: Int? = null
    internal var lastBackend = "none"
        private set
    internal var fallbackReason: String? = null
        private set
    internal val nativeAvailable get() = enableNative && NativeOutputBridge.supported
    internal val gpuRenderer get() = gpu?.renderer
    internal val gpuDisabled get() = fallbackReason != null

    @Synchronized
    fun pack(source: FloatArray, destination: IntArray, pixels: Int, cancelled: () -> Boolean = { false }) {
        check(!closed)
        require(pixels > 0 && pixels <= source.size / 3 && destination.size >= pixels)
        for (offset in 0 until pixels step MAX_PIXELS) {
            packTile(source, destination, minOf(MAX_PIXELS, pixels - offset), offset, cancelled)
        }
    }

    private fun packTile(source: FloatArray, destination: IntArray, pixels: Int, offset: Int,
                         cancelled: () -> Boolean) {
        checkCancellation(cancelled)
        // The CPU kernel validates values itself. GLES must reject the same invalid domain.
        if (enableGpu && pixels >= GPU_MIN_PIXELS && fallbackReason == null) {
            for (i in offset * 3 until (offset + pixels) * 3)
                require(source[i].isFinite() && source[i] in 0f..1f) { "Expected normalized working RGB" }
            try {
                if (!gpuTried) {
                    gpuTried = true
                    gpu = GlesOutputTransform.create(bytes)
                }
                val candidate = requireNotNull(gpu)
                val started = System.nanoTime()
                candidate.pack(source, destination, pixels, offset, cancelled)
                check(failGpuAfterTiles?.let { successfulGpuTiles >= it } != true) { "Injected output GPU failure" }
                val duration = System.nanoTime() - started
                if (!gpuChecked || assessGpuSpeed && speedChecks < 3) {
                    if (comparison.size < pixels) comparison = IntArray(pixels)
                    val cpuStart = System.nanoTime()
                    cpuPack(source, comparison, pixels, offset, 0)
                    val cpuDuration = System.nanoTime() - cpuStart
                    for (i in 0 until pixels) check(destination[offset + i] == comparison[i]) { "Output GPU verification failed" }
                    if (gpuChecked) {
                        gpuNanos += duration
                        cpuNanos += cpuDuration
                        speedChecks++
                    }
                    if (!gpuChecked) Log.i("CXOPerf", "OUTPUT_GPU renderer=${candidate.renderer} pixels=$pixels verified=true")
                    gpuChecked = true
                }
                successfulGpuTiles++
                lastBackend = "gpu"
                if (assessGpuSpeed && speedChecks == 3 && gpuNanos >= cpuNanos) disableGpu("GPU transfer and compute slower than CPU")
                checkCancellation(cancelled)
                return
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { disableGpu(failure.message ?: failure.javaClass.simpleName) }
            catch (failure: LinkageError) { disableGpu(failure.javaClass.simpleName) }
        }
        cpuPack(source, destination, pixels, offset, offset)
        checkCancellation(cancelled)
    }

    private fun cpuPack(source: FloatArray, destination: IntArray, pixels: Int, sourceOffset: Int, destinationOffset: Int) {
        if (nativeAvailable) {
            packNativeOnly(source, destination, pixels, sourceOffset, destinationOffset)
            lastBackend = "native"
        } else {
            val length = pixels * 3
            if (scratch.size != length) scratch = FloatArray(length)
            // Preserve the unmodified working source for cancellation and GPU recovery.
            source.copyInto(scratch, 0, sourceOffset * 3, sourceOffset * 3 + length)
            reference.render(scratch, scratch)
            for (i in 0 until pixels) {
                fun channel(c: Int) = (scratch[i * 3 + c].coerceIn(0f, 1f) * 255f).roundToInt()
                destination[destinationOffset + i] = (255 shl 24) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2)
            }
            lastBackend = "kotlin"
        }
    }

    /** Thread-safe immutable native kernel for export workers. Owner joins all
     * workers before closing this transform. No GLES or reusable scratch here. */
    fun packNativeOnly(source: FloatArray, destination: IntArray, pixels: Int,
                       sourceOffset: Int = 0, destinationOffset: Int = 0) {
        check(!closed && nativeAvailable)
        NativeOutputBridge.pack(grid, source, destination, pixels, sourceOffset, destinationOffset)
    }

    private fun disableGpu(reason: String) {
        fallbackReason = reason
        Log.i("CXOPerf", "OUTPUT_GPU disabled=$reason")
        runCatching { gpu?.close() }
        gpu = null
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        runCatching { gpu?.close() }.onFailure { Log.w("CXOPerf", "Output GPU cleanup failed", it) }
        gpu = null
        scratch = FloatArray(0)
        comparison = IntArray(0)
    }

    companion object {
        const val MAX_PIXELS = 65536
        const val GPU_MIN_PIXELS = 16384
        fun read(context: Context, enableNative: Boolean = true, enableGpu: Boolean = false,
                 assessGpuSpeed: Boolean = true) = OutputColorTransform(
            context.assets.open("films/output-cmm/widegamut-to-srgb.lcmsbin").use { it.readBytes() },
            enableNative, enableGpu, assessGpuSpeed)
        private fun checkCancellation(cancelled: () -> Boolean) {
            if (Thread.currentThread().isInterrupted || cancelled()) throw CancellationException("已取消")
        }
    }
}

internal object NativeOutputBridge {
    val supported = try {
        System.loadLibrary("cxo_output")
        true
    } catch (_: LinkageError) { false }
    catch (_: SecurityException) { false }
    external fun pack(grid: ByteBuffer, source: FloatArray, destination: IntArray, pixels: Int, sourceOffset: Int, destinationOffset: Int)
}
