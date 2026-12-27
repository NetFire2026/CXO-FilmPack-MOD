package dev.cxo.filmpack.app

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

/**
 * Off-heap / mapped-file backed linear float frame mirroring iOS `LinearFrame`
 * (`Pixels.swift` / `Noise.swift`). Frames >= 64 MiB are backed by an unlinked
 * temp file via `FileChannel.map(READ_WRITE)` so 50MP–102MP exports never OOM
 * the Android JVM heap.
 */
internal class ExperimentalLinearFrame(
    val width: Int,
    val height: Int,
    val channels: Int = 3,
    cacheDir: File? = null,
    mmapThresholdBytes: Long = DEFAULT_MMAP_THRESHOLD_BYTES,
) : Closeable {
    val pixelCount: Long
    val floatCount: Long
    val byteSize: Long
    val isFileBacked: Boolean
    val backedFilePath: String?
    val unlinkedOnCreate: Boolean

    private val rowStride = width * channels
    private val rowsPerBuffer: Int
    private val byteBuffers = mutableListOf<ByteBuffer>()
    private val floatBuffers = mutableListOf<FloatBuffer>()
    private var mappedTempFile: File? = null
    @Volatile
    private var closed: Boolean = false

    init {
        require(width in 1..65535 && height in 1..65535) {
            "Dimensions out of range: ${width}x$height"
        }
        require(channels in 1..4) { "Unsupported channel count: $channels" }
        val pixels = width.toLong() * height.toLong()
        require(pixels <= MAX_PIXELS) { "Frame exceeds 250MP limit: $pixels" }

        val floats = pixels * channels.toLong()
        val bytes = floats * 4L
        // Keep complete scanlines together and stay inside Java's per-buffer Int capacity.
        rowsPerBuffer = if (bytes <= Int.MAX_VALUE) height else (1024 * 1024 * 1024 / (rowStride * 4))

        pixelCount = pixels
        floatCount = floats
        byteSize = bytes

        if (bytes < mmapThresholdBytes && rowsPerBuffer == height) {
            isFileBacked = false
            backedFilePath = null
            unlinkedOnCreate = false
            val direct = ByteBuffer.allocateDirect(bytes.toInt()).order(ByteOrder.nativeOrder())
            byteBuffers.add(direct)
            floatBuffers.add(direct.asFloatBuffer())
        } else {
            val dir = (cacheDir ?: defaultCacheDir()).apply {
                if (!exists()) mkdirs()
            }
            if (!dir.isDirectory) {
                throw IOException("LinearFrame cache directory unavailable: ${dir.absolutePath}")
            }
            val tempFile = File.createTempFile("cxo-frame-", ".mmap", dir)
            var raf: RandomAccessFile? = null
            var channel: FileChannel? = null
            try {
                raf = RandomAccessFile(tempFile, "rw")
                channel = raf.channel
                val unlinked = tempFile.delete()
                if (!unlinked) {
                    mappedTempFile = tempFile
                }
                raf.setLength(bytes)
                val rowBytes = rowStride * 4L
                for (top in 0 until height step rowsPerBuffer) {
                    val bandBytes = min(rowsPerBuffer, height - top) * rowBytes
                    val mapped = channel.map(FileChannel.MapMode.READ_WRITE, top * rowBytes, bandBytes)
                        .order(ByteOrder.nativeOrder())
                    byteBuffers.add(mapped)
                    floatBuffers.add(mapped.asFloatBuffer())
                }
                isFileBacked = true
                backedFilePath = tempFile.absolutePath
                unlinkedOnCreate = unlinked
            } catch (t: Throwable) {
                byteBuffers.forEach(::releaseDirectBuffer)
                runCatching { channel?.close() }
                runCatching { raf?.close() }
                runCatching { tempFile.delete() }
                throw t
            } finally {
                runCatching { channel?.close() }
                runCatching { raf?.close() }
            }
        }
    }

    val isClosed: Boolean get() = closed

    private fun bufferForRow(y: Int): FloatBuffer {
        check(!closed) { "ExperimentalLinearFrame is already closed" }
        return floatBuffers[y / rowsPerBuffer]
    }

    private fun rowOffset(y: Int): Int = y % rowsPerBuffer * rowStride

    fun asFloatBuffer(): FloatBuffer = duplicateByteBuffer().asFloatBuffer()

    fun duplicateByteBuffer(): ByteBuffer {
        check(!closed) { "ExperimentalLinearFrame is already closed" }
        check(byteBuffers.size == 1) { "Segmented linear frames require row or tile access" }
        return byteBuffers.single().duplicate().order(ByteOrder.nativeOrder())
    }

    fun getPixel(x: Int, y: Int, dst: FloatArray, dstOffset: Int = 0) {
        require(x in 0 until width && y in 0 until height) { "Pixel ($x, $y) out of ${width}x$height" }
        require(dstOffset >= 0 && dstOffset + channels <= dst.size) { "Destination array too small" }
        val fb = bufferForRow(y)
        val base = rowOffset(y) + x * channels
        for (c in 0 until channels) {
            dst[dstOffset + c] = fb.get(base + c)
        }
    }

    fun setPixel(x: Int, y: Int, r: Float, g: Float, b: Float) {
        require(channels >= 3) { "setPixel(r,g,b) requires >= 3 channels" }
        require(x in 0 until width && y in 0 until height) { "Pixel ($x, $y) out of ${width}x$height" }
        val fb = bufferForRow(y)
        val base = rowOffset(y) + x * channels
        fb.put(base, r)
        fb.put(base + 1, g)
        fb.put(base + 2, b)
    }

    fun setPixel(x: Int, y: Int, src: FloatArray, srcOffset: Int = 0) {
        require(x in 0 until width && y in 0 until height) { "Pixel ($x, $y) out of ${width}x$height" }
        require(srcOffset >= 0 && srcOffset + channels <= src.size) { "Source array too small" }
        val fb = bufferForRow(y)
        val base = rowOffset(y) + x * channels
        for (c in 0 until channels) {
            fb.put(base + c, src[srcOffset + c])
        }
    }

    fun readRow(y: Int, dst: FloatArray, dstOffset: Int = 0) = readRows(y, 1, dst, dstOffset)

    fun writeRow(y: Int, src: FloatArray, srcOffset: Int = 0) = writeRows(y, 1, src, srcOffset)

    fun readRows(top: Int, rowCount: Int, dst: FloatArray, dstOffset: Int = 0) {
        require(top >= 0 && rowCount >= 0 && top + rowCount <= height) {
            "Row range [$top, ${top + rowCount}) out of height $height"
        }
        val count = rowCount.toLong() * rowStride
        require(dstOffset >= 0 && dstOffset + count <= dst.size) { "Destination buffer too small" }
        var row = top
        val end = top + rowCount
        var offset = dstOffset
        while (row < end) {
            val rows = min(end - row, rowsPerBuffer - row % rowsPerBuffer)
            val samples = rows * rowStride
            val fb = bufferForRow(row).duplicate()
            fb.position(rowOffset(row))
            fb.get(dst, offset, samples)
            row += rows
            offset += samples
        }
    }

    fun writeRows(top: Int, rowCount: Int, src: FloatArray, srcOffset: Int = 0) {
        require(top >= 0 && rowCount >= 0 && top + rowCount <= height) {
            "Row range [$top, ${top + rowCount}) out of height $height"
        }
        val count = rowCount.toLong() * rowStride
        require(srcOffset >= 0 && srcOffset + count <= src.size) { "Source buffer too small" }
        var row = top
        val end = top + rowCount
        var offset = srcOffset
        while (row < end) {
            val rows = min(end - row, rowsPerBuffer - row % rowsPerBuffer)
            val samples = rows * rowStride
            val fb = bufferForRow(row).duplicate()
            fb.position(rowOffset(row))
            fb.put(src, offset, samples)
            row += rows
            offset += samples
        }
    }

    /**
     * Reads a [tileW]x[tileH] tile starting at ([tileX], [tileY]).
     * Out-of-bounds coordinates are edge-clamped so tiled denoise/super-res padding matches iOS.
     */
    fun readTile(
        tileX: Int,
        tileY: Int,
        tileW: Int,
        tileH: Int,
        dst: FloatArray,
        dstOffset: Int = 0,
    ) {
        require(tileW > 0 && tileH > 0) { "Tile dimensions must be positive" }
        val needed = tileW * tileH * channels
        require(dstOffset >= 0 && dstOffset + needed <= dst.size) { "Tile destination too small" }
        for (j in 0 until tileH) {
            val sy = min(height - 1, max(0, tileY + j))
            val fb = bufferForRow(sy)
            val syBase = rowOffset(sy)
            val dstRow = dstOffset + j * tileW * channels
            if (tileX >= 0 && tileX + tileW <= width) {
                val dup = fb.duplicate()
                dup.position(syBase + tileX * channels)
                dup.get(dst, dstRow, tileW * channels)
            } else {
                for (i in 0 until tileW) {
                    val sx = min(width - 1, max(0, tileX + i))
                    val srcPos = syBase + sx * channels
                    val dstPos = dstRow + i * channels
                    for (c in 0 until channels) {
                        dst[dstPos + c] = fb.get(srcPos + c)
                    }
                }
            }
        }
    }

    /** Writes the in-bounds region of a [tileW]x[tileH] tile starting at ([tileX], [tileY]). */
    fun writeTile(
        tileX: Int,
        tileY: Int,
        tileW: Int,
        tileH: Int,
        src: FloatArray,
        srcOffset: Int = 0,
    ) {
        require(tileW > 0 && tileH > 0) { "Tile dimensions must be positive" }
        val needed = tileW * tileH * channels
        require(srcOffset >= 0 && srcOffset + needed <= src.size) { "Tile source too small" }
        val x0 = max(0, tileX)
        val y0 = max(0, tileY)
        val x1 = min(width, tileX + tileW)
        val y1 = min(height, tileY + tileH)
        if (x0 >= x1 || y0 >= y1) return
        val copyCount = (x1 - x0) * channels
        for (y in y0 until y1) {
            val dup = bufferForRow(y).duplicate()
            dup.position(rowOffset(y) + x0 * channels)
            val srcPos = srcOffset + ((y - tileY) * tileW + (x0 - tileX)) * channels
            dup.put(src, srcPos, copyCount)
        }
    }

    fun fill(value: Float) {
        check(!closed)
        for (fb in floatBuffers) {
            for (i in 0 until fb.capacity()) fb.put(i, value)
        }
    }

    fun maxFiniteValue(): Float {
        check(!closed)
        var peak = 0f
        for (fb in floatBuffers) {
            for (i in 0 until fb.capacity()) {
                val v = fb.get(i)
                if (v.isFinite() && v > peak) peak = v
            }
        }
        return peak
    }

    override fun close() {
        if (closed) return
        closed = true
        floatBuffers.clear()
        byteBuffers.forEach(::releaseDirectBuffer)
        byteBuffers.clear()
        mappedTempFile?.let { file ->
            runCatching { if (file.exists()) file.delete() }
            mappedTempFile = null
        }
    }

    companion object {
        const val DEFAULT_MMAP_THRESHOLD_BYTES: Long = 64L * 1024L * 1024L
        const val MAX_PIXELS: Long = 250_000_000L

        private fun defaultCacheDir(): File {
            val prop = System.getProperty("java.io.tmpdir")
            return if (!prop.isNullOrBlank()) File(prop) else File("/data/local/tmp")
        }

        private fun releaseDirectBuffer(buffer: ByteBuffer) {
            // Best-effort unmap on Android ART / OpenJDK without throwing across API levels.
            runCatching {
                val cleanerMethod = buffer.javaClass.getMethod("cleaner")
                cleanerMethod.isAccessible = true
                val cleaner = cleanerMethod.invoke(buffer)
                if (cleaner != null) {
                    cleaner.javaClass.getMethod("clean").invoke(cleaner)
                }
            }
        }
    }
}
