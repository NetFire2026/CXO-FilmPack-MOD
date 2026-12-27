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
        for (spec in ModelStore.catalog) {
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
                                "super_res" -> 3 * 1024 * 1024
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
