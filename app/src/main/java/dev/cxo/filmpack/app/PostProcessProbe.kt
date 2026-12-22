package dev.cxo.filmpack.app

import java.util.concurrent.atomic.LongAdder

/** Diagnostics: time spent inside PostProcessTransform row passes. Workers
 *  add, the export/preview logs subtract snapshots. No effect on results.
 *  rgb16 = applyRgb16InPlace (sRGB source rows/frames), linearQ15 =
 *  applyLinearQ15InPlace (ProRAW/Indigo DNG rows). The camera-linear scaled
 *  path is already covered by RawStageProbe.prepare (rawPrepMs). */
internal object PostProcessProbe {
    val rgb16 = LongAdder()
    val linearQ15 = LongAdder()

    fun snapshot(): LongArray = longArrayOf(rgb16.sum(), linearQ15.sum())
}
