package dev.cxo.filmpack.app

import android.util.Log

/**
 * Low-overhead stage timing for AI denoise / super-resolution export diagnosis.
 *
 * One compact `CXOPERF` line per stage gives a single-export breakdown without
 * a rebuild; disable with `adb shell setprop debug.cxo.perf.timing 0`.
 */
internal object PerformanceTiming {
    private const val TAG = "CXOPERF"
    private const val PROP = "debug.cxo.perf.timing"

    val enabled: Boolean get() = DebugFlags.flag(PROP, true)

    fun log(message: String) {
        if (enabled) Log.i(TAG, message)
    }

    class Accumulator {
        private val parts = ArrayList<Pair<String, Long>>(8)

        /** Repeated labels (per-tile phases) are summed into one compact total. */
        fun add(label: String, nanos: Long) {
            val ms = nanos / 1_000_000L
            val idx = parts.indexOfFirst { it.first == label }
            if (idx >= 0) parts[idx] = label to parts[idx].second + ms
            else parts.add(label to ms)
        }

        fun format(): String = buildString {
            for ((label, ms) in parts) {
                if (isNotEmpty()) append(' ')
                append(label).append('=').append(ms).append("ms")
            }
        }
    }
}
