package dev.cxo.filmpack.app

import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Consumer

/** Why the native area resampler is or is not in use; logged per export. */
internal object AreaResampleNativeStatus {
    @Volatile var reason: String = "unused"
}

/** Output pixels produced by the native area resampler since process start. */
internal val areaResampleNativePixels: Long get() = NativeAreaResampler.stats.get()

/** Optional native port of ExportImageWriter.AreaRows.
 *
 * The Kotlin reference stays the fallback and the gold comparison: this
 * object refuses to participate on a non-ARM64 ABI or when `debug.cxo.area`
 * asks for `kotlin` (Kotlin reference) or `scalar` (scalar C++ kernel). The
 * caller owns one instance per export and closes it in a finally block. */
internal object NativeAreaResampler {
    const val KERNEL_SCALAR = 0
    const val KERNEL_NEON = 1
    const val MAX_DIMENSION = 8_000_000

    val stats = AtomicLong()

    val supported: Boolean get() = NativeAreaResamplerBridge.supported
    val loadFailure: String? get() = NativeAreaResamplerBridge.loadFailure

    /** Android system property (adb setprop) used for A/B without a rebuild. */
    fun abMode(): String? = try {
        val clazz = Class.forName("android.os.SystemProperties")
        clazz.getMethod("get", String::class.java).invoke(null, "debug.cxo.area") as? String
    } catch (_: Throwable) {
        null
    }

    /** Builds a native resampler for one export; null when the Kotlin reference must run. */
    fun create(
        width: Int, height: Int, outWidth: Int, outHeight: Int,
        nativeEnabled: Boolean, cancelled: () -> Boolean,
        source: (Int, Int, IntArray) -> Unit,
    ): NativeAreaRows? {
        if (!nativeEnabled) {
            AreaResampleNativeStatus.reason = "disabled"
            return null
        }
        if (width > MAX_DIMENSION || height > MAX_DIMENSION) {
            AreaResampleNativeStatus.reason = "too-large"
            return null
        }
        if (!NativeAreaResamplerBridge.supported) {
            AreaResampleNativeStatus.reason = NativeAreaResamplerBridge.loadFailure ?: "no-abi"
            return null
        }
        val mode = abMode()
        if (mode == "kotlin") {
            AreaResampleNativeStatus.reason = "kotlin-ab"
            return null
        }
        val kernel = if (mode == "scalar") KERNEL_SCALAR else KERNEL_NEON
        val resampler = NativeAreaRows(
            width, height, outWidth, outHeight, kernel, cancelled, source,
        )
        AreaResampleNativeStatus.reason = if (kernel == KERNEL_NEON) "ready" else "ready-scalar"
        return resampler
    }
}

/** Pull-based native area downscaler. [read] mirrors ExportImageWriter.AreaRows.read:
 *  batches are sequential output rows of 1..8, source rows are pulled through a
 *  sequential eight-row strip callback, and failures/cancellation propagate
 *  with their original identity. */
internal class NativeAreaRows(
    private val width: Int, private val height: Int,
    private val outWidth: Int, private val outHeight: Int,
    kernel: Int, private val cancelled: () -> Boolean,
    source: (Int, Int, IntArray) -> Unit,
) : AutoCloseable {
    private var handle: Long
    private var nextTop = 0
    private var nextStripTop = 0

    init {
        require(width > 0 && height > 0 && outWidth in 1..width && outHeight in 1..height) {
            "Invalid area resampler dimensions"
        }
        val reader = Consumer<IntArray> { argb ->
            checkCancelled()
            check(nextStripTop < height && argb.size == width * 8) { "Unexpected area source strip" }
            val count = minOf(8, height - nextStripTop)
            source(nextStripTop, count, argb)
            nextStripTop += count
            checkCancelled()
        }
        handle = NativeAreaResamplerBridge.create(
            width, height, outWidth, outHeight, reader, kernel,
            SrgbLinear.table, SrgbLinear.thresholds,
        )
        check(handle != 0L) { "Native area resampler could not be created" }
    }

    fun read(top: Int, count: Int, argb: IntArray) {
        check(top == nextTop && count in 1..8 && top + count <= outHeight)
        checkCancelled()
        NativeAreaResamplerBridge.read(handle, top, count, argb)
        nextTop += count
        NativeAreaResampler.stats.addAndGet(outWidth.toLong() * count)
    }

    override fun close() {
        if (handle != 0L) {
            NativeAreaResamplerBridge.free(handle)
            handle = 0L
        }
    }

    /** Same interruption contract as ExportImageWriter.checkCancelled. */
    private fun checkCancelled() {
        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("已取消")
    }
}

private object NativeAreaResamplerBridge {
    /** Set when System.loadLibrary throws, so the reason lands in the export log. */
    var loadFailure: String? = null
        private set

    val supported: Boolean = try {
        System.loadLibrary("cxo_resample")
        isAArch64()
    } catch (failure: LinkageError) {
        loadFailure = "load:" + (failure.message ?: failure.javaClass.simpleName)
        false
    } catch (failure: SecurityException) {
        loadFailure = "security:" + failure.message
        false
    }

    private external fun isAArch64(): Boolean
    external fun create(
        width: Int, height: Int, outWidth: Int, outHeight: Int,
        reader: Consumer<IntArray>, kernel: Int,
        linearTable: IntArray, thresholds: IntArray,
    ): Long
    external fun read(handle: Long, top: Int, count: Int, argb: IntArray)
    external fun free(handle: Long)
}
