package dev.cxo.filmpack.app.indigo

import dev.cxo.filmpack.app.DiagnosticCodes
import dev.cxo.filmpack.app.DiagnosticSeverity
import dev.cxo.filmpack.app.ExperimentalDiagnostic
import dev.cxo.filmpack.app.ExperimentalDiagnosticItem
import dev.cxo.filmpack.app.ExperimentalLinearFrame
import dev.cxo.filmpack.app.IndigoColorMode
import dev.cxo.filmpack.app.RawSrgb16Photo
import dev.cxo.filmpack.app.StageResult
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Port of iOS `IndigoRender.swift` + `IndigoRender.metal`:
 * - Supports `IndigoColorMode.LINEAR` (skips `RGBTables`) vs `IndigoColorMode.ADOBE_SDR` (applies `RGBTables`).
 * - Applies `ProfileGainTableMap2` / v1 in linear ProPhoto RGB (`srgbToPP`), optional `ProfileToneCurve`,
 *   and tetrahedral 3D LUT `RGBTables` interpolation with out-of-gamut headroom preservation.
 * - Operates row-by-row over off-heap [ExperimentalLinearFrame] and emits `INDIGO_GAINMAP_FALLBACK` on partial tag errors.
 */
internal object IndigoDngRenderer {
    const val STAGE_NAME = "indigo"

    private val srgbToPP = floatArrayOf(
        0.529317f, 0.330092f, 0.140588f,
        0.098368f, 0.873465f, 0.028169f,
        0.016879f, 0.117663f, 0.865457f,
    )
    private val ppToSRGB = floatArrayOf(
        2.034369f, -0.727635f, -0.306734f,
        -0.228827f, 1.231753f, -0.002927f,
        -0.008565f, -0.153273f, 1.161838f,
    )
    private val ppToAdobeRGB = floatArrayOf(
        1.398283f, -0.398283f, 0f,
        0f, 1f, 0f,
        0f, -0.042938f, 1.042938f,
    )
    private val adobeRGBToPP = floatArrayOf(
        0.715163f, 0.284837f, 0f,
        0f, 1f, 0f,
        0f, 0.041170f, 0.958830f,
    )
    private val ppToP3 = floatArrayOf(
        1.660491f, -0.587641f, -0.072850f,
        -0.124550f, 1.132900f, -0.008349f,
        -0.018151f, -0.100579f, 1.118730f,
    )
    private val p3ToPP = floatArrayOf(
        0.627404f, 0.329283f, 0.043313f,
        0.069097f, 0.919540f, 0.011362f,
        0.016391f, 0.088013f, 0.895595f,
    )
    private val ppToRec2020 = floatArrayOf(
        1.345787f, -0.255580f, -0.090207f,
        -0.028259f, 1.028259f, 0f,
        0f, -0.025792f, 1.025792f,
    )
    private val rec2020ToPP = floatArrayOf(
        0.746915f, 0.187347f, 0.065738f,
        0.020534f, 0.979466f, 0f,
        0.000516f, 0.024631f, 0.974853f,
    )

    private class PowLut(gamma: Float) {
        private val n = 4096
        private val table = FloatArray(n + 1) { i ->
            (i.toDouble() / n.toDouble()).pow(gamma.toDouble()).toFloat()
        }

        fun map(v: Float): Float {
            val x = v.coerceIn(0f, 1f) * n.toFloat()
            val i = min(x.toInt(), n - 1)
            val f = x - i.toFloat()
            return table[i] + (table[i + 1] - table[i]) * f
        }
    }

    private val gamma18Enc = PowLut(1f / 1.8f)
    private val gamma18Dec = PowLut(1.8f)
    private val gamma22Enc = PowLut(1f / 2.2f)
    private val gamma22Dec = PowLut(2.2f)

    private data class TableTransform(
        val table: DngProfile.RgbTable,
        val mask: DngProfile.SemanticMask?,
    ) {
        fun weight(v: Double, h: Double): Float {
            val m = mask ?: return 0f
            val x = h * m.fullWidth.toDouble() - m.left.toDouble() - 0.5
            val y = v * m.fullHeight.toDouble() - m.top.toDouble() - 0.5
            val x0 = floor(x).toInt()
            val y0 = floor(y).toInt()
            val dx = (x - x0.toDouble()).toFloat()
            val dy = (y - y0.toDouble()).toFloat()
            fun sample(col: Int, row: Int): Float =
                if (col in 0 until m.width && row in 0 until m.height) m.values[row * m.width + col] else 0f
            val top = sample(x0, y0) * (1f - dx) + sample(x0 + 1, y0) * dx
            val bot = sample(x0, y0 + 1) * (1f - dx) + sample(x0 + 1, y0 + 1) * dx
            return top * (1f - dy) + bot * dy
        }

        fun apply(ppRgb: FloatArray, out: FloatArray) {
            val inSpace = proPhotoToPrimaries(ppRgb[0], ppRgb[1], ppRgb[2], table.primaries)
            val c0 = inSpace[0].coerceIn(0f, 1f)
            val c1 = inSpace[1].coerceIn(0f, 1f)
            val c2 = inSpace[2].coerceIn(0f, 1f)
            val er = encodeGamma(c0, table.gamma)
            val eg = encodeGamma(c1, table.gamma)
            val eb = encodeGamma(c2, table.gamma)
            val lut = tetrahedralLookup(table, er, eg, eb)
            val dec0 = decodeGamma(lut[0], table.gamma)
            val dec1 = decodeGamma(lut[1], table.gamma)
            val dec2 = decodeGamma(lut[2], table.gamma)
            val pp = primariesToProPhoto(
                dec0 + (inSpace[0] - c0),
                dec1 + (inSpace[1] - c1),
                dec2 + (inSpace[2] - c2),
                table.primaries,
            )
            out[0] = pp[0]
            out[1] = pp[1]
            out[2] = pp[2]
        }
    }

    fun decodeToLinearFrame(
        photo: RawSrgb16Photo,
        cacheDir: File? = null,
        cancelled: () -> Boolean = { false },
    ): ExperimentalLinearFrame {
        require(photo.colorDomain == "indigo_linear_srgb" || photo.colorDomain == "srgb_encoded") {
            "Expected linear sRGB domain for Indigo renderer, got ${photo.colorDomain}"
        }
        val linearOne = photo.metadata.optDouble("linearOne", 16384.0).toFloat().coerceAtLeast(1f)
        val frame = ExperimentalLinearFrame(photo.width, photo.height, channels = 3, cacheDir = cacheDir)
        try {
            val shortRow = ShortArray(photo.width * 3)
            val floatRow = FloatArray(photo.width * 3)
            for (y in 0 until photo.height) {
                if (cancelled()) throw CancellationException("Indigo 解码已取消")
                photo.readRows(y, 1, shortRow)
                for (i in shortRow.indices) {
                    floatRow[i] = (shortRow[i].toInt() and 0xFFFF).toFloat() / linearOne
                }
                frame.writeRow(y, floatRow)
            }
            return frame
        } catch (t: Throwable) {
            runCatching { frame.close() }
            throw t
        }
    }

    fun render(
        frame: ExperimentalLinearFrame,
        profile: DngProfile?,
        mode: IndigoColorMode,
        applyBaselineExposure: Boolean = false,
        applyToneCurve: Boolean = false,
        cacheDir: File? = null,
        cancelled: () -> Boolean = { false },
    ): StageResult<ExperimentalLinearFrame> {
        if (cancelled()) throw CancellationException("Indigo 渲染已取消")
        if (profile == null) {
            return StageResult(frame)
        }
        val diagnostics = ArrayList<ExperimentalDiagnosticItem>(profile.diagnostics)
        val applyRgbTables = mode == IndigoColorMode.ADOBE_SDR

        val validTables = ArrayList<TableTransform>()
        if (applyRgbTables) {
            for (t in profile.tables) {
                val expectedCount = t.divisions * t.divisions * t.divisions * 3
                val validSpec = t.primaries in 0..4 &&
                    t.gamma in 0..4 &&
                    t.divisions in 2..32 &&
                    t.data.size == expectedCount
                if (!validSpec) {
                    diagnostics += ExperimentalDiagnostic.emit(
                        ExperimentalDiagnosticItem(
                            code = DiagnosticCodes.INDIGO_GAINMAP_FALLBACK,
                            stage = STAGE_NAME,
                            severity = DiagnosticSeverity.WARNING,
                            userMessage = "Indigo 色彩查找表异常，已安全跳过无效表",
                            detail = "table=${t.name} div=${t.divisions} prim=${t.primaries} gamma=${t.gamma}",
                        ),
                    )
                    continue
                }
                val mask = if (t.name.isEmpty()) null else profile.masks.firstOrNull { it.name == t.name }
                if (t.name.isNotEmpty() && mask == null) {
                    // Skip masked table whose semantic mask is missing.
                    continue
                }
                if (mask != null) {
                    val validMask = mask.width > 0 && mask.height > 0 &&
                        mask.fullWidth >= mask.width && mask.fullHeight >= mask.height &&
                        mask.left >= 0 && mask.top >= 0 &&
                        mask.left <= mask.fullWidth - mask.width &&
                        mask.top <= mask.fullHeight - mask.height &&
                        mask.values.size == mask.width * mask.height
                    if (!validMask) {
                        diagnostics += ExperimentalDiagnostic.emit(
                            ExperimentalDiagnosticItem(
                                code = DiagnosticCodes.INDIGO_GAINMAP_FALLBACK,
                                stage = STAGE_NAME,
                                severity = DiagnosticSeverity.WARNING,
                                userMessage = "Indigo 语义蒙版越界，已跳过对应局部色彩表",
                                detail = "mask=${mask.name}",
                            ),
                        )
                        continue
                    }
                }
                validTables += TableTransform(t, mask)
            }
        }

        val gm = profile.gainMap?.let { candidate ->
            val validGm = candidate.pointsV > 0 && candidate.pointsH > 0 && candidate.pointsN > 0 &&
                candidate.spacingV > 0.0 && candidate.spacingH > 0.0 &&
                candidate.weights.size == 5 &&
                candidate.gains.size == candidate.pointsV * candidate.pointsH * candidate.pointsN
            if (!validGm) {
                diagnostics += ExperimentalDiagnostic.emit(
                    ExperimentalDiagnosticItem(
                        code = DiagnosticCodes.INDIGO_GAINMAP_FALLBACK,
                        stage = STAGE_NAME,
                        severity = DiagnosticSeverity.WARNING,
                        userMessage = "Indigo 增益图元数据不完整，已安全回退无增益图输出",
                        detail = "invalid_gainmap_dimensions",
                    ),
                )
                null
            } else {
                candidate
            }
        }

        val curve = if (applyToneCurve) profile.toneCurve?.takeIf { it.size >= 4 && it.size % 2 == 0 } else null
        val baselineScale = if (applyBaselineExposure) {
            val ev = (profile.baselineExposure ?: 0.0) + (profile.baselineExposureOffset ?: 0.0)
            exp(ev * ln(2.0)).toFloat()
        } else {
            1.0f
        }

        if (gm == null && validTables.isEmpty() && curve == null && baselineScale == 1.0f) {
            return StageResult(frame, diagnostics)
        }

        val w = frame.width
        val h = frame.height
        val dst = ExperimentalLinearFrame(w, h, channels = 3, cacheDir = cacheDir)
        try {
            val gmLut = gm?.let { PowLut(it.gamma) }
            val crop = profile.cropInActiveArea
            val stepX = crop.width.toDouble() / w.toDouble()
            val stepY = crop.height.toDouble() / h.toDouble()
            val startX = crop.x.toDouble() + 0.5 * stepX
            val startY = crop.y.toDouble() + 0.5 * stepY
            val masked = validTables.filter { it.table.name.isNotEmpty() }
            val background = validTables.firstOrNull { it.table.name.isEmpty() }
            val sequential = profile.compositeSequential

            val rowBuf = FloatArray(w * 3)
            val pp = FloatArray(3)
            val tmpTableOut = FloatArray(3)
            val sumTable = FloatArray(3)

            for (y in 0 until h) {
                if (cancelled()) throw CancellationException("Indigo 渲染已取消")
                frame.readRow(y, rowBuf)
                val vPos = startY + y.toDouble() * stepY
                for (x in 0 until w) {
                    val p = x * 3
                    val r0 = rowBuf[p] * baselineScale
                    val g0 = rowBuf[p + 1] * baselineScale
                    val b0 = rowBuf[p + 2] * baselineScale

                    pp[0] = srgbToPP[0] * r0 + srgbToPP[1] * g0 + srgbToPP[2] * b0
                    pp[1] = srgbToPP[3] * r0 + srgbToPP[4] * g0 + srgbToPP[5] * b0
                    pp[2] = srgbToPP[6] * r0 + srgbToPP[7] * g0 + srgbToPP[8] * b0

                    if (gm != null && gmLut != null) {
                        val gain = gainAt(gm, gmLut, vPos, startX + x.toDouble() * stepX, pp[0], pp[1], pp[2])
                        pp[0] *= gain
                        pp[1] *= gain
                        pp[2] *= gain
                    }

                    if (curve != null) {
                        pp[0] = applyToneCurve(curve, pp[0])
                        pp[1] = applyToneCurve(curve, pp[1])
                        pp[2] = applyToneCurve(curve, pp[2])
                    }

                    if (validTables.isNotEmpty()) {
                        val hPos = startX + x.toDouble() * stepX
                        if (sequential) {
                            var maskedSum = 0f
                            for (t in masked) maskedSum += t.weight(vPos, hPos)
                            val bgW = max(0f, 1f - maskedSum)
                            for (t in validTables) {
                                val weight = if (t.table.name.isEmpty()) bgW else t.weight(vPos, hPos)
                                if (weight > 0f) {
                                    t.apply(pp, tmpTableOut)
                                    pp[0] += weight * (tmpTableOut[0] - pp[0])
                                    pp[1] += weight * (tmpTableOut[1] - pp[1])
                                    pp[2] += weight * (tmpTableOut[2] - pp[2])
                                }
                            }
                        } else {
                            sumTable[0] = 0f
                            sumTable[1] = 0f
                            sumTable[2] = 0f
                            var wSum = 0f
                            for (t in masked) {
                                val weight = t.weight(vPos, hPos)
                                if (weight > 0f) {
                                    t.apply(pp, tmpTableOut)
                                    sumTable[0] += weight * tmpTableOut[0]
                                    sumTable[1] += weight * tmpTableOut[1]
                                    sumTable[2] += weight * tmpTableOut[2]
                                    wSum += weight
                                }
                            }
                            val bgW = max(0f, 1f - wSum)
                            if (bgW > 0f) {
                                if (background != null) {
                                    background.apply(pp, tmpTableOut)
                                    sumTable[0] += bgW * tmpTableOut[0]
                                    sumTable[1] += bgW * tmpTableOut[1]
                                    sumTable[2] += bgW * tmpTableOut[2]
                                } else {
                                    sumTable[0] += bgW * pp[0]
                                    sumTable[1] += bgW * pp[1]
                                    sumTable[2] += bgW * pp[2]
                                }
                            }
                            val denom = max(1f, wSum)
                            pp[0] = sumTable[0] / denom
                            pp[1] = sumTable[1] / denom
                            pp[2] = sumTable[2] / denom
                        }
                    }

                    rowBuf[p] = ppToSRGB[0] * pp[0] + ppToSRGB[1] * pp[1] + ppToSRGB[2] * pp[2]
                    rowBuf[p + 1] = ppToSRGB[3] * pp[0] + ppToSRGB[4] * pp[1] + ppToSRGB[5] * pp[2]
                    rowBuf[p + 2] = ppToSRGB[6] * pp[0] + ppToSRGB[7] * pp[1] + ppToSRGB[8] * pp[2]
                }
                dst.writeRow(y, rowBuf)
            }
            return StageResult(dst, diagnostics)
        } catch (t: Throwable) {
            runCatching { dst.close() }
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            diagnostics += ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.INDIGO_GAINMAP_FALLBACK,
                    stage = STAGE_NAME,
                    severity = DiagnosticSeverity.ERROR,
                    userMessage = "Indigo DNG 色彩渲染异常，已安全回退原始线性画面",
                    detail = ExperimentalDiagnostic.describeError(t),
                ),
                cause = t,
            )
            return StageResult(frame, diagnostics)
        }
    }

    internal fun gainAt(
        m: DngProfile.GainMap,
        v: Double,
        h: Double,
        r: Float,
        g: Float,
        b: Float,
    ): Float = gainAt(m, PowLut(m.gamma), v, h, r, g, b)

    private fun gainAt(
        m: DngProfile.GainMap,
        gl: PowLut,
        v: Double,
        h: Double,
        r: Float,
        g: Float,
        b: Float,
    ): Float {
        val w = m.weights
        val minRgb = min(r, min(g, b))
        val maxRgb = max(r, max(g, b))
        val t = (w[0] * r + w[1] * g + w[2] * b + w[3] * minRgb + w[4] * maxRgb).coerceIn(0f, 1f)
        val fi = if (m.pointsN > 1) gl.map(t) * (m.pointsN - 1).toFloat() else 0f
        val i0 = min(fi.toInt(), m.pointsN - 1)
        val i1 = min(i0 + 1, m.pointsN - 1)
        val ft = fi - i0.toFloat()

        val vv = ((v - m.originV) / m.spacingV).coerceIn(0.0, (m.pointsV - 1).toDouble())
        val hh = ((h - m.originH) / m.spacingH).coerceIn(0.0, (m.pointsH - 1).toDouble())
        val v0 = vv.toInt()
        val h0 = hh.toInt()
        val v1 = min(v0 + 1, m.pointsV - 1)
        val h1 = min(h0 + 1, m.pointsH - 1)
        val fv = (vv - v0.toDouble()).toFloat()
        val fh = (hh - h0.toDouble()).toFloat()
        val n = m.pointsN

        fun tab(vi: Int, hi: Int): Float {
            val base = (vi * m.pointsH + hi) * n
            val a = m.gains[base + i0]
            val c = m.gains[base + i1]
            return a + (c - a) * ft
        }

        val top = tab(v0, h0) * (1f - fh) + tab(v0, h1) * fh
        val bot = tab(v1, h0) * (1f - fh) + tab(v1, h1) * fh
        return top * (1f - fv) + bot * fv
    }

    internal fun applyToneCurve(c: FloatArray, v: Float): Float {
        if (c.size < 4) return v
        val x = v.coerceIn(0f, 1f)
        var i = 0
        while (i + 3 < c.size && c[i + 2] < x) {
            i += 2
        }
        if (i + 3 >= c.size) return c[c.size - 1]
        val x0 = c[i]
        val y0 = c[i + 1]
        val x1 = c[i + 2]
        val y1 = c[i + 3]
        return if (x1 > x0) y0 + (y1 - y0) * (x - x0) / (x1 - x0) else y1
    }

    internal fun tetrahedralLookup(
        t: DngProfile.RgbTable,
        r: Float,
        g: Float,
        b: Float,
    ): FloatArray {
        val d = t.divisions
        val fr = r.coerceIn(0f, 1f) * (d - 1).toFloat()
        val fg = g.coerceIn(0f, 1f) * (d - 1).toFloat()
        val fb = b.coerceIn(0f, 1f) * (d - 1).toFloat()
        val r0 = min(fr.toInt(), d - 2)
        val g0 = min(fg.toInt(), d - 2)
        val b0 = min(fb.toInt(), d - 2)
        val r1 = r0 + 1
        val g1 = g0 + 1
        val b1 = b0 + 1
        val dr = fr - r0.toFloat()
        val dg = fg - g0.toFloat()
        val db = fb - b0.toFloat()
        val data = t.data

        fun idx(ri: Int, gi: Int, bi: Int): Int = ((ri * d + gi) * d + bi) * 3

        val i000 = idx(r0, g0, b0)
        val i111 = idx(r1, g1, b1)
        val c000r = data[i000]
        val c000g = data[i000 + 1]
        val c000b = data[i000 + 2]
        val c111r = data[i111]
        val c111g = data[i111 + 1]
        val c111b = data[i111 + 2]

        val outR: Float
        val outG: Float
        val outB: Float
        if (dr >= dg) {
            if (dg >= db) {
                val i100 = idx(r1, g0, b0)
                val i110 = idx(r1, g1, b0)
                outR = c000r + dr * (data[i100] - c000r) + dg * (data[i110] - data[i100]) + db * (c111r - data[i110])
                outG = c000g + dr * (data[i100 + 1] - c000g) + dg * (data[i110 + 1] - data[i100 + 1]) + db * (c111g - data[i110 + 1])
                outB = c000b + dr * (data[i100 + 2] - c000b) + dg * (data[i110 + 2] - data[i100 + 2]) + db * (c111b - data[i110 + 2])
            } else if (dr >= db) {
                val i100 = idx(r1, g0, b0)
                val i101 = idx(r1, g0, b1)
                outR = c000r + dr * (data[i100] - c000r) + db * (data[i101] - data[i100]) + dg * (c111r - data[i101])
                outG = c000g + dr * (data[i100 + 1] - c000g) + db * (data[i101 + 1] - data[i100 + 1]) + dg * (c111g - data[i101 + 1])
                outB = c000b + dr * (data[i100 + 2] - c000b) + db * (data[i101 + 2] - data[i100 + 2]) + dg * (c111b - data[i101 + 2])
            } else {
                val i001 = idx(r0, g0, b1)
                val i101 = idx(r1, g0, b1)
                outR = c000r + db * (data[i001] - c000r) + dr * (data[i101] - data[i001]) + dg * (c111r - data[i101])
                outG = c000g + db * (data[i001 + 1] - c000g) + dr * (data[i101 + 1] - data[i001 + 1]) + dg * (c111g - data[i101 + 1])
                outB = c000b + db * (data[i001 + 2] - c000b) + dr * (data[i101 + 2] - data[i001 + 2]) + dg * (c111b - data[i101 + 2])
            }
        } else {
            if (db > dg) {
                val i001 = idx(r0, g0, b1)
                val i011 = idx(r0, g1, b1)
                outR = c000r + db * (data[i001] - c000r) + dg * (data[i011] - data[i001]) + dr * (c111r - data[i011])
                outG = c000g + db * (data[i001 + 1] - c000g) + dg * (data[i011 + 1] - data[i001 + 1]) + dr * (c111g - data[i011 + 1])
                outB = c000b + db * (data[i001 + 2] - c000b) + dg * (data[i011 + 2] - data[i001 + 2]) + dr * (c111b - data[i011 + 2])
            } else if (db > dr) {
                val i010 = idx(r0, g1, b0)
                val i011 = idx(r0, g1, b1)
                outR = c000r + dg * (data[i010] - c000r) + db * (data[i011] - data[i010]) + dr * (c111r - data[i011])
                outG = c000g + dg * (data[i010 + 1] - c000g) + db * (data[i011 + 1] - data[i010 + 1]) + dr * (c111g - data[i011 + 1])
                outB = c000b + dg * (data[i010 + 2] - c000b) + db * (data[i011 + 2] - data[i010 + 2]) + dr * (c111b - data[i011 + 2])
            } else {
                val i010 = idx(r0, g1, b0)
                val i110 = idx(r1, g1, b0)
                outR = c000r + dg * (data[i010] - c000r) + dr * (data[i110] - data[i010]) + db * (c111r - data[i110])
                outG = c000g + dg * (data[i010 + 1] - c000g) + dr * (data[i110 + 1] - data[i010 + 1]) + db * (c111g - data[i110 + 1])
                outB = c000b + dg * (data[i010 + 2] - c000b) + dr * (data[i110 + 2] - data[i010 + 2]) + db * (c111b - data[i110 + 2])
            }
        }
        return floatArrayOf(outR, outG, outB)
    }

    private fun mul3x3(m: FloatArray, r: Float, g: Float, b: Float): FloatArray = floatArrayOf(
        m[0] * r + m[1] * g + m[2] * b,
        m[3] * r + m[4] * g + m[5] * b,
        m[6] * r + m[7] * g + m[8] * b,
    )

    private fun proPhotoToPrimaries(r: Float, g: Float, b: Float, primaries: Int): FloatArray = when (primaries) {
        0 -> mul3x3(ppToSRGB, r, g, b)
        1 -> mul3x3(ppToAdobeRGB, r, g, b)
        2 -> mul3x3(ppToP3, r, g, b)
        3 -> mul3x3(ppToRec2020, r, g, b)
        else -> floatArrayOf(r, g, b)
    }

    private fun primariesToProPhoto(r: Float, g: Float, b: Float, primaries: Int): FloatArray = when (primaries) {
        0 -> mul3x3(srgbToPP, r, g, b)
        1 -> mul3x3(adobeRGBToPP, r, g, b)
        2 -> mul3x3(p3ToPP, r, g, b)
        3 -> mul3x3(rec2020ToPP, r, g, b)
        else -> floatArrayOf(r, g, b)
    }

    private fun encodeGamma(x: Float, gammaType: Int): Float {
        val c = x.coerceIn(0f, 1f)
        return when (gammaType) {
            1 -> if (c <= 0.0031308f) 12.92f * c else 1.055f * c.pow(1f / 2.4f) - 0.055f
            2 -> gamma18Enc.map(c)
            3 -> gamma22Enc.map(c)
            4 -> {
                val alpha = 1.0992968f
                val beta = 0.018053969f
                if (c < beta) 4.5f * c else alpha * c.pow(0.45f) - (alpha - 1f)
            }
            else -> c
        }
    }

    private fun decodeGamma(x: Float, gammaType: Int): Float {
        val c = x.coerceIn(0f, 1f)
        return when (gammaType) {
            1 -> if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
            2 -> gamma18Dec.map(c)
            3 -> gamma22Dec.map(c)
            4 -> {
                val alpha = 1.0992968f
                val beta = 0.018053969f
                if (c < 4.5f * beta) c / 4.5f else ((c + (alpha - 1f)) / alpha).pow(1f / 0.45f)
            }
            else -> c
        }
    }
}
