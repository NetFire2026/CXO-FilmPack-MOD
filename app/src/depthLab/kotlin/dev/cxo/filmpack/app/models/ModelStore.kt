package dev.cxo.filmpack.app.models

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.cxo.filmpack.app.DiagnosticCodes
import dev.cxo.filmpack.app.DiagnosticSeverity
import dev.cxo.filmpack.app.ExperimentalDiagnostic
import dev.cxo.filmpack.app.ExperimentalDiagnosticItem
import dev.cxo.filmpack.app.StageResult
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.zip.ZipInputStream
import org.json.JSONObject

/** Installation status of an ONNX model matching iOS `ModelSource`. */
enum class ModelSource(val displayLabel: String) {
    BUNDLED("已内置"),
    EXTERNAL("已导入"),
    MISSING("未安装");

    val isInstalled: Boolean get() = this != MISSING
}

/** Descriptor for each experimental ONNX model in the Model Manager catalog. */
data class ModelSpec(
    val id: String,
    val file: String,
    val channels: Int,
    val kind: String,
    val displayName: String,
    val purpose: String,
    val bundledAssetName: String? = file,
) {
    val isDepthModel: Boolean get() = kind == "depth"
    val isFaceLandmarksModel: Boolean get() = kind == "face_landmarks"
    val isBodyPoseModel: Boolean get() = kind == "body_pose"
    val isPersonSegModel: Boolean get() = kind == "person_seg"
    val isFaceParsingModel: Boolean get() = kind == "face_parsing"
    val isSkinRetouchModel: Boolean get() = kind == "skin_retouch"
    val isSuperResModel: Boolean get() = kind == "super_res"
    val isDenoiseModel: Boolean get() = kind == "denoise"
}

/** Resolved status + storage metadata for a single [ModelSpec]. */
data class ModelInventoryEntry(
    val spec: ModelSpec,
    val source: ModelSource,
    val file: File?,
    val sizeBytes: Long?,
)

/** Resolved runtime model source (either external file on disk or bundled Android asset). */
sealed interface ResolvedModel {
    data class ExternalFile(val file: File) : ResolvedModel
    data class BundledAsset(val assetName: String) : ResolvedModel
}

/**
 * External ONNX Model Manager ported from iOS `EditorModel.swift` / `Noise.swift`.
 *
 * - Primary storage: `File(context.filesDir, "Models")`
 * - Secondary fallback scan: `File(context.getExternalFilesDir(null), "Models")`
 * - Bundled fallback: `proxy.onnx` in APK `assets/`
 * - Zero hardcoded download URLs; optional user-supplied HTTP/HTTPS URL only.
 * - All imports undergo Zip-Slip canonical path checks, 512 MB cap, atomic `.tmp` staging,
 *   and ONNX Runtime `createSession` validation before committing.
 */
internal object ModelStore {
    const val STAGE_NAME = "model_store"
    const val MAX_MODEL_BYTES: Long = 512L * 1024L * 1024L
    private const val MAX_NCNN_PARAM_BYTES: Long = 8L * 1024L * 1024L
    private const val QNN_MANIFEST_NAME = "manifest.json"
    private const val QNN_MANIFEST_MAX_BYTES: Long = 64L * 1024L
    private const val MAX_QNN_LIB_BYTES: Long = 64L * 1024L * 1024L
    private const val MAX_QNN_CTX_BYTES: Long = 256L * 1024L * 1024L
    private const val QNN_DRUNET_ID = "drunet_rgb_512"
    private val QNN_SUPPORTED_ARCHES = setOf(73, 75, 79, 81)
    private val QNN_LIB_NAMES: Set<String> = buildSet {
        add("libQnnHtp.so")
        add("libQnnSystem.so")
        for (arch in QNN_SUPPORTED_ARCHES) {
            add("libQnnHtpV${arch}Stub.so")
            add("libQnnHtpV${arch}Skel.so")
        }
    }
    private val QNN_CTX_NAMES: Set<String> =
        QNN_SUPPORTED_ARCHES.map { "drunet_rgb_512.fp16.v$it.qnnctx" }.toSet()

    val catalog: List<ModelSpec> = listOf(
        ModelSpec(
            id = "proxy_depth",
            file = "proxy.onnx",
            channels = 3,
            kind = "depth",
            displayName = "Depth Anything V2 Small",
            purpose = "光学虚化 / 人像深度代理（已内置）",
            bundledAssetName = "proxy.onnx",
        ),
        ModelSpec(
            id = "face_landmarks",
            file = "face_landmarks.onnx",
            channels = 3,
            kind = "face_landmarks",
            displayName = "人脸关键点检测",
            purpose = "高精度五官轮廓定位（缺省回退 AOSP）",
        ),
        ModelSpec(
            id = "body_pose",
            file = "body_pose.onnx",
            channels = 3,
            kind = "body_pose",
            displayName = "人体骨骼姿态",
            purpose = "全身瘦身 / 瘦腰 / 长腿骨骼驱动",
        ),
        ModelSpec(
            id = "person_seg",
            file = "person_seg.onnx",
            channels = 3,
            kind = "person_seg",
            displayName = "人像主体分割",
            purpose = "人像前景分离（缺省回退深度图）",
        ),
        ModelSpec(
            id = "face_parsing_512",
            file = "face_parsing_512.onnx",
            channels = 3,
            kind = "face_parsing",
            displayName = "SegFormer-B0 人脸分割 512",
            purpose = "皮肤 / 唇部 / 眼部精细语义遮罩",
        ),
        ModelSpec(
            id = "skin_retouch_512",
            file = "skin_retouch_512.onnx",
            channels = 3,
            kind = "skin_retouch",
            displayName = "AI 祛痘精修 512",
            purpose = "高保真高频残差祛痘印修复",
        ),
        ModelSpec(
            id = "purephoto_span_x4",
            file = "purephoto_span_x4.onnx",
            channels = 3,
            kind = "super_res",
            displayName = "PurePhoto-SPAN 4×（16-bit 线性细节回贴）",
            purpose = "导出阶段 AI 超分（4× 细节放大，优先内置；缺省回退 Lanczos-3）",
            bundledAssetName = "purephoto_span_x4.onnx",
        ),
        ModelSpec(
            id = "drunet_rgb_512",
            file = "drunet_rgb_512.onnx",
            channels = 4,
            kind = "denoise",
            displayName = "DRUNet RGB 512",
            purpose = "相机 Bayer RAW AI 降噪（默认推荐；骁龙 8 系可导入带 QNN 的离线包走 NPU）",
        ),
        ModelSpec(
            id = "nafnet_rgb_512",
            file = "nafnet_rgb_512.onnx",
            channels = 3,
            kind = "denoise",
            displayName = "NAFNet RGB 512",
            purpose = "相机 Bayer RAW 轻量 AI 降噪（可选离线包导入）",
        ),
    )

    fun primaryModelsDir(context: Context): File =
        File(context.filesDir, "Models").apply { if (!exists()) mkdirs() }

    fun secondaryModelsDir(context: Context): File? =
        context.getExternalFilesDir(null)?.let { File(it, "Models") }

    fun specForId(id: String): ModelSpec? = catalog.firstOrNull { it.id == id }

    fun specForFilename(filename: String): ModelSpec? =
        catalog.firstOrNull { it.file.equals(filename, ignoreCase = true) }

    fun resolve(context: Context, spec: ModelSpec): ResolvedModel? {
        val primaryFile = File(primaryModelsDir(context), spec.file)
        if (primaryFile.isFile && primaryFile.length() > 0L) {
            return ResolvedModel.ExternalFile(primaryFile)
        }
        val secondaryFile = secondaryModelsDir(context)?.let { File(it, spec.file) }
        if (secondaryFile != null && secondaryFile.isFile && secondaryFile.length() > 0L) {
            return ResolvedModel.ExternalFile(secondaryFile)
        }
        val assetName = spec.bundledAssetName
        if (assetName != null && hasAsset(context, assetName)) {
            return ResolvedModel.BundledAsset(assetName)
        }
        return null
    }

    // File-backed ORT sessions avoid a full Java heap copy for large networks.
    @Synchronized
    fun modelFile(context: Context, resolved: ResolvedModel): File {
        if (resolved is ResolvedModel.ExternalFile) return resolved.file
        val name = (resolved as ResolvedModel.BundledAsset).assetName
        val directory = File(context.codeCacheDir, "bundled-models").apply { mkdirs() }
        val target = File(directory, name)
        if (target.isFile && target.length() > 0) return target
        val staging = File.createTempFile("model-", ".tmp", directory)
        try {
            context.assets.open(name).use { copyStreamBounded(it, staging, MAX_MODEL_BYTES) }
            check(staging.renameTo(target)) { "无法准备内置模型 $name" }
            return target
        } finally {
            staging.delete()
        }
    }

    fun isInstalled(context: Context, modelId: String): Boolean {
        val spec = specForId(modelId) ?: return false
        return resolve(context, spec) != null
    }

    fun inventory(context: Context): List<ModelInventoryEntry> = catalog.map { spec ->
        when (val resolved = resolve(context, spec)) {
            is ResolvedModel.ExternalFile -> {
                // Imported packages may carry ncnn sidecars next to the ONNX; report the
                // full on-disk footprint the user would free by deleting this model.
                val base = spec.file.removeSuffix(".onnx")
                val sidecarBytes = listOf("$base.ncnn.param", "$base.ncnn.bin")
                    .map { File(resolved.file.parentFile, it) }
                    .filter { it.isFile }
                    .sumOf { it.length() }
                val qnnBytes = qnnSideDir(resolved.file.parentFile, base)
                    ?.takeIf { it.isDirectory }
                    ?.walkTopDown()
                    ?.filter { it.isFile }
                    ?.sumOf { it.length() } ?: 0L
                ModelInventoryEntry(
                    spec = spec,
                    source = ModelSource.EXTERNAL,
                    file = resolved.file,
                    sizeBytes = resolved.file.length() + sidecarBytes + qnnBytes,
                )
            }
            is ResolvedModel.BundledAsset -> ModelInventoryEntry(
                spec = spec,
                source = ModelSource.BUNDLED,
                file = null,
                sizeBytes = assetLength(context, resolved.assetName),
            )
            null -> ModelInventoryEntry(
                spec = spec,
                source = ModelSource.MISSING,
                file = null,
                sizeBytes = null,
            )
        }
    }

    fun importFromUri(
        context: Context,
        uri: Uri,
        targetSpec: ModelSpec? = null,
        onnxValidator: (File) -> Unit = ::validateWithOrt,
    ): StageResult<List<String>> {
        val displayName = resolveUriDisplayName(context, uri)
            ?: targetSpec?.file
            ?: "model.onnx"
        return try {
            val stream = context.contentResolver.openInputStream(uri)
                ?: return invalidImport("无法读取所选文件，请重新授权访问", displayName)
            stream.use { input ->
                importFromStream(
                    context = context,
                    inputStream = input,
                    sourceName = displayName,
                    targetSpec = targetSpec,
                    onnxValidator = onnxValidator,
                )
            }
        } catch (t: Throwable) {
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            invalidImport("导入模型失败：${ExperimentalDiagnostic.describeError(t)}", t.message ?: displayName, t)
        }
    }

    fun importFromStream(
        context: Context,
        inputStream: InputStream,
        sourceName: String,
        targetSpec: ModelSpec? = null,
        modelsDirOverride: File? = null,
        onnxValidator: (File) -> Unit = ::validateWithOrt,
    ): StageResult<List<String>> {
        val modelsDir = (modelsDirOverride ?: primaryModelsDir(context)).apply {
            if (!exists()) mkdirs()
        }
        val cleanName = sourceName.substringAfterLast('/').substringAfterLast('\\').trim()
        if (cleanName.isEmpty() || cleanName == "." || cleanName == "..") {
            return invalidImport("非法模型文件名：$sourceName", sourceName)
        }
        val lower = cleanName.lowercase()
        val isZip = lower.endsWith(".zip")
        val isOnnx = lower.endsWith(".onnx")
        if (!isZip && !isOnnx) {
            if (lower.endsWith(".ncnn.param") || lower.endsWith(".ncnn.bin")) {
                return invalidImport(
                    "ncnn 模型需与配套文件一起打包为 .zip 导入：$cleanName",
                    cleanName,
                )
            }
            return invalidImport(
                "不支持的模型文件：$cleanName（仅支持 .onnx 或 .zip）",
                cleanName,
            )
        }

        val stagingDir = File(modelsDir, ".stage-${UUID.randomUUID()}").apply { mkdirs() }
        val tempFiles = mutableListOf<File>()
        val extraCleanups = mutableListOf<File>()
        try {
            if (isOnnx) {
                val destName = targetSpec?.file ?: (specForFilename(cleanName)?.file ?: cleanName)
                val destFile = resolveSafeChild(modelsDir, destName)
                    ?: return invalidImport("非法模型目标路径：$destName", destName)

                val tmpFile = File(modelsDir, ".tmp-${UUID.randomUUID()}-$destName")
                tempFiles += tmpFile
                val bytesWritten = copyStreamBounded(inputStream, tmpFile, MAX_MODEL_BYTES)
                if (bytesWritten <= 0L) {
                    return invalidImport("模型文件为空：$cleanName", cleanName)
                }

                validateOrReject(tmpFile, destName, onnxValidator)
                commitAtomic(tmpFile, destFile)
                // A lone custom ONNX carries its own weights: drop any QNN sidecar
                // context imported earlier so its embedded weights never shadow it.
                removeQnnSideDir(modelsDir, destName.removeSuffix(".onnx"))
                return StageResult(listOf(destName))
            }

            // ZIP archive flow with Zip-Slip path sanitization + size cap + validation
            // before committing. Accepts ONNX payloads and optional ncnn sidecars
            // (`<base>.ncnn.param` + `<base>.ncnn.bin`) so an imported model can run on
            // the ncnn Vulkan fast path instead of degrading to ORT CPU.
            val extracted = extractZipSafely(inputStream, stagingDir)
            val onnxFiles = extracted.filter { it.name.lowercase().endsWith(".onnx") }
            val sidecarGroups = extracted
                .mapNotNull { file -> ncnnBaseOf(file.name)?.let { base -> base to file } }
                .groupBy({ it.first }, { it.second })
            if (onnxFiles.isEmpty()) {
                return invalidImport(
                    "压缩包内未找到 .onnx 模型文件（ncnn 伴随文件需与 onnx 一起打包）",
                    cleanName,
                )
            }
            // Reject a package dropped on the wrong model row: selecting drunet_rgb_512.zip
            // from NAFNet's 导入 button would otherwise commit DRUNet weights under the
            // NAFNet name and leave mismatched ncnn sidecars behind.
            if (targetSpec != null && onnxFiles.size == 1) {
                val matched = specForFilename(onnxFiles[0].name)
                if (matched != null && matched.id != targetSpec.id) {
                    return invalidImport(
                        "该离线包属于「${matched.displayName}」（${matched.file}），请在对应模型条目下导入",
                        cleanName,
                    )
                }
            }

            // Phase 1: copy to staging temp files and validate everything before any
            // catalog file is touched, so a bad member cannot leave a half-imported model.
            val pending = mutableListOf<Pair<File, String>>() // tmp -> destination name
            val onnxDestBase = mutableMapOf<String, String>()
            for (candidate in onnxFiles) {
                val candidateName = candidate.name
                val destName = if (targetSpec != null && onnxFiles.size == 1) {
                    targetSpec.file
                } else {
                    specForFilename(candidateName)?.file ?: candidateName
                }
                resolveSafeChild(modelsDir, destName)
                    ?: return invalidImport("压缩包内包含非法目标路径：$candidateName", candidateName)
                val tmpFile = File(modelsDir, ".tmp-${UUID.randomUUID()}-$destName")
                tempFiles += tmpFile
                copyFileBounded(candidate, tmpFile, MAX_MODEL_BYTES)
                validateOrReject(tmpFile, destName, onnxValidator)
                pending += tmpFile to destName
                onnxDestBase[candidateName.dropLast(".onnx".length)] = destName.removeSuffix(".onnx")
            }

            for ((base, files) in sidecarGroups) {
                val param = files.firstOrNull { it.name.lowercase().endsWith(".ncnn.param") }
                    ?: return invalidImport("压缩包缺少 ${base}.ncnn.param（需与 .ncnn.bin 成对出现）", base)
                val bin = files.firstOrNull { it.name.lowercase().endsWith(".ncnn.bin") }
                    ?: return invalidImport("压缩包缺少 ${base}.ncnn.bin（需与 .ncnn.param 成对出现）", base)
                val destBase = onnxDestBase[base]
                    ?: return invalidImport(
                        "压缩包内的 ncnn 文件（$base.ncnn.*）与 ONNX 文件名不匹配",
                        base,
                    )
                validateNcnnPair(param, bin)
                for ((source, suffix) in listOf(param to ".ncnn.param", bin to ".ncnn.bin")) {
                    val destName = destBase + suffix
                    resolveSafeChild(modelsDir, destName)
                        ?: return invalidImport("压缩包内包含非法目标路径：${source.name}", source.name)
                    val tmpFile = File(modelsDir, ".tmp-${UUID.randomUUID()}-$destName")
                    tempFiles += tmpFile
                    copyFileBounded(source, tmpFile, MAX_MODEL_BYTES)
                    pending += tmpFile to destName
                }
            }

            // Optional QNN sidecar package under qnn/ (QNN offline DRUNet packages).
            // Whitelist member names + sizes, validate manifest.json and ELF headers,
            // and stage into its own temp dir before any catalog file is touched.
            val qnnExtractedDir = File(stagingDir, "qnn")
            val hasQnnManifest = File(qnnExtractedDir, QNN_MANIFEST_NAME).isFile
            var qnnCommitDir: File? = null
            var qnnTargetBase: String? = null
            if (hasQnnManifest) {
                val manifest = validateQnnPackage(qnnExtractedDir)
                if (onnxFiles.size != 1 || "drunet_rgb_512" !in onnxDestBase) {
                    return invalidImport(
                        "带 QNN 的压缩包目前仅支持 ${QNN_DRUNET_ID} 单模型离线包",
                        cleanName,
                    )
                }
                val destBase = onnxDestBase.values.single()
                if (manifest != QNN_DRUNET_ID || destBase != QNN_DRUNET_ID) {
                    return invalidImport("QNN 清单中的模型与压缩包内 ONNX 不匹配", cleanName)
                }
                val stageQnn = File(modelsDir, ".tmp-qnn-${UUID.randomUUID()}").apply { mkdirs() }
                extraCleanups += stageQnn
                for (file in qnnExtractedDir.listFiles().orEmpty().filter { it.isFile }) {
                    val maxBytes = when {
                        file.name == QNN_MANIFEST_NAME -> QNN_MANIFEST_MAX_BYTES
                        file.name in QNN_CTX_NAMES -> MAX_QNN_CTX_BYTES
                        else -> MAX_QNN_LIB_BYTES
                    }
                    val tmpOut = File(stageQnn, file.name)
                    copyFileBounded(file, tmpOut, maxBytes)
                    tmpOut.setReadable(true, false)
                    if (file.name.endsWith(".so")) tmpOut.setExecutable(true, false)
                }
                qnnCommitDir = stageQnn
                qnnTargetBase = destBase
            }

            // Phase 2: atomic commit of every validated member.
            val imported = mutableListOf<String>()
            for ((tmpFile, destName) in pending) {
                val destFile = resolveSafeChild(modelsDir, destName)
                    ?: return invalidImport("压缩包内包含非法目标路径：$destName", destName)
                commitAtomic(tmpFile, destFile)
                imported += destName
            }
            if (qnnCommitDir != null && qnnTargetBase != null) {
                swapQnnSideDir(modelsDir, qnnTargetBase, qnnCommitDir, extraCleanups)
            } else {
                // Plain (non-QNN) offline package: clear any previously imported QNN
                // sidecar so its embedded weights never shadow these weights.
                for (destBase in onnxDestBase.values) removeQnnSideDir(modelsDir, destBase)
            }
            return StageResult(imported)
        } catch (t: Throwable) {
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            val userMsg = when (t) {
                is ModelValidationException -> t.userMessage
                is SecurityException -> "压缩包路径不安全（已拦截）：${t.message ?: ""}"
                else -> "导入模型失败：${ExperimentalDiagnostic.describeError(t)}"
            }
            return invalidImport(userMsg, t.message ?: cleanName, t)
        } finally {
            for (tmp in tempFiles) {
                runCatching { if (tmp.exists()) tmp.delete() }
            }
            for (dir in extraCleanups) {
                runCatching { if (dir.exists()) dir.deleteRecursively() }
            }
            runCatching { stagingDir.deleteRecursively() }
        }
    }

    fun downloadFromUrl(
        context: Context,
        urlString: String,
        targetSpec: ModelSpec? = null,
        cancelled: () -> Boolean = { false },
        onProgress: (fraction: Float, downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _, _ -> },
        onnxValidator: (File) -> Unit = ::validateWithOrt,
    ): StageResult<List<String>> {
        val trimmed = urlString.trim()
        val parsedUrl = try {
            URL(trimmed)
        } catch (t: Throwable) {
            return invalidImport("无效的下载地址：$trimmed", t.message ?: trimmed, t)
        }
        val scheme = parsedUrl.protocol.lowercase()
        if (scheme != "http" && scheme != "https") {
            return invalidImport("仅支持 http:// 或 https:// 模型下载地址", trimmed)
        }

        val stagingDownload = File(
            context.cacheDir,
            "cxo-model-dl-${UUID.randomUUID()}-${guessDownloadName(parsedUrl, targetSpec)}",
        )
        var connection: HttpURLConnection? = null
        try {
            connection = (parsedUrl.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                requestMethod = "GET"
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                return invalidImport("下载模型失败：HTTP $code", "HTTP $code")
            }
            val expectedLength = connection.contentLengthLong
            if (expectedLength > MAX_MODEL_BYTES) {
                return invalidImport("模型体积超过 512 MB 安全上限", "Content-Length=$expectedLength")
            }

            BufferedInputStream(connection.inputStream).use { input ->
                FileOutputStream(stagingDownload).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        if (cancelled()) throw CancellationException("模型下载已取消")
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_MODEL_BYTES) {
                            throw ModelValidationException("下载文件超过 512 MB 安全上限")
                        }
                        output.write(buffer, 0, read)
                        val fraction = if (expectedLength > 0L) {
                            (total.toFloat() / expectedLength.toFloat()).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                        onProgress(fraction, total, expectedLength)
                    }
                    output.flush()
                }
            }
            if (cancelled()) throw CancellationException("模型下载已取消")
            FileInputStream(stagingDownload).use { downloaded ->
                return importFromStream(
                    context = context,
                    inputStream = downloaded,
                    sourceName = stagingDownload.name,
                    targetSpec = targetSpec,
                    onnxValidator = onnxValidator,
                )
            }
        } catch (t: Throwable) {
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            return invalidImport("下载模型失败：${ExperimentalDiagnostic.describeError(t)}", trimmed, t)
        } finally {
            runCatching { connection?.disconnect() }
            runCatching { if (stagingDownload.exists()) stagingDownload.delete() }
        }
    }

    fun deleteExternalModel(context: Context, spec: ModelSpec): StageResult<Boolean> {
        return try {
            var deleted = false
            val base = spec.file.removeSuffix(".onnx")
            val names = listOf(spec.file, "$base.ncnn.param", "$base.ncnn.bin")
            val dirs = listOfNotNull(primaryModelsDir(context), secondaryModelsDir(context))
            for (name in names) {
                for (dir in dirs) {
                    val f = File(dir, name)
                    if (f.exists()) {
                        if (!f.delete()) throw IOException("无法删除 ${f.name}")
                        deleted = true
                    }
                }
            }
            for (dir in dirs) {
                val qnnDir = qnnSideDir(dir, base)
                if (qnnDir != null && qnnDir.exists()) {
                    if (!qnnDir.deleteRecursively()) throw IOException("无法删除 ${qnnDir.name}")
                    deleted = true
                }
            }
            StageResult(deleted)
        } catch (t: Throwable) {
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            val diag = ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.MODEL_IMPORT_INVALID,
                    stage = STAGE_NAME,
                    severity = DiagnosticSeverity.ERROR,
                    userMessage = "删除模型失败：${spec.displayName}",
                    detail = ExperimentalDiagnostic.describeError(t),
                ),
                cause = t,
            )
            StageResult(false, listOf(diag))
        }
    }

    fun validateWithOrt(file: File) {
        if (!file.isFile || file.length() <= 0L) {
            throw ModelValidationException("模型文件为空或不存在：${file.name}")
        }
        try {
            val env = OrtEnvironment.getEnvironment()
            OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(1)
                env.createSession(file.absolutePath, options).use { session ->
                    if (session.inputNames.isEmpty() || session.outputNames.isEmpty()) {
                        throw ModelValidationException("ONNX 模型缺少输入或输出节点：${file.name}")
                    }
                }
            }
        } catch (t: Throwable) {
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            if (t is ModelValidationException) throw t
            throw ModelValidationException("ONNX 校验失败（${file.name}）：${t.message ?: t::class.java.simpleName}", t)
        }
    }

    private fun validateOrReject(file: File, displayName: String, validator: (File) -> Unit) {
        try {
            validator(file)
        } catch (t: Throwable) {
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            if (t is ModelValidationException) throw t
            throw ModelValidationException("模型校验失败（$displayName）：${t.message ?: t::class.java.simpleName}", t)
        }
    }

    private fun extractZipSafely(inputStream: InputStream, stagingDir: File): List<File> {
        val rootCanonical = stagingDir.canonicalPath
        val extracted = mutableListOf<File>()
        var totalExtractedBytes = 0L
        val buffer = ByteArray(64 * 1024)

        ZipInputStream(BufferedInputStream(inputStream)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val rawName = entry.name
                val normalized = rawName.replace('\\', '/')
                if (normalized.isEmpty() ||
                    normalized.startsWith("__MACOSX/") ||
                    normalized.startsWith("._") ||
                    normalized.contains("/._")
                ) {
                    zip.closeEntry()
                    continue
                }
                if (normalized.startsWith("/") || normalized.split('/').any { it == ".." }) {
                    throw SecurityException("非法路径条目：$rawName")
                }

                val target = File(stagingDir, normalized)
                val targetCanonical = target.canonicalPath
                if (targetCanonical != rootCanonical &&
                    !targetCanonical.startsWith(rootCanonical + File.separator)
                ) {
                    throw SecurityException("Zip-Slip 路径越界：$rawName")
                }

                if (entry.isDirectory) {
                    target.mkdirs()
                    zip.closeEntry()
                    continue
                }

                target.parentFile?.mkdirs()
                FileOutputStream(target).use { out ->
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        totalExtractedBytes += read
                        if (totalExtractedBytes > MAX_MODEL_BYTES) {
                            throw ModelValidationException("压缩包解压体积超过 512 MB 安全上限")
                        }
                        out.write(buffer, 0, read)
                    }
                    out.flush()
                }
                zip.closeEntry()

                if (target.length() > 0L) {
                    extracted += target
                }
            }
        }
        return extracted
    }

    /** Base name of an ncnn sidecar (`<base>.ncnn.param` / `<base>.ncnn.bin`), or null. */
    private fun ncnnBaseOf(fileName: String): String? {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".ncnn.param") -> fileName.dropLast(".ncnn.param".length)
            lower.endsWith(".ncnn.bin") -> fileName.dropLast(".ncnn.bin".length)
            else -> null
        }
    }

    /** ncnn `.param` starts with the plain-text magic `7767517`; the `.bin` is raw weights. */
    private fun validateNcnnPair(param: File, bin: File) {
        if (param.length() <= 0L) throw ModelValidationException("ncnn 参数文件为空：${param.name}")
        if (param.length() > MAX_NCNN_PARAM_BYTES) throw ModelValidationException("ncnn 参数文件异常过大：${param.name}")
        if (bin.length() <= 0L) throw ModelValidationException("ncnn 权重文件为空：${bin.name}")
        val header = ByteArray(16)
        val read = FileInputStream(param).use { it.read(header) }
        val magic = if (read > 0) String(header, 0, read, Charsets.US_ASCII).trim() else ""
        if (!magic.startsWith("7767517")) {
            throw ModelValidationException("ncnn 参数文件头部校验失败（缺少 7767517 魔数）：${param.name}")
        }
    }

    /** Sidecar directory name holding QNN runtime libs + context next to `Models/`. */
    fun qnnSideDir(modelDir: File?, modelBase: String): File? =
        modelDir?.let { File(it, "${modelBase}_qnn") }

    private fun removeQnnSideDir(modelsDir: File, modelBase: String) {
        val dir = qnnSideDir(modelsDir, modelBase) ?: return
        if (dir.exists()) {
            dir.setExecutable(true, false)
            dir.deleteRecursively()
        }
    }

    private fun swapQnnSideDir(
        modelsDir: File,
        modelBase: String,
        staged: File,
        extraCleanups: MutableList<File>,
    ) {
        val target = File(modelsDir, "${modelBase}_qnn")
        var backup: File? = null
        if (target.exists()) {
            target.setExecutable(true, false)
            val b = File(modelsDir, ".tmp-qnn-old-${UUID.randomUUID()}")
            extraCleanups += b
            if (!target.renameTo(b)) {
                throw IOException("无法替换已有 QNN 组件目录")
            }
            backup = b
        }
        val renamed = staged.renameTo(target)
        if (!renamed) {
            try {
                staged.copyRecursively(target, overwrite = true)
                staged.deleteRecursively()
            } catch (t: Throwable) {
                target.deleteRecursively()
                if (backup != null && backup.exists()) backup.renameTo(target)
                throw t
            }
        }
        target.setExecutable(true, false)
        target.listFiles().orEmpty().forEach { child ->
            child.setReadable(true, false)
            if (child.name.endsWith(".so")) child.setExecutable(true, false)
        }
        if (backup != null && backup.exists()) {
            backup.deleteRecursively()
        }
    }

    /**
     * Validates the extracted `qnn/` directory of an offline DRUNet QNN zip:
     * strict flat-file whitelist, size limits, ELF header on every `.so`, and a
     * `manifest.json` (`format=1, model="drunet_rgb_512", arches=[...]`) whose
     * declared arches each have matching context + Stub + Skel files.
     * Returns the validated model id on success; throws ModelValidationException otherwise.
     */
    private fun validateQnnPackage(qnnDir: File): String {
        val manifestFile = File(qnnDir, QNN_MANIFEST_NAME)
        if (!manifestFile.isFile || manifestFile.length() !in 1..QNN_MANIFEST_MAX_BYTES) {
            throw ModelValidationException("QNN 清单缺失或体积异常：${QNN_MANIFEST_NAME}")
        }
        val qnnCanonical = qnnDir.canonicalFile
        val present = mutableSetOf<String>()
        for (f in qnnDir.walkTopDown()) {
            if (f.isDirectory) continue
            if (f.canonicalFile.parentFile != qnnCanonical) {
                throw ModelValidationException("QNN 目录不允许包含子目录：${f.name}")
            }
            val okName = f.name == QNN_MANIFEST_NAME || f.name in QNN_LIB_NAMES || f.name in QNN_CTX_NAMES
            if (!okName) throw ModelValidationException("QNN 包含未授权文件：${f.name}")
            val maxBytes = when (f.name) {
                QNN_MANIFEST_NAME -> QNN_MANIFEST_MAX_BYTES
                in QNN_CTX_NAMES -> MAX_QNN_CTX_BYTES
                else -> MAX_QNN_LIB_BYTES
            }
            if (f.length() <= 0L || f.length() > maxBytes) {
                throw ModelValidationException("QNN 文件体积异常：${f.name}")
            }
            if (f.name.endsWith(".so")) {
                val hdr = ByteArray(4)
                val n = FileInputStream(f).use { it.read(hdr) }
                if (n < 4 || hdr[0] != 0x7F.toByte() || hdr[1] != 'E'.code.toByte() ||
                    hdr[2] != 'L'.code.toByte() || hdr[3] != 'F'.code.toByte()
                ) {
                    throw ModelValidationException("QNN 运行库不是有效 ELF 文件：${f.name}")
                }
            }
            present += f.name
        }
        val json = try {
            JSONObject(manifestFile.readText(Charsets.UTF_8))
        } catch (t: Throwable) {
            throw ModelValidationException("QNN 清单 JSON 解析失败：${t.message ?: t::class.java.simpleName}")
        }
        if (json.optInt("format", 0) != 1 || json.optString("model") != QNN_DRUNET_ID) {
            throw ModelValidationException("QNN 清单格式或模型标识不受支持")
        }
        val arr = json.optJSONArray("arches")
            ?: throw ModelValidationException("QNN 清单缺少 arches 列表")
        if (arr.length() == 0 || arr.length() > QNN_SUPPORTED_ARCHES.size) {
            throw ModelValidationException("QNN 清单 arches 数量异常")
        }
        val arches = mutableSetOf<Int>()
        for (i in 0 until arr.length()) {
            val a = arr.optInt(i, -1)
            if (a !in QNN_SUPPORTED_ARCHES) throw ModelValidationException("QNN 清单包含不支持的代际：$a")
            arches += a
        }
        if ("libQnnHtp.so" !in present || "libQnnSystem.so" !in present) {
            throw ModelValidationException("QNN 压缩包缺少公共运行库 libQnnHtp.so / libQnnSystem.so")
        }
        for (arch in arches) {
            val needed = listOf(
                "drunet_rgb_512.fp16.v${arch}.qnnctx",
                "libQnnHtpV${arch}Stub.so",
                "libQnnHtpV${arch}Skel.so",
            )
            val missing = needed.filter { it !in present }
            if (missing.isNotEmpty()) {
                throw ModelValidationException("QNN 包缺少 V$arch 配套文件：${missing.joinToString("、")}")
            }
        }
        return QNN_DRUNET_ID
    }

    private fun resolveSafeChild(rootDir: File, childName: String): File? {
        if (childName.isBlank() || childName.contains('/') || childName.contains('\\') || childName == "..") {
            return null
        }
        val rootCanonical = rootDir.canonicalPath
        val target = File(rootDir, childName)
        val targetCanonical = target.canonicalPath
        return if (targetCanonical.startsWith(rootCanonical + File.separator)) target else null
    }

    private fun commitAtomic(tmpFile: File, destFile: File) {
        if (destFile.exists() && !destFile.delete()) {
            throw IOException("无法替换已有模型文件：${destFile.name}")
        }
        if (!tmpFile.renameTo(destFile)) {
            copyFileBounded(tmpFile, destFile, MAX_MODEL_BYTES)
            tmpFile.delete()
        }
    }

    private fun copyStreamBounded(input: InputStream, dst: File, maxBytes: Long): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        FileOutputStream(dst).use { out ->
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw ModelValidationException("模型文件超过 512 MB 安全上限")
                }
                out.write(buf, 0, read)
            }
            out.flush()
        }
        return total
    }

    private fun copyFileBounded(src: File, dst: File, maxBytes: Long): Long {
        if (src.length() > maxBytes) {
            throw ModelValidationException("模型文件超过 512 MB 安全上限")
        }
        FileInputStream(src).use { input ->
            return copyStreamBounded(input, dst, maxBytes)
        }
    }

    private fun hasAsset(context: Context, assetName: String): Boolean =
        runCatching {
            context.assets.open(assetName).use { true }
        }.getOrDefault(false)

    private fun assetLength(context: Context, assetName: String): Long? =
        runCatching {
            context.assets.openFd(assetName).use { it.length }
        }.getOrElse {
            runCatching {
                context.assets.open(assetName).use { it.available().toLong().takeIf { len -> len > 0L } }
            }.getOrNull()
        }

    private fun resolveUriDisplayName(context: Context, uri: Uri): String? {
        if (uri.scheme == "file") {
            return uri.path?.let { File(it).name }
        }
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return cursor.getString(idx)
                }
            }
        }
        return uri.lastPathSegment
    }

    private fun guessDownloadName(url: URL, targetSpec: ModelSpec?): String {
        val raw = url.path.substringAfterLast('/').trim()
        val lower = raw.lowercase()
        return when {
            lower.endsWith(".zip") || lower.endsWith(".onnx") -> raw
            targetSpec != null -> targetSpec.file
            else -> "model.onnx"
        }
    }

    private fun invalidImport(
        userMessage: String,
        detail: String,
        cause: Throwable? = null,
    ): StageResult<List<String>> {
        val item = ExperimentalDiagnostic.emit(
            ExperimentalDiagnosticItem(
                code = DiagnosticCodes.MODEL_IMPORT_INVALID,
                stage = STAGE_NAME,
                severity = DiagnosticSeverity.ERROR,
                userMessage = userMessage,
                detail = detail,
            ),
            cause = cause,
        )
        return StageResult(emptyList(), listOf(item))
    }

    private class ModelValidationException(message: String, cause: Throwable? = null) : Exception(message, cause) {
        val userMessage: String get() = message ?: "模型校验失败"
    }
}
