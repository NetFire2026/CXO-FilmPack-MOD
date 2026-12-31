package dev.cxo.filmpack.app.superres

import dev.cxo.filmpack.app.ExperimentalLinearFrame
import dev.cxo.filmpack.app.forEachRowChunk
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Separable Lanczos-3 resampler operating row-by-row over off-heap/mmap [ExperimentalLinearFrame]
 * so 50MP super-resolution exports never allocate full-frame arrays on the JVM heap.
 */
internal object Lanczos3Resampler {
    fun kernel(x: Float): Float {
        val ax = abs(x)
        if (ax < 1e-6f) return 1.0f
        if (ax >= 3.0f) return 0.0f
        val pix = PI.toFloat() * ax
        val pix3 = pix / 3.0f
        return (sin(pix) / pix) * (sin(pix3) / pix3)
    }

    fun resize(
        src: ExperimentalLinearFrame,
        targetW: Int,
        targetH: Int,
        cacheDir: File? = null,
        cancelled: () -> Boolean = { false },
    ): ExperimentalLinearFrame {
        require(targetW >= 2 && targetH >= 2) { "Invalid Lanczos-3 target size: ${targetW}x$targetH" }
        val dst = ExperimentalLinearFrame(targetW, targetH, channels = 3, cacheDir = cacheDir)
        try {
            if (src.width == targetW && src.height == targetH) {
                forEachRowChunk(targetH) { startRow, endRow ->
                    val row = FloatArray(targetW * 3)
                    for (y in startRow until endRow) {
                        if (cancelled()) throw CancellationException("Lanczos-3 已取消")
                        src.readRow(y, row)
                        dst.writeRow(y, row)
                    }
                }
                return dst
            }

            val tmp = ExperimentalLinearFrame(targetW, src.height, channels = 3, cacheDir = cacheDir)
            try {
            // Horizontal pass: src(src.width x src.height) -> tmp(targetW x src.height)
            val scaleX = src.width.toFloat() / targetW.toFloat()
            val supportX = max(3.0f, 3.0f * scaleX)
            val filterScaleX = max(1.0f, scaleX)

            val hOffsets = IntArray(targetW)
            val hCounts = IntArray(targetW)
            val hIdxList = ArrayList<Int>(targetW * 8)
            val hWList = ArrayList<Float>(targetW * 8)

            for (x in 0 until targetW) {
                val center = (x + 0.5f) * scaleX - 0.5f
                val left = max(0, floor(center - supportX).toInt())
                val right = min(src.width - 1, ceil(center + supportX).toInt())
                hOffsets[x] = hIdxList.size
                var sumW = 0f
                val startW = hWList.size
                for (sx in left..right) {
                    val w = kernel((sx - center) / filterScaleX)
                    if (abs(w) > 1e-6f) {
                        hIdxList.add(sx)
                        hWList.add(w)
                        sumW += w
                    }
                }
                if (sumW > 1e-6f) {
                    val inv = 1.0f / sumW
                    for (k in startW until hWList.size) {
                        hWList[k] = hWList[k] * inv
                    }
                }
                hCounts[x] = hIdxList.size - hOffsets[x]
            }

            val hIndices = hIdxList.toIntArray()
            val hWeights = hWList.toFloatArray()
            val srcRowLen = src.width * 3

            // Rows are independent, so both passes are split across workers
            // (each worker streams its own row buffers into disjoint frame rows).
            forEachRowChunk(src.height) { startRow, endRow ->
                val srcRow = FloatArray(srcRowLen)
                val tmpRow = FloatArray(targetW * 3)
                for (y in startRow until endRow) {
                    if (cancelled()) throw CancellationException("Lanczos-3 已取消")
                    src.readRow(y, srcRow)
                    for (x in 0 until targetW) {
                        val off = hOffsets[x]
                        val cnt = hCounts[x]
                        var r = 0f
                        var g = 0f
                        var b = 0f
                        for (k in 0 until cnt) {
                            val s = hIndices[off + k] * 3
                            val w = hWeights[off + k]
                            r += srcRow[s] * w
                            g += srcRow[s + 1] * w
                            b += srcRow[s + 2] * w
                        }
                        val d = x * 3
                        tmpRow[d] = r.coerceIn(0f, 1f)
                        tmpRow[d + 1] = g.coerceIn(0f, 1f)
                        tmpRow[d + 2] = b.coerceIn(0f, 1f)
                    }
                    tmp.writeRow(y, tmpRow)
                }
            }

            // Vertical pass with per-worker sliding row caches:
            // tmp(targetW x src.height) -> dst(targetW x targetH)
            val scaleY = src.height.toFloat() / targetH.toFloat()
            val supportY = max(3.0f, 3.0f * scaleY)
            val filterScaleY = max(1.0f, scaleY)
            val maxCacheRows = max(12, ceil(supportY * 2f).toInt() + 4)
            forEachRowChunk(targetH) { startRow, endRow ->
                val rowCache = LinkedHashMap<Int, FloatArray>(16, 0.75f, true)
                val dstRow = FloatArray(targetW * 3)
                val vIndices = ArrayList<Int>(16)
                val vWeights = ArrayList<Float>(16)
                for (y in startRow until endRow) {
                    if (cancelled()) throw CancellationException("Lanczos-3 已取消")
                    val center = (y + 0.5f) * scaleY - 0.5f
                    val top = max(0, floor(center - supportY).toInt())
                    val bot = min(src.height - 1, ceil(center + supportY).toInt())
                    vIndices.clear()
                    vWeights.clear()
                    var sumW = 0f
                    for (sy in top..bot) {
                        val w = kernel((sy - center) / filterScaleY)
                        if (abs(w) > 1e-6f) {
                            vIndices.add(sy)
                            vWeights.add(w)
                            sumW += w
                        }
                    }
                    if (sumW > 1e-6f) {
                        val inv = 1.0f / sumW
                        for (k in vWeights.indices) {
                            vWeights[k] = vWeights[k] * inv
                        }
                    }

                    dstRow.fill(0f)
                    for (k in vIndices.indices) {
                        val sy = vIndices[k]
                        val w = vWeights[k]
                        var cached = rowCache[sy]
                        if (cached == null) {
                            cached = if (rowCache.size >= maxCacheRows) {
                                val eldestKey = rowCache.keys.first()
                                val recycled = rowCache.remove(eldestKey)!!
                                tmp.readRow(sy, recycled)
                                recycled
                            } else {
                                FloatArray(targetW * 3).also { tmp.readRow(sy, it) }
                            }
                            rowCache[sy] = cached
                        }
                        for (i in dstRow.indices) {
                            dstRow[i] += cached[i] * w
                        }
                    }
                    for (i in dstRow.indices) {
                        dstRow[i] = dstRow[i].coerceIn(0f, 1f)
                    }
                    dst.writeRow(y, dstRow)
                }
            }

                return dst
            } finally {
                runCatching { tmp.close() }
            }
        } catch (t: Throwable) {
            runCatching { dst.close() }
            throw t
        }
    }

    /** Convenience pure-array resize for small tests and verification. */
    fun resizeRgbArray(src: FloatArray, srcW: Int, srcH: Int, targetW: Int, targetH: Int): FloatArray {
        require(src.size == srcW * srcH * 3)
        ExperimentalLinearFrame(srcW, srcH, channels = 3).use { inFrame ->
            inFrame.writeRows(0, srcH, src)
            resize(inFrame, targetW, targetH).use { outFrame ->
                val out = FloatArray(targetW * targetH * 3)
                outFrame.readRows(0, targetH, out)
                return out
            }
        }
    }
}
