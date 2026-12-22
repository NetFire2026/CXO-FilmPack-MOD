package dev.cxo.filmpack.core

import java.util.concurrent.atomic.AtomicLong

/** Optional native port of the per-pixel evaluator in [PostProcessTransform]
 *  (65^3 tetrahedral sampling plus the RAW gain-table lookup).
 *
 * The Kotlin implementation stays the gold reference and the fallback: this
 * bridge refuses to participate on a non-ARM64 ABI, when the library cannot be
 * loaded, or when `debug.cxo.post=kotlin` asks for the reference path. The
 * tables are passed as plain arrays the transform already owns, so parallel
 * tile workers share them read-only with no native handle to free. */
internal object NativePostBridge {
    /** Set when System.loadLibrary throws, so callers can report the cause. */
    var loadFailure: String? = null
        private set

    val supported: Boolean = try {
        System.loadLibrary("cxo_post")
        isAArch64()
    } catch (failure: LinkageError) {
        loadFailure = "load:" + (failure.message ?: failure.javaClass.simpleName)
        false
    } catch (failure: SecurityException) {
        loadFailure = "security:" + failure.message
        false
    }

    /** Pixels evaluated by the native kernel since process start. */
    val pixels = AtomicLong()

    private external fun isAArch64(): Boolean
    external fun applyRgb16(pixels: ShortArray, grid: FloatArray)
    external fun applyLinearQ15(pixels: ShortArray, linearGrid: FloatArray, coordinates: FloatArray)
    external fun applyGains(source: ShortArray, destination: ShortArray,
                            gains0: ShortArray, gains1: ShortArray, gains2: ShortArray)
}

/** Why the native post transform is or is not in use; logged per export. */
object PostTransformNativeStatus {
    @Volatile var reason: String = "unused"
}

/** Pixels evaluated by the native post kernel since process start. The app logs
 *  the delta per export so a device run can prove which path ran. */
val postTransformNativePixels: Long get() = NativePostBridge.pixels.get()

/** Decides the evaluator for a newly created transform. Called once per
 *  transform instance (never per tile), so device A/B costs
 *  `setprop debug.cxo.post kotlin` + a new transform, no rebuild. Default is the
 *  native kernel; `kotlin` forces the pure Kotlin reference path. */
internal fun nativePostEnabled(): Boolean {
    if (!NativePostBridge.supported) {
        PostTransformNativeStatus.reason = NativePostBridge.loadFailure ?: "no-abi"
        return false
    }
    val mode = try {
        val clazz = Class.forName("android.os.SystemProperties")
        clazz.getMethod("get", String::class.java).invoke(null, "debug.cxo.post") as? String
    } catch (_: Throwable) {
        null
    }
    if (mode == "kotlin") {
        PostTransformNativeStatus.reason = "kotlin-ab"
        return false
    }
    PostTransformNativeStatus.reason = "ready"
    return true
}
