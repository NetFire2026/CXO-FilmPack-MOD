package dev.cxo.filmpack.app.portrait

import dev.cxo.filmpack.app.OrtProviders
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import dev.cxo.filmpack.app.DiagnosticCodes
import dev.cxo.filmpack.app.DiagnosticSeverity
import dev.cxo.filmpack.app.ExperimentalDiagnostic
import dev.cxo.filmpack.app.ExperimentalDiagnosticItem
import dev.cxo.filmpack.app.ExperimentalLinearFrame
import dev.cxo.filmpack.app.StageResult
import dev.cxo.filmpack.app.models.ModelStore
import dev.cxo.filmpack.app.models.ResolvedModel
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Optional external AI skin retouch pre-Pass-1 residual channel (`skin_retouch_512.onnx`).
 *
 * Faithful port of iOS `PortraitRetouch.swift` L780, L1970-2201:
 * - Triggers when `!interactive && acneStrength > 0.001f` (independent of `smoothMode`).
 * - Crops a `1.45x` square ROI per face (up to 6 faces), runs `512x512` inference,
 *   applies a `3x3` tent filter to `(aiClean - aiInput)`, and suppresses local high-frequency
 *   texture ONLY where `resMag > 0.025f`, preserving healthy skin pores 100%.
 * - Missing/failing model degrades cleanly and emits `PORTRAIT_SKIN_MODEL_FALLBACK`.
 */
internal object SkinRetouchOrt {
    private const val STAGE = "portrait"
    private const val INPUT_SIZE = 512
    private const val MAX_FACES = 6

    private val sessionLock = Any()
    private var cachedKey: String? = null
    private var cachedStamp: Long = 0L
    private var cachedSession: OrtSession? = null

    // Keep one exact 512² input/output pair (6 MiB), independent of strength.
    // These arrays are private and read-only after inference. Geometry alone
    // cannot key a residual because film and color edits alter the source RGB.
    private class Inference(val session: OrtSession, val input: FloatArray, val output: FloatArray)
    @Volatile private var lastInference: Inference? = null

    fun clearInferenceCache() {
        lastInference = null
    }

    fun closeSession() {
        synchronized(sessionLock) {
            runCatching { cachedSession?.close() }
            clearInferenceCache()
            cachedSession = null
            cachedKey = null
            cachedStamp = 0L
        }
    }

    /**
     * Runs pre-Pass-1 AI skin retouch residual on [frame].
     * Caller owns closing the returned [ExperimentalLinearFrame] if it differs from [frame].
     */
    fun applyResidual(
        context: Context,
        frame: ExperimentalLinearFrame,
        faces: List<PortraitFaceGeometry>,
        masks: PackedPortraitMasks,
        acneStrength: Float,
        interactive: Boolean,
        cancelled: () -> Boolean = { false },
        inferenceOverride: ((rgbHwc512: FloatArray, size: Int) -> FloatArray?)? = null,
    ): StageResult<ExperimentalLinearFrame> {
        if (interactive || acneStrength <= 0.001f || faces.isEmpty()) {
            return StageResult(frame)
        }

        val runner: (FloatArray, Int) -> FloatArray? = if (inferenceOverride != null) {
            inferenceOverride
        } else {
            val spec = ModelStore.specForId("skin_retouch_512")
            val resolved = spec?.let { ModelStore.resolve(context, it) }
            if (resolved == null) {
                val diag = ExperimentalDiagnostic.emit(
                    ExperimentalDiagnosticItem(
                        code = DiagnosticCodes.PORTRAIT_SKIN_MODEL_FALLBACK,
                        stage = STAGE,
                        severity = DiagnosticSeverity.INFO,
                        userMessage = "未安装 AI 祛痘模型 skin_retouch_512.onnx，已使用基础 GPU 祛痘算法",
                    )
                )
                return StageResult(frame, listOf(diag))
            }
            val session = try {
                getOrLoadSession(context, resolved)
            } catch (t: Throwable) {
                ExperimentalDiagnostic.rethrowIfCancellation(t)
                val diag = ExperimentalDiagnostic.emit(
                    ExperimentalDiagnosticItem(
                        code = DiagnosticCodes.PORTRAIT_SKIN_MODEL_FALLBACK,
                        stage = STAGE,
                        severity = DiagnosticSeverity.INFO,
                        userMessage = "AI 祛痘模型加载失败，已回退基础 GPU 祛痘算法",
                        detail = ExperimentalDiagnostic.describeError(t),
                    ),
                    cause = t,
                )
                return StageResult(frame, listOf(diag))
            }
            { aiInput, size ->
                val hit = lastInference
                if (hit != null && hit.session === session && hit.input.contentEquals(aiInput)) {
                    hit.output
                } else {
                    runOrt512(session, aiInput, size)?.also { output ->
                        if (faces.size == 1) lastInference = Inference(session, aiInput, output)
                    }
                }
            }
        }

        return try {
            val out = applyResidualInternal(
                frame = frame,
                faces = faces,
                maskABytes = masks.maskA,
                maskW = masks.width,
                maskH = masks.height,
                acneStrength = acneStrength,
                cacheDir = context.cacheDir,
                cancelled = cancelled,
                infer512 = runner,
            )
            StageResult(out)
        } catch (t: Throwable) {
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            val diag = ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.PORTRAIT_SKIN_MODEL_FALLBACK,
                    stage = STAGE,
                    severity = DiagnosticSeverity.INFO,
                    userMessage = "AI 祛痘推理异常，已回退基础 GPU 祛痘算法",
                    detail = ExperimentalDiagnostic.describeError(t),
                ),
                cause = t,
            )
            StageResult(frame, listOf(diag))
        }
    }

    internal fun applyResidualInternal(
        frame: ExperimentalLinearFrame,
        faces: List<PortraitFaceGeometry>,
        maskABytes: ByteArray,
        maskW: Int,
        maskH: Int,
        acneStrength: Float,
        cacheDir: File? = null,
        cancelled: () -> Boolean = { false },
        infer512: (FloatArray, Int) -> FloatArray?,
    ): ExperimentalLinearFrame {
        val w = frame.width
        val h = frame.height
        val ch = frame.channels
        val planeCount = INPUT_SIZE * INPUT_SIZE
        var outputFrame: ExperimentalLinearFrame? = null

        try {
            for (face in faces.take(MAX_FACES)) {
                checkCancelled(cancelled)
                val facePxW = face.bounds.width * w
                val facePxH = face.bounds.height * h
                val sidePx = max(32.0f, max(facePxW, facePxH) * 1.45f)
                val cxPx = face.bounds.midX * w
                val cyPx = face.bounds.midY * h

                val x0 = max(0, floor(cxPx - sidePx * 0.5f).toInt())
                val y0 = max(0, floor(cyPx - sidePx * 0.5f).toInt())
                val x1 = min(w, ceil(cxPx + sidePx * 0.5f).toInt())
                val y1 = min(h, ceil(cyPx + sidePx * 0.5f).toInt())
                val roiW = x1 - x0
                val roiH = y1 - y0
                if (roiW < 16 || roiH < 16) continue

                val srcRef = outputFrame ?: frame

                // Bilinearly sample ROI into 512x512 sRGB float [0, 1] buffer (HWC packed).
                val aiInput = FloatArray(planeCount * 3)
                // Bilinear interpolation needs a one-pixel halo on either side.
                // Read two contiguous rows instead of 4 * 512² direct-buffer pixel fetches.
                val srcChannels = srcRef.channels
                val left = max(0, x0 - 1)
                val span = min(w, x1 + 1) - left
                val pair = FloatArray(2 * span * srcChannels)
                for (py in 0 until INPUT_SIZE) {
                    checkCancelled(cancelled)
                    val sy = y0 + (py + 0.5f) * roiH / INPUT_SIZE - 0.5f
                    val iy0 = min(h - 1, max(0, floor(sy).toInt()))
                    srcRef.readTile(left, iy0, span, 2, pair)
                    val fy = (sy - iy0).coerceIn(0f, 1f)
                    for (px in 0 until INPUT_SIZE) {
                        val sx = x0 + (px + 0.5f) * roiW / INPUT_SIZE - 0.5f
                        val ix0 = min(w - 1, max(0, floor(sx).toInt()))
                        val ix1 = min(w - 1, ix0 + 1)
                        val fx = (sx - ix0).coerceIn(0f, 1f)

                        val l = (ix0 - left) * srcChannels
                        val r = (ix1 - left) * srcChannels
                        val stride = span * srcChannels

                        val idx = (py * INPUT_SIZE + px) * 3
                        for (c in 0..2) {
                            val cIdx = min(c, srcChannels - 1)
                            val tl = pair[l + cIdx]
                            val bl = pair[stride + l + cIdx]
                            val top = tl + (pair[r + cIdx] - tl) * fx
                            val bot = bl + (pair[stride + r + cIdx] - bl) * fx
                            val col = top + (bot - top) * fy
                            aiInput[idx + c] = col.coerceIn(0f, 1f)
                        }
                    }
                }

                checkCancelled(cancelled)
                val aiClean = infer512(aiInput, INPUT_SIZE) ?: continue
                if (aiClean.size != planeCount * 3) continue

                checkCancelled(cancelled)
                val delta = computeTentFilteredDelta(aiInput, aiClean, INPUT_SIZE)

                // Lazily materialize destination frame copy on first valid face output.
                if (outputFrame == null) {
                    val copy = ExperimentalLinearFrame(w, h, channels = 3, cacheDir = cacheDir)
                    outputFrame = copy
                    val rowScratch = FloatArray(w * ch)
                    val dstRow = FloatArray(w * 3)
                    for (y in 0 until h) {
                        checkCancelled(cancelled)
                        frame.readRow(y, rowScratch)
                        if (ch == 3) {
                            copy.writeRow(y, rowScratch)
                        } else {
                            for (x in 0 until w) {
                                val s = x * ch
                                val d = x * 3
                                dstRow[d] = rowScratch[s]
                                dstRow[d + 1] = rowScratch[min(s + 1, s + ch - 1)]
                                dstRow[d + 2] = rowScratch[min(s + 2, s + ch - 1)]
                            }
                            copy.writeRow(y, dstRow)
                        }
                    }
                }
                val dst = outputFrame

                // Upsample residual back to full-res ROI, gated by skinMask + ROI edge feather.
                val featherBand = max(4.0f, min(roiW, roiH) * 0.08f)
                val rowAbove = FloatArray(w * srcChannels)
                val rowCurr = FloatArray(w * srcChannels)
                val rowBelow = FloatArray(w * srcChannels)
                val outRow = FloatArray(w * 3)

                for (y in y0 until y1) {
                    checkCancelled(cancelled)
                    val fyEdge = min((y - y0).toFloat(), (y1 - 1 - y).toFloat()) / featherBand
                    val wy = fyEdge.coerceIn(0f, 1f)
                    val vNorm = (y - y0 + 0.5f) / roiH.toFloat()
                    val dy = vNorm * INPUT_SIZE - 0.5f
                    val dy0 = min(INPUT_SIZE - 1, max(0, floor(dy).toInt()))
                    val dy1 = min(INPUT_SIZE - 1, dy0 + 1)
                    val ty = (dy - dy0).coerceIn(0f, 1f)

                    val my = min(maskH - 1, max(0, (((y + 0.5f) / h.toFloat()) * maskH).toInt()))
                    val ym = max(0, y - 1)
                    val yp = min(h - 1, y + 1)

                    srcRef.readRow(ym, rowAbove)
                    srcRef.readRow(y, rowCurr)
                    srcRef.readRow(yp, rowBelow)
                    dst.readRow(y, outRow)

                    for (x in x0 until x1) {
                        val mx = min(maskW - 1, max(0, (((x + 0.5f) / w.toFloat()) * maskW).toInt()))
                        val skinM = (maskABytes[(my * maskW + mx) * 4].toInt() and 0xFF) / 255.0f
                        if (skinM <= 0.004f) continue

                        val fxEdge = min((x - x0).toFloat(), (x1 - 1 - x).toFloat()) / featherBand
                        val wx = fxEdge.coerceIn(0f, 1f)
                        val weight = skinM * min(wx, wy) * acneStrength
                        if (weight <= 0.001f) continue

                        val uNorm = (x - x0 + 0.5f) / roiW.toFloat()
                        val dx = uNorm * INPUT_SIZE - 0.5f
                        val dx0 = min(INPUT_SIZE - 1, max(0, floor(dx).toInt()))
                        val dx1 = min(INPUT_SIZE - 1, dx0 + 1)
                        val tx = (dx - dx0).coerceIn(0f, 1f)

                        val i00 = (dy0 * INPUT_SIZE + dx0) * 3
                        val i10 = (dy0 * INPUT_SIZE + dx1) * 3
                        val i01 = (dy1 * INPUT_SIZE + dx0) * 3
                        val i11 = (dy1 * INPUT_SIZE + dx1) * 3

                        val dR = (delta[i00] + (delta[i10] - delta[i00]) * tx) * (1f - ty) +
                            (delta[i01] + (delta[i11] - delta[i01]) * tx) * ty
                        val dG = (delta[i00 + 1] + (delta[i10 + 1] - delta[i00 + 1]) * tx) * (1f - ty) +
                            (delta[i01 + 1] + (delta[i11 + 1] - delta[i01 + 1]) * tx) * ty
                        val dB = (delta[i00 + 2] + (delta[i10 + 2] - delta[i00 + 2]) * tx) * (1f - ty) +
                            (delta[i01 + 2] + (delta[i11 + 2] - delta[i01 + 2]) * tx) * ty

                        val resMag = sqrt(dR * dR + dG * dG + dB * dB)
                        val curOff = x * srcChannels
                        val origR = rowCurr[curOff]
                        val origG = if (srcChannels > 1) rowCurr[curOff + 1] else origR
                        val origB = if (srcChannels > 2) rowCurr[curOff + 2] else origR

                        var baseR = origR
                        var baseG = origG
                        var baseB = origB

                        // Suppress local HF only where residual magnitude indicates a real blemish (resMag > 0.025f).
                        if (resMag > 0.025f) {
                            val t = ((resMag - 0.025f) / (0.11f - 0.025f)).coerceIn(0f, 1f)
                            val smoothT = t * t * (3.0f - 2.0f * t)
                            val hfSuppress = smoothT * 0.38f * weight
                            val xm = max(0, x - 1) * srcChannels
                            val xp = min(w - 1, x + 1) * srcChannels
                            val avgR = (rowAbove[curOff] + rowBelow[curOff] + rowCurr[xm] + rowCurr[xp]) * 0.25f
                            val avgG = if (srcChannels > 1) {
                                (rowAbove[curOff + 1] + rowBelow[curOff + 1] + rowCurr[xm + 1] + rowCurr[xp + 1]) * 0.25f
                            } else avgR
                            val avgB = if (srcChannels > 2) {
                                (rowAbove[curOff + 2] + rowBelow[curOff + 2] + rowCurr[xm + 2] + rowCurr[xp + 2]) * 0.25f
                            } else avgR
                            baseR = origR + (avgR - origR) * hfSuppress
                            baseG = origG + (avgG - origG) * hfSuppress
                            baseB = origB + (avgB - origB) * hfSuppress
                        }

                        val dOff = x * 3
                        outRow[dOff] = (baseR + dR * weight).coerceIn(0f, 1f)
                        outRow[dOff + 1] = (baseG + dG * weight).coerceIn(0f, 1f)
                        outRow[dOff + 2] = (baseB + dB * weight).coerceIn(0f, 1f)
                    }
                    dst.writeRow(y, outRow)
                }
            }

            return outputFrame ?: frame
        } catch (error: Throwable) {
            outputFrame?.close()
            throw error
        }
    }

    /** Computes `3x3` tent-filtered `(aiClean - aiInput)` matching `PortraitRetouch.swift` L2088-2119. */
    internal fun computeTentFilteredDelta(
        aiInput: FloatArray,
        aiClean: FloatArray,
        size: Int,
    ): FloatArray {
        val planeCount = size * size
        val rawDelta = FloatArray(planeCount * 3)
        for (i in rawDelta.indices) {
            rawDelta[i] = aiClean[i] - aiInput[i]
        }
        val delta = FloatArray(planeCount * 3)
        val inv16 = 1.0f / 16.0f
        for (y in 0 until size) {
            val ym = max(0, y - 1)
            val yp = min(size - 1, y + 1)
            for (x in 0 until size) {
                val xm = max(0, x - 1)
                val xp = min(size - 1, x + 1)
                val o = (y * size + x) * 3
                val idx00 = (ym * size + xm) * 3
                val idx10 = (ym * size + x) * 3
                val idx20 = (ym * size + xp) * 3
                val idx01 = (y * size + xm) * 3
                val idx21 = (y * size + xp) * 3
                val idx02 = (yp * size + xm) * 3
                val idx12 = (yp * size + x) * 3
                val idx22 = (yp * size + xp) * 3
                for (c in 0 until 3) {
                    val corners = rawDelta[idx00 + c] + rawDelta[idx20 + c] + rawDelta[idx02 + c] + rawDelta[idx22 + c]
                    val edges = rawDelta[idx10 + c] + rawDelta[idx01 + c] + rawDelta[idx21 + c] + rawDelta[idx12 + c]
                    delta[o + c] = (corners + 2.0f * edges + 4.0f * rawDelta[o + c]) * inv16
                }
            }
        }
        return delta
    }

    private fun runOrt512(session: OrtSession, aiInputHwc: FloatArray, size: Int): FloatArray? {
        val inputName = session.inputNames.firstOrNull() ?: return null
        val inputInfo = session.inputInfo[inputName]?.info as? ai.onnxruntime.TensorInfo ?: return null
        val shape = inputInfo.shape
        val isNchw = shape.size == 4 && (shape[1] == 3L || shape[1] == -1L) && shape[3] != 3L
        val planeCount = size * size
        val inputBuf = if (isNchw) {
            FloatArray(planeCount * 3).also { nchw ->
                for (i in 0 until planeCount) {
                    nchw[i] = aiInputHwc[i * 3]
                    nchw[planeCount + i] = aiInputHwc[i * 3 + 1]
                    nchw[planeCount * 2 + i] = aiInputHwc[i * 3 + 2]
                }
            }
        } else {
            aiInputHwc
        }
        val tensorShape = if (isNchw) {
            longArrayOf(1, 3, size.toLong(), size.toLong())
        } else {
            longArrayOf(1, size.toLong(), size.toLong(), 3)
        }

        val env = OrtEnvironment.getEnvironment()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(inputBuf), tensorShape).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { output ->
                val outTensor = output[0] as? OnnxTensor ?: return null
                val outShape = outTensor.info.shape
                val fb = outTensor.floatBuffer
                val rgb = FloatArray(planeCount * 3)
                var maxVal = 0f
                if (outShape.size == 4 && outShape[1] == 3L && outShape[2] == size.toLong() && outShape[3] == size.toLong()) {
                    for (i in 0 until planeCount) {
                        val r = fb.get(i)
                        val g = fb.get(planeCount + i)
                        val b = fb.get(planeCount * 2 + i)
                        maxVal = max(maxVal, max(r, max(g, b)))
                        val o = i * 3
                        rgb[o] = r
                        rgb[o + 1] = g
                        rgb[o + 2] = b
                    }
                } else if (outShape.size == 4 && outShape[3] == 3L && outShape[1] == size.toLong() && outShape[2] == size.toLong()) {
                    fb.get(rgb)
                    for (v in rgb) maxVal = max(maxVal, v)
                } else {
                    return null
                }
                val scale = if (maxVal > 2.0f) 1.0f / 255.0f else 1.0f
                for (i in rgb.indices) {
                    rgb[i] = (rgb[i] * scale).coerceIn(0f, 1f)
                }
                return rgb
            }
        }
    }

    private fun getOrLoadSession(context: Context, resolved: ResolvedModel): OrtSession {
        val (key, stamp, file) = when (resolved) {
            is ResolvedModel.ExternalFile -> Triple(resolved.file.absolutePath, resolved.file.lastModified(), resolved.file)
            is ResolvedModel.BundledAsset -> Triple("asset:${resolved.assetName}", 0L, null)
        }
        synchronized(sessionLock) {
            if (cachedKey == key && cachedStamp == stamp && cachedSession != null) {
                return cachedSession!!
            }
            runCatching { cachedSession?.close() }
            cachedSession = null
            clearInferenceCache()
            val env = OrtEnvironment.getEnvironment()
            val modelPath = file?.absolutePath
                ?: ModelStore.modelFile(context, resolved).absolutePath
            val session = OrtProviders.createSession(env, "skin_retouch_512", modelPath, null,
                Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
            cachedKey = key
            cachedStamp = stamp
            cachedSession = session
            return session
        }
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (Thread.currentThread().isInterrupted || cancelled()) {
            throw java.util.concurrent.CancellationException("已取消 AI 祛痘")
        }
    }
}
