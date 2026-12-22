package dev.cxo.filmpack.app

import dev.cxo.filmpack.core.HsvFilmLut
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Optional native HSV film kernel. The pure Kotlin [HsvFilmLut.renderRgb]
 *  remains the reference and fallback; this only replaces the hot per-pixel
 *  render with a bit-exact port. The direct buffer owns an immutable packed
 *  table snapshot and is passed on every synchronous call, so parallel tile
 *  workers keep it alive with no native handle to free. */
class NativeRgbFilm private constructor(
    private val tables: ByteBuffer,
    private val toneMode: Int,
    private val runtimeBw: Boolean,
    private val postChannels: Int,
) {
    fun render(source: FloatArray, destination: FloatArray, strength: Float) {
        require(source.size % 3 == 0 && source.size == destination.size)
        require(strength in 0f..1f)
        NativeRgbFilmBridge.render(tables, source, destination, strength, toneMode, runtimeBw, postChannels)
    }

    companion object {
        val isSupported: Boolean get() = NativeRgbFilmBridge.supported

        /** Android system property (adb setprop) used for A/B: "kotlin" forces
         *  the reference renderer. Read once per transform, never per tile. */
        fun abMode(): String? = try {
            val clazz = Class.forName("android.os.SystemProperties")
            clazz.getMethod("get", String::class.java).invoke(null, "debug.cxo.film") as? String
        } catch (_: Throwable) {
            null
        }

        fun create(lut: HsvFilmLut, enabled: Boolean = true): NativeRgbFilm? {
            if (!enabled || !isSupported) return null
            val packed = lut.packTables()
            val bytes = ByteBuffer.allocateDirect(packed.size * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
            bytes.asFloatBuffer().put(packed)
            val tables = bytes.asReadOnlyBuffer().order(ByteOrder.nativeOrder())
            // MP9: scan the packed table once here (native, finite entries only)
            // so the per-call render entry no longer rescans 154k-252k floats.
            NativeRgbFilmBridge.validate(tables, lut.postCurveChannels)
            return NativeRgbFilm(
                tables,
                lut.jpegToneMode,
                lut.runtimeBw,
                lut.postCurveChannels,
            )
        }
    }
}

private object NativeRgbFilmBridge {
    val supported: Boolean = try {
        System.loadLibrary("cxo_film")
        isAArch64()
    } catch (_: LinkageError) {
        false
    } catch (_: SecurityException) {
        false
    }

    private external fun isAArch64(): Boolean
    external fun validate(tables: ByteBuffer, postChannels: Int)
    external fun render(
        tables: ByteBuffer, source: FloatArray, destination: FloatArray,
        strength: Float, toneMode: Int, runtimeBw: Boolean, postChannels: Int,
    )
}
