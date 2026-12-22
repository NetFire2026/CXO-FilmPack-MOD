package dev.cxo.filmpack.app

import java.io.Closeable

/** Sequential raw-layout sRGB row source consumed by the streaming export and
 * the 1:1 detail tile renderer. [width]/[height] are sensor-layout dimensions;
 * [orientation] is the EXIF value still to be applied by the consumer, so
 * display geometry is `displayWidth` x `displayHeight`. */
internal interface SrgbRowSource : Closeable {
    val orientation: Int
    val width: Int
    val height: Int
    val displayWidth: Int get() = if (orientation >= 5) height else width
    val displayHeight: Int get() = if (orientation >= 5) width else height
    fun readRows(top: Int, count: Int, argb: IntArray)
}
