package dev.cxo.filmpack.core

/**
 * A luminance-only stage applied to encoded working Q15 at the end of the RAW tail.
 *
 * Implementations must be luminance preserving: they move the tonal placement of a
 * pixel without touching its RGB ratios, so hue and saturation survive. The stage is
 * per-camera calibration data, never a global default; an identity implementation is
 * expected when a camera profile carries no tonal response.
 */
interface RawToneStage {
    val isIdentity: Boolean

    /** Interleaved encoded RGB Q15, modified in place. */
    fun applyQ15(pixels: ShortArray)
}
