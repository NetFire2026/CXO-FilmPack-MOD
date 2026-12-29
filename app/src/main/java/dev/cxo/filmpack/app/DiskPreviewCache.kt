package dev.cxo.filmpack.app

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.CheckedOutputStream

/** Shared budget behind the "预览缓存设置" dialog (default 1 GB). All persistent
 *  preview caches follow it: 0 disables and clears them, otherwise entries are
 *  kept by LRU within the chosen byte budget — the retained photo count is
 *  derived from the budget and each photo's cache size, not a fixed number. */
internal object PreviewCacheBudget {
    const val DEFAULT_LIMIT_BYTES = 1L shl 30
    private const val PREFS_NAME = "settled-previews"
    private const val KEY_LIMIT = "limit"

    fun limitBytes(context: Context): Long =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LIMIT, DEFAULT_LIMIT_BYTES).coerceAtLeast(0L)

    fun setLimitBytes(context: Context, bytes: Long) {
        val value = bytes.coerceAtLeast(0L)
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putLong(KEY_LIMIT, value).apply()
    }

    fun keepBytes(limit: Long): Long = limit * 3L / 4L

    fun sizeBytes(dir: File): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    /** Distinct cache entries (one `.jpg`/`.json` or `.frame` group per photo). */
    fun entryCount(dir: File): Int = dir.listFiles()?.filterNot { it.name.endsWith(".tmp") }
        ?.map { it.name.substringBeforeLast('.') }?.distinct()?.size ?: 0

    /** LRU trim by grouped entry; [limit] <= 0 removes everything. */
    fun trimDir(dir: File, limit: Long, keep: Long = keepBytes(limit), staleTmpMs: Long = 600_000L) {
        val files = dir.listFiles() ?: return
        val now = System.currentTimeMillis()
        files.filter { it.name.endsWith(".tmp") }
            .forEach { if (now - it.lastModified() > staleTmpMs) it.delete() }
        val entries = files.filterNot { it.name.endsWith(".tmp") }
            .groupBy { it.name.substringBeforeLast('.') }
        if (limit <= 0L) {
            entries.values.flatten().forEach { it.delete() }
            return
        }
        var total = entries.values.sumOf { group -> group.sumOf { it.length() } }
        if (total <= limit) return
        for ((_, group) in entries.entries.sortedBy { it.value.maxOf { file -> file.lastModified() } }) {
            if (total <= keep) break
            val size = group.sumOf { it.length() }
            if (group.all { it.delete() }) total -= size
        }
    }
}

/** Worker-thread only. One replaceable, lossless, settled preview per source, never export input. */
internal class DiskPreviewCache(context: Context, namespace: String = "settled-previews") {
    private val app = context.applicationContext
    private val root = File(app.cacheDir, namespace)
    private val catalog by lazy { PhotoLibraryStore(app) }
    private val build by lazy { app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime }

    var limitBytes: Long
        get() = PreviewCacheBudget.limitBytes(app)
        set(value) {
            synchronized(lock) {
                PreviewCacheBudget.setLimitBytes(app, value)
                trim()
            }
        }

    fun sizeBytes(): Long = synchronized(lock) { PreviewCacheBudget.sizeBytes(root) }

    fun entryCount(): Int = synchronized(lock) { PreviewCacheBudget.entryCount(root) }

    fun clear() {
        synchronized(lock) {
            generation++
            entries().forEach { it.delete() }
        }
    }

    fun remove(uri: Uri) {
        synchronized(lock) {
            generation++
            entry(uri).delete()
        }
    }

    private fun entries() = root.listFiles().orEmpty().filter { it.extension == "frame" || it.extension == "tmp" }

    private fun trim() {
        PreviewCacheBudget.trimDir(root, limitBytes, keep = limitBytes)
    }

    private fun entry(uri: Uri): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(uri.toString().toByteArray())
        return File(root, Base64.encodeToString(hash, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING) + ".frame")
    }

    // Validate access on every hit. Sample seekable files without decoding or hashing a whole RAW.
    // Content providers offering only a stream fall through to ordinary rendering.
    private fun fingerprint(uri: Uri, recipe: PhotoRecipe): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(value: Any) {
            digest.update(value.toString().toByteArray())
            digest.update(0.toByte())
        }
        add(build)
        add(uri)
        val settings = catalog.encodeRecipe(recipe)
        val post = settings.getJSONObject("post")
        if (!post.has("experimental")) {
            post.put("experimental", ExperimentalRecipeCodec.encodeExperimental(recipe.post.experimental))
        }
        add(settings)
        if (recipe.post.lens?.enabled == true || !recipe.post.experimental.isIdentity) {
            add(app.faceParsingEvaluation)
            for (dir in listOfNotNull(app.filesDir, app.getExternalFilesDir(null))) {
                File(dir, "Models").listFiles().orEmpty().filter { it.extension == "onnx" }
                    .sortedBy { it.name }.forEach { add(it); add(it.length()); add(it.lastModified()) }
            }
        }
        requireNotNull(app.contentResolver.openAssetFileDescriptor(uri, "r")).use { source ->
            val fd = source.fileDescriptor
            val stat = Os.fstat(fd)
            val length = source.length
            require(OsConstants.S_ISREG(stat.st_mode) && length > 0)
            add(length)
            add(stat.st_mtime)
            if (android.os.Build.VERSION.SDK_INT >= 27) add(stat.st_mtim.tv_nsec)
            val bytes = ByteArray(minOf(length, 4096L).toInt())
            val last = length - bytes.size
            for (offset in listOf(0L, last / 2, last).distinct()) {
                require(Os.pread(fd, bytes, 0, bytes.size, source.startOffset + offset) == bytes.size)
                digest.update(bytes)
            }
        }
        return digest.digest()
    }

    fun read(uri: Uri, recipe: PhotoRecipe): Bitmap? {
        val file = entry(uri)
        if (limitBytes == 0L || !file.isFile) return null
        val key = try { fingerprint(uri, recipe) } catch (_: Exception) { return null }
        synchronized(lock) {
            if (!file.isFile || limitBytes == 0L) return null
            var bitmap: Bitmap? = null
            try {
                val crc = CRC32()
                DataInputStream(CheckedInputStream(file.inputStream(), crc)).use { input ->
                    require(input.readInt() == MAGIC)
                    val stored = ByteArray(key.size)
                    input.readFully(stored)
                    if (!key.contentEquals(stored)) return null
                    val w = input.readInt()
                    val h = input.readInt()
                    require(validSize(w, h) && file.length() == HEADER_AND_CRC + 4L * w * h)
                    val frame = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bitmap = frame
                    strips(w, h) { y, rows, pixels, buffer ->
                        input.readFully(buffer.array(), 0, rows * w * 4)
                        buffer.asIntBuffer().get(pixels, 0, rows * w)
                        frame.setPixels(pixels, 0, w, 0, y, w, rows)
                    }
                    require(crc.value.toInt() == input.readInt())
                }
                file.setLastModified(System.currentTimeMillis())
                return bitmap
            } catch (_: Exception) {
                bitmap?.recycle()
                file.delete()
                return null
            } catch (_: OutOfMemoryError) {
                bitmap?.recycle()
                return null
            }
        }
    }

    fun write(uri: Uri, recipe: PhotoRecipe, bitmap: Bitmap, cancelled: () -> Boolean = { false }) {
        try {
            val ticket = synchronized(lock) { generation }
            if (cancelled() || bitmap.isRecycled || limitBytes == 0L) return
            val w = bitmap.width
            val h = bitmap.height
            if (!validSize(w, h) || HEADER_AND_CRC + 4L * w * h > limitBytes) return
            val key = fingerprint(uri, recipe)
            synchronized(lock) {
                if (ticket != generation || cancelled() || HEADER_AND_CRC + 4L * w * h > limitBytes) return
                root.mkdirs()
                val temp = File(root, "pending.tmp")
                try {
                    val crc = CRC32()
                    DataOutputStream(CheckedOutputStream(temp.outputStream(), crc)).use { output ->
                        output.writeInt(MAGIC)
                        output.write(key)
                        output.writeInt(w)
                        output.writeInt(h)
                        strips(w, h) { y, rows, pixels, buffer ->
                            if (cancelled()) return
                            bitmap.getPixels(pixels, 0, w, 0, y, w, rows)
                            buffer.asIntBuffer().put(pixels, 0, rows * w)
                            output.write(buffer.array(), 0, rows * w * 4)
                        }
                        output.writeInt(crc.value.toInt())
                    }
                    if (cancelled()) return
                    Os.rename(temp.path, entry(uri).path)
                    trim()
                } finally {
                    temp.delete()
                }
            }
        } catch (_: Exception) {
            // A missing source or full disk must never turn a finished edit into a preview error.
        } catch (_: OutOfMemoryError) {
            // Optional cache allocation. The displayed bitmap still belongs to the caller.
        }
    }

    private inline fun strips(w: Int, h: Int, block: (Int, Int, IntArray, ByteBuffer) -> Unit) {
        val rows = minOf(h, 32768 / w)
        val pixels = IntArray(rows * w)
        val buffer = ByteBuffer.allocate(rows * w * 4)
        for (y in 0 until h step rows) block(y, minOf(rows, h - y), pixels, buffer)
    }

    private fun validSize(w: Int, h: Int) = w in 1..4096 && h in 1..4096 && w * h <= 4_194_304

    private companion object {
        const val MAGIC = 0x43584f01
        const val HEADER_AND_CRC = 48L
        val lock = Any()
        var generation = 0L
    }
}
