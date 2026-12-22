package dev.cxo.filmpack.app

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import dev.cxo.filmpack.app.post.PostEditingSettings
import dev.cxo.filmpack.core.FixedWideGamutToSrgb
import dev.cxo.filmpack.core.NativeGrain8Patch
import dev.cxo.filmpack.core.PostProcessSettings
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * C2 A/B measurement (not a pass/fail product contract): how does intensity-0
 * grain behave in each render domain, and is the 0 -> 1 strength step continuous?
 *
 * Domains measured with one synthetic luma-dependent grain kernel:
 *  - sRGB preview (`render`), sRGB lossless export (TIFF), sRGB detail tile
 *  - camera RAW preview, detail tile (native phase), export rows
 *  - ProRAW preview, detail tile, export rows
 *
 * Every grain effect is relative to the SAME domain with a zero-amplitude layer,
 * so only the grain delta is measured; the zero-amplitude layer is also compared
 * with the grainless call to show any path difference it exposes.
 * Output lines: `CXOPerf C2_AB ...`.
 *
 * Fixtures: /data/local/tmp/a6000-1.ARW and /data/local/tmp/IMG_1800.DNG.
 */
private fun round3(value: Double): Double = (value * 1000.0).roundToInt() / 1000.0

private data class AbStats(val meanDelta: Double, val meanAbs: Double, val maxAbs: Int, val changedPct: Double) {
    fun json(): JSONObject = JSONObject()
        .put("meanDelta", round3(meanDelta))
        .put("meanAbs", round3(meanAbs))
        .put("maxAbs", maxAbs)
        .put("changedPct", round3(changedPct))
}

@Suppress("DEPRECATION")
class ZeroStrengthGrainAbTest : ForegroundEditorTest() {
    private val context get() = instrumentation.targetContext
    private val tag = "C2_AB"
    private val intensities = listOf(0, 1, 2, 5)

    private fun report(name: String, body: JSONObject) {
        Log.i("CXOPerf", "$tag $name $body")
        instrumentation.sendStatus(2, Bundle().apply { putString(tag, "$name $body") })
    }

    private fun fixture(name: String): File {
        activity
        val staged = File(context.cacheDir, "raw-fixtures/$name")
        if (staged.isFile && staged.length() > 1024) return staged
        staged.parentFile?.mkdirs()
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("cat /data/local/tmp/$name")
        ).use { input -> staged.outputStream().use { input.copyTo(it) } }
        assertTrue("Stage $name in /data/local/tmp", staged.length() > 1024)
        return staged
    }

    /** Luma-dependent amplitude (6..37) so domain differences in luma change strength. */
    private fun kernel(): NativeGrain8Patch = NativeGrain8Patch(
        ByteArray(7 * 7 * 3) { i -> (70 + (i * 37 % 115)).toByte() }, 7, 7, 7,
        IntArray(256) { i -> 6 + i / 8 }, color = true, neutralizeRedBlue = false)

    private fun zeroKernel(): NativeGrain8Patch = NativeGrain8Patch(
        ByteArray(7 * 7 * 3) { i -> (70 + (i * 37 % 115)).toByte() }, 7, 7, 7,
        IntArray(256) { 0 }, color = true, neutralizeRedBlue = false)

    private fun pixels(bitmap: Bitmap): IntArray =
        IntArray(bitmap.width * bitmap.height).also {
            bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        }

    private fun diffPacked(a: IntArray, b: IntArray): AbStats {
        require(a.size == b.size) { "size ${a.size} != ${b.size}" }
        var sum = 0.0; var absSum = 0.0; var maxAbs = 0; var changed = 0
        for (i in a.indices) {
            val x = a[i]; val y = b[i]; var any = false
            for (c in 0..2) {
                val shift = 16 - c * 8
                val d = ((x ushr shift) and 255) - ((y ushr shift) and 255)
                sum += d; absSum += abs(d)
                if (abs(d) > maxAbs) maxAbs = abs(d)
                if (d != 0) any = true
            }
            if (any) changed++
        }
        return AbStats(sum / (a.size * 3.0), absSum / (a.size * 3.0), maxAbs, changed * 100.0 / a.size)
    }

    /** ARGB bitmap pixels (what Bitmap.getPixels returns and readTiff produces). */
    private fun diff(a: IntArray, b: IntArray): AbStats = diffPacked(a, b)

    private fun diff(a: Bitmap, b: Bitmap): AbStats {
        assertEquals(a.width, b.width); assertEquals(a.height, b.height)
        return diffPacked(pixels(a), pixels(b))
    }

    private fun crop(source: IntArray, width: Int, left: Int, top: Int, w: Int, h: Int): IntArray =
        IntArray(w * h) { i -> source[(top + i / w) * width + left + (i % w)] }

    private fun readTiff(file: File, width: Int, height: Int): IntArray = RandomAccessFile(file, "r").use { input ->
        fun short(): Int = input.readUnsignedByte() or (input.readUnsignedByte() shl 8)
        fun long(): Long = short().toLong() or (short().toLong() shl 16)
        check(input.readUnsignedByte() == 73 && input.readUnsignedByte() == 73 && short() == 42)
        input.seek(long())
        val tags = HashMap<Int, Long>()
        repeat(short()) { val tag = short(); short(); long(); tags[tag] = long() }
        assertEquals(width.toLong(), requireNotNull(tags[256])); assertEquals(height.toLong(), requireNotNull(tags[257]))
        assertEquals(1L, requireNotNull(tags[259])); assertEquals(3L, requireNotNull(tags[277]))
        input.seek(requireNotNull(tags[273]))
        IntArray(width * height) { Color.rgb(input.readUnsignedByte(), input.readUnsignedByte(), input.readUnsignedByte()) }
    }

    /** Centre 32x32 drawable window at a scale that yields a 32-px sample grid. */
    private fun detailWindow(drawableWidth: Int, drawableHeight: Int, view: Int, scale: Float): DetailWindow {
        val left = (drawableWidth - view) / 2
        val top = (drawableHeight - view) / 2
        return DetailWindow(left.toFloat(), top.toFloat(), (left + view).toFloat(), (top + view).toFloat(),
            scale, drawableWidth, drawableHeight)
    }

    private fun continuity(grained: Map<Int, IntArray>): JSONObject = JSONObject()
        .put("g0_g1", diff(grained.getValue(1), grained.getValue(0)).json())
        .put("g1_g2", diff(grained.getValue(2), grained.getValue(1)).json())
        .put("g0_g2", diff(grained.getValue(2), grained.getValue(0)).json())

    /** Preview-grade layer for a level grid: display dims are the oriented level bitmap. */
    private fun levelLayer(gp: PhotoGrainPreview, patch: NativeGrain8Patch): PhotoGrainLayer {
        val level = gp.invocationScale
        val lw = gp.sourceWidth shr level; val lh = gp.sourceHeight shr level
        val dw = if (gp.sourceExifOrientation >= 5) lh else lw
        val dh = if (gp.sourceExifOrientation >= 5) lw else lh
        return PhotoGrainLayer(dw, dh, patch, sourceWidth = lw, sourceHeight = lh,
            sourceExifOrientation = gp.sourceExifOrientation, invocationScale = level)
    }

    /** Native (invocationScale 0) layer at full sensor dimensions. */
    private fun nativeLayer(gp: PhotoGrainPreview, patch: NativeGrain8Patch): PhotoGrainLayer {
        val sw = gp.sourceWidth; val sh = gp.sourceHeight
        val dw = if (gp.sourceExifOrientation >= 5) sh else sw
        val dh = if (gp.sourceExifOrientation >= 5) sw else sh
        return PhotoGrainLayer(dw, dh, patch, sourceWidth = sw, sourceHeight = sh,
            sourceExifOrientation = gp.sourceExifOrientation, invocationScale = 0)
    }

    // ---------------------------------------------------------------- sRGB

    fun testSrgbDomains() {
        activity
        PhotoProcessor(context).use { engine ->
            val film = engine.films.single { it.token == "KodakPortra400" }
            val png = File(context.cacheDir, "c2-ab-source.png")
            Bitmap.createBitmap(384, 256, Bitmap.Config.ARGB_8888).let { bmp ->
                for (y in 0 until 256) for (x in 0 until 384)
                    bmp.setPixel(x, y, Color.rgb(x * 255 / 383, y * 255 / 255, (x + y) * 255 / 638))
                png.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bmp.recycle()
            }
            val uri = Uri.fromFile(png)
            val preview = engine.decodeGrainPreview(uri)
            val src = preview.bitmap
            val layer = PhotoGrainLayer(src.width, src.height, kernel(),
                sourceWidth = src.width, sourceHeight = src.height, sourceExifOrientation = 1, invocationScale = 0)
            val zeroLayer = PhotoGrainLayer(src.width, src.height, zeroKernel(),
                sourceWidth = src.width, sourceHeight = src.height, sourceExifOrientation = 1, invocationScale = 0)
            val grained = HashMap<Int, IntArray>()
            val out = JSONObject().put("size", "${src.width}x${src.height}")
            try {
                for (intensity in intensities) {
                    val entry = JSONObject()
                    val base = engine.render(src, film, {}, { false }, intensity, null)
                    val zero = engine.render(src, film, {}, { false }, intensity, zeroLayer)
                    val withGrain = engine.render(src, film, {}, { false }, intensity, layer)
                    val basePx = pixels(base); val zeroPx = pixels(zero); val grainPx = pixels(withGrain)
                    grained[intensity] = grainPx
                    entry.put("previewGrainEffect", diff(grainPx, zeroPx).json())
                    entry.put("previewZeroVsGrainless", diff(zeroPx, basePx).json())
                    val tif = File(context.cacheDir, "c2-ab-$intensity.tif")
                    engine.export(uri, film, Uri.fromFile(tif), {}, { false }, intensity, layer,
                        PostEditingSettings(), ExportSettings(ExportFormat.TIFF))
                    val exported = readTiff(tif, src.width, src.height)
                    tif.delete()
                    entry.put("exportVsPreview", diff(exported, grainPx).json())
                    entry.put("exportGrainEffect", diff(exported, basePx).json())
                    val left = 100; val top = 60; val size = 32
                    val window = DetailWindow(left.toFloat(), top.toFloat(), (left + size).toFloat(),
                        (top + size).toFloat(), 1f, src.width, src.height)
                    val tile = engine.renderDetail(uri, film, intensity, layer, PostEditingSettings(), window)
                    assertNotNull("srgb detail tile", tile)
                    val tilePx = pixels(tile!!.bitmap); tile.bitmap.recycle()
                    val cropPx = crop(grainPx, src.width, left, top, size, size)
                    entry.put("detailVsPreview", diff(tilePx, cropPx).json())
                    val zeroTile = engine.renderDetail(uri, film, intensity, zeroLayer, PostEditingSettings(), window)
                    assertNotNull("srgb detail baseline", zeroTile)
                    val zeroTilePx = pixels(zeroTile!!.bitmap); zeroTile.bitmap.recycle()
                    entry.put("detailGrainEffect", diff(tilePx, zeroTilePx).json())
                    entry.put("detailZeroVsGrainless", diff(zeroTilePx,
                        crop(basePx, src.width, left, top, size, size)).json())
                    base.recycle(); zero.recycle(); withGrain.recycle()
                    out.put("i$intensity", entry)
                }
                out.put("continuity", continuity(grained))
                report("srgb", out)
            } finally { src.recycle() }
        }
    }

    // ---------------------------------------------------------------- camera RAW

    fun testCameraDomains() {
        activity
        val uri = Uri.fromFile(fixture("a6000-1.ARW"))
        PhotoProcessor(context).use { engine ->
            val film = engine.films.single { it.token == "KodakPortra400" }
            val gp = engine.decodeGrainPreview(uri)
            val w = gp.bitmap.width; val h = gp.bitmap.height
            val sw = gp.sourceWidth; val sh = gp.sourceHeight; val ori = gp.sourceExifOrientation
            val dw = if (ori >= 5) sh else sw; val dh = if (ori >= 5) sw else sh
            val previewLayer = levelLayer(gp, kernel())
            val previewZero = levelLayer(gp, zeroKernel())
            val nativeLayer = nativeLayer(gp, kernel())
            val nativeZero = nativeLayer(gp, zeroKernel())
            val scale = dw.toFloat() / w
            val window = detailWindow(w, h, 32, scale)
            val grained = HashMap<Int, IntArray>()
            val out = JSONObject()
            out.put("grid", "${w}x$h").put("sensor", "${sw}x$sh").put("orientation", ori)
                .put("level", gp.invocationScale).put("scale", scale)
            try {
                for (intensity in intensities) {
                    val entry = JSONObject()
                    // preview: baseline shares the grained (full-frame + grain) path
                    val zero = engine.render(gp.bitmap, film, {}, { false }, intensity, previewZero, rawUri = uri)
                    val withGrain = engine.render(gp.bitmap, film, {}, { false }, intensity, previewLayer, rawUri = uri)
                    val grainless = engine.render(gp.bitmap, film, {}, { false }, intensity, null, rawUri = uri)
                    val zeroPx = pixels(zero); val grainPx = pixels(withGrain); val grainlessPx = pixels(grainless)
                    grained[intensity] = grainPx
                    entry.put("previewGrainEffect", diff(grainPx, zeroPx).json())
                    entry.put("previewZeroVsGrainless", diff(zeroPx, grainlessPx).json())
                    // detail (native phase); zero-amplitude layer keeps statistics=null
                    val baseTile = engine.renderDetail(uri, film, intensity, nativeZero, PostEditingSettings(), window)
                    assertNotNull("camera detail baseline", baseTile)
                    val baseTilePx = pixels(baseTile!!.bitmap); baseTile.bitmap.recycle()
                    val tile = engine.renderDetail(uri, film, intensity, nativeLayer, PostEditingSettings(), window)
                    assertNotNull("camera detail tile", tile)
                    val tilePx = pixels(tile!!.bitmap); tile.bitmap.recycle()
                    entry.put("detailGrainEffect", diff(tilePx, baseTilePx).json())
                    // export rows (same after-stage as exportRgb16Rows)
                    entry.put("exportRowGrainEffect", cameraExportRows(engine, uri, film, intensity, nativeLayer))
                    zero.recycle(); withGrain.recycle(); grainless.recycle()
                    out.put("i$intensity", entry)
                }
                out.put("continuity", continuity(grained))
                report("camera", out)
            } finally { gp.bitmap.recycle() }
        }
    }

    /** Replicates exportRgb16Rows' after-stage for three sample rows. */
    private fun cameraExportRows(engine: PhotoProcessor, uri: Uri, film: FilmChoice, intensity: Int,
                                layer: PhotoGrainLayer): JSONObject {
        val cmm = FixedWideGamutToSrgb.read(
            context.assets.open("films/output-cmm/widegamut-to-srgb.lcmsbin").use { it.readBytes() })
        val pipeline = engine.rawPipeline
        RawPhotoStore(context).use { store ->
            requireNotNull(store.openCameraIfRaw(uri)).use { raw ->
                val apply = pipeline.prepareRows(raw, film, intensity, PostProcessSettings(), { false })
                val width = raw.width
                val src = ShortArray(width * 3); val norm = ShortArray(width * 3)
                val work = ShortArray(width * 3); val enc = ShortArray(width * 3)
                val baseAll = ArrayList<Int>(); val grainAll = ArrayList<Int>()
                for (y in intArrayOf(raw.height / 4, raw.height / 2, raw.height * 3 / 4)) {
                    raw.readRows(y, 1, src)
                    apply(src, norm, work, enc)
                    val base = FloatArray(width * 3) { i -> Q15_TO_FLOAT[minOf(enc[i].toInt() and 0xFFFF, 32767)] }
                    val withGrain = base.copyOf()
                    layer.renderSourceLayout(withGrain, withGrain, width, 0, y)
                    cmm.render(base, base); cmm.render(withGrain, withGrain)
                    packRow(base, baseAll); packRow(withGrain, grainAll)
                }
                return diffPacked(grainAll.toIntArray(), baseAll.toIntArray()).json()
            }
        }
    }

    /** 8-bit ARGB per pixel, same rounding as export (value*255 roundToInt). */
    private fun packRow(values: FloatArray, out: MutableList<Int>) {
        for (p in 0 until values.size / 3) {
            fun channel(c: Int): Int = (values[p * 3 + c].coerceIn(0f, 1f) * 255f).roundToInt()
            out.add(Color.rgb(channel(0), channel(1), channel(2)))
        }
    }

    // ---------------------------------------------------------------- ProRAW

    fun testProRawDomains() {
        activity
        val uri = Uri.fromFile(fixture("IMG_1800.DNG"))
        PhotoProcessor(context).use { engine ->
            val film = engine.films.single { it.token == "KodakPortra400" }
            val gp = engine.decodeGrainPreview(uri)
            val w = gp.bitmap.width; val h = gp.bitmap.height
            val sw = gp.sourceWidth; val sh = gp.sourceHeight; val ori = gp.sourceExifOrientation
            val dw = if (ori >= 5) sh else sw; val dh = if (ori >= 5) sw else sh
            val previewLayer = levelLayer(gp, kernel())
            val previewZero = levelLayer(gp, zeroKernel())
            val nativeLayer = nativeLayer(gp, kernel())
            val nativeZero = nativeLayer(gp, zeroKernel())
            val scale = dw.toFloat() / w
            val window = detailWindow(w, h, 32, scale)
            val grained = HashMap<Int, IntArray>()
            val out = JSONObject()
            out.put("grid", "${w}x$h").put("sensor", "${sw}x$sh").put("orientation", ori)
                .put("level", gp.invocationScale).put("scale", scale)
            try {
                for (intensity in intensities) {
                    val entry = JSONObject()
                    val zero = engine.render(gp.bitmap, film, {}, { false }, intensity, previewZero, rawUri = uri)
                    val withGrain = engine.render(gp.bitmap, film, {}, { false }, intensity, previewLayer, rawUri = uri)
                    val grainless = engine.render(gp.bitmap, film, {}, { false }, intensity, null, rawUri = uri)
                    val zeroPx = pixels(zero); val grainPx = pixels(withGrain); val grainlessPx = pixels(grainless)
                    grained[intensity] = grainPx
                    entry.put("previewGrainEffect", diff(grainPx, zeroPx).json())
                    entry.put("previewZeroVsGrainless", diff(zeroPx, grainlessPx).json())
                    val baseTile = engine.renderDetail(uri, film, intensity, nativeZero, PostEditingSettings(), window)
                    assertNotNull("proraw detail baseline", baseTile)
                    val baseTilePx = pixels(baseTile!!.bitmap); baseTile.bitmap.recycle()
                    val tile = engine.renderDetail(uri, film, intensity, nativeLayer, PostEditingSettings(), window)
                    assertNotNull("proraw detail tile", tile)
                    val tilePx = pixels(tile!!.bitmap); tile.bitmap.recycle()
                    entry.put("detailGrainEffect", diff(tilePx, baseTilePx).json())
                    entry.put("exportRowGrainEffect", proRawExportRows(engine, uri, film, intensity, nativeLayer))
                    zero.recycle(); withGrain.recycle(); grainless.recycle()
                    out.put("i$intensity", entry)
                }
                out.put("continuity", continuity(grained))
                report("proraw", out)
            } finally { gp.bitmap.recycle() }
        }
    }

    /** Replicates exportRgb16Rows' after-stage for three ProRAW rows. */
    private fun proRawExportRows(engine: PhotoProcessor, uri: Uri, film: FilmChoice, intensity: Int,
                                 layer: PhotoGrainLayer): JSONObject {
        val cmm = FixedWideGamutToSrgb.read(
            context.assets.open("films/output-cmm/widegamut-to-srgb.lcmsbin").use { it.readBytes() })
        RawPhotoStore(context).use { store ->
            requireNotNull(store.openAppleProRaw(uri)).use { raw ->
                val transform = engine.dngTransform(raw, film, intensity, { false }, PostProcessSettings())
                val width = raw.width
                val src = ShortArray(width * 3); val floats = FloatArray(width * 3)
                val baseAll = ArrayList<Int>(); val grainAll = ArrayList<Int>()
                for (y in intArrayOf(raw.height / 4, raw.height / 2, raw.height * 3 / 4)) {
                    raw.readRows(y, 1, src)
                    transform(src, floats, width, 0)
                    val base = floats.copyOf()
                    val withGrain = floats.copyOf()
                    layer.renderSourceLayout(withGrain, withGrain, width, 0, y)
                    cmm.render(base, base); cmm.render(withGrain, withGrain)
                    packRow(base, baseAll); packRow(withGrain, grainAll)
                }
                return diffPacked(grainAll.toIntArray(), baseAll.toIntArray()).json()
            }
        }
    }
}
