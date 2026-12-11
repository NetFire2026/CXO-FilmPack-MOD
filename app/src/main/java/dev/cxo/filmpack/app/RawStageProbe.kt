package dev.cxo.filmpack.app

import java.util.concurrent.atomic.LongAdder

/** Diagnostics only: per-stage CPU accumulators for the RAW row transform.
 *  Workers add, the export log subtracts snapshots. No effect on results. */
internal object RawStageProbe {
    val prepare = LongAdder()
    val sensor = LongAdder()
    val render = LongAdder()
    val tone = LongAdder()
    val convert = LongAdder()
    val copy = LongAdder()
    val copyIn = LongAdder()
    val sync = LongAdder()

    fun snapshot(): LongArray =
        longArrayOf(prepare.sum(), sensor.sum(), render.sum(), tone.sum(), convert.sum(),
            copy.sum(), copyIn.sum(), sync.sum())
}
