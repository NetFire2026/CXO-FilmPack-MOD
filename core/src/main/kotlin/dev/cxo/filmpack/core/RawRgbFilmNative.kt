package dev.cxo.filmpack.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong

/** Optional native port of [RawRgbFilmRenderer.renderQ15].
 *
 * The Kotlin renderer stays the reference and the fallback: this class refuses
 * to participate on a non-ARM64 ABI or when `debug.cxo.rgbfilm` asks for the
 * reference path. The direct buffer holds an immutable packed snapshot of the
 * 65^3 B65,G65,R65,C4 grid, so parallel tile workers share it without any
 * native handle to free.
 */
internal class RawRgbFilmNative private constructor(
    private val grid: ByteBuffer,
    private val runtimeBw: Boolean,
) {
    fun renderQ15(source: ShortArray, destination: ShortArray, intensity: Int) {
        RawRgbFilmBridge.render(grid, source, destination, intensity, runtimeBw)
        stats.addAndGet((source.size / 3).toLong())
    }

    companion object {
        /** Pixels rendered by the native kernel since process start. */
        val stats = AtomicLong()

        private const val GRID_FLOATS = RawRgbGridBaker.GRID_FLOATS

        /** Android system property (adb setprop) used for A/B without a rebuild. */
        private fun abMode(): String? = try {
            val clazz = Class.forName("android.os.SystemProperties")
            clazz.getMethod("get", String::class.java).invoke(null, "debug.cxo.rgbfilm") as? String
        } catch (_: Throwable) {
            null
        }

        fun create(grid: FloatArray, runtimeBw: Boolean): RawRgbFilmNative? {
            if (!RawRgbFilmBridge.supported) {
                // Distinguish "no ARM64 kernel in this APK" from "the kernel
                // failed to load" so a device log explains a silent fallback.
                RawRgbFilmStatus.reason = RawRgbFilmBridge.loadFailure ?: "no-abi"
                return null
            }
            if (abMode() == "kotlin") {
                RawRgbFilmStatus.reason = "kotlin-ab"
                return null
            }
            require(grid.size == GRID_FLOATS) { "Expected B65,G65,R65,C4 grid" }
            val bytes = ByteBuffer.allocateDirect(grid.size * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
            bytes.asFloatBuffer().put(grid)
            RawRgbFilmStatus.reason = "ready"
            return RawRgbFilmNative(
                bytes.asReadOnlyBuffer().order(ByteOrder.nativeOrder()),
                runtimeBw,
            )
        }
    }
}

private object RawRgbFilmBridge {
    /** Set when System.loadLibrary throws, so callers can report the cause. */
    var loadFailure: String? = null
        private set

    val supported: Boolean = try {
        System.loadLibrary("cxo_rawrgb")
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
        grid: ByteBuffer, source: ShortArray, destination: ShortArray,
        intensity: Int, runtimeBw: Boolean,
    )
}

/** Why the native RAW RGB0 kernel is or is not in use; logged per export. */
object RawRgbFilmStatus {
    @Volatile var reason: String = "unused"
}

/** Pixels rendered by the native RAW RGB0 kernel since process start. The app
 *  logs the delta per export so a device run can prove which path ran. */
val rawRgbFilmNativePixels: Long get() = RawRgbFilmNative.stats.get()
