package dev.cxo.filmpack.app

import org.json.JSONObject
import java.io.File

/**
 * Kotlin facade for the TrueLinearDNG reconstruction core (native `truelinear/`).
 *
 * Decoding stays in CXO's profiled-DNG paths (`RawSrgb16Photo` caches). This
 * object runs the 12-tap scene-linear reconstruction + optional linear optics /
 * Day-7 highlight shoulder on a decoded cache and writes a 24 MP / 48 MP cache
 * in the same RGB16LE domain, which can be reopened as a [RawSrgb16Photo].
 */
internal object TrueLinearEngine {
    const val STAGE_SCENE = 0
    const val STAGE_GRADED = 1
    const val BACKEND_AUTO = 0
    const val BACKEND_VULKAN = 1
    const val BACKEND_CPU = 2

    data class Result(
        val width: Int,
        val height: Int,
        val backend: String,
        val ms: Long,
    )

    val isVulkanAvailable: Boolean
        get() = try {
            NativeRawBridge.trueLinearVulkanAvailable()
        } catch (t: Throwable) {
            false
        }

    val vulkanDevice: String
        get() = try {
            NativeRawBridge.trueLinearVulkanDevice()
        } catch (t: Throwable) {
            ""
        }

    fun render(
        source: RawSrgb16Photo,
        outputFile: File,
        mp: Int = 24,
        stage: Int = STAGE_SCENE,
        diffusion: Float = 0.12f,
        glow: Float = 0.25f,
        halation: Float = 0.10f,
        mild: Boolean = false,
        cubePath: String? = null,
        encodedSrgbLut: Boolean = true,
        backend: Int = BACKEND_AUTO,
        cancelled: () -> Boolean = { false },
    ): Result {
        val json = NativeRawBridge.trueLinearRender(
            source.cacheFile.absolutePath,
            source.width,
            source.height,
            source.colorDomain,
            outputFile.absolutePath,
            mp,
            stage,
            diffusion,
            glow,
            halation,
            mild,
            cubePath,
            encodedSrgbLut,
            backend,
            RawCancellationProbe(cancelled),
        ) ?: error("TrueLinear render returned no result")
        val obj = JSONObject(json)
        return Result(
            width = obj.getInt("width"),
            height = obj.getInt("height"),
            backend = obj.optString("backend", "cpu"),
            ms = obj.optLong("ms", 0L),
        )
    }

    /** Reopens the reconstructed cache as a normal profiled-DNG photo handle. */
    fun openResult(source: RawSrgb16Photo, outputFile: File, result: Result): RawSrgb16Photo {
        val meta = JSONObject(source.metadata.toString())
            .put("width", result.width)
            .put("height", result.height)
            .put(
                "trueLinear",
                JSONObject()
                    .put("sourceWidth", source.width)
                    .put("sourceHeight", source.height)
                    .put("backend", result.backend)
                    .put("ms", result.ms),
            )
        return RawSrgb16Photo.open(outputFile, meta)
    }
}
