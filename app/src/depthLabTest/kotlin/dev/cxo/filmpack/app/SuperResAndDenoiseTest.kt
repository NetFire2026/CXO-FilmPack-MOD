package dev.cxo.filmpack.app

import android.net.Uri
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.denoise.DenoiseEngine
import dev.cxo.filmpack.app.denoise.DenoiseMath
import dev.cxo.filmpack.app.denoise.DenoiseTileModel
import dev.cxo.filmpack.app.indigo.DngProfile
import dev.cxo.filmpack.app.indigo.DngTagParser
import dev.cxo.filmpack.app.indigo.IndigoDngRenderer
import dev.cxo.filmpack.app.superres.Lanczos3Resampler
import dev.cxo.filmpack.app.superres.SuperResEngine
import dev.cxo.filmpack.app.superres.SuperResPlan
import dev.cxo.filmpack.app.superres.SuperResTileModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

@Suppress("DEPRECATION")
class SuperResAndDenoiseTest : InstrumentationTestCase() {

    fun testDenoiseNonBayerBypassAndMissingModelDiagnostics() {
        val context = instrumentation.targetContext
        ExperimentalLinearFrame(64, 48, channels = 3, cacheDir = context.cacheDir).use { frame ->
            frame.fill(0.25f)
            val cfg = DenoiseConfig(enabled = true, model = DenoiseModel.DRUNET)

            // 1. Non-Bayer (ProRAW / Indigo / JPEG) -> skip + DENOISE_NON_RAW_SKIPPED
            val nonRawRes = DenoiseEngine.apply(
                context = context,
                frame = frame,
                config = cfg,
                isCameraBayerRaw = false,
                interactive = false,
            )
            check(nonRawRes.value === frame)
            check(nonRawRes.diagnostics.any { it.code == DiagnosticCodes.DENOISE_NON_RAW_SKIPPED }) {
                "Expected DENOISE_NON_RAW_SKIPPED, got ${nonRawRes.diagnostics}"
            }

            // 2. Camera Bayer RAW with missing external ONNX -> safe passthrough + DENOISE_MODEL_MISSING
            val missingRes = DenoiseEngine.apply(
                resolveModel = { _, _ -> null },
                context = context,
                frame = frame,
                config = cfg,
                isCameraBayerRaw = true,
                interactive = false,
            )
            check(missingRes.value === frame)
            check(missingRes.diagnostics.any { it.code == DiagnosticCodes.DENOISE_MODEL_MISSING }) {
                "Expected DENOISE_MODEL_MISSING, got ${missingRes.diagnostics}"
            }
        }
    }

    fun testDenoiseMockTileModelMeanShiftYCbCrAndMmap() {
        val context = instrumentation.targetContext
        val w = 72
        val h = 56
        // Force file-backed mmap path using small threshold
        ExperimentalLinearFrame(
            width = w,
            height = h,
            channels = 3,
            cacheDir = context.cacheDir,
            mmapThresholdBytes = 1024L,
        ).use { frame ->
            check(frame.isFileBacked)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val alt = if ((x + y) % 2 == 0) 0.12f else -0.12f
                    // High-frequency chroma noise + constant mid-grey base
                    frame.setPixel(x, y, 0.50f + alt, 0.50f, 0.50f - alt)
                }
            }
            val mockModel = object : DenoiseTileModel {
                override val channels: Int = 4
                override fun run(inputNchw: FloatArray): FloatArray {
                    val area = DenoiseMath.TILE_SIZE * DenoiseMath.TILE_SIZE
                    val out = FloatArray(3 * area)
                    // Predict clean constant 0.5 with slight bias (+0.05 in encoded space)
                    val peak = 0.62f
                    val encodedClean = DenoiseMath.encode(0.50f, 10f, peak) + 0.05f
                    out.fill(encodedClean)
                    return out
                }

                override fun close() {}
            }
            val cfg = DenoiseConfig(
                enabled = true,
                model = DenoiseModel.DRUNET,
                lumaStrength = 0.0f,
                chromaStrength = 1.0f,
            )
            val res = DenoiseEngine.apply(
                context = context,
                frame = frame,
                config = cfg,
                isCameraBayerRaw = true,
                interactive = false,
                iso = 800f,
                tileModelOverride = mockModel,
            )
            check(res.diagnostics.isEmpty())
            check(res.value !== frame)
            res.value.use { out ->
                val px0 = FloatArray(3)
                val px1 = FloatArray(3)
                out.getPixel(10, 10, px0)
                out.getPixel(11, 10, px1)
                // Chroma noise removed while global mean-shift bias was compensated
                check(abs(px0[0] - px0[2]) < 0.05f) { "Chroma noise was not suppressed: ${px0.contentToString()}" }
                val avgG = (px0[1] + px1[1]) * 0.5f
                check(abs(avgG - 0.50f) < 0.03f) { "Mean-shift compensation failed: avgG=$avgG" }
            }
        }
    }

    fun testSuperResPlanFallbackAndDetailBlend() {
        val context = instrumentation.targetContext

        val pLow = SuperResPlan.plan(1600, 1200)
        check(pLow.passes == 2 && pLow.outputWCheck(6400, 4800))
        val p24 = SuperResPlan.plan(6000, 4000)
        check(p24.passes == 1 && p24.needsDownscaleCap && p24.outputPixels <= 50_000_000L)
        val p50 = SuperResPlan.plan(10000, 5000)
        check(p50.bypassedBecauseAlreadyHighRes && p50.passes == 0)

        // 1. >= 50MP bypass
        ExperimentalLinearFrame(10000, 5000, channels = 3, cacheDir = context.cacheDir).use { big ->
            val resBig = SuperResEngine.apply(
                context = context,
                frame = big,
                config = SuperResConfig(enabled = true, detail = 0.75f),
                interactive = false,
            )
            check(resBig.value === big)
            check(resBig.diagnostics.any { it.code == DiagnosticCodes.SUPERRES_50MP_CAP_CLAMPED })
        }

        // 2. Missing sr_x2_512.onnx -> Lanczos-3 fallback + SUPERRES_MODEL_MISSING
        // Use 2000x1600 (> 3.1MP -> 1x 2x pass = 4000x3200) or smaller 64x48 (<= 3.1MP -> 4x = 256x192)
        ExperimentalLinearFrame(64, 48, channels = 3, cacheDir = context.cacheDir).use { small ->
            for (y in 0 until 48) {
                for (x in 0 until 64) {
                    small.setPixel(x, y, x / 63f, y / 47f, 0.5f)
                }
            }
            val missing = SuperResEngine.apply(
                resolveModel = { _, _ -> null },
                context = context,
                frame = small,
                config = SuperResConfig(enabled = true, detail = 0.75f),
                interactive = false,
            )
            check(missing.diagnostics.any { it.code == DiagnosticCodes.SUPERRES_MODEL_MISSING })
            missing.value.use { upscaled ->
                check(upscaled.width == 256 && upscaled.height == 192)
            }

            // 3. Mock SuperResTileModel + detail blend check
            val constantSmall = FloatArray(4 * 4 * 3) { 0.42f }
            val lanczosUpscaled = Lanczos3Resampler.resizeRgbArray(constantSmall, 4, 4, 8, 8)
            check(lanczosUpscaled.all { abs(it - 0.42f) < 0.02f })
            val mockSr = object : SuperResTileModel {
                override val tileSize: Int = 64
                override val overlap: Int = 8
                override fun inferX2(inputNchw: FloatArray): FloatArray =
                    FloatArray(128 * 128 * 3) { 0.9f }

                override fun close() {}
            }
            val aiFull = SuperResEngine.apply(
                context = context,
                frame = small,
                config = SuperResConfig(enabled = true, detail = 1.0f),
                interactive = false,
                tileModelOverride = mockSr,
            )
            val lanczosOnly = SuperResEngine.apply(
                context = context,
                frame = small,
                config = SuperResConfig(enabled = true, detail = 0.0f),
                interactive = false,
                tileModelOverride = mockSr,
            )
            aiFull.value.use { ai ->
                lanczosOnly.value.use { lz ->
                    val pAi = FloatArray(3)
                    val pLz = FloatArray(3)
                    ai.getPixel(10, 10, pAi)
                    lz.getPixel(10, 10, pLz)
                    check(abs(pAi[0] - 0.9f) < 0.02f)
                    check(pLz[0] < 0.2f)
                }
            }
        }
    }

    private fun SuperResPlan.outputWCheck(w: Int, h: Int): Boolean = outputWidth == w && outputHeight == h

    fun testIndigoTagParserRendererModesAndBridgeGate() {
        val context = instrumentation.targetContext

        // 1. Build synthetic little-endian Indigo DNG byte payload with tags 52543, 52544, 50940, SubIFD 0 & 65540
        val dngBytes = buildSyntheticIndigoDng()
        val parsed = requireNotNull(DngTagParser.parse(dngBytes))
        check(parsed.isIndigo)
        check(parsed.hasSupportedRawIfd)
        check(parsed.gainMap != null)
        check(parsed.tables.size == 1)
        check(parsed.masks.size == 1 && parsed.masks[0].name == "sky")
        check(parsed.toneCurve != null)

        // 2. IndigoColorMode.LINEAR skips RGBTables, while ADOBE_SDR applies RGBTables
        ExperimentalLinearFrame(16, 16, channels = 3, cacheDir = context.cacheDir).use { frame ->
            frame.fill(0.4f)
            val linRes = IndigoDngRenderer.render(frame, parsed, IndigoColorMode.LINEAR)
            val sdrRes = IndigoDngRenderer.render(frame, parsed, IndigoColorMode.ADOBE_SDR)
            check(linRes.diagnostics.isEmpty() && sdrRes.diagnostics.isEmpty())
            linRes.value.use { linOut ->
                sdrRes.value.use { sdrOut ->
                    val pLin = FloatArray(3)
                    val pSdr = FloatArray(3)
                    linOut.getPixel(8, 8, pLin)
                    sdrOut.getPixel(8, 8, pSdr)
                    // GainMap applies 2.0x in LINEAR, while ADOBE_SDR also applies RGBTable (maps -> ~0.1)
                    check(abs(pLin[0] - 0.8f) < 0.05f) { "Expected GainMap 2x in LINEAR, got ${pLin.contentToString()}" }
                    check(pSdr[0] < 0.35f) { "Expected RGBTable tint in ADOBE_SDR, got ${pSdr.contentToString()}" }
                }
            }
        }

        // 3. Partial/invalid GainMap emits INDIGO_GAINMAP_FALLBACK safely
        val brokenProfile = parsed.copy(
            gainMap = DngProfile.GainMap(
                pointsV = 2,
                pointsH = 2,
                spacingV = 1.0,
                spacingH = 1.0,
                originV = 0.0,
                originH = 0.0,
                pointsN = 1,
                weights = floatArrayOf(1f, 0f, 0f, 0f, 0f),
                gamma = 1f,
                gains = floatArrayOf(1f), // wrong size (1 != 4)
            ),
        )
        ExperimentalLinearFrame(8, 8, channels = 3, cacheDir = context.cacheDir).use { frame ->
            frame.fill(0.5f)
            val fbRes = IndigoDngRenderer.render(frame, brokenProfile, IndigoColorMode.LINEAR)
            check(fbRes.diagnostics.any { it.code == DiagnosticCodes.INDIGO_GAINMAP_FALLBACK })
        }

        // 4. Native Indigo bridge safely returns null on non-DNG / ordinary TIFF / non-Indigo inputs
        val tempJpg = File(context.cacheDir, "indigo-nonraw-test.jpg")
        val tempOut = File(context.cacheDir, "indigo-nonraw-out.rgb16")
        try {
            val bmp = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
            tempJpg.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
            bmp.recycle()
            val probe = RawCancellationProbe { false }
            val result = NativeRawBridge.decodeIndigoLinearDng(tempJpg.absolutePath, tempOut.absolutePath, probe)
            check(result == null) { "JPEG must return null from decodeIndigoLinearDng" }
            RawPhotoStore(context).use { store ->
                check(store.openIndigoLinearDng(Uri.fromFile(tempJpg)) == null)
            }
        } finally {
            tempJpg.delete()
            tempOut.delete()
        }
    }

    private fun buildSyntheticIndigoDng(): ByteArray {
        val out = ByteArrayOutputStream()
        fun writeU16(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }
        fun writeU32(v: Long) {
            out.write((v and 0xFF).toInt())
            out.write(((v ushr 8) and 0xFF).toInt())
            out.write(((v ushr 16) and 0xFF).toInt())
            out.write(((v ushr 24) and 0xFF).toInt())
        }
        fun leBytes(block: ByteBuffer.() -> Unit): ByteArray {
            val buf = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
            buf.block()
            return buf.array().copyOf(buf.position())
        }

        val softwareBytes = "Project Indigo 1.0\u0000".toByteArray(Charsets.UTF_8)
        // RGBTable (1 background table, div=2, type=u8, gamma=0 linear, prim=0 sRGB, all outputs ~0.1)
        val rgbTableBytes = leBytes {
            putInt(1) // count
            putInt(0) // sequential = false
            putShort(0) // nameLen = 0 (background)
            put(2) // div = 2
            put(0) // ptype = 0 (u8)
            put(0) // gamma = 0 (linear)
            put(0) // primaries = 0 (sRGB)
            put(0) // extendsGamut = 0
            repeat(2 * 2 * 2 * 3) { put(26.toByte()) } // ~0.102
        }
        // GainMap2 (1x1 grid, 1 entry = 2.0f)
        val gainMap2Bytes = leBytes {
            putInt(1); putInt(1)
            putDouble(1.0); putDouble(1.0); putDouble(0.0); putDouble(0.0)
            putInt(1)
            putFloat(1f); putFloat(0f); putFloat(0f); putFloat(0f); putFloat(0f)
            putInt(3) // f32
            putFloat(1f); putFloat(1f); putFloat(2f)
            putFloat(2.0f)
        }
        val toneCurveBytes = leBytes {
            putFloat(0f); putFloat(0f); putFloat(0.5f); putFloat(0.6f); putFloat(1f); putFloat(1f)
        }
        // 4 bytes in TIFF ASCII is stored inline in valueOffset; make inline little-endian "sky\0"
        val skyInlineValue = (('s'.code) or ('k'.code shl 8) or ('y'.code shl 16)).toLong()
        val maskPixels = ByteArray(16) { 255.toByte() } // 4x4 mask = 1.0

        // TIFF header (8 bytes)
        out.write('I'.code); out.write('I'.code)
        writeU16(42)
        writeU32(8) // IFD0 offset

        // Layout: IFD0 (8 entries = 2 + 8*12 + 4 = 102 bytes -> ends at 110)
        // SubIFD0 at 110 (3 entries = 2 + 3*12 + 4 = 42 bytes -> ends at 152)
        // MaskSubIFD at 152 (9 entries = 2 + 9*12 + 4 = 114 bytes -> ends at 266)
        val ifd0Count = 8
        val subIfd0Offset = 8 + 2 + ifd0Count * 12 + 4
        val maskIfdOffset = subIfd0Offset + 2 + 3 * 12 + 4
        val maskIfdCount = 9
        var payloadOffset = maskIfdOffset + 2 + maskIfdCount * 12 + 4

        val subIfdOffsetsBytes = leBytes { putInt(subIfd0Offset); putInt(maskIfdOffset) }
        val maskAreaBytes = leBytes { putInt(0); putInt(0); putInt(16); putInt(16) }

        val payloads = listOf(
            softwareBytes,
            subIfdOffsetsBytes,
            toneCurveBytes,
            rgbTableBytes,
            gainMap2Bytes,
            maskPixels,
            maskAreaBytes,
        )
        val offsets = IntArray(payloads.size)
        for (i in payloads.indices) {
            offsets[i] = payloadOffset
            payloadOffset += payloads[i].size
        }

        fun writeEntry(tag: Int, type: Int, count: Int, valOrOff: Long) {
            writeU16(tag)
            writeU16(type)
            writeU32(count.toLong())
            writeU32(valOrOff)
        }

        // Write IFD0 (tags sorted ascending)
        writeU16(ifd0Count)
        writeEntry(256, 4, 1, 16)
        writeEntry(257, 4, 1, 16)
        writeEntry(274, 3, 1, 1) // Orientation
        writeEntry(305, 2, softwareBytes.size, offsets[0].toLong()) // Software
        writeEntry(330, 4, 2, offsets[1].toLong()) // SubIFDs
        writeEntry(50940, 11, 6, offsets[2].toLong()) // ProfileToneCurve
        writeEntry(52543, 1, rgbTableBytes.size, offsets[3].toLong()) // RGBTables
        writeEntry(52544, 1, gainMap2Bytes.size, offsets[4].toLong()) // ProfileGainTableMap2
        writeU32(0)

        // Write SubIFD0 (RAW LinearRaw 34892)
        writeU16(3)
        writeEntry(254, 4, 1, 0) // NewSubFileType = 0
        writeEntry(256, 4, 1, 16)
        writeEntry(262, 3, 1, 34892) // PhotometricInterpretation = LinearRaw
        writeU32(0)

        // Write MaskSubIFD (NewSubFileType = 65540)
        writeU16(maskIfdCount)
        writeEntry(254, 4, 1, 65540)
        writeEntry(256, 4, 1, 4)
        writeEntry(257, 4, 1, 4)
        writeEntry(258, 3, 1, 8)
        writeEntry(259, 3, 1, 1) // Uncompressed
        writeEntry(273, 4, 1, offsets[5].toLong()) // StripOffsets
        writeEntry(279, 4, 1, maskPixels.size.toLong()) // StripByteCounts
        writeEntry(52526, 2, 4, skyInlineValue) // MaskName inline "sky\0"
        writeEntry(52536, 4, 4, offsets[6].toLong()) // MaskSubArea
        writeU32(0)

        for (p in payloads) out.write(p)
        return out.toByteArray()
    }
}
