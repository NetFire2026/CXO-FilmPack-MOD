package dev.cxo.filmpack.app

import android.os.ParcelFileDescriptor
import dev.cxo.filmpack.core.PostProcessTransform
import dev.cxo.filmpack.core.RawColorIntentEstimator
import java.util.concurrent.CancellationException

/** Optional native port of the full-frame RAW scene statistics sample
 * ([RawColorIntentEstimator.meanDownsampleQ15] after the post-process
 * transform). The Kotlin implementation stays the gold reference and the
 * fallback: this bridge declines on a non-ARM64 ABI, when the library cannot
 * be loaded, when `debug.cxo.scene=kotlin` asks for the reference path, or when
 * the kernel rejects its inputs. */
internal object NativeScene {
    val supported: Boolean = try {
        System.loadLibrary("cxo_scene")
        isAArch64()
    } catch (_: LinkageError) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun enabled(): Boolean =
        supported && !"kotlin".equals(DebugFlags.text("debug.cxo.scene")?.trim(), ignoreCase = true)

    /** Returns null when the native path is unavailable or declined, so the
     * caller runs its Kotlin sample unchanged. [rowStride] keeps the caller's
     * strided population: the window mean divides by rowsRead * windowWidth. */
    fun sample(width: Int, height: Int, transform: PostProcessTransform, scale: Double?,
               rowStride: Int, duplicate: () -> ParcelFileDescriptor, cancelled: () -> Boolean
    ): RawColorIntentEstimator.SampledImage? {
        if (!enabled() || rowStride < 1) return null
        val (w, h) = RawColorIntentEstimator.sampledDimensions(width, height)
        val result = ShortArray(w * h * 3)
        fun checkCancelled() {
            if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("已取消")
        }
        checkCancelled()
        val tables = transform.sceneTables(scale)
        val xs = RawColorIntentEstimator.windows(width, w)
        val ys = RawColorIntentEstimator.windows(height, h)
        val ok = duplicate().use { file ->
            compute(file.fd, width, height, rowStride, xs, ys, tables.gains, tables.coordinates,
                tables.grid, result, RawCancellationProbe(cancelled))
        }
        checkCancelled()
        return if (ok) RawColorIntentEstimator.SampledImage(w, h, result) else null
    }

    private external fun isAArch64(): Boolean
    private external fun compute(fd: Int, width: Int, height: Int, rowStride: Int,
                                 xs: IntArray, ys: IntArray, gains: ShortArray, coordinates: FloatArray,
                                 grid: FloatArray, result: ShortArray, probe: RawCancellationProbe): Boolean
}
