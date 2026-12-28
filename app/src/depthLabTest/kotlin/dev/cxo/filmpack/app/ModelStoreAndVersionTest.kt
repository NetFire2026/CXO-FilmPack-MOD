package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import android.util.Log
import dev.cxo.filmpack.app.denoise.DenoiseEngine
import dev.cxo.filmpack.app.models.ModelSource
import dev.cxo.filmpack.app.models.ModelStore
import dev.cxo.filmpack.app.models.ResolvedModel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CancellationException as JavaCancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException as CoroutineCancellationException

@Suppress("DEPRECATION")
class ModelStoreAndVersionTest : InstrumentationTestCase() {

    fun testExperimentalVersionAndContractDefaults() {
        check(BuildConfig.VERSION_NAME == "2.0.0") {
            "Expected performance depthLab versionName 2.0.0, got ${BuildConfig.VERSION_NAME}"
        }
        check(BuildConfig.VERSION_CODE == 41) {
            "Expected performance depthLab versionCode 41, got ${BuildConfig.VERSION_CODE}"
        }
        check(ExperimentalLab.isAvailable) { "Expected ExperimentalLab.isAvailable == true in depthLab" }

        val portrait = PortraitConfig()
        check(!portrait.enabled)
        check(portrait.smoothMode == PortraitSmoothMode.NEUTRAL_GRAY)
        check(portrait.texture == 65)
        check(!portrait.isActive)
        check(!portrait.hasChanges())

        val keyBase = portrait.geometryKey(1080, 1440, PerspectiveConfig())
        val keyAfterSkin = portrait.copy(enabled = true, smooth = 80, skinTone = 20)
            .geometryKey(1080, 1440, PerspectiveConfig())
        check(keyBase == keyAfterSkin) { "Pixel-only portrait edits must not invalidate geometryKey" }

        val keyAfterCrop = portrait.geometryKey(1080, 1440, PerspectiveConfig(zoom = 1.5f))
        check(keyBase != keyAfterCrop) { "Perspective change must invalidate geometryKey" }

        val persp = PerspectiveConfig()
        check(persp.mode == PerspectiveMode.OFF)
        check(persp.strength == 85)
        check(persp.autoCrop)
        check(persp.aspect == PerspectiveAspect.FREE)
        check(!persp.isActive)
        check(PerspectiveAspect.entries.size == 12)

        val denoise = DenoiseConfig()
        check(!denoise.enabled)
        check(denoise.model == DenoiseModel.DRUNET)
        check(denoise.lumaStrength == 0.35f)
        check(denoise.chromaStrength == 0.85f)
        check(!denoise.isActive(isCameraBayerRaw = false, interactive = false))
        check(denoise.copy(enabled = true).isActive(isCameraBayerRaw = true, interactive = false))
        check(!denoise.copy(enabled = true).isActive(isCameraBayerRaw = true, interactive = true))

        val sr = SuperResConfig()
        check(!sr.enabled)
        check(sr.detail == 0.75f)
        check(WatermarkStyle.entries.size == 7)
    }

    fun testLinearFrameDirectAndMappedLifecycle() {
        val context = instrumentation.targetContext
        val tempRoot = File(context.cacheDir, "linear-frame-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            // 1. Small direct-buffer frame (< threshold)
            ExperimentalLinearFrame(16, 12, channels = 3, cacheDir = tempRoot).use { small ->
                check(!small.isFileBacked)
                small.setPixel(3, 4, 0.25f, 0.5f, 1.25f)
                val px = FloatArray(3)
                small.getPixel(3, 4, px)
                check(px[0] == 0.25f && px[1] == 0.5f && px[2] == 1.25f)
                check(small.maxFiniteValue() == 1.25f)

                val tile = FloatArray(4 * 4 * 3)
                small.readTile(-1, -1, 4, 4, tile)
                check(tile.size == 48)
            }

            // 2. Threshold-triggered mapped unlinked temp file in cacheDir
            lateinit var closedMapped: ExperimentalLinearFrame
            ExperimentalLinearFrame(
                width = 32,
                height = 32,
                channels = 3,
                cacheDir = tempRoot,
                mmapThresholdBytes = 1024L,
            ).use { mapped ->
                closedMapped = mapped
                check(mapped.isFileBacked)
                val path = requireNotNull(mapped.backedFilePath)
                check(File(path).parentFile?.canonicalPath == tempRoot.canonicalPath)
                check(mapped.unlinkedOnCreate)
                check(!File(path).exists()) { "Unlinked mmap file should not remain visible in cacheDir" }

                val row = FloatArray(32 * 3) { (it % 7) * 0.1f }
                mapped.writeRow(17, row)
                val readBack = FloatArray(32 * 3)
                mapped.readRow(17, readBack)
                check(row.contentEquals(readBack))
            }
            check(closedMapped.isClosed)
            var threwAfterClose = false
            try {
                closedMapped.readRow(0, FloatArray(32 * 3))
            } catch (_: IllegalStateException) {
                threwAfterClose = true
            }
            check(threwAfterClose) { "Accessing closed ExperimentalLinearFrame must throw" }

            // 3. Default 64 MiB threshold check (2400x2400x3x4 = 69,120,000 bytes >= 64 MiB)
            ExperimentalLinearFrame(2400, 2400, channels = 3, cacheDir = tempRoot).use { big ->
                check(big.byteSize >= ExperimentalLinearFrame.DEFAULT_MMAP_THRESHOLD_BYTES)
                check(big.isFileBacked)
                big.setPixel(0, 0, 0.1f, 0.2f, 0.3f)
                big.setPixel(2399, 2399, 0.7f, 0.8f, 0.9f)
                val px = FloatArray(3)
                big.getPixel(2399, 2399, px)
                check(px[0] == 0.7f && px[1] == 0.8f && px[2] == 0.9f)
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    fun testDiagnosticCancellationRethrowAndFallback() {
        val localCollector = DiagnosticCollector()

        var coroutineCancelled = false
        try {
            ExperimentalDiagnostic.guardStage(
                stage = "portrait",
                code = DiagnosticCodes.GPU_COMPUTE_FAILED,
                userMessage = "should not emit",
                collector = localCollector,
                fallback = { "fallback" },
            ) {
                throw CoroutineCancellationException("coroutine cancelled")
            }
        } catch (_: CoroutineCancellationException) {
            coroutineCancelled = true
        }
        check(coroutineCancelled) { "Coroutine CancellationException must always be rethrown" }

        var javaCancelled = false
        try {
            ExperimentalDiagnostic.guardStageResult(
                stage = "bokeh",
                code = DiagnosticCodes.GPU_COMPUTE_FAILED,
                userMessage = "should not emit",
                collector = localCollector,
                fallback = { "fallback" },
            ) {
                throw JavaCancellationException("worker cancelled")
            }
        } catch (_: JavaCancellationException) {
            javaCancelled = true
        }
        check(javaCancelled) { "java.util.concurrent.CancellationException must always be rethrown" }
        check(localCollector.snapshot().isEmpty()) { "Cancellation must not record diagnostics" }

        val guarded = ExperimentalDiagnostic.guardStage(
            stage = "super_res",
            code = DiagnosticCodes.SUPERRES_MODEL_MISSING,
            userMessage = "未安装超分模型，已回退 Lanczos-3",
            severity = DiagnosticSeverity.WARNING,
            collector = localCollector,
            fallback = { "lanczos3" },
        ) {
            error("sr_x2_512.onnx missing")
        }
        check(guarded.value == "lanczos3")
        check(guarded.diagnostics.size == 1)
        check(guarded.diagnostics.single().code == DiagnosticCodes.SUPERRES_MODEL_MISSING)
        check(localCollector.drain().size == 1)
        check(localCollector.snapshot().isEmpty())
    }

    fun testModelStoreInventoryZipSlipCorruptAndRealOrtValidation() {
        val context = instrumentation.targetContext
        val inventory = ModelStore.inventory(context)
        val expectedIds = listOf(
            "proxy_depth",
            "face_landmarks",
            "body_pose",
            "person_seg",
            "face_parsing_512",
            "skin_retouch_512",
            "purephoto_span_x4",
            "drunet_rgb_512",
            "nafnet_rgb_512",
        )
        check(inventory.map { it.spec.id } == expectedIds)
        val proxyEntry = inventory.first { it.spec.id == "proxy_depth" }
        check(proxyEntry.source.isInstalled)

        val isolatedModelsDir = File(context.cacheDir, "models-test-${System.nanoTime()}").apply { mkdirs() }
        val evilTarget = File(isolatedModelsDir.parentFile, "evil.onnx")
        evilTarget.delete()
        try {
            // 1. Zip-Slip attack rejection
            val zipSlipBytes = ByteArrayOutputStream().apply {
                ZipOutputStream(this).use { zos ->
                    zos.putNextEntry(ZipEntry("../../evil.onnx"))
                    zos.write("malicious".toByteArray())
                    zos.closeEntry()
                }
            }.toByteArray()

            val zipSlipResult = ModelStore.importFromStream(
                context = context,
                inputStream = ByteArrayInputStream(zipSlipBytes),
                sourceName = "attack.zip",
                modelsDirOverride = isolatedModelsDir,
            )
            check(zipSlipResult.value.isEmpty()) { "Zip-Slip archive must be rejected" }
            check(zipSlipResult.diagnostics.any { it.code == DiagnosticCodes.MODEL_IMPORT_INVALID })
            check(!evilTarget.exists()) { "Zip-Slip must never write outside modelsDir" }
            check(isolatedModelsDir.listFiles().orEmpty().isEmpty()) { "No temp files may remain after Zip-Slip" }

            // 2. Corrupt ONNX rejection using real ORT createSession validation
            val corruptBytes = "not-a-valid-onnx-protobuf".toByteArray()
            val corruptResult = ModelStore.importFromStream(
                context = context,
                inputStream = ByteArrayInputStream(corruptBytes),
                sourceName = "drunet_rgb_512.onnx",
                modelsDirOverride = isolatedModelsDir,
            )
            check(corruptResult.value.isEmpty()) { "Corrupt ONNX bytes must be rejected by ORT" }
            check(corruptResult.diagnostics.any { it.code == DiagnosticCodes.MODEL_IMPORT_INVALID })
            check(isolatedModelsDir.listFiles().orEmpty().isEmpty()) {
                "Corrupt .tmp files must be deleted cleanly, found: ${isolatedModelsDir.listFiles()?.map { it.name }}"
            }

            // 3. Invalid URL scheme rejection (no hardcoded URLs)
            val badUrlResult = ModelStore.downloadFromUrl(context, "file:///data/local/tmp/proxy.onnx")
            check(badUrlResult.value.isEmpty())
            check(badUrlResult.diagnostics.any { it.code == DiagnosticCodes.MODEL_IMPORT_INVALID })

            // 4. Real ORT validation commit + delete using bundled proxy.onnx bytes
            val proxySpec = requireNotNull(ModelStore.specForId("proxy_depth"))
            val importRealResult = context.assets.open("proxy.onnx").use { assetStream ->
                ModelStore.importFromStream(
                    context = context,
                    inputStream = assetStream,
                    sourceName = "proxy.onnx",
                    targetSpec = proxySpec,
                )
            }
            check(importRealResult.value == listOf("proxy.onnx")) {
                "Expected real ORT validation to accept proxy.onnx, got diagnostics: ${importRealResult.diagnostics}"
            }
            val afterImport = ModelStore.inventory(context).first { it.spec.id == "proxy_depth" }
            check(afterImport.source == ModelSource.EXTERNAL)
            check((afterImport.sizeBytes ?: 0L) > 1_000_000L)

            val deleted = ModelStore.deleteExternalModel(context, proxySpec)
            check(deleted.value)
            val afterDelete = ModelStore.inventory(context).first { it.spec.id == "proxy_depth" }
            check(afterDelete.source == ModelSource.BUNDLED)

            // 5. Offline package import: zip carrying an ONNX plus ncnn param/bin sidecars
            //    (NAFNet is no longer bundled and ships this way). The onnxValidator is
            //    injected so the test can use tiny placeholder payloads.
            val nafnetSpec = requireNotNull(ModelStore.specForId("nafnet_rgb_512"))
            val acceptAll: (File) -> Unit = {}
            val nafnetZip = ByteArrayOutputStream().apply {
                ZipOutputStream(this).use { zos ->
                    zos.putNextEntry(ZipEntry("nafnet_rgb_512.onnx"))
                    zos.write("onnx-placeholder".toByteArray())
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("nafnet_rgb_512.ncnn.param"))
                    zos.write("7767517\n2 1\nInput in 0 1 in 0=1\n".toByteArray())
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("nafnet_rgb_512.ncnn.bin"))
                    zos.write(ByteArray(64) { 7 })
                    zos.closeEntry()
                }
            }.toByteArray()
            val pkgResult = ModelStore.importFromStream(
                context = context,
                inputStream = ByteArrayInputStream(nafnetZip),
                sourceName = "nafnet_rgb_512.zip",
                targetSpec = nafnetSpec,
                modelsDirOverride = isolatedModelsDir,
                onnxValidator = acceptAll,
            )
            check(pkgResult.value == listOf(
                "nafnet_rgb_512.onnx",
                "nafnet_rgb_512.ncnn.param",
                "nafnet_rgb_512.ncnn.bin",
            )) { "Offline package import failed: ${pkgResult.diagnostics}" }
            val sidecarParam = File(isolatedModelsDir, "nafnet_rgb_512.ncnn.param")
            val sidecarBin = File(isolatedModelsDir, "nafnet_rgb_512.ncnn.bin")
            check(sidecarParam.isFile && sidecarParam.length() > 0L) { "ncnn param not committed" }
            check(sidecarBin.isFile && sidecarBin.length() == 64L) { "ncnn bin not committed" }

            // 5b. Missing companion bin must be rejected without leaving any files behind
            isolatedModelsDir.listFiles().orEmpty().forEach { it.delete() }
            val missingBinZip = ByteArrayOutputStream().apply {
                ZipOutputStream(this).use { zos ->
                    zos.putNextEntry(ZipEntry("nafnet_rgb_512.onnx"))
                    zos.write("onnx-placeholder".toByteArray())
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("nafnet_rgb_512.ncnn.param"))
                    zos.write("7767517\n2 1\n".toByteArray())
                    zos.closeEntry()
                }
            }.toByteArray()
            val missingBin = ModelStore.importFromStream(
                context = context,
                inputStream = ByteArrayInputStream(missingBinZip),
                sourceName = "nafnet_rgb_512.zip",
                modelsDirOverride = isolatedModelsDir,
                onnxValidator = acceptAll,
            )
            check(missingBin.value.isEmpty()) { "Zip without .ncnn.bin must be rejected" }
            check(missingBin.diagnostics.any { it.code == DiagnosticCodes.MODEL_IMPORT_INVALID })
            check(isolatedModelsDir.listFiles().orEmpty().isEmpty()) {
                "Rejected package must not leave files behind, found: ${isolatedModelsDir.listFiles()?.map { it.name }}"
            }

            // 5c. Bad ncnn param magic must be rejected
            val badMagicZip = ByteArrayOutputStream().apply {
                ZipOutputStream(this).use { zos ->
                    zos.putNextEntry(ZipEntry("nafnet_rgb_512.onnx"))
                    zos.write("onnx-placeholder".toByteArray())
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("nafnet_rgb_512.ncnn.param"))
                    zos.write("not-ncnn-param".toByteArray())
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("nafnet_rgb_512.ncnn.bin"))
                    zos.write(ByteArray(16))
                    zos.closeEntry()
                }
            }.toByteArray()
            val badMagic = ModelStore.importFromStream(
                context = context,
                inputStream = ByteArrayInputStream(badMagicZip),
                sourceName = "nafnet_rgb_512.zip",
                modelsDirOverride = isolatedModelsDir,
                onnxValidator = acceptAll,
            )
            check(badMagic.value.isEmpty()) { "Bad ncnn param magic must be rejected" }
            check(badMagic.diagnostics.any { it.code == DiagnosticCodes.MODEL_IMPORT_INVALID })
            check(isolatedModelsDir.listFiles().orEmpty().isEmpty()) {
                "Rejected package must not leave files behind, found: ${isolatedModelsDir.listFiles()?.map { it.name }}"
            }

            // 5d. A NAFNet package selected from the DRUNet row must be rejected instead of
            //     being committed under the wrong catalog file name with mismatched sidecars.
            val drunetSpec = requireNotNull(ModelStore.specForId("drunet_rgb_512"))
            val wrongRow = ModelStore.importFromStream(
                context = context,
                inputStream = ByteArrayInputStream(nafnetZip),
                sourceName = "nafnet_rgb_512.zip",
                targetSpec = drunetSpec,
                modelsDirOverride = isolatedModelsDir,
                onnxValidator = acceptAll,
            )
            check(wrongRow.value.isEmpty()) { "NAFNet package must not import into the DRUNet row" }
            check(wrongRow.diagnostics.any { it.code == DiagnosticCodes.MODEL_IMPORT_INVALID })
            check(isolatedModelsDir.listFiles().orEmpty().isEmpty()) {
                "Mismatched package must not leave files behind, found: ${isolatedModelsDir.listFiles()?.map { it.name }}"
            }

            // 5e. A zip carrying only ncnn sidecars (no ONNX) must be rejected: ModelStore
            //     resolves availability through the ONNX file, so it would show as 未安装.
            val sidecarOnlyZip = ByteArrayOutputStream().apply {
                ZipOutputStream(this).use { zos ->
                    zos.putNextEntry(ZipEntry("nafnet_rgb_512.ncnn.param"))
                    zos.write("7767517\n2 1\n".toByteArray())
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("nafnet_rgb_512.ncnn.bin"))
                    zos.write(ByteArray(64))
                    zos.closeEntry()
                }
            }.toByteArray()
            val sidecarOnly = ModelStore.importFromStream(
                context = context,
                inputStream = ByteArrayInputStream(sidecarOnlyZip),
                sourceName = "nafnet_rgb_512.zip",
                modelsDirOverride = isolatedModelsDir,
                onnxValidator = acceptAll,
            )
            check(sidecarOnly.value.isEmpty()) { "Zip with sidecars but no ONNX must be rejected" }
            check(sidecarOnly.diagnostics.any { it.code == DiagnosticCodes.MODEL_IMPORT_INVALID })
            check(isolatedModelsDir.listFiles().orEmpty().isEmpty()) {
                "Sidecar-only package must not leave files behind, found: ${isolatedModelsDir.listFiles()?.map { it.name }}"
            }
        } finally {
            evilTarget.delete()
            isolatedModelsDir.deleteRecursively()
        }
    }

    /**
     * End-to-end check for the optional NAFNet offline package: the zip pushed to the
     * app's external files dir is imported through the same ModelStore path as the UI
     * (real ORT validation, atomic commit) and the engine must then pick the imported
     * ncnn param/bin pair (ncnn Vulkan) instead of falling back to ORT CPU.
     * Skipped (pass) when the package was not pushed.
     */
    fun testImportedNafnetOfflinePackageRunsOnExternalNcnn() {
        val context = instrumentation.targetContext
        val pkg = File(context.getExternalFilesDir(null), "nafnet_rgb_512.zip")
        if (!pkg.isFile) {
            Log.i("CXOModels", "SKIP nafnet offline package test: ${pkg.absolutePath} missing")
            return
        }
        val spec = requireNotNull(ModelStore.specForId("nafnet_rgb_512"))
        // Start from a clean slate: remove any previously imported copy.
        runCatching { ModelStore.deleteExternalModel(context, spec) }

        val result = pkg.inputStream().use { input ->
            ModelStore.importFromStream(
                context = context,
                inputStream = input,
                sourceName = "nafnet_rgb_512.zip",
                targetSpec = spec,
            )
        }
        check(result.value == listOf(
            "nafnet_rgb_512.onnx",
            "nafnet_rgb_512.ncnn.param",
            "nafnet_rgb_512.ncnn.bin",
        )) { "Offline package import failed: ${result.diagnostics}" }
        val resolved = ModelStore.resolve(context, spec)
        check(resolved is ResolvedModel.ExternalFile) { "Expected external ONNX, got $resolved" }
        val pair = NcnnBridge.modelPair(context, "nafnet_rgb_512")
        check(pair != null) { "Imported ncnn pair was not resolved" }
        val modelsDir = ModelStore.primaryModelsDir(context).canonicalPath
        check(pair.first.canonicalPath.startsWith(modelsDir)) {
            "ncnn param must come from the imported Models dir, got ${pair.first}"
        }
        check(pair.second.canonicalPath.startsWith(modelsDir)) {
            "ncnn bin must come from the imported Models dir, got ${pair.second}"
        }
        Log.i("CXOModels", "NAFNET_PKG imported onnx=${resolved.file.length()} param=${pair.first.length()} bin=${pair.second.length()}")

        ExperimentalLinearFrame(512, 512, channels = 3, cacheDir = context.cacheDir).use { frame ->
            frame.fill(0.3f)
            val res = DenoiseEngine.apply(
                context = context,
                frame = frame,
                config = DenoiseConfig(
                    enabled = true,
                    model = DenoiseModel.NAFNET,
                    lumaStrength = 0.35f,
                    chromaStrength = 0.85f,
                ),
                isCameraBayerRaw = true,
                interactive = false,
                iso = 800f,
                cacheDir = context.cacheDir,
            )
            check(res.diagnostics.none { it.code == DiagnosticCodes.GPU_BACKEND_FALLBACK }) {
                "NAFNet fell back to ORT CPU instead of ncnn Vulkan: ${res.diagnostics}"
            }
            check(res.diagnostics.none { it.code == DiagnosticCodes.DENOISE_MODEL_MISSING }) {
                "NAFNet model not found: ${res.diagnostics}"
            }
            res.value.use { out ->
                val px = FloatArray(3)
                out.getPixel(256, 256, px)
                Log.i("CXOModels", "NAFNET_PKG denoised center=${px.contentToString()} diags=${res.diagnostics.map { it.code }}")
                check(px.all { it.isFinite() }) { "Non-finite NAFNet output: ${px.contentToString()}" }
                check(px.all { it in 0f..1.5f }) { "Unexpected NAFNet output level: ${px.contentToString()}" }
            }
        }
        // Leave the device clean; the UI import path commits the same files.
        ModelStore.deleteExternalModel(context, spec)
    }

    /**
     * End-to-end check for the optional DRUNet offline package: the zip pushed to the
     * app's external files dir is imported through the same ModelStore path as the UI
     * (real ORT validation, atomic commit) and the engine must then pick the imported
     * ncnn param/bin pair (ncnn Vulkan) instead of falling back to ORT CPU.
     * Skipped (pass) when the package was not pushed.
     */
    fun testImportedDrunetOfflinePackageRunsOnExternalNcnn() {
        val context = instrumentation.targetContext
        val pkg = File(context.getExternalFilesDir(null), "drunet_rgb_512.zip")
        if (!pkg.isFile) {
            Log.i("CXOModels", "SKIP drunet offline package test: ${pkg.absolutePath} missing")
            return
        }
        val spec = requireNotNull(ModelStore.specForId("drunet_rgb_512"))
        // Start from a clean slate: remove any previously imported copy.
        runCatching { ModelStore.deleteExternalModel(context, spec) }

        val result = pkg.inputStream().use { input ->
            ModelStore.importFromStream(
                context = context,
                inputStream = input,
                sourceName = "drunet_rgb_512.zip",
                targetSpec = spec,
            )
        }
        check(result.value == listOf(
            "drunet_rgb_512.onnx",
            "drunet_rgb_512.ncnn.param",
            "drunet_rgb_512.ncnn.bin",
        )) { "Offline package import failed: ${result.diagnostics}" }
        val resolved = ModelStore.resolve(context, spec)
        check(resolved is ResolvedModel.ExternalFile) { "Expected external ONNX, got $resolved" }
        val pair = NcnnBridge.modelPair(context, "drunet_rgb_512")
        check(pair != null) { "Imported ncnn pair was not resolved" }
        val modelsDir = ModelStore.primaryModelsDir(context).canonicalPath
        check(pair.first.canonicalPath.startsWith(modelsDir)) {
            "ncnn param must come from the imported Models dir, got ${pair.first}"
        }
        check(pair.second.canonicalPath.startsWith(modelsDir)) {
            "ncnn bin must come from the imported Models dir, got ${pair.second}"
        }
        Log.i("CXOModels", "DRUNET_PKG imported onnx=${resolved.file.length()} param=${pair.first.length()} bin=${pair.second.length()}")

        ExperimentalLinearFrame(512, 512, channels = 3, cacheDir = context.cacheDir).use { frame ->
            frame.fill(0.3f)
            val res = DenoiseEngine.apply(
                context = context,
                frame = frame,
                config = DenoiseConfig(
                    enabled = true,
                    model = DenoiseModel.DRUNET,
                    lumaStrength = 0.35f,
                    chromaStrength = 0.85f,
                ),
                isCameraBayerRaw = true,
                interactive = false,
                iso = 800f,
                cacheDir = context.cacheDir,
            )
            check(res.diagnostics.none { it.code == DiagnosticCodes.GPU_BACKEND_FALLBACK }) {
                "DRUNet fell back to ORT CPU instead of ncnn Vulkan: ${res.diagnostics}"
            }
            check(res.diagnostics.none { it.code == DiagnosticCodes.DENOISE_MODEL_MISSING }) {
                "DRUNet model not found: ${res.diagnostics}"
            }
            res.value.use { out ->
                val px = FloatArray(3)
                out.getPixel(256, 256, px)
                Log.i("CXOModels", "DRUNET_PKG denoised center=${px.contentToString()} diags=${res.diagnostics.map { it.code }}")
                check(px.all { it.isFinite() }) { "Non-finite DRUNet output: ${px.contentToString()}" }
                check(px.all { it in 0f..1.5f }) { "Unexpected DRUNet output level: ${px.contentToString()}" }
            }
        }
        // Leave the device clean; the UI import path commits the same files.
        ModelStore.deleteExternalModel(context, spec)
    }
}
