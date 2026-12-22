package dev.cxo.filmpack.app

/** One place for the worker-count policy shared by export, RAW preview and
 * detail tiles (C-9).
 *
 * Before this object the three paths each wrote their own
 * `minOf(4, cores)` / `minOf(8, cores)` expression, so a device-wide limit or
 * an A/B knob could not reach all of them. The per-path defaults are the
 * measured ones and stay unchanged:
 *  - export: min(8, cores) (`defaultExportWorkers`, measured 8 on the 8-core
 *    test device, batch per worker 8 rows);
 *  - preview / detail: min(4, cores) (measured: four workers match eight on
 *    the 1280x853 preview, extra workers only add memory/cache handles).
 *
 * `debug.cxo.threads=N` (1..8) clamps every path to N at once for a device
 * A/B; the per-path `debug.cxo.workers` / `debug.cxo.preview` /
 * `debug.cxo.detail` knobs keep their existing precedence over the defaults.
 * The compiled defaults are deliberately not changed here: any new default
 * must come from an on-device A/B first (MP8), and the knobs make that
 * measurement a `setprop` away. */
internal object CxoThreads {
    /** Hard ceiling for any worker pool in this process. */
    const val HARD_CAP = 8

    /** Preview and detail-tile ceiling (measured saturation point). */
    private const val RENDER_CAP = 4

    private val cores: Int
        get() = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    /** Process-wide worker ceiling: `debug.cxo.threads` in 1..HARD_CAP,
     * otherwise min(HARD_CAP, cores). */
    fun cap(): Int = DebugFlags.integer("debug.cxo.threads", minOf(HARD_CAP, cores), 1..HARD_CAP)

    /** Default export workers (row pipeline threads). */
    fun exportDefault(): Int = cap()

    /** Default preview/detail workers. A tighter global cap also lowers this
     * path; it never raises it above RENDER_CAP. */
    fun renderDefault(): Int = minOf(RENDER_CAP, cap())

    /** Parses a free-form `debug.cxo.preview` / `debug.cxo.detail` value:
     * `single`/`off`/`seq`/`0` mean 1, a positive integer means that many
     * workers, anything else means "no override" (0). */
    fun parseSelector(text: String?): Int = when (val value = text?.trim()?.lowercase()) {
        null, "" -> 0
        "single", "off", "seq", "0" -> 1
        else -> value.toIntOrNull() ?: 0
    }

    /** Clamps an explicit count to the process ceiling. */
    fun clamp(value: Int): Int = value.coerceIn(1, HARD_CAP)
}
