package dev.cxo.filmpack.app

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File

/**
 * On-device diagnostic trace for the library thumbnail path.
 *
 * This ROM drops info/debug logcat traffic from non-system apps, so a failure that
 * only logs there is invisible exactly when it matters. The trace therefore also
 * appends to the app's external files directory, which adb can read without root.
 *
 * Diagnostics only: every failure here is swallowed, and nothing is written until
 * [attach] has a writable target.
 */
internal object DiagTrace {
    private val started = SystemClock.elapsedRealtime()
    @Volatile
    private var target: File? = null

    fun attach(context: Context) {
        if (target != null) return
        target = runCatching { File(context.getExternalFilesDir(null), "diag.log") }.getOrNull()
    }

    fun log(tag: String, message: String, throwable: Throwable? = null) {
        Log.i(tag, message)
        if (throwable != null) Log.w(tag, message, throwable)
        val file = target ?: return
        val line = "${SystemClock.elapsedRealtime() - started}ms $tag $message" +
            (throwable?.let { " | ${it::class.java.name}: ${it.message}" } ?: "") + "\n"
        runCatching {
            synchronized(this) {
                // Bounded: a diagnostic must never become a storage problem.
                if (file.length() > 256 * 1024) file.delete()
                file.appendText(line)
            }
        }
    }
}
