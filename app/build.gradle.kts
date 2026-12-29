import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Package only production render assets referenced by films.json. Research
// catalogs and golden fixtures stay out of the application APK.
val productFilmAssets = layout.buildDirectory.dir("generated/product-film-assets")
abstract class StageProductFilmAssets : Sync() {
    @get:OutputDirectory abstract val assetsDirectory: DirectoryProperty
}
val stageProductFilmAssets = tasks.register<StageProductFilmAssets>("stageProductFilmAssets") {
    assetsDirectory.set(productFilmAssets)
    from(project(":core").layout.projectDirectory.dir("local-data")) {
        include("shared-catalog/*.cxohsv")
        include("bw-catalog/*.cxohsv")
        include("threecurve-catalog/*.cxohsv")
        include("rgb-catalog/*.cxorgb")
        include("dynamic-direct-catalog/*.cxohsv")
        include("dynamic-provider-bw-catalog/*.cxohsv")
        include("srgb-entry-pix65.cxoentry")
        include("output-cmm/widegamut-to-srgb.lcmsbin")
        exclude("shared-catalog/ColorModeArgentiqueKodakEkta64T.cxohsv")
        into("films")
    }
    from(rootProject.layout.projectDirectory.dir("THIRD_PARTY_NOTICES")) {
        include("*.txt")
        into("licenses")
    }
    from(rootProject.layout.projectDirectory.file("release/dependency-license-review.csv")) {
        into("licenses")
    }
    from(rootProject.layout.projectDirectory.file("release/PRIVACY.md")) {
        into("legal")
    }
    from(project(":core").layout.projectDirectory.dir("local-data/grain")) {
        include("no-toning-context.cxoctx")
        into("films")
    }
    // Static camera calibration and provider resources; no captured photo bakes.
    from(project(":core").layout.projectDirectory.dir("local-data/raw-profile")) {
        include("cameras.json")
        include("s1rii-fidelity.json")
        include("s9-fidelity.json")
        include("sony-a7iv-fidelity.json")
        include("google-24122rkc7c-fidelity.json")
        include("google-generic-fidelity.json")
        include("batch-generated/cameras.json")
        include("batch-generated/profiles/*.json")
        include("batch-generated/white-balance/*.cxowb")
        into("raw")
    }
    from(project(":core").layout.projectDirectory.dir("local-data/raw-wb")) {
        include("s1rii-grid.golden")
        include("s9-grid.cxowb")
        include("sony-a7iv-grid.cxowb")
        include("google-24122rkc7c-grid.cxowb")
        include("google-generic-grid.cxowb")
        into("raw")
    }
    from(project(":core").layout.projectDirectory.dir("local-data/raw-films")) {
        include("curves/*.bin")
        into("raw-films")
    }
    from(project(":core").layout.projectDirectory.dir("local-data/raw-negative-providers")) {
        include("catalog.cxornp")
        into("raw-negative-providers")
    }
    from(project(":core").layout.projectDirectory.dir("local-data/raw-static-providers")) {
        include("catalog.cxornp")
        into("raw-static-providers")
    }
    from(project(":core").layout.projectDirectory.dir("local-data/raw-special-providers")) {
        include("catalog.cxornp")
        into("raw-special-providers")
    }
    from(project(":core").layout.projectDirectory.dir("local-data/raw-camera-bw")) {
        include("catalog.json")
        include("curves/*.bin")
        into("raw-camera-bw")
    }
    into(assetsDirectory)
}

// Stage the canonical verified resource pack once into generated APK assets.
val bundledGrainAssets = layout.buildDirectory.dir("generated/bundled-grain-assets")
abstract class StageBundledGrainAsset : Sync() {
    @get:OutputDirectory abstract val assetsDirectory: DirectoryProperty
}
// The app verifies the bundled pack at runtime against GrainPackStore.PACK_BYTES
// and PACK_SHA256. Shipping different bytes of the same length builds fine and
// only fails after install with "内置颗粒尚未就绪", so gate the build instead.
// Keep these two constants in sync with GrainPackStore.kt.
val canonicalGrainBytes = 129_743_465L
val canonicalGrainSha256 = "4772ae8a5ba44192595b8f9b87c5fc8e7ad949cb14882046517cff0d0d14e21e"
val stageBundledGrainAsset = tasks.register<StageBundledGrainAsset>("stageBundledGrainAsset") {
    assetsDirectory.set(bundledGrainAssets)
    from(rootProject.layout.projectDirectory.file("releases/native-grain8-v1.cxograinpack"))
    into(assetsDirectory)
    doFirst {
        val pack = rootProject.file("releases/native-grain8-v1.cxograinpack")
        check(pack.isFile) { "Missing canonical bundled grain pack: ${pack.path}" }
        check(pack.length() == canonicalGrainBytes) {
            "Bundled grain pack is ${pack.length()} bytes but the app expects $canonicalGrainBytes"
        }
        val digest = MessageDigest.getInstance("SHA-256")
        pack.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                digest.update(buffer, 0, count)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        check(actual == canonicalGrainSha256) {
            "Bundled grain pack hash mismatch.\n" +
                "  expected: $canonicalGrainSha256\n" +
                "  actual  : $actual\n" +
                "The runtime rejects this pack (GrainPackStore), so the built APK would show " +
                "\"内置颗粒尚未就绪\". Use the pack shipped in the official release APK."
        }
    }
}

// 本地签名材料（.cxo-release-signing.properties + keystore）不入版本库。
// 没有它也能构建，但产物是未签名包，装不上。
//
// C-25: passwords may also come from the environment or from
// ~/.gradle/gradle.properties instead of sitting in the project directory.
// Precedence (highest first):
//   1. environment: CXO_SIGNING_STORE_FILE, CXO_SIGNING_STORE_PASSWORD,
//                   CXO_SIGNING_KEY_ALIAS, CXO_SIGNING_KEY_PASSWORD
//   2. Gradle properties: cxoSigning.storeFile, cxoSigning.storePassword,
//                         cxoSigning.keyAlias, cxoSigning.keyPassword
//                         (e.g. in ~/.gradle/gradle.properties)
//   3. legacy .cxo-release-signing.properties next to the project
val publicSigningEnv = mapOf(
    "storeFile" to "CXO_SIGNING_STORE_FILE",
    "storePassword" to "CXO_SIGNING_STORE_PASSWORD",
    "keyAlias" to "CXO_SIGNING_KEY_ALIAS",
    "keyPassword" to "CXO_SIGNING_KEY_PASSWORD",
)
val publicSigningFile = rootProject.file(".cxo-release-signing.properties")
val publicSigningLegacy = Properties().apply {
    if (publicSigningFile.isFile) publicSigningFile.inputStream().use(::load)
}
fun signingValue(key: String): String? =
    publicSigningEnv[key]?.let { name ->
        providers.environmentVariable(name).orNull
            ?: providers.gradleProperty("cxoSigning.$key").orNull
    }?.takeIf { it.isNotBlank() }
        ?: publicSigningLegacy.getProperty(key)?.takeIf { it.isNotBlank() }
val publicSigningStore = signingValue("storeFile")?.let(rootProject::file)
val publicSigningStorePassword = signingValue("storePassword")
val publicSigningKeyAlias = signingValue("keyAlias")
val publicSigningKeyPassword = signingValue("keyPassword")
val publicSigningReady = publicSigningStore != null && publicSigningStorePassword != null &&
    publicSigningKeyAlias != null && publicSigningKeyPassword != null

val depthLab = providers.gradleProperty("cxoDepthLab").orNull?.let { file(it) }
val stableDepth = depthLab ?: gradle.gradleUserHomeDir.resolve("cxo-depth")
// Which AI denoise model ships inside the APK. `drunet` (default) bundles DRUNet RGB 512
// so AI 降噪 works out of the box; `none` keeps both denoise models out of the APK
// (drunet_rgb_512.zip / nafnet_rgb_512.zip import through AI 模型管理). NAFNet is never
// bundled: it is slower with the safety gate on and always ships as an offline package.
val bundledDenoiseModels: List<String> = when (
    val value = providers.gradleProperty("cxoBundleDenoise").orElse("drunet").get().lowercase()
) {
    "drunet" -> listOf("drunet_rgb_512")
    "none" -> emptyList()
    else -> error("Unsupported cxoBundleDenoise=$value (expected 'drunet' or 'none')")
}

// QNN HTP generations bundled in this APK, tracked per model:
//  - Super-res (`purephoto_span_x4`): contexts are tiny (~4.5 MB each), so all four
//    generations ship by default (V73 SM8550 / V75 SM8650 / V79 SM8750 / V81 SM8850).
//  - DRUNet denoise: ~69 MB per context, so only V79 is bundled when DRUNet itself is
//    bundled; other generations come from the QNN offline zips.
// `-PcxoQnnArches=73,75` (legacy) overrides both lists; `none` bundles no QNN
// context/runtime at all (denoise QNN then comes from imported QNN zips).
fun parseQnnArches(raw: String, property: String): List<Int> = raw
    .trim().lowercase()
    .let { value ->
        if (value == "none" || value.isEmpty()) {
            emptyList()
        } else {
            value.split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { it.toIntOrNull() ?: error("Invalid $property entry: $it") }
                .also { list ->
                    list.forEach { arch ->
                        require(arch in setOf(73, 75, 79, 81)) { "Unsupported $property arch: $arch" }
                    }
                }
                .distinct()
        }
    }
val qnnArchesOverride: String? = providers.gradleProperty("cxoQnnArches").orNull
val qnnSrArches: List<Int> = parseQnnArches(
    qnnArchesOverride ?: providers.gradleProperty("cxoQnnSrArches").orElse("73,75,79,81").get(),
    "cxoQnnSrArches",
)
val qnnDenoiseArches: List<Int> = parseQnnArches(
    qnnArchesOverride ?: providers.gradleProperty("cxoQnnDenoiseArches").orElse("79").get(),
    "cxoQnnDenoiseArches",
)
val qnnArches: List<Int> = (qnnSrArches + qnnDenoiseArches).distinct().sorted()
val qnnArchesBuildConfig = qnnArches.joinToString(",")
val qnnSrArchesBuildConfig = qnnSrArches.joinToString(",")
val qnnDenoiseArchesBuildConfig = qnnDenoiseArches.joinToString(",")
fun qnnContextSuffix(arch: Int): String = if (arch == 79) "sm8750" else "v$arch"

android {
    namespace = "dev.cxo.filmpack.app"
    androidResources.noCompress += "onnx"
    androidResources.noCompress += "qnnctx"
    buildFeatures { compose = true; aidl = true; buildConfig = true }
    compileSdk = 37
    ndkVersion = "30.0.16248370"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    defaultConfig {
        // Side-by-side comparison build: distinct applicationId from the
        // upstream release ("dev.cxo.filmpack.app") so both can coexist on one
        // device. The namespace (and thus JNI symbol binding) stays unchanged.
        // -Pcxo.debugId builds a standalone debuggable copy that coexists with
        // the release identity instead of colliding with its signing key.
        applicationId = if (providers.gradleProperty("cxo.debugId").orElse("false").get() == "true")
            "dev.cxo.filmpack.dbg" else "dev.cxo.filmpack.mod"
        buildConfigField("boolean", "EXPERIMENTAL_GPU_OUTPUT", "false")
        buildConfigField(
            "String",
            "BUNDLED_DENOISE_MODELS",
            "\"${bundledDenoiseModels.joinToString(",")}\"",
        )
        buildConfigField("String", "QNN_HTP_ARCHES", "\"$qnnArchesBuildConfig\"")
        buildConfigField("String", "QNN_SR_ARCHES", "\"$qnnSrArchesBuildConfig\"")
        buildConfigField("String", "QNN_DENOISE_ARCHES", "\"$qnnDenoiseArchesBuildConfig\"")
        minSdk = 26
        targetSdk = 37
        versionCode = 41
        versionName = "2.0.0"
        // Release packaging ships arm64-v8a only (the ncnn Vulkan runtime is already
        // arm64-v8a only; dropping the other three ABIs saves ~86 MB of native libs).
        ndk { abiFilters += listOf("arm64-v8a") }
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_static" } }
        testInstrumentationRunner = "android.test.InstrumentationTestRunner"
    }

    signingConfigs {
        // Single long-term release identity shared by the public-beta and the
        // closed-group stable build. Preview keeps the debug key so existing
        // test installs stay upgrade-compatible until the one-time migration.
        create("cxoRelease") {
            // v2 covers API 26+; v3 adds the key-rotation lineage record so a
            // future key change can still be delivered as an in-place update.
            enableV2Signing = true
            enableV3Signing = true
            if (publicSigningReady) {
                storeFile = publicSigningStore
                storePassword = publicSigningStorePassword
                keyAlias = publicSigningKeyAlias
                keyPassword = publicSigningKeyPassword
            }
        }
    }

    buildTypes {
        // 唯一的正式分发线：发布级运行 + 长期密钥。日常开发与发版都走这里。
        create("stable") {
            initWith(getByName("release"))
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            matchingFallbacks += "release"
            signingConfig = signingConfigs.getByName("cxoRelease")
        }
        // 性能测量线：与 stable 同样的非 debuggable 运行模式，但沿用 debug
        // 签名，可直接覆盖安装到已装调试包的设备上做真机耗时对比。
        create("perf") {
            initWith(getByName("release"))
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            matchingFallbacks += "release"
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    testBuildType = providers.gradleProperty("cxoTestBuildType").orElse("debug").get()

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    useLibrary("android.test.runner")
    useLibrary("android.test.base")
    useLibrary("android.test.mock")
}

androidComponents.onVariants { variant ->
    if (variant.buildType == "stable" || variant.buildType == "perf") {
        variant.outputs.forEach { output ->
            output.versionCode.set(41)
            output.versionName.set("2.0.0")
        }
    }
    variant.sources.assets?.addGeneratedSourceDirectory(stageProductFilmAssets) { it.assetsDirectory }
    variant.sources.assets?.addGeneratedSourceDirectory(stageBundledGrainAsset) { it.assetsDirectory }
}

dependencies {
    implementation(project(":glass-catalog"))
    implementation(project(":core"))
    implementation(project(":android-adapter"))
    testImplementation("junit:junit:4.13.2")
}

// Stable and perf always ship the depth pipeline (bokeh/portrait/composition/AI).
// Debug can too when -PcxoDepthLab=<models dir> is supplied; otherwise it compiles
// the noDepth stubs so everyday debug builds stay fast.
for (type in listOf("debug", "stable", "perf")) {
    val source = android.sourceSets.getByName(type)
    val inputsDir = when (type) {
        "debug" -> depthLab
        else -> stableDepth
    }
    if (inputsDir == null) {
        source.kotlin.srcDir("src/noDepth/kotlin")
        continue
    }
    source.kotlin.srcDirs("src/depthLab/kotlin", "src/depthCommon/kotlin")
    // AI denoise packaging is controlled by -PcxoBundleDenoise: `drunet` (default) bundles
    // DRUNet RGB 512 (onnx + ncnn param/bin), `none` bundles neither denoise model. NAFNet
    // is never bundled and always ships as nafnet_rgb_512.zip (import via AI 模型管理);
    // `packageOfflineModels` builds both offline zips. The 7 base models cover
    // depth/face/segmentation/super-res.
    val models = (
        listOf(
            "proxy", "body_pose", "person_seg", "face_landmarks", "face_parsing_512",
            "skin_retouch_512", "purephoto_span_x4",
        ) + bundledDenoiseModels
    ).map { inputsDir.resolve("$it.onnx") }
    val ncnnRequired = (listOf("purephoto_span_x4") + bundledDenoiseModels)
        .flatMap { base -> listOf("$base.ncnn.param", "$base.ncnn.bin") }
        .map { inputsDir.resolve(it) }
    // Do not let `exists()` silently drop GPU assets: without them both AI engines
    // fall back to ONNX Runtime CPU (several times slower on 24MP exports).
    val ncnnModels = ncnnRequired.filter { it.exists() }
    // QNN HTP NPU context + runtime libs for the selected generations: super-res
    // defaults to all four (`cxoQnnSrArches=73,75,79,81`), bundled DRUNet to V79
    // (`cxoQnnDenoiseArches=79`). On non-matching SoCs DenoiseEngine and
    // PurePhotoSpanEngine fall back to ncnn Vulkan / ORT.
    val qnnDir = inputsDir.resolve("qnn")
    val qnnDenoiseContexts = if ("drunet_rgb_512" in bundledDenoiseModels) {
        qnnDenoiseArches.map { qnnDir.resolve("drunet_rgb_512.fp16.${qnnContextSuffix(it)}.qnnctx") }
    } else {
        emptyList()
    }
    val qnnSrContexts = qnnSrArches.map {
        qnnDir.resolve("purephoto_span_x4.fp16.${qnnContextSuffix(it)}.qnnctx")
    }
    val qnnContexts = qnnDenoiseContexts + qnnSrContexts
    val qnnRuntimeNames = listOf("libQnnHtp.so", "libQnnSystem.so") +
        qnnArches.flatMap { arch -> listOf("libQnnHtpV${arch}Stub.so", "libQnnHtpV${arch}Skel.so") }
    val qnnRuntimeReady = qnnRuntimeNames.all { qnnDir.resolve(it).isFile }
    val qnnBundled = qnnArches.isNotEmpty() && qnnRuntimeReady &&
        qnnSrContexts.all { it.isFile } && qnnDenoiseContexts.all { it.isFile }
    val stageDepth = tasks.register<StageProductFilmAssets>("stageDepthModelFor$type") {
        (models + ncnnModels).forEach { inputs.file(it) }
        from(models + ncnnModels)
        if (qnnBundled) {
            qnnContexts.forEach { inputs.file(it) }
            qnnRuntimeNames.forEach { inputs.file(qnnDir.resolve(it)) }
            from(qnnContexts)
            from(qnnDir) {
                include(*qnnRuntimeNames.toTypedArray())
                into("qnn-runtime")
            }
        }
        assetsDirectory.set(layout.buildDirectory.dir("depthLabAssets/$type"))
        into(assetsDirectory)
        doFirst {
            val missing = ncnnRequired.filter { !it.isFile || it.length() <= 0L }
            check(missing.isEmpty()) {
                "Missing ncnn Vulkan assets for $type in ${inputsDir.absolutePath}: " +
                    missing.joinToString { it.name } +
                    ". AI denoise/super-res would silently fall back to ORT CPU."
            }
            if (qnnBundled) {
                val missingQnn = (qnnContexts + qnnRuntimeNames.map { qnnDir.resolve(it) })
                    .filter { !it.isFile || it.length() <= 0L }
                check(missingQnn.isEmpty()) {
                    "Missing staged QNN files: ${missingQnn.joinToString { it.name }}"
                }
            }
        }
    }
    androidComponents.onVariants(androidComponents.selector().withBuildType(type)) { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(stageDepth) { it.assetsDirectory }
    }
    dependencies.add("${type}Implementation", files(inputsDir.resolve("ort.aar")))
}

// Offline packages for the AI denoise models (no longer bundled): one .zip per model
// holding the ONNX (ORT fallback + import validation) and the ncnn Vulkan assets (fast
// path) under the catalog file names, importable from AI 模型管理 → <模型> → 导入.
// Output: app/build/offline-models/drunet_rgb_512.zip and nafnet_rgb_512.zip
fun registerOfflineModelTask(taskName: String, base: String) = tasks.register<Zip>(taskName) {
    group = "distribution"
    description = "Builds $base.zip for manual import via AI 模型管理."
    from(stableDepth) {
        include("$base.onnx", "$base.ncnn.param", "$base.ncnn.bin")
    }
    archiveFileName.set("$base.zip")
    destinationDirectory.set(layout.buildDirectory.dir("offline-models"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
val packageDrunetOffline = registerOfflineModelTask("packageDrunetOffline", "drunet_rgb_512")
val packageNafnetOffline = registerOfflineModelTask("packageNafnetOffline", "nafnet_rgb_512")
tasks.register("packageOfflineModels") {
    group = "distribution"
    description = "Builds all optional denoise model packages into build/offline-models."
    dependsOn(packageDrunetOffline, packageNafnetOffline)
}

// DRUNet offline packages carrying Qualcomm QNN HTP runtime + per-generation FP16
// context binaries under qnn/, alongside ONNX + ncnn Vulkan sidecars for fallback.
// Imported on the DRUNet row via AI 模型管理; QNN is used only when the phone's HTP
// generation is covered by the package's manifest.
fun registerDrunetQnnOfflineTask(taskName: String, zipName: String, arches: List<Int>) = run {
    val qnnDir = stableDepth.resolve("qnn")
    val manifestDir = layout.buildDirectory.dir("generated/offline-qnn-manifest/${arches.joinToString("_")}")
    val manifestFile = manifestDir.map { it.file("manifest.json") }
    val manifestTask = tasks.register("generateDrunetQnnManifest${arches.joinToString("")}") {
        val out = manifestFile
        outputs.file(out)
        doLast {
            val f = out.get().asFile
            f.parentFile.mkdirs()
            f.writeText("""{"format":1,"model":"drunet_rgb_512","arches":[${arches.joinToString(",")}],"runtime":"apk"}""")
        }
    }
    tasks.register<Zip>(taskName) {
        group = "distribution"
        description = "Builds $zipName (DRUNet + ncnn + QNN HTP ${arches.joinToString(",")}; runtime libs come from the APK) into build/offline-models."
        // QNN runtime libraries (libQnnHtp*, Stub/Skel) are NOT shipped in the zip:
        // the APK bundles identical copies in assets/qnn-runtime, so QnnBridge
        // borrows them from the installed APK for the matching arch.
        val ctxFiles = arches.map { "drunet_rgb_512.fp16.v$it.qnnctx" }
        from(stableDepth) {
            include("drunet_rgb_512.onnx", "drunet_rgb_512.ncnn.param", "drunet_rgb_512.ncnn.bin")
        }
        from(qnnDir) {
            include(*ctxFiles.toTypedArray())
            into("qnn")
        }
        from(manifestDir) {
            into("qnn")
        }
        dependsOn(manifestTask)
        inputs.files(ctxFiles.map { qnnDir.resolve(it) })
        archiveFileName.set(zipName)
        destinationDirectory.set(layout.buildDirectory.dir("offline-models"))
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
        doFirst {
            val missing = (listOf("drunet_rgb_512.onnx", "drunet_rgb_512.ncnn.param", "drunet_rgb_512.ncnn.bin")
                .map { stableDepth.resolve(it) } + ctxFiles.map { qnnDir.resolve(it) })
                .filter { !it.isFile || it.length() <= 0L }
            check(missing.isEmpty()) {
                "Missing DRUNet QNN offline package inputs: ${missing.joinToString { it.absolutePath }}"
            }
        }
    }
}
val packageDrunetQnnV73V75 = registerDrunetQnnOfflineTask(
    "packageDrunetQnnV73V75", "drunet_rgb_512_qnn_v73_v75.zip", listOf(73, 75),
)
val packageDrunetQnnV79V81 = registerDrunetQnnOfflineTask(
    "packageDrunetQnnV79V81", "drunet_rgb_512_qnn_v79_v81.zip", listOf(79, 81),
)
tasks.register("packageDrunetQnnOffline") {
    group = "distribution"
    description = "Builds both QNN-enabled DRUNet offline packages (V73+V75 and V79+V81)."
    dependsOn(packageDrunetQnnV73V75, packageDrunetQnnV79V81)
}

val testAar = providers.gradleProperty("cxoDepthTestAar").orNull
if (depthLab != null && android.testBuildType == "debug") {
    android.sourceSets.getByName("androidTest").kotlin.srcDir("src/depthLabTest/kotlin")
}
if (android.testBuildType == "stable") {
    android.sourceSets.getByName("androidTest").kotlin.srcDirs("src/depthTest/kotlin", "src/depthLabTest/kotlin")
} else if (testAar != null || (depthLab != null && android.testBuildType == "perf")) {
    require(android.testBuildType == "perf")
    val tests = android.sourceSets.getByName("androidTest")
    tests.kotlin.srcDir("src/depthTest/kotlin")
    if (depthLab == null) {
        tests.kotlin.srcDir("src/depthCommon/kotlin")
        dependencies.add("androidTestImplementation", files(requireNotNull(testAar)))
    } else tests.kotlin.srcDir("src/depthLabTest/kotlin")
}
