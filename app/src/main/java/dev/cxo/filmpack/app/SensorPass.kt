package dev.cxo.filmpack.app

import dev.cxo.filmpack.core.RawSensorToWorking
import java.util.concurrent.atomic.AtomicLong

/** Optional ARM64 NEON port of [RawSensorToWorking.renderQ15]. The Kotlin
 * reference stays the fallback: non-ARM64 ABIs, a failed library load,
 * `debug.cxo.sensor=kotlin`, negative inputs or a shape mismatch. */
internal class SensorPass(private val reference: RawSensorToWorking, enable: Boolean = true) {
    private val params = if (enable && NativeScene.supported && enabledByFlag())
        reference.kernelParameters() else null

    fun render(input: ShortArray, output: ShortArray) {
        val parameters = params
        if (parameters == null || !convert(input, output, parameters)) {
            reference.renderQ15(input, output)
        } else {
            nativePixels.addAndGet((input.size / 3).toLong())
        }
    }

    private external fun convert(input: ShortArray, output: ShortArray, parameters: FloatArray): Boolean

    companion object {
        /** Pixels converted by the native kernel since process start. */
        val nativePixels = AtomicLong()

        private fun enabledByFlag(): Boolean =
            !"kotlin".equals(DebugFlags.text("debug.cxo.sensor")?.trim(), ignoreCase = true)
    }
}
