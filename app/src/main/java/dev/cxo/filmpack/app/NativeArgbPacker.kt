package dev.cxo.filmpack.app

/** Optional native float-RGB -> ARGB quantizer for the export tile path.
 *  The Kotlin loop remains the reference on other ABIs and on failure. */
internal object NativeArgbPacker {
    val supported: Boolean = try {
        System.loadLibrary("cxo_pack")
        isAArch64()
    } catch (_: LinkageError) {
        false
    } catch (_: SecurityException) {
        false
    }

    private external fun isAArch64(): Boolean

    /** [pixels] covers the first `pixels * 3` floats of [source]. */
    fun quantize(source: FloatArray, destination: IntArray, pixels: Int) {
        quantizeF32ToArgb(source, destination, pixels)
    }

    external fun quantizeF32ToArgb(source: FloatArray, destination: IntArray, pixels: Int)
}
