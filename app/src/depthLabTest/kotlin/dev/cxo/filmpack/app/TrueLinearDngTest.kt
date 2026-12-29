package dev.cxo.filmpack.app

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow

/**
 * Device verification for the TrueLinearDNG core (truelinear/) over CXO's
 * existing profiled-DNG decode caches.
 *
 * Fixtures are pushed to /data/local/tmp:
 *   iPhone_PRORAW_IMG_1800.DNG, Indigo_270.DNG
 * Run with:
 *   am instrument -w -e class dev.cxo.filmpack.app.TrueLinearDngTest \
 *     dev.cxo.filmpack.app.test/android.test.InstrumentationTestRunner
 * Tag: CXOTRUELINEAR
 */
@Suppress("DEPRECATION")
class TrueLinearDngTest : InstrumentationTestCase() {
    private val tag = "CXOTRUELINEAR"

    private fun context() = instrumentation.targetContext

    private fun workDir(): File = File(context().cacheDir, "truelinear-test").apply { mkdirs() }

    private fun stageFixture(name: String): File? {
        // Preferred: fixture was adb-pushed to the app's external files dir.
        val ext = File(File(context().getExternalFilesDir(null), "fixtures"), name)
        if (ext.isFile && ext.length() > 0L) return ext
        val target = File(workDir(), name)
        if (target.isFile && target.length() > 0L) return target
        val ok = try {
            ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("cat /data/local/tmp/$name"),
            ).use { input -> target.outputStream().use { input.copyTo(it) } }
            target.isFile && target.length() > 0L
        } catch (t: Throwable) {
            Log.w(tag, "stageFixture copy threw: $t")
            false
        }
        if (!ok) {
            Log.w(tag, "SKIP fixture missing (pushed to /sdcard/Android/data/dev.cxo.filmpack.mod/files/fixtures/) $name")
            return null
        }
        return target
    }

    private fun writePreview(photo: RawSrgb16Photo, target: File, maxEdge: Int = 1600) {
        val scale = minOf(1.0, maxEdge.toDouble() / max(photo.width, photo.height))
        val w = max(1, (photo.width * scale).toInt())
        val h = max(1, (photo.height * scale).toInt())
        val pixels = IntArray(w * h)
        val chunk = ShortArray(photo.width * 3)
        // ProPhoto linear D50 -> sRGB linear D65 (Bradford adapted, Lindbloom).
        val m = arrayOf(
            doubleArrayOf(1.3459433, -0.2556075, -0.0511118),
            doubleArrayOf(-0.5445989, 1.5081673, 0.0205351),
            doubleArrayOf(0.0, 0.0, 1.2118128),
        )
        fun toSrgb(v: Double): Int {
            val x = v.coerceIn(0.0, 1.0)
            val e = if (x <= 0.0031308) 12.92 * x else 1.055 * x.pow(1.0 / 2.4) - 0.055
            return (e * 255.0 + 0.5).toInt().coerceIn(0, 255)
        }
        for (y in 0 until h) {
            val sy = (y.toLong() * photo.height / h).toInt().coerceIn(0, photo.height - 1)
            photo.readRows(sy, 1, chunk)
            for (x in 0 until w) {
                val sx = (x.toLong() * photo.width / w).toInt().coerceIn(0, photo.width - 1)
                val r = (chunk[sx * 3].toInt() and 0xffff) / 32767.0
                val g = (chunk[sx * 3 + 1].toInt() and 0xffff) / 32767.0
                val b = (chunk[sx * 3 + 2].toInt() and 0xffff) / 32767.0
                val lr = m[0][0] * r + m[0][1] * g + m[0][2] * b
                val lg = m[1][0] * r + m[1][1] * g + m[1][2] * b
                val lb = m[2][0] * r + m[2][1] * g + m[2][2] * b
                pixels[y * w + x] = (0xff shl 24) or (toSrgb(lr) shl 16) or (toSrgb(lg) shl 8) or toSrgb(lb)
            }
        }
        val bitmap = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        target.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out) }
        bitmap.recycle()
        Log.i(tag, "PREVIEW ${target.absolutePath} ${w}x${h}")
    }

    private fun fill(input: FileInputStream, arr: ByteArray): Int {
        var off = 0
        while (off < arr.size) {
            val n = input.read(arr, off, arr.size - off)
            if (n < 0) break
            off += n
        }
        return off
    }

    private fun probeMean(path: File): Double {
        val arr = ByteArray(1 shl 20)
        FileInputStream(path).use { input ->
            val n = fill(input, arr)
            val sb = ByteBuffer.wrap(arr, 0, n).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var sum = 0L
            val count = minOf(sb.remaining(), 65536)
            for (i in 0 until count) sum += sb.get(i).toInt() and 0xffff
            return if (count > 0) sum.toDouble() / count else -1.0
        }
    }

    private fun compare(a: File, b: File): String {
        val sizeA = a.length()
        val sizeB = b.length()
        require(sizeA == sizeB) { "output sizes differ $sizeA vs $sizeB" }
        val bufA = ByteArray(1 shl 20)
        val bufB = ByteArray(1 shl 20)
        var maxDiff = 0
        var diffCount = 0L
        var total = 0L
        var sumAbs = 0.0
        FileInputStream(a).use { ia ->
            FileInputStream(b).use { ib ->
                while (true) {
                    val na = fill(ia, bufA)
                    val nb = fill(ib, bufB)
                    if (na <= 0 || nb <= 0) break
                    val sa = ByteBuffer.wrap(bufA, 0, na).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val sb = ByteBuffer.wrap(bufB, 0, nb).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val limit = minOf(sa.remaining(), sb.remaining())
                    for (i in 0 until limit) {
                        val va = sa.get(i).toInt() and 0xffff
                        val vb = sb.get(i).toInt() and 0xffff
                        val d = abs(va - vb)
                        if (d > 0) {
                            diffCount++
                            if (d > maxDiff) maxDiff = d
                        }
                        sumAbs += d
                        total++
                    }
                    if (na < bufA.size || nb < bufB.size) break
                }
            }
        }
        return "maxDiff=$maxDiff diffCount=$diffCount/$total meanAbs=${if (total > 0) sumAbs / total else 0.0}"
    }

    /**
     * TrueLinearDNG's canvas grows a ~12MP source to 24MP / 48MP (1.414x / 2x side).
     * The ProRAW fixture here is already 48MP, so box-downsample it 2x2 (in the
     * linear domain the q15 codes already are) into a ~12MP cache before rendering;
     * otherwise mp=24 would write a ~97MP cache and mp=48 a ~195MP one.
     */
    private fun twelveMpCache(work: File, src: File, meta: JSONObject, outName: String): Pair<File, JSONObject> {
        val w = meta.getInt("width")
        val h = meta.getInt("height")
        if (w.toLong() * h <= 20_000_000L) return src to meta
        val nw = w / 2
        val nh = h / 2
        val out = File(work, outName)
        val rowBytes = ByteArray(w * 6)
        val rowA = ShortArray(w * 3)
        val rowB = ShortArray(w * 3)
        val outBytes = ByteArray(nw * 6)
        val outShorts = ShortArray(nw * 3)
        FileInputStream(src).use { input ->
            out.outputStream().buffered(1 shl 20).use { output ->
                for (y in 0 until nh) {
                    fill(input, rowBytes)
                    ByteBuffer.wrap(rowBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(rowA)
                    fill(input, rowBytes)
                    ByteBuffer.wrap(rowBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(rowB)
                    for (x in 0 until nw) {
                        for (c in 0 until 3) {
                            val i0 = (2 * x) * 3 + c
                            val i1 = (2 * x + 1) * 3 + c
                            val sum = (rowA[i0].toInt() and 0xffff) + (rowA[i1].toInt() and 0xffff) +
                                (rowB[i0].toInt() and 0xffff) + (rowB[i1].toInt() and 0xffff)
                            outShorts[x * 3 + c] = ((sum + 2) / 4).toShort()
                        }
                    }
                    ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(outShorts)
                    output.write(outBytes)
                }
            }
        }
        val scaled = JSONObject(meta.toString()).put("width", nw).put("height", nh)
        Log.i(tag, "HALF $w x $h -> $nw x $nh bytes=${out.length()}")
        return out to scaled
    }

    fun testAppleProRawTrueLinear() {
        val fixture = stageFixture("iPhone_PRORAW_IMG_1800.DNG") ?: return
        Log.i(tag, "vulkanAvailable=${TrueLinearEngine.isVulkanAvailable} device=${TrueLinearEngine.vulkanDevice}")
        val work = workDir()
        val srcCache = File(work, "proraw_src.rgb16le")
        val meta = NativeRawBridge.decodeAppleProRaw(
            fixture.absolutePath, srcCache.absolutePath, RawCancellationProbe { false },
        )
        assertNotNull("decodeAppleProRaw returned null", meta)
        val json = JSONObject(meta!!)
        val w = json.getInt("width")
        val h = json.getInt("height")
        val domain = json.getString("colorDomain")
        Log.i(tag, "PROC decoded ${w}x${h} domain=$domain size=${srcCache.length()}")
        val outDir = File(context().getExternalFilesDir(null), "truelinear").apply { mkdirs() }
        writeFullPreview(srcCache, json, File(outDir, "proraw_src.jpg"))
        val (smallCache, smallMeta) = twelveMpCache(work, srcCache, json, "proraw_12mp.rgb16le")
        val w12 = smallMeta.getInt("width")
        val h12 = smallMeta.getInt("height")
        val prepared = RawSrgb16Photo.open(smallCache, smallMeta)
        try {
            val cpuOut = File(work, "proraw_24_scene_cpu.rgb16le")
            val cpu = TrueLinearEngine.render(
                prepared, cpuOut, mp = 24, stage = TrueLinearEngine.STAGE_SCENE,
                backend = TrueLinearEngine.BACKEND_CPU,
            )
            Log.i(tag, "RENDER proraw mp=24 stage=scene backend=cpu out=${cpu.width}x${cpu.height} ms=${cpu.ms} bytes=${cpuOut.length()} mean=${probeMean(cpuOut)}")
            assertTrue(cpu.width > w12 && cpu.height > h12)
            assertTrue(cpuOut.length() == cpu.width.toLong() * cpu.height * 6L)

            val autoOut = File(work, "proraw_24_scene_auto.rgb16le")
            val auto = TrueLinearEngine.render(
                prepared, autoOut, mp = 24, stage = TrueLinearEngine.STAGE_SCENE,
                backend = TrueLinearEngine.BACKEND_AUTO,
            )
            Log.i(tag, "RENDER proraw mp=24 stage=scene backend=${auto.backend} out=${auto.width}x${auto.height} ms=${auto.ms} mean=${probeMean(autoOut)}")
            if (auto.backend == "vulkan") {
                Log.i(tag, "PARITY auto vs cpu: ${compare(autoOut, cpuOut)}")
            }

            val gradedOut = File(work, "proraw_24_graded_auto.rgb16le")
            val graded = TrueLinearEngine.render(
                prepared, gradedOut, mp = 24, stage = TrueLinearEngine.STAGE_GRADED,
                backend = TrueLinearEngine.BACKEND_AUTO,
            )
            Log.i(tag, "RENDER proraw mp=24 stage=graded backend=${graded.backend} out=${graded.width}x${graded.height} ms=${graded.ms}")
            TrueLinearEngine.openResult(prepared, gradedOut, graded).use { photo ->
                writePreview(photo, File(outDir, "proraw_24_graded.jpg"))
            }
            TrueLinearEngine.openResult(prepared, autoOut, auto).use { photo ->
                writePreview(photo, File(outDir, "proraw_24_scene.jpg"))
            }
            TrueLinearEngine.openResult(prepared, cpuOut, cpu).use { photo ->
                writePreview(photo, File(outDir, "proraw_24_scene_cpu.jpg"))
            }

            val out48 = File(work, "proraw_48_scene_auto.rgb16le")
            val res48 = TrueLinearEngine.render(
                prepared, out48, mp = 48, stage = TrueLinearEngine.STAGE_SCENE,
                backend = TrueLinearEngine.BACKEND_AUTO,
            )
            Log.i(tag, "RENDER proraw mp=48 stage=scene backend=${res48.backend} out=${res48.width}x${res48.height} ms=${res48.ms} bytes=${out48.length()}")
            assertEquals(w12 * 2, res48.width)
            assertEquals(h12 * 2, res48.height)
            TrueLinearEngine.openResult(prepared, out48, res48).use { photo ->
                writePreview(photo, File(outDir, "proraw_48_scene.jpg"))
            }
        } finally {
            prepared.close()
        }
    }

    private fun writeFullPreview(srcCache: File, meta: JSONObject, target: File) {
        RawSrgb16Photo.open(srcCache, meta).use { writePreview(it, target) }
    }

    fun testIndigoTrueLinear() {
        val fixture = stageFixture("Indigo_270.DNG") ?: return
        Log.i(tag, "vulkanAvailable=${TrueLinearEngine.isVulkanAvailable} device=${TrueLinearEngine.vulkanDevice}")
        val work = workDir()
        val srcCache = File(work, "indigo_src.rgb16le")
        // Indigo_270 is an iPhone 15 Pro DNG 1.7 file (RGBTables + ProfileGainTableMap),
        // so it goes through decodeIndigoDng (prophoto_linear_q15).
        val meta = NativeRawBridge.decodeIndigoDng(
            fixture.absolutePath, srcCache.absolutePath, RawCancellationProbe { false },
        )
        if (meta == null) {
            Log.i(tag, "SKIP Indigo fixture not accepted by decodeIndigoDng")
            return
        }
        val json = JSONObject(meta)
        val w = json.getInt("width")
        val h = json.getInt("height")
        val domain = json.getString("colorDomain")
        Log.i(tag, "INDIGO decoded ${w}x${h} domain=$domain size=${srcCache.length()}")
        val outDir = File(context().getExternalFilesDir(null), "truelinear").apply { mkdirs() }
        val (smallCache, smallMeta) = twelveMpCache(work, srcCache, json, "indigo_12mp.rgb16le")
        val prepared = RawSrgb16Photo.open(smallCache, smallMeta)
        try {
            val out = File(work, "indigo_24_scene_auto.rgb16le")
            val res = TrueLinearEngine.render(
                prepared, out, mp = 24, stage = TrueLinearEngine.STAGE_SCENE,
                backend = TrueLinearEngine.BACKEND_AUTO,
            )
            Log.i(tag, "RENDER indigo mp=24 stage=scene backend=${res.backend} out=${res.width}x${res.height} ms=${res.ms} mean=${probeMean(out)}")
            TrueLinearEngine.openResult(prepared, out, res).use { photo ->
                writePreview(photo, File(outDir, "indigo_24_scene.jpg"))
            }
        } finally {
            prepared.close()
        }
    }
}
