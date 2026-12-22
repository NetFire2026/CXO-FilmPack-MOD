package dev.cxo.filmpack.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong

/** Optional native port of [RawHsvFilmRenderer.renderQ15].
 *
 * The Kotlin renderer stays the reference and the fallback: this class refuses
 * to participate whenever the optional [RawScaleFilterStage] is present, on a
 * non-ARM64 ABI, or when `debug.cxo.rawfilm` asks for the reference path. The
 * direct buffer holds an immutable packed snapshot of the grid and post curve,
 * so parallel tile workers share it without any native handle to free.
 */
internal class RawHsvFilmNative private constructor(
    private val tables: ByteBuffer,
    private val runtimeBw: Boolean,
    private val channelPost: Boolean,
) {
    fun renderQ15(source: ShortArray, destination: ShortArray, intensity: Int) {
        RawHsvFilmBridge.render(tables, source, destination, intensity, runtimeBw, channelPost)
        stats.addAndGet((source.size / 3).toLong())
    }

    companion object {
        /** Pixels completed by the native kernel since process start. */
        val stats = AtomicLong()

        private const val GRID_FLOATS = 17 * 91 * 12 * 3
        private const val POST_SAMPLES = 32769

        /** Android system property (adb setprop) used for A/B without a rebuild. */
        private fun abMode(): String? = try {
            val clazz = Class.forName("android.os.SystemProperties")
            clazz.getMethod("get", String::class.java).invoke(null, "debug.cxo.rawfilm") as? String
        } catch (_: Throwable) {
            null
        }

        fun create(grid: FloatArray, sharedPost: FloatArray, channelPost: Array<FloatArray>?,
                   runtimeBw: Boolean): RawHsvFilmNative? {
            if (!RawHsvFilmBridge.supported) {
                // Distinguish "no ARM64 kernel in this APK" from "the kernel
                // failed to load" so a device log explains a silent fallback.
                RawHsvFilmStatus.reason = RawHsvFilmBridge.loadFailure ?: "no-abi"
                return null
            }
            if (abMode() == "kotlin") {
                RawHsvFilmStatus.reason = "kotlin-ab"
                return null
            }
            require(grid.size == GRID_FLOATS) { "Expected repaired S17,H91,V12,3 grid" }
            require(sharedPost.size == POST_SAMPLES) { "Expected one extended Q15 post curve" }
            if (channelPost != null) {
                require(channelPost.size == 3) { "Expected three postcurves in R/G/B order" }
                channelPost.forEach { require(it.size == POST_SAMPLES) { "Expected extended Q15 channel curve" } }
            }
            val packed = FloatArray(GRID_FLOATS + (if (channelPost == null) 1 else 3) * POST_SAMPLES)
            System.arraycopy(grid, 0, packed, 0, GRID_FLOATS)
            if (channelPost == null) {
                System.arraycopy(sharedPost, 0, packed, GRID_FLOATS, POST_SAMPLES)
            } else {
                for (c in 0..2) {
                    System.arraycopy(channelPost[c], 0, packed,
                        GRID_FLOATS + c * POST_SAMPLES, POST_SAMPLES)
                }
            }
            val bytes = ByteBuffer.allocateDirect(packed.size * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
            bytes.asFloatBuffer().put(packed)
            val tables = bytes.asReadOnlyBuffer().order(ByteOrder.nativeOrder())
            // MP9: scan the packed tables once here (native, finite entries only)
            // so the per-call render entry no longer rescans 88k-154k floats.
            RawHsvFilmBridge.validate(tables, channelPost != null)
            RawHsvFilmStatus.reason = "ready"
            return RawHsvFilmNative(
                tables,
                runtimeBw,
                channelPost != null,
            )
        }
    }
}

private object RawHsvFilmBridge {
    /** Set when System.loadLibrary throws, so callers can report the cause. */
    var loadFailure: String? = null
        private set

    val supported: Boolean = try {
        System.loadLibrary("cxo_rawhsv")
        isAArch64()
    } catch (failure: LinkageError) {
        loadFailure = "load:" + (failure.message ?: failure.javaClass.simpleName)
        false
    } catch (failure: SecurityException) {
        loadFailure = "security:" + failure.message
        false
    }

    private external fun isAArch64(): Boolean
    external fun validate(tables: ByteBuffer, channelPost: Boolean)
    external fun render(
        tables: ByteBuffer, source: ShortArray, destination: ShortArray,
        intensity: Int, runtimeBw: Boolean, channelPost: Boolean,
    )
}

/** Why the native RAW HSV kernel is or is not in use; logged per export. */
object RawHsvFilmStatus {
    @Volatile var reason: String = "unused"
}

/** Pixels rendered by the native RAW HSV kernel since process start. The app
 *  logs the delta per export so a device run can prove which path ran. */
val rawHsvFilmNativePixels: Long get() = RawHsvFilmNative.stats.get()
