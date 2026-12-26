package dev.cxo.filmpack.app

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * On-device diagnostic trace for the library thumbnail path.
 *
 * This ROM drops info/debug logcat traffic from non-system apps, so a failure that
 * only logs there is invisible exactly when it matters. File tracing is therefore
 * available, but off by default in release builds: it is only enabled in debug
 * builds or after the user explicitly turns it on in settings. When enabled the
 * file still lives under external files so adb can read it without root.
 *
 * Diagnostics only: every failure here is swallowed, and nothing is written until
 * [attach] has a writable target.
 */
internal object DiagTrace {
    private const val PREFS = "photo-settings"
    private const val KEY_FILE_LOG = "diagnostics.fileEnabled"

    private val started = SystemClock.elapsedRealtime()
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var target: File? = null

    /** File appends run on their own thread: the trace is written from the
     *  library thumbnail path on the main thread, and external storage can stall a
     *  caller for tens of milliseconds. Logcat stays synchronous. A burst that
     *  outruns the disk drops its oldest lines instead of queueing without bound. */
    private val writer = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(1024), { task -> Thread(task, "cxo-diag-trace") },
        ThreadPoolExecutor.DiscardOldestPolicy())

    fun attach(context: Context) {
        appContext = context.applicationContext
        refreshTarget()
    }

    /** Called from settings; release builds default to logcat-only. */
    fun setFileLoggingEnabled(enabled: Boolean) {
        val app = appContext ?: return
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_FILE_LOG, enabled).apply()
        refreshTarget()
    }

    fun fileLoggingEnabled(): Boolean {
        val app = appContext ?: return false
        val debuggable = (app.applicationInfo.flags and
            android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_FILE_LOG, debuggable)
    }

    private fun refreshTarget() {
        val app = appContext
        target = if (app != null && fileLoggingEnabled())
            runCatching { File(app.getExternalFilesDir(null), "diag.log") }.getOrNull()
        else null
    }

    fun log(tag: String, message: String, throwable: Throwable? = null) {
        // Locations are redacted on both sinks: logcat is world-readable via
        // adb on this ROM's builds, and diag.log is user-shareable.
        val safe = DiagSanitizer.sanitize(message)
        Log.i(tag, safe)
        if (throwable != null) {
            // Log.w(tag, msg, tr) prints the throwable verbatim, so the text is
            // built and redacted here instead of handing the object to logcat.
            Log.w(tag, safe + "\n" + DiagSanitizer.sanitizeThrowable(throwable))
        }
        val file = target ?: return
        val line = "${SystemClock.elapsedRealtime() - started}ms $tag $safe" +
            (throwable?.let {
                // The class name is the error category and stays; the message
                // itself may embed the offending URI/path.
                " | ${it::class.java.name}: ${DiagSanitizer.sanitize(it.message ?: "")}"
            } ?: "") + "\n"
        writer.execute {
            runCatching {
                // A toggle-off must also stop writes already queued on this thread.
                if (!fileLoggingEnabled()) return@runCatching
                // Bounded: a diagnostic must never become a storage problem.
                if (file.length() > 256 * 1024) file.delete()
                file.appendText(line)
            }
        }
    }
}
