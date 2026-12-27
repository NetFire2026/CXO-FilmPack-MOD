package dev.cxo.filmpack.app

import ai.onnxruntime.*
import ai.onnxruntime.providers.NNAPIFlags
import android.os.SystemClock.elapsedRealtime
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.models.ModelStore
import dev.cxo.filmpack.app.models.ResolvedModel
import java.nio.FloatBuffer
import java.util.EnumSet
import kotlin.math.abs

/** Opt-in device probe. NNAPI may partition the graph and leave work on ORT CPU. */
class SkinBackendProbe : InstrumentationTestCase() {
    fun testSkinProviders() {
        if ((instrumentation as android.test.InstrumentationTestRunner).arguments.getString("probeSkin") != "yes") return
        val env = OrtEnvironment.getEnvironment()
        val spec = ModelStore.catalog.single { it.id == "skin_retouch_512" }
        val file = ModelStore.modelFile(instrumentation.targetContext, ResolvedModel.BundledAsset(requireNotNull(spec.bundledAssetName)))
        val values = FloatArray(3*512*512) { (it % 251) / 250f }
        var reference: FloatArray? = null
        for (backend in listOf("cpu2","cpu4","nnapi","fp16")) {
            val start = elapsedRealtime()
            try {
                OrtSession.SessionOptions().use { opts ->
                    opts.setIntraOpNumThreads(if (backend=="cpu4") 4 else 2)
                    if (backend=="nnapi") opts.addNnapi(EnumSet.of(NNAPIFlags.CPU_DISABLED))
                    if (backend=="fp16") opts.addNnapi(EnumSet.of(NNAPIFlags.CPU_DISABLED,NNAPIFlags.USE_FP16))
                    env.createSession(file.absolutePath,opts).use { session ->
                        val info = session.inputInfo.entries.single()
                        val shape = (info.value.info as TensorInfo).shape
                        val inputShape = if (shape[1]==3L) longArrayOf(1,3,512,512) else longArrayOf(1,512,512,3)
                        val init = elapsedRealtime()-start
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(values),inputShape).use { input ->
                            for (i in 1..2) {
                                val t = elapsedRealtime()
                                val output = FloatArray(values.size)
                                session.run(mapOf(info.key to input)).use { ((it[0]) as OnnxTensor).floatBuffer.get(output) }
                                val ms = elapsedRealtime()-t
                                val ref = reference ?: output.also { reference=it }
                                var peak = 0f
                                var sum = 0.0
                                for (j in output.indices) {
                                    val delta = abs(output[j]-ref[j])
                                    peak = maxOf(peak,delta)
                                    sum += delta
                                }
                                assertTrue(peak.isFinite())
                                android.util.Log.i("CXOSkinBench","$backend init=$init run=$i ms=$ms max=$peak mean=${sum/output.size}")
                            }
                        }
                    }
                }
            } catch (e: OrtException) {
                if (backend.startsWith("cpu")) throw e
                android.util.Log.w("CXOSkinBench", "$backend unavailable: ${e.message}")
            }
        }
    }
}
