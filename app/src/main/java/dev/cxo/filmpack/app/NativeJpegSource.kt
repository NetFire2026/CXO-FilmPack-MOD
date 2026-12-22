package dev.cxo.filmpack.app

import android.content.Context
import android.net.Uri
import java.util.concurrent.atomic.AtomicLong

/** Why the native sequential JPEG source is or is not in use; logged per export. */
internal object JpegSourceNativeStatus {
    @Volatile var reason: String = "unused"
}

/** Source pixels produced by the native sequential JPEG reader since process start. */
internal val jpegSourceNativePixels: Long get() = NativeJpegSource.stats.get()

/** Optional native sequential JPEG source decoder (vendored libjpeg-turbo).
 *
 * Replaces BitmapRegionDecoder's per-strip restart with one forward decode pass
 * plus a bounded trailing band of rows. The platform decoder remains the
 * fallback and the golden oracle: this object refuses to participate on a
 * non-ARM64 ABI, when `debug.cxo.src` asks for `platform`/`kotlin`, or when the
 * JPEG needs features the reader does not implement (ICC profile, CMYK/YCCK). */
internal object NativeJpegSource {
    val stats = AtomicLong()

    private val supported: Boolean get() = NativeJpegSourceBridge.supported
    private val loadFailure: String? get() = NativeJpegSourceBridge.loadFailure

    /** Android system property (adb setprop) used for A/B without a rebuild. */
    private fun abMode(): String? = try {
        val clazz = Class.forName("android.os.SystemProperties")
        clazz.getMethod("get", String::class.java).invoke(null, "debug.cxo.src") as? String
    } catch (_: Throwable) {
        null
    }

    private fun reasonFor(code: Int): String = when (code) {
        0 -> "ready"
        1 -> "fallback:icc"
        2 -> "fallback:color"
        3 -> "fallback:error"
        4 -> "fallback:memory"
        5 -> "fallback:fd"
        6 -> "fallback:dimension"
        7 -> "fallback:progressive"
        else -> "fallback:$code"
    }

    /** Opens a native reader for the JPEG at [uri]; null asks for the platform path. */
    fun open(
        context: Context, uri: Uri, expectedWidth: Int, expectedHeight: Int,
        nativeEnabled: Boolean = true,
    ): NativeJpegSourceHandle? {
        if (!nativeEnabled) {
            JpegSourceNativeStatus.reason = "disabled"
            return null
        }
        val mode = abMode()
        if (mode == "kotlin" || mode == "platform") {
            JpegSourceNativeStatus.reason = "platform-ab"
            return null
        }
        if (!supported) {
            JpegSourceNativeStatus.reason = loadFailure ?: "no-abi"
            return null
        }
        val info = IntArray(3)
        val handle = try {
            val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
                ?: run {
                    JpegSourceNativeStatus.reason = "fallback:fd"
                    return null
                }
            descriptor.use { NativeJpegSourceBridge.open(it.fd, info) }
        } catch (_: Exception) {
            JpegSourceNativeStatus.reason = "fallback:fd"
            return null
        }
        if (handle == 0L) {
            JpegSourceNativeStatus.reason = reasonFor(info[2])
            return null
        }
        if (info[0] != expectedWidth || info[1] != expectedHeight) {
            NativeJpegSourceBridge.free(handle)
            JpegSourceNativeStatus.reason = "fallback:dimension"
            return null
        }
        JpegSourceNativeStatus.reason = "ready"
        return NativeJpegSourceHandle(info[0], info[1], handle)
    }
}

/** One native decoder handle, owned by a single RegionSrgbPhoto/export. */
internal class NativeJpegSourceHandle(
    val width: Int, val height: Int, handle: Long,
) : AutoCloseable {
    private var handle: Long = handle

    /** Same contract as RegionSrgbPhoto.readRows; rows may be requested in any order. */
    fun readRows(top: Int, count: Int, argb: IntArray) {
        require(top >= 0 && count > 0 && top.toLong() + count <= height && argb.size.toLong() >= width.toLong() * count)
        val current = checkNotNull(handle.takeIf { it != 0L }) { "JPEG source is closed" }
        NativeJpegSourceBridge.read(current, top, count, argb)
        NativeJpegSource.stats.addAndGet(width.toLong() * count)
    }

    override fun close() {
        if (handle != 0L) {
            NativeJpegSourceBridge.free(handle)
            handle = 0L
        }
    }
}

private object NativeJpegSourceBridge {
    /** Set when System.loadLibrary throws, so the reason lands in the export log. */
    var loadFailure: String? = null
        private set

    val supported: Boolean = try {
        System.loadLibrary("cxo_jpeg")
        isAArch64()
    } catch (failure: LinkageError) {
        loadFailure = "load:" + (failure.message ?: failure.javaClass.simpleName)
        false
    } catch (failure: SecurityException) {
        loadFailure = "security:" + failure.message
        false
    }

    private external fun isAArch64(): Boolean
    external fun open(fd: Int, info: IntArray): Long
    external fun read(handle: Long, top: Int, count: Int, argb: IntArray)
    external fun free(handle: Long)
}
