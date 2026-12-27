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

/** Worker-thread only. One replaceable, lossless, settled preview per source, never export input. */
internal class DiskPreviewCache(context: Context, namespace: String = "settled-previews") {
    private val app = context.applicationContext
    private val root = File(app.cacheDir, namespace)
    private val prefs = app.getSharedPreferences(namespace, Context.MODE_PRIVATE)
    private val catalog by lazy { PhotoLibraryStore(app) }
    private val build by lazy { app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime }

    var limitBytes: Long
        get() = prefs.getLong("limit", 1L shl 30)
        set(value) {
            synchronized(lock) {
                prefs.edit().putLong("limit", value.coerceAtLeast(0)).apply()
                trim()
            }
        }

    fun sizeBytes(): Long = synchronized(lock) { entries().sumOf { it.length() } }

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
        val files = entries()
        var total = files.sumOf { it.length() }
        val limit = limitBytes
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= limit) break
            val length = file.length()
            if (file.delete()) total -= length
        }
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
