package dev.cxo.filmpack.app.indigo

import android.content.Context
import android.net.Uri
import dev.cxo.filmpack.app.DiagnosticCodes
import dev.cxo.filmpack.app.DiagnosticSeverity
import dev.cxo.filmpack.app.ExperimentalDiagnostic
import dev.cxo.filmpack.app.ExperimentalDiagnosticItem
import dev.cxo.filmpack.app.NormalizedRect
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Parses Adobe DNG 1.6/1.7 metadata tags (`DNGProfile.swift`):
 * - `52543` (`RGBTables`)
 * - `52544` (`ProfileGainTableMap2`) & `52525` (`ProfileGainTableMap` v1)
 * - `50940` (`ProfileToneCurve`)
 * - `50730` / `51109` (`BaselineExposure` / `BaselineExposureOffset`)
 * - SubIFD `65540` semantic masks (`52526` name, `52536` MaskSubArea, uncompressed & Lossless JPEG SOF3)
 */
internal data class DngProfile(
    val isIndigo: Boolean = false,
    val orientation: Int = 1,
    val baselineExposure: Double? = null,
    val baselineExposureOffset: Double? = null,
    val cropInActiveArea: NormalizedRect = NormalizedRect(0f, 0f, 1f, 1f),
    val rawDisplaySize: Pair<Int, Int>? = null,
    val toneCurve: FloatArray? = null,
    val tables: List<RgbTable> = emptyList(),
    val compositeSequential: Boolean = false,
    val gainMap: GainMap? = null,
    val masks: List<SemanticMask> = emptyList(),
    val hasSupportedRawIfd: Boolean = false,
    val diagnostics: List<ExperimentalDiagnosticItem> = emptyList(),
) {
    val needsAdobeRender: Boolean
        get() = hasSupportedRawIfd && (tables.isNotEmpty() || gainMap != null)

    data class RgbTable(
        val name: String,
        val divisions: Int,
        val gamma: Int,
        val primaries: Int,
        val extendsGamut: Boolean,
        val data: FloatArray,
    )

    data class GainMap(
        val pointsV: Int,
        val pointsH: Int,
        val spacingV: Double,
        val spacingH: Double,
        val originV: Double,
        val originH: Double,
        val pointsN: Int,
        val weights: FloatArray,
        val gamma: Float,
        val gains: FloatArray,
    )

    data class SemanticMask(
        val name: String,
        val width: Int,
        val height: Int,
        val left: Int,
        val top: Int,
        val fullWidth: Int,
        val fullHeight: Int,
        val values: FloatArray,
    )
}

internal object DngTagParser {
    private const val STAGE_NAME = "indigo"

    fun parse(context: Context, uri: Uri): DngProfile? {
        if (uri.scheme == "file" && uri.path != null) {
            java.io.RandomAccessFile(uri.path!!, "r").use { raf ->
                return parse(FileChannelSource(raf.channel))
            }
        }
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            java.io.FileInputStream(pfd.fileDescriptor).use { fis ->
                return parse(FileChannelSource(fis.channel))
            }
        }
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: return null
        return parse(bytes)
    }

    fun parse(data: ByteArray): DngProfile? =
        if (data.size <= 16) null else parse(ByteArraySource(data))

    /**
     * Cheap probe that only reads the TIFF header/IFDs for the raw frame's display
     * size. Unlike [parse], it does not load tone curves, RGB tables, gain maps
     * or semantic masks, so it is safe to call from UI refresh paths.
     */
    fun probeDisplaySize(context: Context, uri: Uri): Pair<Int, Int>? {
        fun read(source: SeekableSource): Pair<Int, Int>? {
            val reader = TiffReader(source)
            if (!reader.valid) return null
            val ifd0 = reader.ifd(reader.u32(4).toLong()) ?: return null
            val orientation = ifd0[274]?.let { reader.uints(it).firstOrNull()?.toInt() } ?: 1
            val subIfds = (ifd0[330]?.let { reader.uints(it) } ?: emptyList()).mapNotNull { reader.ifd(it) }
            val anyRaw = (listOf(ifd0) + subIfds).firstOrNull { ifd ->
                val type = ifd[254]?.let { reader.uints(it).firstOrNull() } ?: 0L
                val photometric = ifd[262]?.let { reader.uints(it).firstOrNull() }
                type == 0L && (photometric == 32803L || photometric == 34892L)
            }
            return anyRaw?.let { displaySize(reader, it, orientation) }
        }
        return runCatching {
            if (uri.scheme == "file" && uri.path != null) {
                java.io.RandomAccessFile(uri.path!!, "r").use { raf -> read(FileChannelSource(raf.channel)) }
            } else {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    java.io.FileInputStream(pfd.fileDescriptor).use { fis -> read(FileChannelSource(fis.channel)) }
                }
            }
        }.getOrNull()
    }

    private fun parse(source: SeekableSource): DngProfile? {
        if (source.size <= 16L) return null
        val reader = TiffReader(source)
        if (!reader.valid) return null
        val ifd0 = reader.ifd(reader.u32(4).toLong()) ?: return null

        val diagnostics = ArrayList<ExperimentalDiagnosticItem>()
        fun warnFallback(detail: String, cause: Throwable? = null) {
            diagnostics += ExperimentalDiagnostic.emit(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.INDIGO_GAINMAP_FALLBACK,
                    stage = STAGE_NAME,
                    severity = DiagnosticSeverity.WARNING,
                    userMessage = "Indigo DNG 部分扩展标签解析异常，已安全回退基础色彩管线",
                    detail = detail,
                ),
                cause = cause,
            )
        }

        val orientation = ifd0[274]?.let { reader.uints(it).firstOrNull()?.toInt() } ?: 1
        val baselineExposure = ifd0[50730]?.takeIf { it.type == 10 && it.count == 1 }
            ?.let { reader.rationals(it, signed = true).firstOrNull() }
        val baselineExposureOffset = ifd0[51109]?.takeIf { it.type == 10 && it.count == 1 }
            ?.let { reader.rationals(it, signed = true).firstOrNull() }

        val toneCurve = ifd0[50940]?.let { entry ->
            val c = reader.floats(entry)
            val isIdentity = c.size == 4 && c[0] == 0f && c[1] == 0f && c[2] == 1f && c[3] == 1f
            if (c.size >= 4 && !isIdentity && c.all { it.isFinite() }) c else null
        }

        var tables: List<DngProfile.RgbTable> = emptyList()
        var compositeSequential = false
        ifd0[52543]?.let { entry ->
            try {
                val parsed = parseTables(reader.bytes(entry), little = reader.little)
                tables = parsed.first
                compositeSequential = parsed.second
            } catch (t: Throwable) {
                warnFallback("tag_52543_parse_error: ${t.message}", t)
            }
        }

        var gainMap: DngProfile.GainMap? = null
        ifd0[52544]?.let { entry ->
            val parsed = runCatching { parseGainMap2(reader.bytes(entry), little = reader.little) }.getOrNull()
            if (parsed != null) {
                gainMap = parsed
            } else {
                warnFallback("tag_52544_gainmap2_invalid")
            }
        }

        val profileName = ifd0[50936]?.let { reader.ascii(it) }
        val software = ifd0[305]?.let { reader.ascii(it) }
        val uniqueModel = ifd0[50708]?.let { reader.ascii(it) }
        val isIndigo = (profileName?.contains("Bonsai", ignoreCase = true) == true) ||
            (software?.contains("Indigo", ignoreCase = true) == true) ||
            (uniqueModel?.contains("Indigo", ignoreCase = true) == true)

        val subIfdOffsets = ifd0[330]?.let { reader.uints(it) } ?: emptyList()
        val subIfds = subIfdOffsets.mapNotNull { reader.ifd(it) }
        val allIfds = listOf(ifd0) + subIfds

        val anyRaw = allIfds.firstOrNull { ifd ->
            val type = ifd[254]?.let { reader.uints(it).firstOrNull() } ?: 0L
            val photometric = ifd[262]?.let { reader.uints(it).firstOrNull() }
            type == 0L && (photometric == 32803L || photometric == 34892L)
        }
        val rawDisplaySize = anyRaw?.let { displaySize(reader, it, orientation) }

        val hasAdobeMaps = tables.isNotEmpty() || gainMap != null
        val rawIfd = allIfds.firstOrNull { ifd ->
            val type = ifd[254]?.let { reader.uints(it).firstOrNull() } ?: 0L
            val photometric = ifd[262]?.let { reader.uints(it).firstOrNull() }
            val hasLocalGain1 = ifd[52525] != null || ifd0[52525] != null
            type == 0L && (photometric == 32803L || (photometric == 34892L && (isIndigo || hasAdobeMaps || hasLocalGain1)))
        }
        if (rawIfd == null) {
            return DngProfile(
                isIndigo = isIndigo,
                orientation = orientation,
                baselineExposure = baselineExposure,
                baselineExposureOffset = baselineExposureOffset,
                rawDisplaySize = rawDisplaySize,
                toneCurve = toneCurve,
                tables = tables,
                compositeSequential = compositeSequential,
                gainMap = gainMap,
                hasSupportedRawIfd = false,
                diagnostics = diagnostics,
            )
        }

        val crop = normalizedCrop(reader, rawIfd)
        if (gainMap == null) {
            val gm1Entry = ifd0[52525] ?: rawIfd[52525]
            if (gm1Entry != null) {
                val parsed = runCatching { parseGainMap1(reader.bytes(gm1Entry), little = reader.little) }.getOrNull()
                if (parsed != null) {
                    gainMap = parsed
                } else {
                    warnFallback("tag_52525_gainmap1_invalid")
                }
            }
        }

        val masks = ArrayList<DngProfile.SemanticMask>()
        for (sub in subIfds) {
            val subType = sub[254]?.let { reader.uints(it).firstOrNull() }
            if (subType == 65540L) {
                val mask = runCatching { parseMask(reader, sub) }.getOrNull()
                if (mask != null) {
                    masks += mask
                } else {
                    warnFallback("subifd_65540_mask_invalid")
                }
            }
        }

        return DngProfile(
            isIndigo = isIndigo,
            orientation = orientation,
            baselineExposure = baselineExposure,
            baselineExposureOffset = baselineExposureOffset,
            cropInActiveArea = crop,
            rawDisplaySize = rawDisplaySize,
            toneCurve = toneCurve,
            tables = tables,
            compositeSequential = compositeSequential,
            gainMap = gainMap,
            masks = masks,
            hasSupportedRawIfd = true,
            diagnostics = diagnostics,
        )
    }

    private fun displaySize(r: TiffReader, raw: Map<Int, TiffReader.Entry>, orientation: Int): Pair<Int, Int>? {
        var w = 0
        var h = 0
        raw[50720]?.takeIf { it.count == 2 }?.let { size ->
            val wh = if (size.type == 5) r.rationals(size, signed = false)
            else r.uints(size).map { it.toDouble() }
            if (wh.size >= 2) {
                w = wh[0].roundToInt()
                h = wh[1].roundToInt()
            }
        }
        if (w <= 0 || h <= 0) {
            w = raw[256]?.let { r.uints(it).firstOrNull()?.toInt() } ?: 0
            h = raw[257]?.let { r.uints(it).firstOrNull()?.toInt() } ?: 0
        }
        if (w <= 0 || h <= 0) return null
        return if (orientation >= 5) h to w else w to h
    }

    private fun normalizedCrop(r: TiffReader, raw: Map<Int, TiffReader.Entry>): NormalizedRect {
        val full = NormalizedRect(0f, 0f, 1f, 1f)
        val active = raw[50829]?.takeIf { it.count == 4 } ?: return full
        val origin = raw[50719]?.takeIf { it.count == 2 } ?: return full
        val size = raw[50720]?.takeIf { it.count == 2 } ?: return full

        val bounds = r.uints(active).map { it.toDouble() }
        if (bounds.size < 4) return full
        val width = bounds[3] - bounds[1]
        val height = bounds[2] - bounds[0]
        val xy = if (origin.type == 5) r.rationals(origin, signed = false) else r.uints(origin).map { it.toDouble() }
        val wh = if (size.type == 5) r.rationals(size, signed = false) else r.uints(size).map { it.toDouble() }
        if (xy.size < 2 || wh.size < 2) return full
        if (width <= 0.0 || height <= 0.0 || wh[0] <= 0.0 || wh[1] <= 0.0) return full
        if (xy[0] + wh[0] > width || xy[1] + wh[1] > height) return full
        return NormalizedRect(
            (xy[0] / width).toFloat(),
            (xy[1] / height).toFloat(),
            (wh[0] / width).toFloat(),
            (wh[1] / height).toFloat(),
        )
    }

    private fun parseTables(data: ByteArray, little: Boolean): Pair<List<DngProfile.RgbTable>, Boolean> {
        if (data.size < 8) return emptyList<DngProfile.RgbTable>() to false
        val b = ByteReader(data, little)
        val n = b.u32().toInt()
        val sequential = b.u32() == 1L
        require(n in 1..20) { "Invalid RGBTables count: $n" }
        val tables = ArrayList<DngProfile.RgbTable>(n)
        for (idx in 0 until n) {
            val ln = b.u16()
            val nameBytes = b.take(ln)
            val name = String(nameBytes, Charsets.UTF_8)
            val div = b.u8()
            val ptype = b.u8()
            val gamma = b.u8()
            val prim = b.u8()
            val extendsGamut = b.u8() == 1
            require(div in 2..32 && ptype in 0..2) { "Invalid table header div=$div ptype=$ptype" }
            val count = div * div * div * 3
            val vals = FloatArray(count)
            for (i in 0 until count) {
                vals[i] = when (ptype) {
                    0 -> b.u8() / 255f
                    1 -> b.u16() / 65535f
                    else -> b.f32()
                }
            }
            require(!b.overrun && vals.all { it.isFinite() }) { "RGBTable $idx truncated or non-finite" }
            tables += DngProfile.RgbTable(name, div, gamma, prim, extendsGamut, vals)
        }
        return tables to sequential
    }

    private fun parseGainMap2(data: ByteArray, little: Boolean): DngProfile.GainMap? {
        if (data.size < 64) return null
        val b = ByteReader(data, little)
        val v = b.u32().toInt()
        val h = b.u32().toInt()
        val sv = b.f64()
        val sh = b.f64()
        val ov = b.f64()
        val oh = b.f64()
        val n = b.u32().toInt()
        val w = FloatArray(5) { b.f32() }
        val dtype = b.u32().toInt()
        val gamma = b.f32()
        val gmin = b.f32()
        val gmax = b.f32()
        if (v <= 0 || h <= 0 || n <= 0 || n >= 10_000_000 || v > 10_000_000 / n / h) return null
        if (!sv.isFinite() || !sh.isFinite() || sv <= 0.0 || sh <= 0.0 || !ov.isFinite() || !oh.isFinite()) return null
        if (!w.all { it.isFinite() } || dtype !in 0..3 || gamma !in 0.25f..4.0f) return null
        val total = v * h * n
        val gains = FloatArray(total)
        for (i in 0 until total) {
            gains[i] = when (dtype) {
                0 -> gmin + (gmax - gmin) * (b.u8() / 255f)
                1 -> gmin + (gmax - gmin) * (b.u16() / 65535f)
                2 -> float16ToFloat(b.u16())
                else -> b.f32()
            }
        }
        if (b.overrun || !gains.all { it.isFinite() }) return null
        return DngProfile.GainMap(v, h, sv, sh, ov, oh, n, w, gamma, gains)
    }

    private fun parseGainMap1(data: ByteArray, little: Boolean): DngProfile.GainMap? {
        if (data.size < 64) return null
        val b = ByteReader(data, little)
        val v = b.u32().toInt()
        val h = b.u32().toInt()
        val sv = b.f64()
        val sh = b.f64()
        val ov = b.f64()
        val oh = b.f64()
        val n = b.u32().toInt()
        val w = FloatArray(5) { b.f32() }
        if (v <= 0 || h <= 0 || n <= 0 || n >= 10_000_000 || v > 10_000_000 / n / h) return null
        if (!sv.isFinite() || !sh.isFinite() || sv <= 0.0 || sh <= 0.0 || !ov.isFinite() || !oh.isFinite()) return null
        if (!w.all { it.isFinite() }) return null
        val gains = FloatArray(v * h * n) { b.f32() }
        if (b.overrun || !gains.all { it.isFinite() }) return null
        return DngProfile.GainMap(v, h, sv, sh, ov, oh, n, w, 1.0f, gains)
    }

    private fun parseMask(r: TiffReader, ifd: Map<Int, TiffReader.Entry>): DngProfile.SemanticMask? {
        val wVal = ifd[256]?.let { r.uints(it).firstOrNull() } ?: return null
        val hVal = ifd[257]?.let { r.uints(it).firstOrNull() } ?: return null
        val nameE = ifd[52526] ?: return null
        val name = r.ascii(nameE) ?: return null
        val w = wVal.toInt()
        val h = hVal.toInt()
        val compression = (ifd[259]?.let { r.uints(it).firstOrNull() } ?: 1L).toInt()
        val bits = (ifd[258]?.let { r.uints(it).firstOrNull() } ?: 8L).toInt()
        if (w <= 0 || h <= 0 || w > 50_000_000 / h || (bits != 8 && bits != 16)) return null
        val maxV = ((1 shl bits) - 1).toFloat()
        val values = FloatArray(w * h)

        val isTiled = ifd[322] != null
        val tw = (ifd[322]?.let { r.uints(it).firstOrNull() } ?: wVal).toInt()
        val th = ((ifd[323] ?: ifd[278])?.let { r.uints(it).firstOrNull() } ?: hVal).toInt()
        if (tw <= 0 || th <= 0) return null
        val offs = (ifd[324] ?: ifd[273])?.let { r.uints(it) } ?: emptyList()
        val cnts = (ifd[325] ?: ifd[279])?.let { r.uints(it) } ?: emptyList()
        val tilesAcross = max(1, (w + tw - 1) / tw)

        val pairCount = min(offs.size, cnts.size)
        for (i in 0 until pairCount) {
            val o = offs[i]
            val c = cnts[i]
            if (o < 0 || c <= 0 || o + c > r.size) continue
            val chunk = r.readSpan(o, c.toInt())
            val pix: IntArray
            val cw: Int
            val ch: Int
            when (compression) {
                7 -> {
                    val dec = LosslessJpeg.decode(chunk) ?: continue
                    pix = dec.pixels
                    cw = dec.width
                    ch = dec.height
                }
                1 -> {
                    cw = tw
                    ch = th
                    if (bits == 16) {
                        val b = ByteReader(chunk, r.little)
                        pix = IntArray(chunk.size / 2) { b.u16() }
                    } else {
                        pix = IntArray(chunk.size) { chunk[it].toInt() and 0xFF }
                    }
                }
                else -> continue
            }
            val ty = if (isTiled) i / tilesAcross else i
            val tx = if (isTiled) i % tilesAcross else 0
            for (y in 0 until ch) {
                val gy = ty * th + y
                if (gy >= h) break
                for (x in 0 until cw) {
                    val gx = tx * tw + x
                    val pIdx = y * cw + x
                    if (gx < w && pIdx < pix.size) {
                        values[gy * w + gx] = pix[pIdx].toFloat() / maxV
                    }
                }
            }
        }

        val areaEntry = ifd[52536]
        if (areaEntry != null && areaEntry.type == 4 && areaEntry.count == 4) {
            val bounds = r.uints(areaEntry)
            if (bounds.size == 4) {
                val top = bounds[0].toInt()
                val left = bounds[1].toInt()
                val fullWidth = bounds[2].toInt()
                val fullHeight = bounds[3].toInt()
                if (top >= 0 && left >= 0 && fullWidth >= w && fullHeight >= h &&
                    left <= fullWidth - w && top <= fullHeight - h
                ) {
                    return DngProfile.SemanticMask(name, w, h, left, top, fullWidth, fullHeight, values)
                }
            }
        }
        return DngProfile.SemanticMask(name, w, h, 0, 0, w, h, values)
    }

    private fun float16ToFloat(hbits: Int): Float {
        val mant = hbits and 0x03FF
        var exp = hbits and 0x7C00
        val sign = hbits and 0x8000
        if (exp == 0x7C00) {
            exp = 0x3FC00
        } else if (exp != 0) {
            exp += 0x1C000
            if (mant == 0 && exp > 0x1C400) {
                return java.lang.Float.intBitsToFloat((sign shl 16) or (exp shl 13) or 0x3FF)
            }
        } else if (mant != 0) {
            exp = 0x1C400
            var m = mant
            do {
                m = m shl 1
                exp -= 0x400
            } while ((m and 0x400) == 0)
            return java.lang.Float.intBitsToFloat((sign shl 16) or ((exp or (m and 0x3FF)) shl 13))
        }
        return java.lang.Float.intBitsToFloat((sign shl 16) or ((exp or mant) shl 13))
    }

    private interface SeekableSource {
        val size: Long
        fun readAt(offset: Long, length: Int): ByteArray
    }

    private class ByteArraySource(private val data: ByteArray) : SeekableSource {
        override val size: Long get() = data.size.toLong()
        override fun readAt(offset: Long, length: Int): ByteArray {
            if (offset < 0 || length <= 0 || offset >= data.size) return ByteArray(0)
            val end = min(data.size.toLong(), offset + length).toInt()
            return data.copyOfRange(offset.toInt(), end)
        }
    }

    private class FileChannelSource(private val channel: FileChannel) : SeekableSource {
        override val size: Long = channel.size()
        override fun readAt(offset: Long, length: Int): ByteArray {
            if (offset < 0 || length <= 0 || offset >= size) return ByteArray(0)
            val want = min(length.toLong(), size - offset).toInt()
            val buf = ByteBuffer.allocate(want)
            var pos = offset
            while (buf.hasRemaining()) {
                val n = channel.read(buf, pos)
                if (n <= 0) break
                pos += n
            }
            return buf.array().copyOf(buf.position())
        }
    }

    private class TiffReader(private val source: SeekableSource) {
        data class Entry(val type: Int, val count: Int, val valueOffset: Long)

        val size: Long get() = source.size
        private val header = source.readAt(0L, 8)
        val little: Boolean = header.size >= 2 && header[0] == 'I'.code.toByte() && header[1] == 'I'.code.toByte()
        val valid: Boolean = header.size >= 8 &&
            ((header[0] == 'I'.code.toByte() && header[1] == 'I'.code.toByte()) ||
                (header[0] == 'M'.code.toByte() && header[1] == 'M'.code.toByte()))

        fun readSpan(offset: Long, length: Int): ByteArray = source.readAt(offset, length)

        private fun u16(buf: ByteArray, o: Int): Int {
            val a = buf[o].toInt() and 0xFF
            val b = buf[o + 1].toInt() and 0xFF
            return if (little) a or (b shl 8) else (a shl 8) or b
        }

        private fun u32(buf: ByteArray, o: Int): Long {
            val a = u16(buf, o).toLong()
            val b = u16(buf, o + 2).toLong()
            return if (little) a or (b shl 16) else (a shl 16) or b
        }

        fun u32(offset: Long): Long {
            val buf = source.readAt(offset, 4)
            return if (buf.size < 4) 0L else u32(buf, 0)
        }

        fun typeSize(type: Int): Int = when (type) {
            1, 2, 6, 7 -> 1
            3, 8 -> 2
            4, 9, 11, 13 -> 4
            5, 10, 12, 16, 17, 18 -> 8
            else -> 1
        }

        fun ifd(offset: Long): Map<Int, Entry>? {
            if (offset <= 0L || offset + 2L > source.size) return null
            val cntBuf = source.readAt(offset, 2)
            if (cntBuf.size < 2) return null
            val n = u16(cntBuf, 0)
            if (n <= 0 || n >= 1000 || offset + 2L + n * 12L > source.size) return null
            val raw = source.readAt(offset + 2L, n * 12)
            if (raw.size < n * 12) return null
            val out = HashMap<Int, Entry>(n)
            for (i in 0 until n) {
                val e = i * 12
                val tag = u16(raw, e)
                val type = u16(raw, e + 2)
                val count = u32(raw, e + 4).toInt()
                if (count < 0) continue
                val total = count.toLong() * typeSize(type).toLong()
                val vo = if (total <= 4L) offset + 2L + e + 8L else u32(raw, e + 8)
                out[tag] = Entry(type, count, vo)
            }
            return out
        }

        fun bytes(e: Entry): ByteArray {
            val len = e.count.toLong() * typeSize(e.type).toLong()
            if (e.valueOffset < 0L || len <= 0L || len > 64_000_000L || e.valueOffset + len > source.size) {
                return ByteArray(0)
            }
            return source.readAt(e.valueOffset, len.toInt())
        }

        fun ascii(e: Entry): String? {
            val raw = bytes(e)
            if (raw.isEmpty()) return null
            val end = raw.indexOf(0.toByte()).let { if (it < 0) raw.size else it }
            return String(raw, 0, end, Charsets.UTF_8)
        }

        fun uints(e: Entry): List<Long> {
            val data = bytes(e)
            if (data.isEmpty()) return emptyList()
            val itemSize = typeSize(e.type)
            val count = min(e.count, data.size / max(1, itemSize))
            return List(count) { i ->
                when (e.type) {
                    3, 8 -> u16(data, i * 2).toLong()
                    1, 7 -> (data[i].toInt() and 0xFF).toLong()
                    else -> u32(data, i * 4)
                }
            }
        }

        fun rationals(e: Entry, signed: Boolean): List<Double> {
            val data = bytes(e)
            val count = min(e.count, data.size / 8)
            return List(count) { i ->
                val n = u32(data, i * 8)
                val d = u32(data, i * 8 + 4)
                val nv = if (signed) n.toInt().toDouble() else n.toDouble()
                val dv = if (signed) d.toInt().toDouble() else d.toDouble()
                if (dv == 0.0) 0.0 else nv / dv
            }
        }

        fun floats(e: Entry): FloatArray {
            val data = bytes(e)
            val count = min(e.count, data.size / 4)
            return FloatArray(count) { i ->
                java.lang.Float.intBitsToFloat(u32(data, i * 4).toInt())
            }
        }
    }

    private class ByteReader(private val data: ByteArray, private val little: Boolean) {
        var pos = 0
        var overrun = false

        private fun byte(): Int {
            if (pos >= data.size) {
                overrun = true
                return 0
            }
            return data[pos++].toInt() and 0xFF
        }

        fun u8(): Int = byte()
        fun u16(): Int {
            val a = byte()
            val b = byte()
            return if (little) a or (b shl 8) else (a shl 8) or b
        }

        fun u32(): Long {
            val a = u16().toLong()
            val b = u16().toLong()
            return if (little) a or (b shl 16) else (a shl 16) or b
        }

        fun u64(): Long {
            val a = u32()
            val b = u32()
            return if (little) a or (b shl 32) else (a shl 32) or b
        }

        fun f32(): Float = java.lang.Float.intBitsToFloat(u32().toInt())
        fun f64(): Double = java.lang.Double.longBitsToDouble(u64())
        fun take(n: Int): ByteArray {
            if (n <= 0) return ByteArray(0)
            if (pos + n > data.size) {
                overrun = true
                pos = data.size
                return ByteArray(0)
            }
            val out = data.copyOfRange(pos, pos + n)
            pos += n
            return out
        }
    }

    internal object LosslessJpeg {
        private class Huff {
            val bits = IntArray(17)
            val vals = IntArray(256)
            val maxcode = IntArray(18) { -1 }
            val valptr = IntArray(17)
            val mincode = IntArray(17)

            fun build() {
                var code = 0
                var k = 0
                for (l in 1..16) {
                    valptr[l] = k
                    mincode[l] = code
                    code += bits[l]
                    k += bits[l]
                    maxcode[l] = if (bits[l] > 0) code - 1 else -1
                    code = code shl 1
                }
            }
        }

        data class Decoded(val pixels: IntArray, val width: Int, val height: Int)

        fun decode(d: ByteArray): Decoded? {
            if (d.size <= 4 || (d[0].toInt() and 0xFF) != 0xFF || (d[1].toInt() and 0xFF) != 0xD8) {
                return null
            }
            val huff = Array(4) { Huff() }
            var w = 0
            var h = 0
            var pBits = 8
            var cCount = 0
            var pred = 1
            var pt = 0
            val tbl = IntArray(4)
            var pos = 2
            var foundScan = false

            fun u8At(idx: Int): Int = d[idx].toInt() and 0xFF

            while (pos + 4 <= d.size) {
                if (u8At(pos) != 0xFF) {
                    pos += 1
                    continue
                }
                val m = u8At(pos + 1)
                pos += 2
                if (pos + 2 > d.size) break
                val len = (u8At(pos) shl 8) or u8At(pos + 1)
                if (len < 2 || len > d.size - pos) return null
                when (m) {
                    0xC3 -> {
                        if (len < 8) return null
                        pBits = u8At(pos + 2)
                        h = (u8At(pos + 3) shl 8) or u8At(pos + 4)
                        w = (u8At(pos + 5) shl 8) or u8At(pos + 6)
                        cCount = u8At(pos + 7)
                        pos += len
                    }
                    0xC4 -> {
                        val end = pos + len
                        pos += 2
                        while (pos < end) {
                            if (end - pos < 17) return null
                            val id = u8At(pos) and 3
                            pos += 1
                            var n = 0
                            for (i in 1..16) {
                                val cnt = u8At(pos)
                                huff[id].bits[i] = cnt
                                n += cnt
                                pos += 1
                            }
                            if (n > 256 || n > end - pos) return null
                            for (i in 0 until n) {
                                huff[id].vals[i] = u8At(pos)
                                pos += 1
                            }
                            huff[id].build()
                        }
                    }
                    0xDA -> {
                        if (len < 8) return null
                        val ns = u8At(pos + 2)
                        if (ns !in 1..4 || ns != cCount || len < 6 + ns * 2) return null
                        for (i in 0 until ns) {
                            val table = u8At(pos + 4 + i * 2) ushr 4
                            if (table !in huff.indices) return null
                            tbl[i] = table
                        }
                        pred = u8At(pos + 3 + ns * 2)
                        pt = u8At(pos + 5 + ns * 2) and 15
                        pos += len
                        foundScan = true
                    }
                    else -> pos += len
                }
                if (foundScan) break
            }
            if (!foundScan || w <= 0 || h <= 0 || pBits !in 2..16 || pt >= pBits || pred !in 1..7) return null
            if (w.toLong() * h * cCount > 64L * 1024 * 1024) return null

            var bitbuf = 0L
            var bitcnt = 0

            fun getbyte(): Long {
                if (pos >= d.size) return 0L
                val c = u8At(pos)
                pos += 1
                if (c == 0xFF) {
                    if (pos < d.size && u8At(pos) == 0) {
                        pos += 1
                    } else {
                        pos -= 1
                        return 0L
                    }
                }
                return c.toLong()
            }

            fun getbits(n: Int): Int {
                while (bitcnt < n) {
                    bitbuf = (bitbuf shl 8) or getbyte()
                    bitcnt += 8
                }
                val v = ((bitbuf ushr (bitcnt - n)) and ((1L shl n) - 1L)).toInt()
                bitcnt -= n
                return v
            }

            fun decodeSym(hf: Huff): Int {
                var code = 0
                for (l in 1..16) {
                    code = (code shl 1) or getbits(1)
                    if (hf.bits[l] > 0 && code <= hf.maxcode[l]) {
                        return hf.vals[hf.valptr[l] + code - hf.mincode[l]]
                    }
                }
                return 0
            }

            val outW = w * cCount
            val out = IntArray(outW * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    for (c in 0 until cCount) {
                        val t = decodeSym(huff[tbl[c]])
                        var diff = 0
                        if (t == 16) {
                            diff = -32768
                        } else if (t > 0) {
                            diff = getbits(t)
                            if ((diff and (1 shl (t - 1))) == 0) {
                                diff -= (1 shl t) - 1
                            }
                        }
                        val idx = y * outW + x * cCount + c
                        val px = when {
                            x == 0 && y == 0 -> 1 shl max(0, pBits - pt - 1)
                            y == 0 -> out[idx - cCount]
                            x == 0 -> out[idx - outW]
                            else -> {
                                val a = out[idx - cCount]
                                val b = out[idx - outW]
                                val cc = out[idx - outW - cCount]
                                when (pred) {
                                    2 -> b
                                    3 -> cc
                                    4 -> a + b - cc
                                    5 -> a + ((b - cc) shr 1)
                                    6 -> b + ((a - cc) shr 1)
                                    7 -> (a + b) shr 1
                                    else -> a
                                }
                            }
                        }
                        out[idx] = (px + diff) and 0xFFFF
                    }
                }
            }
            return Decoded(out, outW, h)
        }
    }
}
