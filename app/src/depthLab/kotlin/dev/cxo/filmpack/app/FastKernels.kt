package dev.cxo.filmpack.app

import java.nio.FloatBuffer
import java.nio.ShortBuffer

/**
 * JNI bridge to `libcxo_depthkernels.so` (arm64-v8a): the per-pixel hot loops of
 * the denoise and super-res pipelines, ported one-to-one from the Kotlin loops
 * that stay in place as the reference and fallback (other ABIs, or a failed
 * library load). Arithmetic order is mirrored exactly, so the native result is
 * bit-identical to the Kotlin path.
 */
internal object FastKernels {
    private val loadError: Throwable? = try {
        System.loadLibrary("cxo_depthkernels")
        null
    } catch (t: Throwable) {
        t
    }

    // Resolve every JNI symbol up front: checking only nativeAvailable() lets a
    // mismatched libcxo_depthkernels.so load cleanly and then throw
    // UnsatisfiedLinkError on the first call instead of falling back to Kotlin.
    // All kernels reject null inputs immediately, so these probes do no work.
    val available: Boolean = loadError == null && runCatching {
        nativeAvailable()
        nativeEncodeTile(null, null, null, 0f, 0.0, 0f, 0, 0, 0f)
        nativeAccumulateBand(
            null, 0, null, null, null, null, null, null, null, null,
            0, 0, 0, 0, 0, 0, 0, 0,
        )
        nativeSpanPrep(null, null, null, 0)
        nativeSpanLumaTile(null, null, 0, 0, 0, 0, 0, 0, 0, null, null)
        nativeSpanLumaBlit(null, 0, null, 0, 0, 0, 0, 0, 0.0, 0.0, 0, 0, 0, 0, false)
    }.getOrDefault(false)

    /** `DenoiseLut.encode` for one tile into planar NCHW (+ sigma plane when channels == 4). */
    fun encodeTile(
        src: FloatArray,
        dst: FloatArray,
        encodeLn: FloatArray,
        k: Float,
        scale: Double,
        invDenom: Float,
        area: Int,
        channels: Int,
        sigma: Float,
    ): Boolean = available && nativeEncodeTile(src, dst, encodeLn, k, scale, invDenom, area, channels, sigma)

    /**
     * Feathered accumulate of one model tile into the rolling band buffer.
     * Returns 0 on success, -1 when a decoded sample is non-finite, other
     * negative values when the kernel refused the request (caller falls back).
     */
    fun accumulateBand(
        band: FloatArray,
        rowFloats: Int,
        tileSrc: FloatArray,
        modelOut: FloatArray?,
        gain: FloatArray?,
        decodeLut: FloatArray,
        axWindow: FloatArray,
        axWeightSums: FloatArray,
        ayWindow: FloatArray,
        ayWeightSums: FloatArray,
        area: Int,
        tile: Int,
        tx: Int,
        ty: Int,
        x0: Int,
        x1: Int,
        y0: Int,
        y1: Int,
    ): Int = if (!available) {
        -2
    } else {
        nativeAccumulateBand(
            band, rowFloats, tileSrc, modelOut, gain, decodeLut,
            axWindow, axWeightSums, ayWindow, ayWeightSums,
            area, tile, tx, ty, x0, x1, y0, y1,
        )
    }

    /** PurePhoto-SPAN tile prep: linear RGB tile -> sRGB NCHW directly in the model input buffer. */
    fun spanPrep(tileRgb: FloatArray, inBuf: FloatBuffer, linearToSrgb: FloatArray, area: Int): Boolean =
        available && nativeSpanPrep(tileRgb, inBuf, linearToSrgb, area)

    /** 16-bit perceptual luminance of the padded 4x SPAN tile into [lumaTile]. */
    fun spanLumaTile(
        outBuf: FloatBuffer,
        lumaTile: ShortArray,
        outArea: Int,
        lumaStride: Int,
        originLocalX: Int,
        originLocalY: Int,
        lumaW: Int,
        lumaH: Int,
        outTile: Int,
        srgbToLinear: FloatArray,
        linearToSrgb: FloatArray,
    ): Boolean = available && nativeSpanLumaTile(
        outBuf, lumaTile, outArea, lumaStride, originLocalX, originLocalY, lumaW, lumaH, outTile,
        srgbToLinear, linearToSrgb,
    )

    /** Copies or bilinearly resamples the tile luminance into the target-sized L16 buffer. */
    fun spanLumaBlit(
        lumaTile: ShortArray,
        lumaStride: Int,
        lumaBuf: ShortBuffer,
        lumaBufW: Int,
        coreOutW: Int,
        coreOutH: Int,
        gx0: Int,
        gy0: Int,
        scaleX: Double,
        scaleY: Double,
        txStart: Int,
        txEnd: Int,
        tyStart: Int,
        tyEnd: Int,
        directScale: Boolean,
    ): Boolean = available && nativeSpanLumaBlit(
        lumaTile, lumaStride, lumaBuf, lumaBufW, coreOutW, coreOutH, gx0, gy0,
        scaleX, scaleY, txStart, txEnd, tyStart, tyEnd, directScale,
    )

    private external fun nativeAvailable(): Boolean

    private external fun nativeEncodeTile(
        src: FloatArray?,
        dst: FloatArray?,
        encodeLn: FloatArray?,
        k: Float,
        scale: Double,
        invDenom: Float,
        area: Int,
        channels: Int,
        sigma: Float,
    ): Boolean

    private external fun nativeAccumulateBand(
        band: FloatArray?,
        rowFloats: Int,
        tileSrc: FloatArray?,
        modelOut: FloatArray?,
        gain: FloatArray?,
        decodeLut: FloatArray?,
        axWindow: FloatArray?,
        axWeightSums: FloatArray?,
        ayWindow: FloatArray?,
        ayWeightSums: FloatArray?,
        area: Int,
        tile: Int,
        tx: Int,
        ty: Int,
        x0: Int,
        x1: Int,
        y0: Int,
        y1: Int,
    ): Int

    private external fun nativeSpanPrep(
        tileRgb: FloatArray?,
        inBuf: FloatBuffer?,
        linearToSrgb: FloatArray?,
        area: Int,
    ): Boolean

    private external fun nativeSpanLumaTile(
        outBuf: FloatBuffer?,
        lumaTile: ShortArray?,
        outArea: Int,
        lumaStride: Int,
        originLocalX: Int,
        originLocalY: Int,
        lumaW: Int,
        lumaH: Int,
        outTile: Int,
        srgbToLinear: FloatArray?,
        linearToSrgb: FloatArray?,
    ): Boolean

    private external fun nativeSpanLumaBlit(
        lumaTile: ShortArray?,
        lumaStride: Int,
        lumaBuf: ShortBuffer?,
        lumaBufW: Int,
        coreOutW: Int,
        coreOutH: Int,
        gx0: Int,
        gy0: Int,
        scaleX: Double,
        scaleY: Double,
        txStart: Int,
        txEnd: Int,
        tyStart: Int,
        tyEnd: Int,
        directScale: Boolean,
    ): Boolean
}
