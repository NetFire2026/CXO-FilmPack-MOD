package dev.cxo.filmpack.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.Base64
import dev.cxo.filmpack.app.models.ModelStore
import dev.cxo.filmpack.app.models.ResolvedModel
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal enum class DepthSource {
    EXIF_AUX,
    AI_DEPTH_MODEL,
    PERSON_SEGMENTATION,
    PLANAR_FALLBACK,
}

internal data class DepthResult(
    val values: FloatArray,
    val width: Int,
    val height: Int,
    val source: DepthSource,
    val diagnostics: List<ExperimentalDiagnosticItem> = emptyList(),
)

/** Depth inference and the GPU upload are reused for all lens adjustments. */
internal class DepthFrame private constructor(
    private val w: Int,
    private val h: Int,
    private val z: FloatArray,
    val depthSource: DepthSource,
    val diagnostics: List<ExperimentalDiagnosticItem>,
    private val scene: LensScene,
    private val gpu: LensGpu?,
    private val cpuFallbackBuffer: ByteBuffer?,
    private val cancelled: () -> Boolean,
) : AutoCloseable {
    fun render(x: Float, y: Float, aperture: Float, lens: Lens, quick: Boolean): Bitmap =
        render(x, y, aperture, lens, quick, Optics.resolve(lens), skipGrain = false)

    fun render(recipe: LensRecipe, quick: Boolean, skipGrain: Boolean = false): Bitmap {
        val clamped = recipe.clamped()
        val optics = Optics.resolve(clamped)
        return render(clamped.x, clamped.y, clamped.aperture, optics.lens, quick, optics, skipGrain)
    }

    fun render(
        x: Float,
        y: Float,
        aperture: Float,
        lens: Lens,
        quick: Boolean,
        optics: ResolvedOptics,
        skipGrain: Boolean = false,
    ): Bitmap {
        val focus = Optics.focus(z, w, h, x, y)
        val radius = Optics.radius(scene.width, scene.height, aperture)
        var result: Bitmap? = null
        val activeGpu = gpu
        if (activeGpu != null) {
            try {
                activeGpu.render(focus, radius, lens, quick, cancelled, optics = optics) {
                    result = scene.develop(it, skipGrain = skipGrain)
                }
                return requireNotNull(result)
            } catch (t: Throwable) {
                ExperimentalDiagnostic.rethrowIfCancellation(t)
                ExperimentalDiagnostic.emit(
                    ExperimentalDiagnosticItem(
                        code = DiagnosticCodes.GPU_COMPUTE_FAILED,
                        stage = "bokeh",
                        severity = DiagnosticSeverity.WARNING,
                        userMessage = "GPU 虚化计算异常，已切换 CPU 兼容路径",
                        detail = ExperimentalDiagnostic.describeError(t),
                    ),
                    cause = t,
                )
            }
        }
        val cpuBuf = cpuFallbackBuffer ?: scene.buildRgbaDepthBuffer(z, w, h)
        val outShorts = renderCpuBokehShorts(cpuBuf, scene.width, scene.height, focus, radius, optics, cancelled)
        return scene.develop(outShorts, skipGrain = skipGrain)
    }

    override fun close() {
        gpu?.close()
    }

    companion object {
        private const val BUNDLED_PROXY_SHA256 =
            "fcf51f1b230362b28690bb9d1809bf0431f29cad20534e3f589bd7285547f20d"

        fun prepare(
            context: Context,
            original: Bitmap,
            inputRecipe: LensInput,
            interactive: Boolean = false,
            cancelled: () -> Boolean,
        ): DepthFrame {
            val lensFocus = inputRecipe.post.lens?.clamped()
            val res = inferWithFallback(
                context,
                original,
                sourceUri = inputRecipe.uri,
                focusX = lensFocus?.x ?: 0.5f,
                focusY = lensFocus?.y ?: 0.5f,
                cancelled = cancelled,
            )
            val scene = LensScene(context, inputRecipe, original, cancelled, interactive)
            val diagnostics = ArrayList<ExperimentalDiagnosticItem>(res.diagnostics)
            val rgbaBuffer = scene.buildRgbaDepthBuffer(res.values, res.width, res.height)
            var gpu: LensGpu? = null
            try {
                gpu = LensGpu.create(scene.width, scene.height, rgbaBuffer)
            } catch (t: Throwable) {
                ExperimentalDiagnostic.rethrowIfCancellation(t)
                diagnostics += ExperimentalDiagnostic.emit(
                    ExperimentalDiagnosticItem(
                        code = DiagnosticCodes.GPU_COMPUTE_FAILED,
                        stage = "bokeh",
                        severity = DiagnosticSeverity.WARNING,
                        userMessage = "OpenGL ES 3.1 计算不可用，已切换 CPU 兼容虚化",
                        detail = ExperimentalDiagnostic.describeError(t),
                    ),
                    cause = t,
                )
            }
            return DepthFrame(
                res.width,
                res.height,
                res.values,
                res.source,
                diagnostics,
                scene,
                gpu,
                if (gpu == null) rgbaBuffer else null,
                cancelled,
            )
        }

        private fun renderCpuBokehShorts(
            rgbaDepthBuffer: ByteBuffer,
            width: Int,
            height: Int,
            focusDepth: Float,
            maxRadius: Float,
            optics: ResolvedOptics,
            cancelled: () -> Boolean,
        ): java.nio.ShortBuffer {
            val fb = rgbaDepthBuffer.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
            val n = width * height
            val src = FloatArray(n * 4)
            fb.get(src)
            val out = ByteBuffer.allocateDirect(n * 8).order(ByteOrder.nativeOrder()).asShortBuffer()
            if (maxRadius < 0.75f) {
                for (i in 0 until n) {
                    val s = i * 4
                    out.put((src[s].coerceIn(0f, 1f) * 65535f).roundToInt().toShort())
                    out.put((src[s + 1].coerceIn(0f, 1f) * 65535f).roundToInt().toShort())
                    out.put((src[s + 2].coerceIn(0f, 1f) * 65535f).roundToInt().toShort())
                    out.put(0)
                }
                out.rewind()
                return out
            }
            val taps = 16
            val golden = 2.39996323
            val gatherRadius = min(24f, maxRadius * 0.55f)
            for (y in 0 until height) {
                if ((y and 15) == 0 && cancelled()) throw CancellationException("CPU 虚化已取消")
                for (x in 0 until width) {
                    val idx = (y * width + x) * 4
                    val cR = src[idx]
                    val cG = src[idx + 1]
                    val cB = src[idx + 2]
                    val cZ = src[idx + 3]
                    val coc = Optics.cocRadius(cZ, focusDepth, optics.dofWidth, maxRadius)
                    if (coc < 0.75f) {
                        out.put((cR.coerceIn(0f, 1f) * 65535f).roundToInt().toShort())
                        out.put((cG.coerceIn(0f, 1f) * 65535f).roundToInt().toShort())
                        out.put((cB.coerceIn(0f, 1f) * 65535f).roundToInt().toShort())
                        out.put(0)
                        continue
                    }
                    var sumR = cR
                    var sumG = cG
                    var sumB = cB
                    var wSum = 1f
                    val rSample = max(coc, gatherRadius)
                    for (t in 0 until taps) {
                        val fi = t + 0.5
                        val rho = sqrt(fi / taps.toDouble()).toFloat()
                        val phi = fi * golden
                        val sx = (x + cos(phi).toFloat() * rho * rSample).roundToInt().coerceIn(0, width - 1)
                        val sy = (y + sin(phi).toFloat() * rho * rSample).roundToInt().coerceIn(0, height - 1)
                        val sIdx = (sy * width + sx) * 4
                        val sZ = src[sIdx + 3]
                        val sCoc = Optics.cocRadius(sZ, focusDepth, optics.dofWidth, maxRadius)
                        val dz = sZ - cZ
                        val dist = hypot((sx - x).toFloat(), (sy - y).toFloat())
                        val w = when {
                            dz > 0.035f -> if (sCoc >= dist && sCoc > 1f) 1f else 0f
                            dz < -0.035f -> if (coc >= dist && coc > 1f) 1f else 0f
                            else -> if (max(coc, sCoc) >= dist) 1f else 0f
                        }
                        if (w > 0f) {
                            sumR += src[sIdx] * w
                            sumG += src[sIdx + 1] * w
                            sumB += src[sIdx + 2] * w
                            wSum += w
                        }
                    }
                    out.put(((sumR / wSum).coerceIn(0f, 1f) * 65535f).roundToInt().toShort())
                    out.put(((sumG / wSum).coerceIn(0f, 1f) * 65535f).roundToInt().toShort())
                    out.put(((sumB / wSum).coerceIn(0f, 1f) * 65535f).roundToInt().toShort())
                    out.put(0)
                }
            }
            out.rewind()
            return out
        }

        private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
            val denom = edge1 - edge0
            val t = if (denom <= 0f) {
                if (x >= edge1) 1f else 0f
            } else {
                ((x - edge0) / denom).coerceIn(0f, 1f)
            }
            return t * t * (3f - 2f * t)
        }

        private fun hdrWeight(r: Float, g: Float, b: Float, boost: Float): Float {
            if (boost <= 0f) return 1f
            val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
            if (luma <= 0.30f) return 1f
            return 1f + boost * 3.8f * (luma - 0.30f).pow(1.65f)
        }

        internal fun renderCpuBokehStrip(
            floats: FloatBuffer,
            w: Int,
            h: Int,
            top: Int,
            pad: Int,
            n: Int,
            focusDepth: Float,
            maxRadius: Float,
            optics: ResolvedOptics,
            exif: Int,
            encode: ShortArray?,
            strip: ShortArray,
            cancelled: () -> Boolean,
        ) {
            if (n <= 0 || w <= 0) return
            fun encodeChannel(linear: Float): Short {
                val code = (linear.coerceIn(0f, 1f) * 65535f).roundToInt().coerceIn(0, 65535)
                return encode?.get(code) ?: code.toShort()
            }

            if (maxRadius < 0.75f) {
                for (dy in 0 until n) {
                    if ((dy and 15) == 0 && cancelled()) throw CancellationException("CPU 虚化已取消")
                    val bufRowBase = (dy + pad) * w * 4
                    val outRowBase = dy * w * 3
                    for (x in 0 until w) {
                        val s = bufRowBase + x * 4
                        val d = outRowBase + x * 3
                        strip[d] = encodeChannel(floats.get(s))
                        strip[d + 1] = encodeChannel(floats.get(s + 1))
                        strip[d + 2] = encodeChannel(floats.get(s + 2))
                    }
                }
                return
            }

            val taps = 16
            val golden = 2.39996323
            val twoPi = 6.283185307f
            val tapDiskX = FloatArray(taps)
            val tapDiskY = FloatArray(taps)
            val tapBasePupil = FloatArray(taps)
            val tapProfile = FloatArray(taps)
            val tapFringe = FloatArray(taps)
            val hasBlades = optics.blades >= 3.0f && optics.roundness < 0.99f
            val sector = if (hasBlades) twoPi / optics.blades else 0f
            val halfSectorCos = if (hasBlades) cos(0.5f * sector) else 1f
            val swapAxes = exif >= 5
            val flipX = exif == 2 || exif == 3 || exif == 7 || exif == 8
            val flipY = exif == 3 || exif == 4 || exif == 6 || exif == 7

            for (t in 0 until taps) {
                val fi = t + 0.5
                val rho = sqrt(fi / taps.toDouble()).toFloat()
                val phi = (fi * golden).toFloat()
                var dx = cos(phi) * rho
                var dy = sin(phi) * rho
                var limit = 1f
                if (hasBlades) {
                    val wrapped = ((phi % sector) + sector) % sector
                    val local = wrapped - 0.5f * sector
                    val poly = halfSectorCos / max(0.25f, cos(local))
                    limit = poly + (1f - poly) * optics.roundness
                }
                if (swapAxes) {
                    val tmp = dx
                    dx = dy
                    dy = tmp
                }
                if (flipX) dx = -dx
                if (flipY) dy = -dy
                tapDiskX[t] = dx
                tapDiskY[t] = dy
                tapBasePupil[t] = 1f - smoothstep(limit - 0.10f, limit + 0.03f, rho)
                tapProfile[t] = if (optics.ring < 0f) {
                    val falloff = exp(-1.65f * rho * rho)
                    1f + (falloff - 1f) * (-optics.ring)
                } else {
                    val ringW = 0.30f + 2.35f * smoothstep(0.60f, 0.95f, rho)
                    1f + (ringW - 1f) * optics.ring
                }
                tapFringe[t] = smoothstep(0.50f, 0.98f, rho) * optics.chromatic * 0.48f
            }

            val bufRows = n + 2 * pad
            val fullDiag = max(1e-4f, hypot(w.toFloat(), h.toFloat()))
            val centerRingFactor = 1f + (0.40f - 1f) * max(0f, optics.ring)
            val minGather = 0.55f * maxRadius

            for (dy in 0 until n) {
                if ((dy and 15) == 0 && cancelled()) throw CancellationException("CPU 虚化已取消")
                val fullY = top + dy
                val posY = 2f * (fullY + 0.5f) - h.toFloat()
                val bufY = dy + pad
                val bufRowBase = bufY * w * 4
                val outRowBase = dy * w * 3
                for (x in 0 until w) {
                    val cIdx = bufRowBase + x * 4
                    val cR = floats.get(cIdx)
                    val cG = floats.get(cIdx + 1)
                    val cB = floats.get(cIdx + 2)
                    val cZ = floats.get(cIdx + 3)
                    val coc = Optics.cocRadius(cZ, focusDepth, optics.dofWidth, maxRadius)

                    val posX = 2f * (x + 0.5f) - w.toFloat()
                    val posLen = hypot(posX, posY)
                    val r = (posLen / fullDiag).coerceIn(0f, 1f)
                    val radialX = if (r > 0.0001f) posX / posLen else 1f
                    val radialY = if (r > 0.0001f) posY / posLen else 0f
                    val tangentX = -radialY
                    val tangentY = radialX
                    val turn = optics.swirl * r * r
                    val scaleR = max(0.32f, 1f - 0.58f * turn)
                    val scaleT = 1f + 0.42f * turn
                    val shift = optics.catEye * 0.92f * r

                    val cocMix = smoothstep(0.5f, 3.0f, coc)
                    val centerW = hdrWeight(cR, cG, cB, optics.boost) *
                        centerRingFactor * (4f + (1f - 4f) * cocMix)
                    var sumR = cR * centerW
                    var sumG = cG * centerW
                    var sumB = cB * centerW
                    var wSumR = centerW
                    var wSumG = centerW
                    var wSumB = centerW

                    val gatherRadius = max(coc, minGather)
                    for (t in 0 until taps) {
                        var pupil = tapBasePupil[t]
                        if (pupil <= 0.001f) continue
                        val diskX = tapDiskX[t]
                        val diskY = tapDiskY[t]
                        if (shift > 0.01f) {
                            val catDist = hypot(diskX - radialX * shift, diskY - radialY * shift)
                            pupil *= 1f - smoothstep(0.90f, 1.04f, catDist)
                            if (pupil <= 0.001f) continue
                        }
                        val dotRadial = diskX * radialX + diskY * radialY
                        val dotTangent = diskX * tangentX + diskY * tangentY
                        val offsetX = gatherRadius * (radialX * dotRadial * scaleR + tangentX * dotTangent * scaleT)
                        val offsetY = gatherRadius * (radialY * dotRadial * scaleR + tangentY * dotTangent * scaleT)
                        val dist = hypot(offsetX, offsetY)

                        val sx = (x + offsetX).roundToInt().coerceIn(0, w - 1)
                        val sy = (bufY + offsetY).roundToInt().coerceIn(0, bufRows - 1)
                        val sIdx = (sy * w + sx) * 4
                        val sZ = floats.get(sIdx + 3)
                        val sCoc = Optics.cocRadius(sZ, focusDepth, optics.dofWidth, maxRadius)
                        val dz = sZ - cZ
                        val layer = when {
                            dz > 0.035f -> smoothstep(dist - 1.5f, dist + 1.5f, sCoc) * smoothstep(0.6f, 2.2f, sCoc)
                            dz < -0.035f -> smoothstep(1.0f, 3.5f, coc) * smoothstep(dist - 1.5f, dist + 1.5f, coc)
                            else -> smoothstep(dist - 1.5f, dist + 1.5f, max(coc, sCoc))
                        }
                        if (layer <= 0.001f) continue

                        val sR = floats.get(sIdx)
                        val sG = floats.get(sIdx + 1)
                        val sB = floats.get(sIdx + 2)
                        val baseW = pupil * layer * tapProfile[t] * hdrWeight(sR, sG, sB, optics.boost)
                        val fringe = tapFringe[t]
                        val sDz = sZ - focusDepth
                        var wR = baseW
                        var wG = baseW
                        var wB = baseW
                        if (sDz < -0.02f) {
                            wR *= 1f - 0.38f * fringe
                            wG *= 1f + 0.30f * fringe
                            wB *= 1f + 0.14f * fringe
                        }
                        if (sDz > 0.02f) {
                            wR *= 1f + 0.28f * fringe
                            wG *= 1f - 0.30f * fringe
                            wB *= 1f + 0.22f * fringe
                        }
                        sumR += sR * wR
                        sumG += sG * wG
                        sumB += sB * wB
                        wSumR += wR
                        wSumG += wG
                        wSumB += wB
                    }

                    val outIdx = outRowBase + x * 3
                    strip[outIdx] = encodeChannel(sumR / wSumR)
                    strip[outIdx + 1] = encodeChannel(sumG / wSumG)
                    strip[outIdx + 2] = encodeChannel(sumB / wSumB)
                }
            }
        }

        // One full and one interactive map. A changed or recycled bitmap cannot hit the cache.
        private class Entry(bitmap: Bitmap, val sourceUriKey: String?, val result: DepthResult) {
            val source = java.lang.ref.WeakReference(bitmap)
            val generation = bitmap.generationId
        }

        private val maps = arrayOfNulls<Entry>(2)

        fun infer(
            context: Context,
            original: Bitmap,
            cancelled: () -> Boolean,
        ): Triple<FloatArray, Int, Int> = infer(
            context = context,
            original = original,
            sourceUri = null,
            focusX = 0.5f,
            focusY = 0.5f,
            cancelled = cancelled,
        )

        fun infer(
            context: Context,
            original: Bitmap,
            sourceUri: Uri? = null,
            focusX: Float = 0.5f,
            focusY: Float = 0.5f,
            cancelled: () -> Boolean = { false },
        ): Triple<FloatArray, Int, Int> {
            val res = inferWithFallback(
                context = context,
                original = original,
                sourceUri = sourceUri,
                focusX = focusX,
                focusY = focusY,
                cancelled = cancelled,
            )
            return Triple(res.values, res.width, res.height)
        }

        fun inferWithFallback(
            context: Context,
            original: Bitmap,
            sourceUri: Uri? = null,
            focusX: Float = 0.5f,
            focusY: Float = 0.5f,
            cancelled: () -> Boolean = { false },
        ): DepthResult {
            if (cancelled()) throw CancellationException()
            val uriKey = sourceUri?.takeIf { it != Uri.EMPTY }?.toString()
            val slot = if (max(original.width, original.height) <= 640) 0 else 1
            synchronized(maps) {
                maps[slot]?.let {
                    if (it.source.get() === original &&
                        original.generationId == it.generation &&
                        it.sourceUriKey == uriKey &&
                        it.result.source != DepthSource.PLANAR_FALLBACK
                    ) {
                        return it.result
                    }
                }
            }
            val result = computeWithFallback(context, original, sourceUri, focusX, focusY, cancelled)
            if (result.source != DepthSource.PLANAR_FALLBACK) {
                synchronized(maps) { maps[slot] = Entry(original, uriKey, result) }
            }
            return result
        }

        private fun computeWithFallback(
            context: Context,
            original: Bitmap,
            sourceUri: Uri?,
            focusX: Float,
            focusY: Float,
            cancelled: () -> Boolean,
        ): DepthResult {
            // Optional Tier 0: Standard XMP GDepth:Data auxiliary map if present.
            if (sourceUri != null && sourceUri != Uri.EMPTY) {
                val aux = try {
                    extractXmpGDepth(context, sourceUri, original.width, original.height, cancelled)
                } catch (t: Throwable) {
                    ExperimentalDiagnostic.rethrowIfCancellation(t)
                    null
                }
                if (aux != null) return aux
            }

            // Tier 1: DepthAnythingV2 proxy.onnx via ORT (external or bundled asset).
            var tier1Failure: String? = null
            try {
                val ai = inferWithProxyOnnx(context, original, cancelled)
                if (ai != null) return ai
                tier1Failure = "proxy.onnx 未安装"
            } catch (t: Throwable) {
                ExperimentalDiagnostic.rethrowIfCancellation(t)
                tier1Failure = ExperimentalDiagnostic.describeError(t)
            }

            // Tier 2: Optional person_seg.onnx + vertical ground-plane gradient prior.
            var tier2Failure: String? = null
            try {
                val seg = inferWithPersonSeg(context, original, cancelled)
                if (seg != null) {
                    val diag = ExperimentalDiagnostic.emit(
                        ExperimentalDiagnosticItem(
                            code = DiagnosticCodes.DEPTH_MODEL_FALLBACK,
                            stage = "depth",
                            severity = DiagnosticSeverity.WARNING,
                            userMessage = "主深度模型不可用，已切换人像分割与地面深度先验",
                            detail = tier1Failure,
                        ),
                    )
                    return seg.copy(diagnostics = listOf(diag))
                }
                tier2Failure = "person_seg.onnx 未安装"
            } catch (t: Throwable) {
                ExperimentalDiagnostic.rethrowIfCancellation(t)
                tier2Failure = ExperimentalDiagnostic.describeError(t)
            }

            // Tier 3: Deterministic planar-tilt fallback centered around (focusX, focusY).
            val fallback = planarFallbackDepth(original.width, original.height, focusX, focusY)
            val diag = ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.DEPTH_MODEL_FALLBACK,
                    stage = "depth",
                    severity = DiagnosticSeverity.WARNING,
                    userMessage = "深度模型不可用，已安全回退平面渐变景深",
                    detail = listOfNotNull(tier1Failure, tier2Failure).joinToString("; "),
                ),
            )
            return fallback.copy(diagnostics = listOf(diag))
        }

        internal fun inferWithProxyOnnx(
            context: Context,
            original: Bitmap,
            cancelled: () -> Boolean,
        ): DepthResult? {
            val spec = ModelStore.specForId("proxy_depth") ?: return null
            val modelBytes: ByteArray = when (val resolved = ModelStore.resolve(context, spec)) {
                is ResolvedModel.ExternalFile -> resolved.file.readBytes()
                is ResolvedModel.BundledAsset -> {
                    val bytes = context.assets.open(resolved.assetName).use { it.readBytes() }
                    val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
                        .joinToString("") { "%02x".format(it) }
                    check(hash == BUNDLED_PROXY_SHA256) { "Bundled proxy.onnx checksum mismatch" }
                    bytes
                }
                null -> return null
            }
            if (cancelled()) throw CancellationException()
            val scale = 46f / max(original.width, original.height)
            val w = max(1, (original.width * scale).roundToInt()) * 14
            val h = max(1, (original.height * scale).roundToInt()) * 14
            val n = w * h
            val base = IntArray(n)
            val scaled = Bitmap.createScaledBitmap(original, w, h, true)
            try {
                scaled.getPixels(base, 0, w, 0, 0, w, h)
            } finally {
                if (scaled !== original) scaled.recycle()
            }
            val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
            val std = floatArrayOf(0.229f, 0.224f, 0.225f)
            val input = FloatArray(3 * n)
            for (i in base.indices) {
                for (c in 0..2) {
                    val shift = 16 - 8 * c
                    input[c * n + i] = (((base[i] ushr shift) and 255) / 255f - mean[c]) / std[c]
                }
            }
            val z = FloatArray(n)
            val env = OrtEnvironment.getEnvironment()
            OrtProviders.createSession(env, "proxy", null, modelBytes, 4).use { session ->
                val inputName = session.inputNames.firstOrNull() ?: "pixel_values"
                OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(input),
                    longArrayOf(1, 3, h.toLong(), w.toLong()),
                ).use { tensor ->
                    session.run(mapOf(inputName to tensor)).use { output ->
                        val depth = output[0] as OnnxTensor
                        check(depth.info.shape.contentEquals(longArrayOf(1, h.toLong(), w.toLong()))) {
                            "Unexpected proxy.onnx output shape"
                        }
                        depth.floatBuffer.get(z)
                    }
                }
            }
            check(z.all { it.isFinite() }) { "Non-finite depth values" }
            val normalized = normalizePercentile(z)
            if (cancelled()) throw CancellationException()
            return DepthResult(normalized, w, h, DepthSource.AI_DEPTH_MODEL)
        }

        internal fun inferWithPersonSeg(
            context: Context,
            original: Bitmap,
            cancelled: () -> Boolean,
        ): DepthResult? {
            val spec = ModelStore.specForId("person_seg") ?: return null
            val resolved = ModelStore.resolve(context, spec) ?: return null
            return inferWithPersonSegFile(ModelStore.modelFile(context, resolved), original, cancelled)
        }

        internal fun inferWithPersonSegFile(
            modelFile: File,
            original: Bitmap,
            cancelled: () -> Boolean,
        ): DepthResult? {
            if (!modelFile.isFile) return null
            if (cancelled()) throw CancellationException()
            val aspect = original.width.toDouble() / max(1, original.height).toDouble()
            val dstW = if (original.width >= original.height) 256 else max(32, (256.0 * aspect).roundToInt())
            val dstH = if (original.height > original.width) 256 else max(32, (256.0 / aspect).roundToInt())
            val env = OrtEnvironment.getEnvironment()
            val (maskW, maskH, rawMatte) = OrtProviders.createSession(
                env, "person_seg", modelFile.absolutePath, null, 2).use { session ->
                    val inputEntry = session.inputInfo.entries.firstOrNull() ?: return null
                    val tensorInfo = inputEntry.value.info as? ai.onnxruntime.TensorInfo ?: return null
                    val shape = tensorInfo.shape
                    val inH = shape.getOrNull(2)?.toInt()?.takeIf { it > 0 } ?: 256
                    val inW = shape.getOrNull(3)?.toInt()?.takeIf { it > 0 } ?: 256
                    val n = inW * inH
                    val pixels = IntArray(n)
                    val scaled = Bitmap.createScaledBitmap(original, inW, inH, true)
                    try {
                        scaled.getPixels(pixels, 0, inW, 0, 0, inW, inH)
                    } finally {
                        if (scaled !== original) scaled.recycle()
                    }
                    val input = FloatArray(3 * n)
                    for (i in 0 until n) {
                        val px = pixels[i]
                        input[i] = ((px ushr 16) and 255) / 255f
                        input[n + i] = ((px ushr 8) and 255) / 255f
                        input[2 * n + i] = (px and 255) / 255f
                    }
                    OnnxTensor.createTensor(
                        env,
                        FloatBuffer.wrap(input),
                        longArrayOf(1, 3, inH.toLong(), inW.toLong()),
                    ).use { tensor ->
                        session.run(mapOf(inputEntry.key to tensor)).use { output ->
                            val outTensor = output[0] as OnnxTensor
                            val outShape = outTensor.info.shape
                            val oh = outShape.getOrNull(outShape.size - 2)?.toInt() ?: inH
                            val ow = outShape.getOrNull(outShape.size - 1)?.toInt() ?: inW
                            val buf = FloatArray(ow * oh)
                            outTensor.floatBuffer.get(buf)
                            Triple(ow, oh, buf)
                        }
                    }
                }
            if (cancelled()) throw CancellationException()
            val resampled = resampleFloatPlane(rawMatte, maskW, maskH, dstW, dstH)
            val depth = synthesizeDepthFromPersonMask(resampled, dstW, dstH)
            return DepthResult(depth, dstW, dstH, DepthSource.PERSON_SEGMENTATION)
        }

        internal fun synthesizeDepthFromPersonMask(
            mask: FloatArray,
            width: Int,
            height: Int,
        ): FloatArray {
            val feathered = separableBlurFloat(mask, width, height, radius = 3)
            val depth = FloatArray(width * height)
            val denom = max(1, height - 1).toFloat()
            for (y in 0 until height) {
                val groundPrior = 0.08f + 0.34f * (y.toFloat() / denom).pow(1.35f)
                val row = y * width
                for (x in 0 until width) {
                    val m = feathered[row + x].coerceIn(0f, 1f)
                    val fgDepth = 0.84f + 0.14f * m
                    depth[row + x] = groundPrior * (1f - m) + fgDepth * m
                }
            }
            return depth
        }

        internal fun planarFallbackDepth(
            targetWidth: Int,
            targetHeight: Int,
            focusX: Float = 0.5f,
            focusY: Float = 0.5f,
        ): DepthResult {
            val gw = 64
            val gh = max(32, (gw.toDouble() * targetHeight.toDouble() / max(1, targetWidth).toDouble()).roundToInt())
            val fx = if (focusX.isFinite()) focusX.coerceIn(0f, 1f) else 0.5f
            val fy = if (focusY.isFinite()) focusY.coerceIn(0f, 1f) else 0.5f
            val vals = FloatArray(gw * gh)
            for (y in 0 until gh) {
                val ny = y.toFloat() / max(1, gh - 1).toFloat()
                for (x in 0 until gw) {
                    val nx = x.toFloat() / max(1, gw - 1).toFloat()
                    vals[y * gw + x] = (0.5f + 0.45f * (ny - fy) + 0.10f * (nx - fx)).coerceIn(0.05f, 0.95f)
                }
            }
            return DepthResult(vals, gw, gh, DepthSource.PLANAR_FALLBACK)
        }

        internal fun extractXmpGDepth(
            context: Context,
            uri: Uri,
            targetWidth: Int,
            targetHeight: Int,
            cancelled: () -> Boolean,
        ): DepthResult? {
            if (cancelled()) throw CancellationException()
            val headerBytes = context.contentResolver.openInputStream(uri)?.use { stream ->
                val maxRead = 512 * 1024
                val buf = ByteArray(maxRead)
                var total = 0
                while (total < maxRead) {
                    if (cancelled()) throw CancellationException()
                    val n = stream.read(buf, total, maxRead - total)
                    if (n <= 0) break
                    total += n
                }
                buf.copyOf(total)
            } ?: return null
            val text = String(headerBytes, Charsets.ISO_8859_1)
            val b64 = extractGDepthBase64(text) ?: return null
            val decodedBytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: return null
            val bmp = BitmapFactory.decodeByteArray(decodedBytes, 0, decodedBytes.size) ?: return null
            val exifOrientation = runCatching {
                ExifInterface(ByteArrayInputStream(headerBytes)).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
            val orientedBmp = try {
                applyXmpExifOrientationIfNeeded(bmp, exifOrientation, targetWidth, targetHeight)
            } catch (t: Throwable) {
                bmp.recycle()
                throw t
            }
            return try {
                val aspect = targetWidth.toDouble() / max(1, targetHeight).toDouble()
                val dstW = if (targetWidth >= targetHeight) 384 else max(32, (384.0 * aspect).roundToInt())
                val dstH = if (targetHeight > targetWidth) 384 else max(32, (384.0 / aspect).roundToInt())
                val scaled = Bitmap.createScaledBitmap(orientedBmp, dstW, dstH, true)
                try {
                    val px = IntArray(dstW * dstH)
                    scaled.getPixels(px, 0, dstW, 0, 0, dstW, dstH)
                    val vals = FloatArray(dstW * dstH) { i ->
                        val c = px[i]
                        val r = (c ushr 16) and 255
                        val g = (c ushr 8) and 255
                        val b = c and 255
                        (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
                    }
                    DepthResult(normalizePercentile(vals), dstW, dstH, DepthSource.EXIF_AUX)
                } finally {
                    if (scaled !== orientedBmp) scaled.recycle()
                }
            } finally {
                if (orientedBmp !== bmp) orientedBmp.recycle()
                bmp.recycle()
            }
        }

        private fun applyXmpExifOrientationIfNeeded(
            bmp: Bitmap,
            exifOrientation: Int,
            targetWidth: Int,
            targetHeight: Int,
        ): Bitmap {
            if (exifOrientation !in 2..8) return bmp
            if (exifOrientation >= 5 &&
                targetWidth != targetHeight &&
                bmp.width != bmp.height &&
                (bmp.width > bmp.height) == (targetWidth > targetHeight)
            ) {
                return bmp
            }
            val matrix = Matrix().apply {
                when (exifOrientation) {
                    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
                    ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
                    ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
                    ExifInterface.ORIENTATION_TRANSPOSE -> { setRotate(90f); postScale(-1f, 1f) }
                    ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
                    ExifInterface.ORIENTATION_TRANSVERSE -> { setRotate(-90f); postScale(-1f, 1f) }
                    ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(-90f)
                }
            }
            if (matrix.isIdentity) return bmp
            return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
        }

        internal fun extractGDepthBase64(xmpText: String): String? {
            val attrStart = xmpText.indexOf("GDepth:Data=\"")
            if (attrStart >= 0) {
                val valStart = attrStart + "GDepth:Data=\"".length
                val valEnd = xmpText.indexOf('"', valStart)
                if (valEnd > valStart) return xmpText.substring(valStart, valEnd)
            }
            val tagOpen = "<GDepth:Data>"
            val tagClose = "</GDepth:Data>"
            val openIdx = xmpText.indexOf(tagOpen)
            if (openIdx >= 0) {
                val valStart = openIdx + tagOpen.length
                val closeIdx = xmpText.indexOf(tagClose, valStart)
                if (closeIdx > valStart) return xmpText.substring(valStart, closeIdx).trim()
            }
            return null
        }

        private fun normalizePercentile(values: FloatArray): FloatArray {
            val n = values.size
            if (n == 0) return values
            val sorted = values.sortedArray()
            val low = sorted[n / 50]
            val high = sorted[n - 1 - n / 50]
            if (high <= low + 1e-6f) {
                return FloatArray(n) { 0.5f }
            }
            val out = FloatArray(n)
            for (i in values.indices) {
                val v = values[i]
                out[i] = if (v.isFinite()) ((v - low) / (high - low)).coerceIn(0f, 1f) else 0f
            }
            return out
        }

        private fun resampleFloatPlane(
            src: FloatArray,
            srcW: Int,
            srcH: Int,
            dstW: Int,
            dstH: Int,
        ): FloatArray {
            if (srcW == dstW && srcH == dstH) return src.copyOf()
            val dst = FloatArray(dstW * dstH)
            for (y in 0 until dstH) {
                val sy = (y + 0.5f) * srcH / dstH - 0.5f
                val y0 = sy.toInt().coerceIn(0, srcH - 1)
                val y1 = min(srcH - 1, y0 + 1)
                val fy = (sy - y0).coerceIn(0f, 1f)
                for (x in 0 until dstW) {
                    val sx = (x + 0.5f) * srcW / dstW - 0.5f
                    val x0 = sx.toInt().coerceIn(0, srcW - 1)
                    val x1 = min(srcW - 1, x0 + 1)
                    val fx = (sx - x0).coerceIn(0f, 1f)
                    val v00 = src[y0 * srcW + x0]
                    val v10 = src[y0 * srcW + x1]
                    val v01 = src[y1 * srcW + x0]
                    val v11 = src[y1 * srcW + x1]
                    val top = v00 * (1f - fx) + v10 * fx
                    val bot = v01 * (1f - fx) + v11 * fx
                    dst[y * dstW + x] = top * (1f - fy) + bot * fy
                }
            }
            return dst
        }

        private fun separableBlurFloat(
            src: FloatArray,
            width: Int,
            height: Int,
            radius: Int,
        ): FloatArray {
            if (radius < 1 || width <= 1 || height <= 1) return src.copyOf()
            val temp = FloatArray(width * height)
            val dst = FloatArray(width * height)
            val inv = 1f / (2 * radius + 1).toFloat()
            for (y in 0 until height) {
                val row = y * width
                var sum = src[row] * (radius + 1)
                for (x in 1..radius) sum += src[row + min(width - 1, x)]
                for (x in 0 until width) {
                    temp[row + x] = sum * inv
                    sum += src[row + min(width - 1, x + radius + 1)] - src[row + max(0, x - radius)]
                }
            }
            for (x in 0 until width) {
                var sum = temp[x] * (radius + 1)
                for (y in 1..radius) sum += temp[min(height - 1, y) * width + x]
                for (y in 0 until height) {
                    dst[y * width + x] = sum * inv
                    sum += temp[min(height - 1, y + radius + 1) * width + x] - temp[max(0, y - radius) * width + x]
                }
            }
            return dst
        }
    }
}
