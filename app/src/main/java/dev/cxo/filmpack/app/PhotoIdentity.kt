package dev.cxo.filmpack.app

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.File
import java.security.MessageDigest

/** Identity of the bytes behind a provider URI, shared by every cache layer so
 * they cannot disagree about what "the same photo" means.
 *
 * Size and last-modified are the only cheap signals a SAF provider offers, and
 * they are enough to make an edited file a different identity instead of a
 * stale hit. When a provider reports neither, the URI alone is still usable: it
 * keeps the append-only gallery correct, it just does not notice in-place edits.
 */
internal object PhotoIdentity {
    fun stamp(resolver: ContentResolver, uri: Uri): String {
        if ("file".equals(uri.scheme, true)) {
            val path = uri.path
            val file = path?.let(::File)
            return if (file != null) "${file.length()}|${file.lastModified()}" else "file|$path"
        }
        var size = -1L
        var modified = -1L
        try {
            resolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                    val modifiedIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (modifiedIndex >= 0 && !cursor.isNull(modifiedIndex)) modified = cursor.getLong(modifiedIndex)
                    // L11: MediaStore rows expose DATE_MODIFIED, not the SAF
                    // COLUMN_LAST_MODIFIED name; without this fallback their
                    // modified stayed -1 and in-place edits were never noticed.
                    if (modified < 0) {
                        val mediaIndex = cursor.getColumnIndex("date_modified")
                        if (mediaIndex >= 0 && !cursor.isNull(mediaIndex)) {
                            val seconds = cursor.getLong(mediaIndex)
                            if (seconds > 0L) modified = seconds * 1000L
                        }
                    }
                }
            }
        } catch (ignored: Exception) {
            // Providers are allowed to reject arbitrary projections; a URI-only
            // identity is still usable, it just does not notice in-place edits.
        }
        return "$size|$modified"
    }

    /** Stable, human-readable identity. Used directly as the preview base cache
     * key: two opens of the same untouched file share it, so the developed base
     * can be reused instead of re-rendered. */
    fun token(resolver: ContentResolver, uri: Uri): String = "$uri|${stamp(resolver, uri)}"

    /** Short digest for on-disk file names. [schema] keeps separate cache layers
     * on separate keys even when they describe the same photo. */
    fun digest(resolver: ContentResolver, uri: Uri, schema: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest("$schema|${token(resolver, uri)}".toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(32)
}
