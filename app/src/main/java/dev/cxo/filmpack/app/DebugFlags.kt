package dev.cxo.filmpack.app

/** Read-only tuning knobs exposed as `debug.cxo.*` system properties, so a
 * device A/B costs `adb shell setprop` + a force-stop instead of a rebuild.
 * `android.os.SystemProperties` is not public API, hence the reflection; any
 * failure falls back to the compiled default and never breaks the export. */
internal object DebugFlags {
    fun text(name: String): String? = try {
        val clazz = Class.forName("android.os.SystemProperties")
        clazz.getMethod("get", String::class.java).invoke(null, name) as? String
    } catch (failure: Throwable) {
        null
    }

    fun integer(name: String, fallback: Int, range: IntRange): Int =
        text(name)?.trim()?.toIntOrNull()?.coerceIn(range) ?: fallback

    /** `1`/`true`/`on` mean enabled; `0`/`false`/`off` mean disabled; anything
     * else (including an unset property) falls back to the compiled default. */
    fun flag(name: String, fallback: Boolean): Boolean = when (text(name)?.trim()?.lowercase()) {
        null, "" -> fallback
        "1", "true", "on", "yes" -> true
        "0", "false", "off", "no" -> false
        else -> fallback
    }
}
