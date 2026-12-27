package dev.cxo.filmpack.core

import java.security.MessageDigest

/** Fixed output ICC pair: DxO WideGamut832f32 -> source sRGB046968.
 * Source-built LCMS2.17, perceptual intent, flags0x40. Apply after film/grain,
 * before display/JPEG packing. This is not a general output-profile selector.
 * Rendering prefers the optional exact native tetrahedral kernel
 * ([NativeOutputCmm]); the pure Kotlin evaluator stays the reference and the
 * fallback, and the active reason is reported via [OutputCmmNativeStatus]. */
class FixedWideGamutToSrgb private constructor(private val transform: LcmsOptimizedQ15Transform) {
    private val native = NativeOutputCmm.create(transform.gridSnapshot, transform.tableSnapshot)

    fun render(source: FloatArray, destination: FloatArray) {
        val active = native
        if (active != null) active.render(source, destination)
        else transform.renderNormalizedQ15ToRgb16(source, destination)
    }

    /** Fused working RGB -> opaque ARGB for the preview band path (CMM + 8-bit
     * pack in one native pass). Returns false when the native kernel is
     * unavailable (non-ARM64 or `debug.cxo.cmm=kotlin`), so the caller keeps its
     * render() + packer fallback. Bit-identical to that two-step path. */
    fun renderArgb(source: FloatArray, destination: IntArray, pixels: Int,
                   sourceOffset: Int = 0, destinationOffset: Int = 0): Boolean {
        val active = native ?: return false
        active.renderArgb(source, destination, pixels, sourceOffset, destinationOffset)
        return true
    }

    companion object {
        const val RESOURCE_SHA256 = "5fd87a9b8e7788aa5036343eef70281121c543ad0c030b3b13178a0c3497b21c"
        fun read(bytes: ByteArray): FixedWideGamutToSrgb {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            require(digest == RESOURCE_SHA256) { "Unsupported output ICC transform" }
            return FixedWideGamutToSrgb(LcmsOptimizedQ15Transform.read(bytes))
        }
    }
}
