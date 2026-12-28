package dev.cxo.filmpack.app

import android.content.Context
import android.util.Log
import dev.cxo.filmpack.app.models.ModelStore
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * JNI bridge to the bundled ncnn Vulkan runtime (libcxo_ncnn.so, arm64-v8a only).
 *
 * Inputs/outputs are direct FloatBuffers laid out as planar NCHW ([c][h][w]) so a
 * tile never lands on the Java heap. Every failure returns a negative code from
 * [run] and the engines fall back to ONNX Runtime on the CPU.
 */
internal object NcnnBridge {
    private const val TAG = "CXONCNN"
    val loadError: Throwable? = try {
        System.loadLibrary("cxo_ncnn")
        null
    } catch (t: Throwable) {
        t
    }
    private val nativeReady: Boolean =
        loadError == null && runCatching { nativeAvailable() }.getOrDefault(false)
    val isAvailable: Boolean get() = nativeReady

    fun allocateFloats(count: Int): FloatBuffer =
        ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    /** Returns 0 when creation failed; logs the reason. */
    fun create(paramPath: String, binPath: String, threads: Int, useVulkan: Boolean, useFp16: Boolean): Long {
        if (!isAvailable) return 0L
        return try {
            nativeCreate(paramPath, binPath, threads, useVulkan, useFp16)
        } catch (t: Throwable) {
            Log.w(TAG, "create failed: ${t.message}")
            0L
        }
    }

    /** Per-stage fp16 control: packed layout, storage, arithmetic (Vulkan only). */
    fun createEx(
        paramPath: String,
        binPath: String,
        threads: Int,
        useVulkan: Boolean,
        fp16Packed: Boolean,
        fp16Storage: Boolean,
        fp16Arithmetic: Boolean,
    ): Long {
        if (!isAvailable) return 0L
        return try {
            nativeCreateEx(paramPath, binPath, threads, useVulkan, fp16Packed, fp16Storage, fp16Arithmetic)
        } catch (t: Throwable) {
            Log.w(TAG, "createEx failed: ${t.message}")
            0L
        }
    }

    /** Returns 0 on success, negative on failure. */
    fun run(
        handle: Long,
        input: FloatBuffer,
        output: FloatBuffer,
        inW: Int,
        inH: Int,
        inCh: Int,
        outW: Int,
        outH: Int,
        outCh: Int,
    ): Int {
        if (!isAvailable || handle == 0L) return -100
        return try {
            nativeRun(handle, input, output, inW, inH, inCh, outW, outH, outCh)
        } catch (t: Throwable) {
            Log.w(TAG, "run failed: ${t.message}")
            -101
        }
    }

    fun close(handle: Long) {
        if (!isAvailable || handle == 0L) return
        runCatching { nativeClose(handle) }
    }

    /**
     * Resolves the `<base>.ncnn.param` / `<base>.ncnn.bin` pair for [base].
     *
     * Imported packages win: a pair committed by Model Manager into `files/Models`
     * (or `externalFilesDir/Models`) enables models excluded from the APK, e.g. the
     * optional NAFNet package. When no external pair exists, both files are extracted
     * from the bundled assets into the app code cache.
     */
    fun modelPair(context: Context, base: String): Pair<File, File>? {
        if (!isAvailable) return null
        return try {
            val paramName = "$base.ncnn.param"
            val binName = "$base.ncnn.bin"
            val dirs = listOfNotNull(
                ModelStore.primaryModelsDir(context),
                ModelStore.secondaryModelsDir(context),
            )
            for (dir in dirs) {
                val param = File(dir, paramName)
                val bin = File(dir, binName)
                if (param.isFile && param.length() > 0L && bin.isFile && bin.length() > 0L) {
                    return param to bin
                }
            }
            val param = extractAsset(context, paramName) ?: return null
            val bin = extractAsset(context, binName) ?: return null
            param to bin
        } catch (t: Throwable) {
            Log.w(TAG, "modelPair($base) failed: ${t.message}")
            null
        }
    }

    private fun extractAsset(context: Context, assetName: String): File? {
        val directory = File(context.codeCacheDir, "bundled-models").apply { mkdirs() }
        val target = File(directory, assetName)
        if (target.isFile && target.length() > 0L && assetPresent(context, assetName)) return target
        return try {
            context.assets.open(assetName).use { input ->
                val staging = File.createTempFile("ncnn-", ".tmp", directory)
                try {
                    staging.outputStream().use { output -> input.copyTo(output, 1 shl 20) }
                    if (staging.length() <= 0L) {
                        staging.delete()
                        return null
                    }
                    if (target.exists()) target.delete()
                    if (staging.renameTo(target)) target else {
                        staging.delete()
                        null
                    }
                } catch (t: Throwable) {
                    staging.delete()
                    throw t
                }
            }
        } catch (t: FileNotFoundException) {
            // The asset is no longer bundled in this build (e.g. NAFNet moved to an
            // optional import): drop any stale extraction so it cannot be reused.
            runCatching { if (target.exists()) target.delete() }
            null
        }
    }

    private fun assetPresent(context: Context, assetName: String): Boolean =
        try {
            context.assets.open(assetName).use { true }
        } catch (t: FileNotFoundException) {
            false
        }

    private external fun nativeAvailable(): Boolean

    private external fun nativeCreate(
        paramPath: String,
        binPath: String,
        threads: Int,
        useVulkan: Boolean,
        useFp16: Boolean,
    ): Long

    private external fun nativeCreateEx(
        paramPath: String,
        binPath: String,
        threads: Int,
        useVulkan: Boolean,
        fp16Packed: Boolean,
        fp16Storage: Boolean,
        fp16Arithmetic: Boolean,
    ): Long

    private external fun nativeRun(
        handle: Long,
        input: FloatBuffer,
        output: FloatBuffer,
        inW: Int,
        inH: Int,
        inCh: Int,
        outW: Int,
        outH: Int,
        outCh: Int,
    ): Int

    private external fun nativeClose(handle: Long)
}
