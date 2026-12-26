package dev.cxo.filmpack.app

import java.io.PrintWriter
import java.io.StringWriter

/**
 * Redacts user-identifying locations from diagnostic messages before they
 * reach logcat or `diag.log`. The file log is readable over adb without root
 * and outlives the session, so a photo URI or an absolute filesystem path in
 * a message would leak gallery structure to anyone with the device (or a
 * shared log). What stays: the failure text, numeric metrics (sizes, ms,
 * dimensions), MIME/extension hints and the throwable class — enough to
 * debug a decode failure without knowing which album it came from.
 *
 * Pure Kotlin with no Android imports so it is unit-testable on the JVM.
 */
internal object DiagSanitizer {
    private val contentUri = Regex("""content://\S+""")
    private val fileUri = Regex("""file://\S+""")
    private val windowsPath = Regex("""(?<![A-Za-z0-9])[A-Za-z]:[\\/](?:[^\s"',;:)\]}]|:(?!\S))*""")
    // C-2: a segment may contain single spaces (album folders such as
    // "My Album"); the greedy segment then stays part of the same match instead
    // of leaving the folder name in the log. The final segment keeps the
    // extension when it has one.
    private val posixPath = Regex("""(?<![\w@:%])/(?:[\w.\-+]+(?: [\w.\-+]+)*/)+(?:[\w.\-+]+(?: [\w.\-+]+)*\.[A-Za-z0-9]+|[\w.\-+]*)""")

    /** Last path segment's extension, e.g. `.jpg`; empty when absent. */
    internal fun extension(token: String): String {
        val tail = token.substringAfterLast('/').substringAfterLast('\\')
        val dot = tail.lastIndexOf('.')
        if (dot <= 0 || dot == tail.length - 1) return ""
        val ext = tail.substring(dot + 1)
        return if (ext.all { it.isLetterOrDigit() }) "." + ext.lowercase() else ""
    }

    fun sanitize(message: String): String {
        if (message.none { it == '/' || it == '\\' || it == ':' }) return message
        var result = contentUri.replace(message) { "content://[uri${extension(it.value)}]" }
        result = fileUri.replace(result) { "file://[path${extension(it.value)}]" }
        result = windowsPath.replace(result) { "[path${extension(it.value)}]" }
        result = posixPath.replace(result) { "[path${extension(it.value)}]" }
        return result
    }

    /** A throwable as logcat prints it for the three-argument `Log.w`: class,
     *  message, the "Caused by" chain and the frames, with every location
     *  redacted exactly like the message. Frames carry no paths, but the
     *  exception messages (and the causes) often do. */
    fun sanitizeThrowable(throwable: Throwable): String {
        val text = StringWriter()
        PrintWriter(text).use { throwable.printStackTrace(it) }
        return sanitize(text.toString().trimEnd('\n'))
    }
}
