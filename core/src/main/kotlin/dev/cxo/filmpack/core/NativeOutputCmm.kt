package dev.cxo.filmpack.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong

/** Optional native port of [LcmsOptimizedQ15Transform.renderNormalizedQ15ToRgb16].
 *
 * The Kotlin evaluator stays the reference and the fallback: this class refuses
 * to participate on a non-ARM64 ABI, or when `debug.cxo.cmm` asks for the
 * reference path. The direct buffer holds an immutable packed snapshot of the
 * grid and CLUT, so parallel tile workers share it without any native handle
 * to free. Value validation stays inside the kernel contract: the native side
 * rejects the whole tile before writing anything, exactly like the reference. */
class NativeOutputCmm private constructor(
    private val tables: ByteBuffer,
    private val kernel: Int,
) {
    fun render(source: FloatArray, destination: FloatArray) {
        require(source.size % 3 == 0 && destination.size == source.size)
        NativeOutputCmmBridge.render(tables, source, destination, kernel)
        stats.addAndGet((source.size / 3).toLong())
    }

    /** Fused working RGB -> opaque ARGB for the preview band path: the CMM
     * tetrahedral evaluation and the 8-bit pack in one native pass. Bit-identical
     * to [render] followed by NativeArgbPacker.quantize; there is no shared
     * scratch, so band workers may call it concurrently on the read-only tables. */
    fun renderArgb(source: FloatArray, destination: IntArray, pixels: Int,
                   sourceOffset: Int = 0, destinationOffset: Int = 0) {
        require(source.size % 3 == 0 && pixels >= 0 && sourceOffset >= 0 && destinationOffset >= 0)
        require(sourceOffset.toLong() + pixels <= source.size / 3 &&
            destinationOffset.toLong() + pixels <= destination.size)
        NativeOutputCmmBridge.renderArgb(tables, source, destination, pixels, sourceOffset,
            destinationOffset, kernel)
        stats.addAndGet(pixels.toLong())
    }

    companion object {
        const val KERNEL_SCALAR = 0
        const val KERNEL_NEON = 1

        /** Pixels completed by the native kernel since process start. */
        val stats = AtomicLong()

        /** Android system property (adb setprop) used for A/B without a rebuild. */
        private fun abMode(): String? = try {
            val clazz = Class.forName("android.os.SystemProperties")
            clazz.getMethod("get", String::class.java).invoke(null, "debug.cxo.cmm") as? String
        } catch (_: Throwable) {
            null
        }

        /** Builds the packed native snapshot from a parsed CXOLCMS1 resource.
         *  Returns null when the kernel is unavailable; the reason lands in
         *  [OutputCmmNativeStatus] so a device log explains a silent fallback.
         *  `debug.cxo.cmm=kotlin` selects the Kotlin reference, `=scalar`
         *  forces the scalar C++ kernel; the default is the NEON kernel. */
        fun create(grid: IntArray, table: IntArray): NativeOutputCmm? {
            if (!NativeOutputCmmBridge.supported) {
                OutputCmmNativeStatus.reason = NativeOutputCmmBridge.loadFailure ?: "no-abi"
                return null
            }
            val mode = abMode()
            if (mode == "kotlin") {
                OutputCmmNativeStatus.reason = "kotlin-ab"
                return null
            }
            return create(grid, table, if (mode == "scalar") KERNEL_SCALAR else KERNEL_NEON)
        }

        /** Builds the packed native snapshot with an explicit kernel; used by
         *  the kernel-equivalence tests and the scalar/NEON A/B switch. */
        fun create(grid: IntArray, table: IntArray, kernel: Int): NativeOutputCmm? {
            if (!NativeOutputCmmBridge.supported) {
                OutputCmmNativeStatus.reason = NativeOutputCmmBridge.loadFailure ?: "no-abi"
                return null
            }
            require(kernel == KERNEL_SCALAR || kernel == KERNEL_NEON) { "Unknown output CMM kernel" }
            require(grid.size == 3) { "Expected three grid dimensions" }
            // Same bounds as the kernel's header check (cmm.cpp) and as the
            // CXOLCMS1 reader: with every dimension in 2..255 the CLUT size fits
            // Int, so the comparison below cannot wrap on a hostile grid.
            require(grid.all { it in 2..255 }) { "Invalid output CMM grid size" }
            require(table.size.toLong() == grid.fold(3L) { acc, n -> acc * n }) { "Invalid CLUT dimensions" }
            val packed = ByteBuffer.allocateDirect(12 + table.size * 2)
                .order(ByteOrder.nativeOrder())
            packed.asIntBuffer().put(grid)
            packed.position(12)
            val shorts = ShortArray(table.size)
            for (i in table.indices) shorts[i] = table[i].toShort()
            packed.asShortBuffer().put(shorts)
            packed.position(0)
            OutputCmmNativeStatus.reason =
                if (kernel == KERNEL_NEON) "ready" else "ready-scalar"
            return NativeOutputCmm(
                packed.asReadOnlyBuffer().order(ByteOrder.nativeOrder()),
                kernel,
            )
        }
    }
}

private object NativeOutputCmmBridge {
    /** Set when System.loadLibrary throws, so callers can report the cause. */
    var loadFailure: String? = null
        private set

    val supported: Boolean = try {
        System.loadLibrary("cxo_cmm")
        isAArch64()
    } catch (failure: LinkageError) {
        loadFailure = "load:" + (failure.message ?: failure.javaClass.simpleName)
        false
    } catch (failure: SecurityException) {
        loadFailure = "security:" + failure.message
        false
    }

    private external fun isAArch64(): Boolean
    external fun render(
        tables: ByteBuffer, source: FloatArray, destination: FloatArray, kernel: Int,
    )
    external fun renderArgb(
        tables: ByteBuffer, source: FloatArray, destination: IntArray, pixels: Int,
        sourceOffset: Int, destinationOffset: Int, kernel: Int,
    )
}

/** Why the native output CMM is or is not in use; logged per export. */
object OutputCmmNativeStatus {
    @Volatile var reason: String = "unused"
}

/** Pixels rendered by the native output CMM kernel since process start. The
 *  app logs the delta per export so a device run can prove which path ran. */
val outputCmmNativePixels: Long get() = NativeOutputCmm.stats.get()
