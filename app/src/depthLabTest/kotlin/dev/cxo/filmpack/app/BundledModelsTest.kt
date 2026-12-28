package dev.cxo.filmpack.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.test.InstrumentationTestCase
import android.util.Log
import dev.cxo.filmpack.app.models.ModelStore
import dev.cxo.filmpack.app.models.ResolvedModel
import java.nio.FloatBuffer

@Suppress("DEPRECATION")
class BundledModelsTest : InstrumentationTestCase() {
    fun testAllBundledModelsRunOffline() {
        val context = instrumentation.targetContext
        val env = OrtEnvironment.getEnvironment()
        assertEquals(9, ModelStore.catalog.size)
        val bundled = ModelStore.catalog.filter { spec ->
            val name = spec.bundledAssetName ?: return@filter false
            runCatching { context.assets.open(name).close() }.isSuccess
        }
        // NAFNet is never bundled (offline package nafnet_rgb_512.zip). DRUNet is
        // bundled by default (-PcxoBundleDenoise=drunet) and omitted by
        // -PcxoBundleDenoise=none, where it also ships as drunet_rgb_512.zip.
        val expectedMissing = buildList {
            if (!BuildConfig.BUNDLED_DENOISE_MODELS.contains("drunet")) add("drunet_rgb_512")
            add("nafnet_rgb_512")
        }
        assertEquals(
            expectedMissing,
            ModelStore.catalog.map { it.id } - bundled.map { it.id }.toSet(),
        )
        for (spec in bundled) {
            val asset = ResolvedModel.BundledAsset(requireNotNull(spec.bundledAssetName))
            val path = ModelStore.modelFile(context, asset)
            val start = android.os.SystemClock.elapsedRealtime()
            OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(4)
                env.createSession(path.absolutePath, options).use { session ->
                    val input = session.inputInfo.entries.single()
                    val shape = (input.value.info as TensorInfo).shape.copyOf()
                    shape[0] = 1
                    for (i in 1 until shape.size) if (shape[i] <= 0) shape[i] = 224
                    val pixels = FloatArray(shape.reduce(Long::times).toInt()) { (it % 251) / 250f }
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(pixels), shape).use { tensor ->
                        session.run(mapOf(input.key to tensor)).use { result ->
                            val output = result[0] as OnnxTensor
                            val values = output.floatBuffer
                            val expected = when (spec.kind) {
                                "depth" -> 224 * 224
                                "body_pose" -> 17 * 3
                                "face_landmarks" -> 468 * 3
                                "person_seg" -> 512 * 512
                                "face_parsing" -> 19 * 512 * 512
                                // The bundled super-res model is the 4x PurePhoto-SPAN, whose
                                // output follows its input size (e.g. 224 -> 896), unlike the
                                // retired fixed-1024 sr_x2_512. Assert the shape it actually ran.
                                "super_res" -> {
                                    val shape = output.info.shape
                                    (shape[1] * shape[2] * shape[3]).toInt()
                                }
                                else -> 3 * 512 * 512
                            }
                            assertEquals(spec.id, expected, values.remaining())
                            while (values.hasRemaining()) check(values.get().isFinite()) { spec.id }
                            Log.i("CXOModels", "${spec.id} ${output.info.shape.contentToString()} ${android.os.SystemClock.elapsedRealtime() - start}ms")
                        }
                    }
                }
            }
        }
    }
}
