package dev.cxo.filmpack.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong

/** Optional native port of [NativeGrain8Patch].
 *
 * The Kotlin implementation stays the reference and the fallback: this class
 * refuses to participate on a non-ARM64 ABI or when `debug.cxo.grain` asks
 * for the reference path (`kotlin`) or the scalar kernel (`scalar`). The
 * direct buffer holds an immutable packed snapshot of the patch, period and
 * 256-entry amplitude table, so parallel tile workers share it without any
 * native handle to free. All four public entry points validate the whole tile
 * before the first write, exactly like the Kotlin reference.
 */
internal class NativeGrain8Native private constructor(
    private val tables: ByteBuffer,
    private val kernel: Int,
) {
    /** Every public entry validates the same shape/coordinate/range contract
     *  as the Kotlin reference before entering JNI, so the native side only
     *  handles kernel availability and the value-domain guards. */
    fun renderQ15(
        source: ShortArray, destination: ShortArray, width: Int,
        xOffset: Int, yOffset: Int,
    ) {
        require(source.size % 3 == 0 && destination.size == source.size) { "Expected equal packed RGB buffers" }
        require(width > 0 && source.size / 3 % width == 0) { "Width must divide the pixel count" }
        val height = source.size / 3 / width
        require(xOffset >= 0 && yOffset >= 0 &&
            xOffset.toLong() + width - 1 <= Int.MAX_VALUE &&
            yOffset.toLong() + maxOf(0, height - 1) <= Int.MAX_VALUE) { "Invalid global coordinates" }
        NativeGrain8Bridge.renderQ15(tables, source, destination, width, xOffset, yOffset, kernel)
        stats.addAndGet((source.size / 3).toLong())
    }

    fun renderNormalized(
        source: FloatArray, destination: FloatArray, width: Int,
        xOffset: Int, yOffset: Int,
    ) {
        require(source.size % 3 == 0 && destination.size == source.size) { "Expected equal packed RGB buffers" }
        require(width > 0 && source.size / 3 % width == 0) { "Width must divide the pixel count" }
        val height = source.size / 3 / width
        require(xOffset >= 0 && yOffset >= 0 &&
            xOffset.toLong() + width - 1 <= Int.MAX_VALUE &&
            yOffset.toLong() + maxOf(0, height - 1) <= Int.MAX_VALUE) { "Invalid global coordinates" }
        NativeGrain8Bridge.renderNormalized(tables, source, destination, width, xOffset, yOffset, kernel)
        stats.addAndGet((source.size / 3).toLong())
    }

    fun renderSourceLayoutQ15(
        source: ShortArray, destination: ShortArray, width: Int,
        sourceWidth: Int, sourceHeight: Int, orientation: Int,
        xOffset: Int, yOffset: Int,
    ) {
        require(source.size == destination.size) { "Expected equal packed RGB buffers" }
        validateSourceLayout(source.size, width, sourceWidth, sourceHeight, orientation, xOffset, yOffset)
        NativeGrain8Bridge.renderSourceLayoutQ15(tables, source, destination, width,
            sourceWidth, sourceHeight, orientation, xOffset, yOffset, kernel)
        stats.addAndGet((source.size / 3).toLong())
    }

    fun renderSourceLayoutNormalized(
        source: FloatArray, destination: FloatArray, width: Int,
        sourceWidth: Int, sourceHeight: Int, orientation: Int,
        xOffset: Int, yOffset: Int,
    ) {
        require(source.size == destination.size) { "Expected equal packed RGB buffers" }
        validateSourceLayout(source.size, width, sourceWidth, sourceHeight, orientation, xOffset, yOffset)
        NativeGrain8Bridge.renderSourceLayoutNormalized(tables, source, destination, width,
            sourceWidth, sourceHeight, orientation, xOffset, yOffset, kernel)
        stats.addAndGet((source.size / 3).toLong())
    }

    private fun validateSourceLayout(
        components: Int, width: Int, sourceWidth: Int, sourceHeight: Int,
        orientation: Int, x: Int, y: Int,
    ) {
        require(width > 0 && components > 0 && components % 3 == 0 && components / 3 % width == 0) {
            "Invalid source tile shape"
        }
        val height = components / 3 / width
        require(sourceWidth > 0 && sourceHeight > 0 && orientation in 0..7 && x >= 0 && y >= 0 &&
            x.toLong() + width <= sourceWidth && y.toLong() + height <= sourceHeight) {
            "Invalid source tile coordinates"
        }
    }

    companion object {
        const val KERNEL_SCALAR = 0
        const val KERNEL_NEON = 1

        /** Pixels completed by the native kernel since process start. */
        val stats = AtomicLong()

        private const val HEADER_BYTES = 16
        private const val AMPLITUDE_BYTES = 256 * 4

        /** Android system property (adb setprop) used for A/B without a rebuild. */
        private fun abMode(): String? = try {
            val clazz = Class.forName("android.os.SystemProperties")
            clazz.getMethod("get", String::class.java).invoke(null, "debug.cxo.grain") as? String
        } catch (_: Throwable) {
            null
        }

        /** Builds the packed native snapshot. Returns null when the kernel is
         *  unavailable; the reason lands in [NativeGrainNativeStatus] so a
         *  device log explains a silent fallback. `debug.cxo.grain=kotlin`
         *  selects the Kotlin reference, `=scalar` forces the scalar C++
         *  kernel; the default is the NEON kernel. */
        fun create(pixels: ByteArray, patchWidth: Int, period: Int, amplitude: IntArray,
                   monochrome: Boolean): NativeGrain8Native? {
            if (!NativeGrain8Bridge.supported) {
                NativeGrainNativeStatus.reason = NativeGrain8Bridge.loadFailure ?: "no-abi"
                return null
            }
            val mode = abMode()
            if (mode == "kotlin") {
                NativeGrainNativeStatus.reason = "kotlin-ab"
                return null
            }
            val kernel = if (mode == "scalar") KERNEL_SCALAR else KERNEL_NEON
            val padded = (pixels.size + 3) and 3.inv()
            val bytes = ByteBuffer.allocateDirect(HEADER_BYTES + AMPLITUDE_BYTES + padded)
                .order(ByteOrder.nativeOrder())
            bytes.putInt(0, patchWidth)
            bytes.putInt(4, period)
            bytes.putInt(8, if (monochrome) 1 else 0)
            bytes.putInt(12, pixels.size)
            for (index in 0 until 256) bytes.putInt(HEADER_BYTES + index * 4, amplitude[index])
            bytes.position(HEADER_BYTES + AMPLITUDE_BYTES)
            bytes.put(pixels)
            bytes.position(0)
            NativeGrainNativeStatus.reason =
                if (kernel == KERNEL_NEON) "ready" else "ready-scalar"
            return NativeGrain8Native(
                bytes.asReadOnlyBuffer().order(ByteOrder.nativeOrder()),
                kernel,
            )
        }
    }
}

private object NativeGrain8Bridge {
    /** Set when System.loadLibrary throws, so callers can report the cause. */
    var loadFailure: String? = null
        private set

    val supported: Boolean = try {
        System.loadLibrary("cxo_grain")
        isAArch64()
    } catch (failure: LinkageError) {
        loadFailure = "load:" + (failure.message ?: failure.javaClass.simpleName)
        false
    } catch (failure: SecurityException) {
        loadFailure = "security:" + failure.message
        false
    }

    private external fun isAArch64(): Boolean
    external fun renderQ15(
        tables: ByteBuffer, source: ShortArray, destination: ShortArray,
        width: Int, xOffset: Int, yOffset: Int, kernel: Int,
    )
    external fun renderNormalized(
        tables: ByteBuffer, source: FloatArray, destination: FloatArray,
        width: Int, xOffset: Int, yOffset: Int, kernel: Int,
    )
    external fun renderSourceLayoutQ15(
        tables: ByteBuffer, source: ShortArray, destination: ShortArray,
        width: Int, sourceWidth: Int, sourceHeight: Int, orientation: Int,
        xOffset: Int, yOffset: Int, kernel: Int,
    )
    external fun renderSourceLayoutNormalized(
        tables: ByteBuffer, source: FloatArray, destination: FloatArray,
        width: Int, sourceWidth: Int, sourceHeight: Int, orientation: Int,
        xOffset: Int, yOffset: Int, kernel: Int,
    )
}

/** Why the native grain kernel is or is not in use; logged per export. */
object NativeGrainNativeStatus {
    @Volatile var reason: String = "unused"
}

/** Pixels rendered by the native grain kernel since process start. The app
 *  logs the delta per export so a device run can prove which path ran. */
val nativeGrainPixels: Long get() = NativeGrain8Native.stats.get()
