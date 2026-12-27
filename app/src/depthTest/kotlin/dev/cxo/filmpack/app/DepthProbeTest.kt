package dev.cxo.filmpack.app

import ai.onnxruntime.*
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import java.io.File
import java.nio.FloatBuffer
import java.security.MessageDigest
import kotlin.math.*
import kotlin.system.measureTimeMillis

@Suppress("DEPRECATION")
class DepthProbeTest : InstrumentationTestCase() {
    private fun staged(name: String) = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand("cat /data/local/tmp/$name"))

    fun testDepthBoundary() {
        val z = FloatArray(32 * 16) { if (it % 32 < 16) 1f else 0f }
        val rgb = FloatArray(3 * z.size)
        for (i in z.indices) {
            rgb[i*3] = z[i] * 2f
            if (z[i] == 0f) rgb[i*3+1] = ((i + i/32) % 2).toFloat()
        }
        val original = rgb.copyOf()
        val depth = z.copyOf()
        fun focus(x: Int, radius: Int) = DepthBokeh.render(rgb, 32, 16, z, x, 8, radius)
        check(focus(0, 0).contentEquals(rgb))
        check(focus(31, 8).contentEquals(rgb))
        val result = focus(0, 8)
        check(!result.contentEquals(original))
        for (i in z.indices) {
            check(result[i*3] == original[i*3])
            if (z[i] == 1f) check(result[i*3+1] == 0f)
        }
        check(original.contentEquals(rgb) && depth.contentEquals(z))
    }

    fun testFocusUsesVerticalCoordinate() {
        val w = 29
        val h = 18
        val depth = FloatArray(w * h) { if (it / w < h / 2) 0f else 1f }
        val rgb = FloatArray(3 * depth.size) { if ((it / 3) % 2 == 0) 3f else 0f }
        for (y in listOf(0, h - 1)) {
            val output = DepthBokeh.render(rgb, w, h, depth, w - 1, y, 5)
            for (row in listOf(4, 13)) {
                val k = 3 * (row * w + 14)
                if (depth[row * w] == depth[y * w]) {
                    check(output[k] == rgb[k])
                } else {
                    check(output[k] > 0f && output[k] < 3f)
                }
            }
        }
    }

    fun testFlatNearFlatHdrAndRadiusZero() {
        val w = 7
        val h = 5
        val n = w * h
        val rgb = FloatArray(n * 3) { i -> 0.1f + (i % 7) * 0.75f + (i / 3 % 5) * 1.25f }
        val orig = rgb.copyOf()
        val flat = FloatArray(n) { 0.4f }
        val nearFlat = FloatArray(n) { i -> 0.5f + 0.025f * i / (n - 1) }
        val varied = FloatArray(n) { i -> i.toFloat() / (n - 1) }
        val flatOut = DepthBokeh.render(rgb, w, h, flat, w - 1, h - 1, 32)
        check(flatOut !== rgb && flatOut.contentEquals(orig))
        val nearOut = DepthBokeh.render(rgb, w, h, nearFlat, w - 1, h - 1, 32)
        check(nearOut !== rgb && nearOut.contentEquals(orig))
        val zeroOut = DepthBokeh.render(rgb, w, h, varied, w - 1, h - 1, 0)
        check(zeroOut !== rgb && zeroOut.contentEquals(orig))
        zeroOut[0] = -1f
        check(rgb[0] == orig[0])
    }

    fun testTinyBordersAndConstantHdrDepth() {
        val color = floatArrayOf(4.25f, 0.125f, 11.5f)
        for ((w, h) in listOf(1 to 1, 1 to 7, 7 to 1, 4 to 3, 1 to 41, 41 to 1, 29 to 17)) {
            val n = w * h
            val rgb = FloatArray(n * 3) { color[it % 3] }
            val disp = FloatArray(n) { if (n == 1) 0.5f else it.toFloat() / (n - 1) }
            val out = DepthBokeh.render(rgb, w, h, disp, w - 1, h - 1, 32)
            check(out !== rgb && out.size == n * 3)
            for (i in out.indices) {
                val d = out[i] - color[i % 3]
                check(d >= -1e-3f && d <= 1e-3f)
            }
        }
    }

    fun testInvalidInputsThrowIllegalArgument() {
        val rgb = FloatArray(12) { 0.5f }
        val disp = FloatArray(4) { 0.5f }
        fun bad(block: () -> Unit) {
            try {
                block()
            } catch (_: IllegalArgumentException) {
                return
            }
            error("Invalid input accepted")
        }
        bad { DepthBokeh.render(FloatArray(0), 0, 2, FloatArray(0), 0, 0, 1) }
        bad { DepthBokeh.render(FloatArray(0), 2, 0, FloatArray(0), 0, 0, 1) }
        bad { DepthBokeh.render(rgb, -1, 2, disp, 0, 0, 1) }
        bad { DepthBokeh.render(rgb, 2, -1, disp, 0, 0, 1) }
        bad { DepthBokeh.render(FloatArray(11) { 0.5f }, 2, 2, disp, 0, 0, 1) }
        bad { DepthBokeh.render(FloatArray(13) { 0.5f }, 2, 2, disp, 0, 0, 1) }
        bad { DepthBokeh.render(rgb, 2, 2, FloatArray(3) { 0.5f }, 0, 0, 1) }
        bad { DepthBokeh.render(rgb, 2, 2, FloatArray(5) { 0.5f }, 0, 0, 1) }
        bad { DepthBokeh.render(rgb, 2, 2, disp, -1, 0, 1) }
        bad { DepthBokeh.render(rgb, 2, 2, disp, 2, 0, 1) }
        bad { DepthBokeh.render(rgb, 2, 2, disp, 0, -1, 1) }
        bad { DepthBokeh.render(rgb, 2, 2, disp, 0, 2, 1) }
        bad { DepthBokeh.render(rgb, 2, 2, disp, 0, 0, -1) }
        bad { DepthBokeh.render(rgb, 2, 2, disp, 0, 0, 33) }
        for (v in floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -0.01f, 1.01f)) {
            bad { DepthBokeh.render(rgb, 2, 2, floatArrayOf(0.5f, 0.5f, 0.5f, v), 0, 0, 1) }
        }
    }

    fun testRefocus() {
        val start = System.nanoTime()
        val context = instrumentation.targetContext
        val model = staged("cxo-small.onnx").use { it.readBytes() }
        val hash = MessageDigest.getInstance("SHA-256").digest(model).joinToString("") { "%02x".format(it) }
        check(hash == "fcf51f1b230362b28690bb9d1809bf0431f29cad20534e3f589bd7285547f20d")
        val env = OrtEnvironment.getEnvironment()
        OrtSession.SessionOptions().use { opts ->
            opts.setIntraOpNumThreads(4)
            env.createSession(model, opts).use { session ->
                instrumentation.sendStatus(2, Bundle().apply {
                    putLong("loadAndVerifyMs", (System.nanoTime() - start) / 1_000_000)
                })
                for (name in listOf("P1035087.RW2", "IMG_3046.DNG")) {
                    val file = File.createTempFile("depth", "." + name.substringAfterLast('.'), context.cacheDir)
                    try {
                        staged(name).use { src -> file.outputStream().use { src.copyTo(it) } }
                        val image = PhotoProcessor(context).use { it.decodePreview(Uri.fromFile(file), 640) }
                        try {
                            for (patches in listOf(28, 46)) probe(name, image, env, session, patches)
                        } finally { image.recycle() }
                    } finally { file.delete() }
                }
            }
        }
    }

    private fun probe(name: String, bitmap: Bitmap, env: OrtEnvironment, session: OrtSession, patches: Int) {
        // Mobile trial: fit to a 392px or 644px long edge with multiples of the 14px patch size.
        val scale = patches.toFloat() / max(bitmap.width, bitmap.height)
        val w = max(1, (bitmap.width * scale).roundToInt()) * 14
        val h = max(1, (bitmap.height * scale).roundToInt()) * 14
        val n = w * h
        val image = Bitmap.createScaledBitmap(bitmap, w, h, true)
        val pixels = IntArray(n)
        image.getPixels(pixels, 0, w, 0, 0, w, h)
        if (image !== bitmap) image.recycle()
        val mean = floatArrayOf(.485f, .456f, .406f)
        val std = floatArrayOf(.229f, .224f, .225f)
        val input = FloatArray(3 * n)
        val rgb = FloatArray(3 * n)
        for (i in pixels.indices) for (c in 0..2) {
            val s = ((pixels[i] ushr (16 - 8*c)) and 255) / 255f
            input[c*n+i] = (s - mean[c]) / std[c]
            rgb[3*i+c] = if (s <= .04045f) s/12.92f else ((s+.055f)/1.055f).pow(2.4f)
        }
        val z = FloatArray(n)
        val inference = measureTimeMillis {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, h.toLong(), w.toLong())).use { t ->
                session.run(mapOf("pixel_values" to t)).use { out ->
                    val depth = out[0] as OnnxTensor
                    check(depth.info.shape.contentEquals(longArrayOf(1, h.toLong(), w.toLong())))
                    depth.floatBuffer.get(z)
                }
            }
        }
        check(z.all { it.isFinite() })
        val sorted = z.sortedArray()
        val low = sorted[n/50]
        val high = sorted[n-1-n/50]
        check(high > low)
        val near = z.indices.maxBy { z[it] }
        val far = z.indices.minBy { z[it] }
        for (i in z.indices) z[i] = ((z[i]-low)/(high-low)).coerceIn(0f,1f)
        fun focus(p: Int) = DepthBokeh.render(rgb, w, h, z, p%w, p/w, 12)
        val first = focus(near)
        check(!first.contentEquals(rgb))
        val times = List(5) {
            measureTimeMillis {
                val other = focus(far)
                check(!other.contentEquals(first))
                for (c in 0..2) {
                    check(first[near*3+c] == rgb[near*3+c])
                    check(other[far*3+c] == rgb[far*3+c])
                }
            }
        }
        instrumentation.sendStatus(2, Bundle().apply {
            putString("depthMs", "$name ${w}x$h infer=$inference refocus=$times")
        })
    }
}
