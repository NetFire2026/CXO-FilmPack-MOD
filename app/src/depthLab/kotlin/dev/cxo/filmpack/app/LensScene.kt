package dev.cxo.filmpack.app

import android.content.Context
import android.graphics.Bitmap
import dev.cxo.filmpack.app.post.applyPostEditing
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.util.concurrent.CancellationException
import kotlin.math.*

/** Display-oriented preview, packed as linear RGBA with disparity in A.
 * RAW input stays in its original code range until the regular film transform. */
internal class LensScene(
    private val context: Context, private val input: LensInput, private val original: Bitmap,
    private val cancelled: () -> Boolean, private val interactive: Boolean = false,
) {
    val width = original.width
    val height = original.height
    private val grain = input.grain()
    private var raw: ((ShortArray,FloatArray) -> Unit)? = null
    private val engine = input.engine
    private val linear = FloatArray(256) {
        val s = it/255f
        if (s <= .04045f) s/12.92f else ((s+.055f)/1.055f).pow(2.4f)
    }
    private val encode by lazy { IntArray(65536) {
        val s = it/65535f
        (255 * if (s<=.0031308f) 12.92f*s else 1.055f*s.pow(1f/2.4f)-.055f).roundToInt()
    } }

    private fun active() { if (cancelled()) throw CancellationException() }

    fun upload(z: FloatArray, zw: Int, zh: Int): LensGpu {
        val bytes = buildRgbaDepthBuffer(z, zw, zh)
        return LensGpu.create(width,height,bytes)
    }

    internal fun buildRgbaDepthBuffer(z: FloatArray, zw: Int, zh: Int): ByteBuffer {
        val bytes = ByteBuffer.allocateDirect(width*height*16).order(ByteOrder.nativeOrder())
        val data = bytes.asFloatBuffer()
        fun sample(sw: Int, sh: Int, orientation: Int, read: (Int,Int,ShortArray)->Unit) {
            val row = ShortArray(sw*3)
            val w = if (orientation >= 5) height else width
            val h = if (orientation >= 5) width else height
            for (y in 0 until h) {
                active()
                read((y.toLong()*sh/h).toInt(),1,row)
                for (x in 0 until w) {
                    val dx = when(orientation) {
                        2,3 -> w-1-x
                        5,8 -> y
                        6,7 -> h-1-y
                        else -> x
                    }
                    val dy = when(orientation) {
                        3,4 -> h-1-y
                        5,6 -> x
                        7,8 -> w-1-x
                        else -> y
                    }
                    val k = (x.toLong()*sw/w).toInt()*3
                    val dst = (dy*width+dx)*4
                    for (c in 0..2) data.put(dst+c,(row[k+c].toInt() and 65535)/65535f)
                }
            }
        }
        val canProbeRaw = input.uri != android.net.Uri.EMPTY &&
            (input.uri.scheme == "file" || input.uri.scheme == "content")
        val proRaw = if (canProbeRaw) engine.rawStore.openAppleProRaw(input.uri, cancelled) else null
        val cameraRaw = if (canProbeRaw && proRaw == null) engine.rawStore.openCameraIfRaw(input.uri, cancelled) else null
        proRaw?.use { src ->
            val apply = engine.dngTransform(src,input.film,input.strength,cancelled,input.post.development,interactive)
            raw = { codes, dst -> apply(codes,dst,width,0) }
            sample(src.width,src.height,src.orientation,src::readRows)
        } ?: cameraRaw?.use { src ->
            val apply = engine.rawPipeline.prepareRows(src,input.film,input.strength,input.post.development,cancelled,interactive)
            val normalized = ShortArray(width*3)
            val work = ShortArray(width*3)
            val encoded = ShortArray(width*3)
            raw = { codes,dst ->
                apply(codes,normalized,work,encoded)
                for (i in encoded.indices) dst[i] = encoded[i]/32767f
            }
            sample(src.width,src.height,src.orientation,src::readRows)
        } ?: run {
            val row = IntArray(width)
            for (y in 0 until height) {
                active()
                original.getPixels(row,0,width,0,y,width,1)
                for (x in row.indices) for (c in 0..2)
                    data.put((y*width+x)*4+c,linear[(row[x] ushr (16-8*c)) and 255])
            }
        }
        // Upsample only the depth plane. Keep the original preview colour samples.
        for (y in 0 until height) {
            active()
            val v = ((y+.5f)*zh/height-.5f).coerceIn(0f,zh-1f)
            val y0 = v.toInt()
            val y1 = min(zh-1,y0+1)
            for (x in 0 until width) {
                val u = ((x+.5f)*zw/width-.5f).coerceIn(0f,zw-1f)
                val x0 = u.toInt()
                val x1 = min(zw-1,x0+1)
                val a = z[y0*zw+x0]*(1-(u-x0))+z[y0*zw+x1]*(u-x0)
                val b = z[y1*zw+x0]*(1-(u-x0))+z[y1*zw+x1]*(u-x0)
                data.put((y*width+x)*4+3,a+(b-a)*(v-y0))
            }
        }
        bytes.rewind()
        return bytes
    }

    fun develop(values: ShortBuffer, skipGrain: Boolean = false): Bitmap {
        val apply = raw
        val output = Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        val row = IntArray(width)
        val codes = ShortArray(width*3)
        val floats = FloatArray(width*3)
        try {
            for (y in 0 until height) {
                active()
                if (apply == null) {
                    for (x in row.indices) {
                        var pixel = -1
                        for (c in 0..2) pixel = (pixel shl 8) or encode[values.get().toInt() and 65535]
                        values.get()
                        row[x] = pixel
                    }
                } else {
                    for (x in row.indices) {
                        for (c in 0..2) codes[x*3+c] = values.get()
                        values.get()
                    }
                    apply(codes,floats)
                    if (!skipGrain) {
                        grain?.kernel?.renderNormalizedRgb(floats,floats,width,0,y)
                    }
                    engine.packedOutput.pack(floats,row,width,cancelled)
                }
                output.setPixels(row,0,width,0,y,width,1)
            }
            if (apply != null) return applyPostEditing(context,output,input.post,cancelled)
            return engine.render(
                output,
                input.film,
                {},
                cancelled,
                input.strength,
                if (skipGrain) null else grain,
                null,
                input.post.copy(lens = null),
                interactive = interactive,
            ).also { if (it !== output) output.recycle() }
        } catch (failure: Throwable) {
            output.recycle()
            throw failure
        }
    }
}
