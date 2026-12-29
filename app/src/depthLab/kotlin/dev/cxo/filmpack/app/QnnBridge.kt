package dev.cxo.filmpack.app

import android.content.Context
import android.os.Build
import android.util.Log
import dev.cxo.filmpack.app.models.ResolvedModel
import java.io.File
import java.io.FileNotFoundException
import java.nio.FloatBuffer
import org.json.JSONObject

/**
 * JNI bridge to Qualcomm QNN HTP (libcxo_qnnbridge.so, arm64-v8a only).
 *
 * Pre-compiled FP16 context binaries are bundled per Hexagon HTP generation
 * (V73 / V75 / V79 / V81, selected at build time via `-PcxoQnnSrArches` /
 * `-PcxoQnnDenoiseArches`, legacy `-PcxoQnnArches` overrides both). The bundled
 * super-res model ships all four generations (each context is only ~4.5 MB);
 * bundled DRUNet ships V79 only, other generations come from imported QNN zips.
 * At runtime the device's SoC is mapped to its HTP generation; QNN is only used
 * when this APK actually bundles both the matching Stub/Skel and the model's
 * context for that generation. Anything else falls back to ncnn Vulkan or ORT CPU.
 */
internal object QnnBridge {
    private const val TAG = "CXOQNN"
    private const val SR_MODEL_ID = "purephoto_span_x4"
    private const val DRUNET_MODEL_ID = "drunet_rgb_512"
    private val COMMON_RUNTIME_LIBS = listOf("libQnnSystem.so", "libQnnHtp.so")

    // Mapping from Qualcomm SoC model (Build.SOC_MODEL / ro.soc.model) to HTP arch.
    // Derived from QAIRT SDK 2.53.40 soc_model_to_arch (mobile SoCs only).
    private val SOC_TO_HTP_ARCH = mapOf(
        // Hexagon V73: 8 Gen 2, 8s Gen 4, 8s Gen 3, 7 Gen 4, 7+ Gen 3, 7 Gen 3, ...
        "SM8550" to 73,
        "SM8735" to 73,
        "SM8635" to 73,
        "SM7750" to 73,
        "SM7675" to 73,
        "SM7550" to 73,
        "SM6650" to 73,
        "SM6450" to 73,
        // Hexagon V75: 8 Gen 3
        "SM8650" to 75,
        // Hexagon V79: 8 Elite
        "SM8750" to 79,
        // Hexagon V81: 8 Elite Gen 5 (SM8850), etc.
        "SM8850" to 81,
        "SM8850L" to 81,
        "SM7950" to 81,
    )

    private fun parseArches(raw: String): Set<Int> = raw.split(',')
        .mapNotNull { it.trim().toIntOrNull() }
        .filter { it == 73 || it == 75 || it == 79 || it == 81 }
        .toSet()

    private val srArches: Set<Int> by lazy { parseArches(BuildConfig.QNN_SR_ARCHES) }
    private val denoiseArches: Set<Int> by lazy { parseArches(BuildConfig.QNN_DENOISE_ARCHES) }

    private fun bundledArchesFor(modelId: String): Set<Int> =
        if (modelId == SR_MODEL_ID) srArches else denoiseArches

    val loadError: Throwable? = try {
        System.loadLibrary("cxo_qnnbridge")
        null
    } catch (t: Throwable) {
        t
    }

    val isAvailable: Boolean =
        loadError == null && runCatching { nativeAvailable() }.getOrDefault(false)

    private val socModel: String by lazy { readSocModel() }

    private fun htpArchForDevice(): Int? {
        val soc = socModel.trim().uppercase().substringBefore('-').substringBefore('_')
        return SOC_TO_HTP_ARCH[soc]
    }

    private fun archSuffix(arch: Int): String = if (arch == 79) "sm8750" else "v$arch"

    private fun contextAssetName(modelId: String, arch: Int): String =
        if (modelId == SR_MODEL_ID) {
            "purephoto_span_x4.fp16.${archSuffix(arch)}.qnnctx"
        } else {
            "drunet_rgb_512.fp16.${archSuffix(arch)}.qnnctx"
        }

    fun isSupportedForDevice(context: Context, modelId: String, channels: Int): Boolean =
        unsupportedReason(context, modelId, channels) == null

    private class ExternalQnnSource(
        val dir: File,
        val arch: Int,
        val contextFile: File,
        /** True when the imported package carries its own QNN runtime .so set. */
        val externalLibs: Boolean,
    )

    private fun externalQnnContextName(arch: Int): String = "drunet_rgb_512.fp16.v${arch}.qnnctx"

    /**
     * Locates QNN payload imported by a DRUNet offline QNN zip. The sidecar lives in
     * `<Models>/drunet_rgb_512_qnn/` next to the external ONNX so its context weights
     * always belong to the imported package rather than the APK.
     */
    private fun findExternalQnnSource(
        context: Context,
        resolved: ResolvedModel.ExternalFile,
        modelId: String,
        channels: Int,
    ): Pair<ExternalQnnSource?, String?> {
        if (modelId != DRUNET_MODEL_ID) return null to "external_model"
        if (channels != 4) return null to "channels=$channels"
        val arch = htpArchForDevice() ?: return null to "soc=$socModel"
        val dir = File(resolved.file.parentFile, "${DRUNET_MODEL_ID}_qnn")
        val manifest = File(dir, "manifest.json")
        if (!manifest.isFile) return null to "external_model"
        try {
            val json = JSONObject(manifest.readText(Charsets.UTF_8))
            if (json.optInt("format", 0) != 1 || json.optString("model") != modelId) {
                return null to "ext_manifest_model"
            }
            val arr = json.optJSONArray("arches") ?: return null to "ext_manifest_arches"
            var found = false
            for (i in 0 until arr.length()) if (arr.optInt(i, -1) == arch) found = true
            if (!found) return null to "ext_arch_mismatch:v$arch not in manifest"
        } catch (t: Throwable) {
            return null to "ext_manifest_parse:${t.message}"
        }
        val ctx = File(dir, externalQnnContextName(arch))
        if (!ctx.isFile || ctx.length() <= 0L) return null to "ext_missing_ctx:v$arch"
        val needed = listOf("libQnnHtpV${arch}Stub.so", "libQnnHtpV${arch}Skel.so") + COMMON_RUNTIME_LIBS
        val extComplete = needed.all { name -> File(dir, name).let { it.isFile && it.length() > 0L } }
        // New zips omit the runtime .so files; borrow the identical copies bundled
        // in the APK for this arch when the package does not carry them.
        if (!extComplete && !hasAsset(context, "qnn-runtime/libQnnHtpV${arch}Stub.so")) {
            return null to "ext_missing_runtime:v$arch (package has no libs, APK bundles no runtime)"
        }
        return ExternalQnnSource(dir, arch, ctx, extComplete) to null
    }

    /** Null when QNN can serve this model; otherwise a short reason for logs. */
    fun unsupportedReason(
        context: Context,
        modelId: String,
        channels: Int,
        resolved: ResolvedModel? = null,
    ): String? {
        if (loadError != null) return "bridge_load_failed:${loadError.message}"
        if (!isAvailable) return "native_unavailable"
        if (resolved is ResolvedModel.ExternalFile) {
            return findExternalQnnSource(context, resolved, modelId, channels).second
        }
        if (modelId != DRUNET_MODEL_ID && modelId != SR_MODEL_ID) return "model=$modelId"
        if (modelId == DRUNET_MODEL_ID && channels != 4) return "channels=$channels"
        if (modelId == SR_MODEL_ID && channels != 3) return "channels=$channels"
        val arch = htpArchForDevice() ?: return "soc=$socModel"
        val bundledArches = bundledArchesFor(modelId)
        if (arch !in bundledArches) return "arch=v$arch not in bundle=$bundledArches"
        if (!hasAsset(context, "qnn-runtime/libQnnHtpV${arch}Stub.so")) return "missing stub v$arch"
        if (!hasAsset(context, contextAssetName(modelId, arch))) {
            return "missing ctx ${contextAssetName(modelId, arch)}"
        }
        return null
    }

    /** Creates a native QNN session or returns 0 on failure (reason in logcat). */
    @Synchronized
    fun create(
        context: Context,
        expectedChannels: Int,
        modelId: String = DRUNET_MODEL_ID,
        resolved: ResolvedModel? = null,
    ): Long {
        val skip = unsupportedReason(context, modelId, expectedChannels, resolved)
        if (skip != null) {
            Log.w(TAG, "create skipped model=$modelId reason=$skip")
            return 0L
        }
        val arch = htpArchForDevice() ?: return 0L
        return try {
            val ctxFile: File
            val libDir: File
            if (resolved is ResolvedModel.ExternalFile) {
                val (source, reason) = findExternalQnnSource(context, resolved, modelId, expectedChannels)
                if (source == null) {
                    Log.w(TAG, "create external source missing reason=$reason")
                    return 0L
                }
                val prepared = (if (source.externalLibs) {
                    prepareExternalRuntimeLibs(context, source)
                } else {
                    extractRuntimeLibs(context, arch)
                }) ?: return 0L
                libDir = prepared
                ctxFile = source.contextFile
            } else {
                val bundledLibs = extractRuntimeLibs(context, arch) ?: return 0L
                libDir = bundledLibs
                val extracted = extractAsset(context, contextAssetName(modelId, arch), cacheCode = true)
                    ?: return 0L
                ctxFile = extracted
            }
            val rtRc = nativeLoadRuntime(libDir.absolutePath, arch)
            if (rtRc != 0) {
                Log.w(TAG, "nativeLoadRuntime failed rc=$rtRc arch=$arch")
                return 0L
            }
            nativeCreate(ctxFile.absolutePath, expectedChannels)
        } catch (t: Throwable) {
            Log.w(TAG, "create failed: ${t.message}")
            0L
        }
    }

    /** Zero-copy execution on direct NCHW float32 buffers (positions must be 0). */
    fun runBuffer(handle: Long, input: FloatBuffer, output: FloatBuffer): Int {
        if (!isAvailable || handle == 0L) return -100
        return try {
            input.position(0)
            output.position(0)
            nativeRunBuffer(handle, input, output)
        } catch (t: Throwable) {
            Log.w(TAG, "runBuffer failed: ${t.message}")
            -101
        }
    }

    fun run(handle: Long, input: FloatArray, output: FloatArray): Int {
        if (!isAvailable || handle == 0L) return -100
        return try {
            nativeRun(handle, input, output)
        } catch (t: Throwable) {
            Log.w(TAG, "run failed: ${t.message}")
            -101
        }
    }

    fun close(handle: Long) {
        if (!isAvailable || handle == 0L) return
        runCatching { nativeClose(handle) }
    }

    private fun readSocModel(): String {
        if (Build.VERSION.SDK_INT >= 31) {
            val s = Build.SOC_MODEL
            if (!s.isNullOrBlank() && s != "unknown") return s
        }
        return try {
            val cls = Class.forName("android.os.SystemProperties")
            val m = cls.getMethod("get", String::class.java)
            (m.invoke(null, "ro.soc.model") as? String).orEmpty()
        } catch (t: Throwable) {
            ""
        }
    }

    private fun hasAsset(context: Context, path: String): Boolean = try {
        context.assets.open(path).use { true }
    } catch (t: Throwable) {
        false
    }

    private fun extractRuntimeLibs(context: Context, arch: Int): File? {
        val dir = File(context.filesDir, "qnn-runtime").apply { mkdirs() }
        val needed = listOf("libQnnHtpV${arch}Stub.so", "libQnnHtpV${arch}Skel.so") + COMMON_RUNTIME_LIBS
        val stamp = File(dir, ".stamp")
        val version = "${packageStamp(context)}|arch=$arch"
        val complete = needed.all { name -> File(dir, name).let { it.isFile && it.length() > 0L } }
        if (complete && stamp.isFile && stamp.readText() == version) {
            return dir
        }
        // Drop Stub/Skel of other generations left by a previously installed flavor.
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith("libQnnHtpV") && f.name !in needed &&
                (f.name.endsWith("Stub.so") || f.name.endsWith("Skel.so"))
            ) {
                f.delete()
            }
        }
        for (name in needed) {
            val target = File(dir, name)
            context.assets.open("qnn-runtime/$name").use { input ->
                val tmp = File.createTempFile("qnn-lib-", ".tmp", dir)
                try {
                    tmp.outputStream().use { out -> input.copyTo(out, 1 shl 20) }
                    tmp.setReadable(true, false)
                    tmp.setExecutable(true, false)
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) {
                        tmp.delete()
                        return null
                    }
                } catch (t: Throwable) {
                    tmp.delete()
                    throw t
                }
            }
        }
        stamp.writeText(version)
        return dir
    }

    /**
     * Copies the imported package's `.so` runtime set into a dedicated app-private
     * directory (same permissions/location pattern as bundled extraction so FastRPC
     * skel lookup and the custom linker namespace behave identically).
     */
    private fun prepareExternalRuntimeLibs(context: Context, source: ExternalQnnSource): File? {
        val dir = File(context.filesDir, "qnn-ext-runtime").apply {
            mkdirs()
            setReadable(true, false)
            setExecutable(true, false)
        }
        val arch = source.arch
        val needed = listOf("libQnnHtpV${arch}Stub.so", "libQnnHtpV${arch}Skel.so") + COMMON_RUNTIME_LIBS
        val stamp = File(dir, ".stamp")
        val version = needed.joinToString(prefix = "arch=$arch|", separator = "|") { name ->
            val f = File(source.dir, name)
            "$name:${f.length()}:${f.lastModified()}"
        }
        val complete = needed.all { name ->
            File(dir, name).let { it.isFile && it.length() == File(source.dir, it.name).length() }
        }
        if (complete && stamp.isFile && stamp.readText() == version) {
            return dir
        }
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith("libQnnHtpV") && f.name !in needed &&
                (f.name.endsWith("Stub.so") || f.name.endsWith("Skel.so"))
            ) {
                f.delete()
            }
        }
        for (name in needed) {
            val srcFile = File(source.dir, name)
            val target = File(dir, name)
            srcFile.inputStream().use { input ->
                val tmp = File.createTempFile("qnn-ext-lib-", ".tmp", dir)
                try {
                    tmp.outputStream().use { out -> input.copyTo(out, 1 shl 20) }
                    tmp.setReadable(true, false)
                    tmp.setExecutable(true, false)
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) {
                        tmp.delete()
                        return null
                    }
                } catch (t: Throwable) {
                    tmp.delete()
                    throw t
                }
            }
        }
        stamp.writeText(version)
        return dir
    }

    private fun extractAsset(context: Context, assetName: String, cacheCode: Boolean): File? {
        val dir = File(if (cacheCode) context.codeCacheDir else context.filesDir, "bundled-models").apply { mkdirs() }
        val target = File(dir, assetName)
        val version = packageStamp(context)
        val stamp = File(dir, "$assetName.stamp")
        if (target.isFile && target.length() > 0L && stamp.isFile && stamp.readText() == version) {
            return target
        }
        return try {
            context.assets.open(assetName).use { input ->
                val staging = File.createTempFile("qnn-ctx-", ".tmp", dir)
                try {
                    staging.outputStream().use { out -> input.copyTo(out, 1 shl 20) }
                    if (staging.length() <= 0L) {
                        staging.delete()
                        return null
                    }
                    if (target.exists()) target.delete()
                    if (staging.renameTo(target)) {
                        stamp.writeText(version)
                        target
                    } else {
                        staging.delete()
                        null
                    }
                } catch (t: Throwable) {
                    staging.delete()
                    throw t
                }
            }
        } catch (t: FileNotFoundException) {
            runCatching { if (target.exists()) target.delete() }
            null
        }
    }

    private fun packageStamp(context: Context): String = try {
        @Suppress("DEPRECATION")
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        "${pi.lastUpdateTime}:${pi.versionCode}"
    } catch (t: Throwable) {
        "0"
    }

    private external fun nativeAvailable(): Boolean
    private external fun nativeLoadRuntime(libDir: String, htpArch: Int): Int
    private external fun nativeCreate(contextPath: String, expectedChannels: Int): Long
    private external fun nativeRun(handle: Long, input: FloatArray, output: FloatArray): Int
    private external fun nativeRunBuffer(handle: Long, input: FloatBuffer, output: FloatBuffer): Int
    private external fun nativeClose(handle: Long)
}
