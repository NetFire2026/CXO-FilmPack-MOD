package dev.cxo.filmpack.app.perspective

import android.content.Context
import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES31 as GL
import dev.cxo.filmpack.app.DiagnosticCodes
import dev.cxo.filmpack.app.DiagnosticSeverity
import dev.cxo.filmpack.app.ExperimentalDiagnostic
import dev.cxo.filmpack.app.ExperimentalDiagnosticItem
import dev.cxo.filmpack.app.ExperimentalLinearFrame
import dev.cxo.filmpack.app.PerspectiveConfig
import dev.cxo.filmpack.app.PerspectiveOutput
import dev.cxo.filmpack.app.PerspectivePose
import dev.cxo.filmpack.app.StageResult
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal data class LinearPerspectiveResult(
    val frame: ExperimentalLinearFrame,
    val effectivePerspective: PerspectiveConfig,
    val pose: PerspectivePose?,
    val ownsNewFrame: Boolean,
)

/**
 * Catmull-Rom 4x4 bicubic warp (GLES 3.1 compute + off-heap CPU fallback) and
 * RAW rational `transfer(inverse:)` ported from `Perspective.swift` & `PhotoBackend.swift`.
 */
internal object PerspectiveWarp {

    /**
     * Exact port of `PhotoBackend.swift` L61-78:
     * `map(v) = inverse ? v / (11 - 10 * v) : 11 * v / (1 + 10 * v)`
     * evaluated on `lo = min(r, g, b)` and `hi = max(r, g, b)` with `sqrt`-normalized per-channel interpolation.
     */
    fun transferRgb(
        r: Float,
        g: Float,
        b: Float,
        inverse: Boolean,
        out: FloatArray,
        outOffset: Int = 0,
    ) {
        val lo = min(r, min(g, b))
        val hi = max(r, max(g, b))
        fun map(v: Float): Float = if (inverse) {
            v / max(1e-6f, 11f - 10f * v)
        } else {
            (11f * v) / max(1e-6f, 1f + 10f * v)
        }
        val l = map(lo)
        val h = map(hi)
        if (hi == lo) {
            out[outOffset] = l
            out[outOffset + 1] = l
            out[outOffset + 2] = l
            return
        }
        if (inverse) {
            val sqrtL = sqrt(max(0f, l))
            val sqrtH = sqrt(max(0f, h))
            val span = hi - lo
            val rootR = sqrtL + (sqrtH - sqrtL) * ((r - lo) / span)
            val rootG = sqrtL + (sqrtH - sqrtL) * ((g - lo) / span)
            val rootB = sqrtL + (sqrtH - sqrtL) * ((b - lo) / span)
            out[outOffset] = rootR * rootR
            out[outOffset + 1] = rootG * rootG
            out[outOffset + 2] = rootB * rootB
        } else {
            val sqrtLo = sqrt(max(0f, lo))
            val sqrtHi = sqrt(max(0f, hi))
            val denom = max(1e-7f, sqrtHi - sqrtLo)
            out[outOffset] = l + (h - l) * ((sqrt(max(0f, r)) - sqrtLo) / denom)
            out[outOffset + 1] = l + (h - l) * ((sqrt(max(0f, g)) - sqrtLo) / denom)
            out[outOffset + 2] = l + (h - l) * ((sqrt(max(0f, b)) - sqrtLo) / denom)
        }
    }

    fun applyTransferInPlace(
        frame: ExperimentalLinearFrame,
        inverse: Boolean,
        cancelled: () -> Boolean = { false },
    ) {
        val w = frame.width
        val h = frame.height
        val ch = frame.channels
        val row = FloatArray(w * ch)
        val tmp = FloatArray(3)
        for (y in 0 until h) {
            if ((y and 31) == 0 && (Thread.currentThread().isInterrupted || cancelled())) {
                throw CancellationException("已取消")
            }
            frame.readRow(y, row)
            var idx = 0
            for (x in 0 until w) {
                val r = row[idx]
                val g = if (ch >= 2) row[idx + 1] else r
                val b = if (ch >= 3) row[idx + 2] else r
                transferRgb(r, g, b, inverse, tmp, 0)
                row[idx] = tmp[0]
                if (ch >= 2) row[idx + 1] = tmp[1]
                if (ch >= 3) row[idx + 2] = tmp[2]
                idx += ch
            }
            frame.writeRow(y, row)
        }
    }

    internal fun catmullRomWeights(t: Float, out: FloatArray) {
        val s = t * t
        val r = s * t
        out[0] = -0.5f * t + s - 0.5f * r
        out[1] = 1f - 2.5f * s + 1.5f * r
        out[2] = 0.5f * t + 2f * s - 1.5f * r
        out[3] = 0.5f * r - 0.5f * s
    }

    fun warpBitmapCpu(
        src: Bitmap,
        plan: WarpPlan,
        cancelled: () -> Boolean = { false },
    ): Bitmap {
        val srcW = src.width
        val srcH = src.height
        val dstW = plan.dstWidth
        val dstH = plan.dstHeight
        val srcPixels = IntArray(srcW * srcH)
        src.getPixels(srcPixels, 0, srcW, 0, 0, srcW, srcH)

        val dstPixels = IntArray(dstW * dstH)
        val m = plan.back.m
        val wx = FloatArray(4)
        val wy = FloatArray(4)
        val maxX = (srcW - 1).toDouble()
        val maxY = (srcH - 1).toDouble()

        for (dy in 0 until dstH) {
            if ((dy and 31) == 0 && (Thread.currentThread().isInterrupted || cancelled())) {
                throw CancellationException("已取消")
            }
            val dyD = dy.toDouble()
            val uRowX = m[1] * dyD + m[2]
            val uRowY = m[4] * dyD + m[5]
            val uRowZ = m[7] * dyD + m[8]
            val dstBase = dy * dstW

            for (dx in 0 until dstW) {
                val dxD = dx.toDouble()
                val uz = m[6] * dxD + uRowZ
                val safeZ = if (kotlin.math.abs(uz) > 1e-9) uz else 1e-9
                val a = ((m[0] * dxD + uRowX) / safeZ).coerceIn(0.0, maxX)
                val b = ((m[3] * dxD + uRowY) / safeZ).coerceIn(0.0, maxY)
                val i = floor(a).toInt()
                val j = floor(b).toInt()
                catmullRomWeights((a - i).toFloat(), wx)
                catmullRomWeights((b - j).toFloat(), wy)

                var rAcc = 0f
                var gAcc = 0f
                var bAcc = 0f
                for (k in 0 until 4) {
                    val sy = (j + k - 1).coerceIn(0, srcH - 1)
                    val rowOffset = sy * srcW
                    val wK = wy[k]
                    var rRow = 0f
                    var gRow = 0f
                    var bRow = 0f
                    for (l in 0 until 4) {
                        val sx = (i + l - 1).coerceIn(0, srcW - 1)
                        val argb = srcPixels[rowOffset + sx]
                        val wl = wx[l]
                        rRow += ((argb ushr 16) and 0xFF) * wl
                        gRow += ((argb ushr 8) and 0xFF) * wl
                        bRow += (argb and 0xFF) * wl
                    }
                    rAcc += rRow * wK
                    gAcc += gRow * wK
                    bAcc += bRow * wK
                }
                val rOut = rAcc.roundToInt().coerceIn(0, 255)
                val gOut = gAcc.roundToInt().coerceIn(0, 255)
                val bOut = bAcc.roundToInt().coerceIn(0, 255)
                dstPixels[dstBase + dx] = (0xFF shl 24) or (rOut shl 16) or (gOut shl 8) or bOut
            }
        }
        return Bitmap.createBitmap(dstPixels, dstW, dstH, Bitmap.Config.ARGB_8888)
    }

    fun warpLinearFrameCpu(
        src: ExperimentalLinearFrame,
        plan: WarpPlan,
        cacheDir: File? = null,
        applyRawTransfer: Boolean = false,
        cancelled: () -> Boolean = { false },
    ): ExperimentalLinearFrame {
        val srcW = src.width
        val srcH = src.height
        val ch = src.channels
        val dstW = plan.dstWidth
        val dstH = plan.dstHeight
        val srcFb = src.asFloatBuffer()
        val dst = ExperimentalLinearFrame(dstW, dstH, channels = ch, cacheDir = cacheDir)
        try {
            val m = plan.back.m
            val wx = FloatArray(4)
            val wy = FloatArray(4)
            val dstRow = FloatArray(dstW * ch)
            val transferOut = FloatArray(3)
            val maxX = (srcW - 1).toDouble()
            val maxY = (srcH - 1).toDouble()

            for (dy in 0 until dstH) {
                if ((dy and 31) == 0 && (Thread.currentThread().isInterrupted || cancelled())) {
                    throw CancellationException("已取消")
                }
                val dyD = dy.toDouble()
                val uRowX = m[1] * dyD + m[2]
                val uRowY = m[4] * dyD + m[5]
                val uRowZ = m[7] * dyD + m[8]

                for (dx in 0 until dstW) {
                    val dxD = dx.toDouble()
                    val uz = m[6] * dxD + uRowZ
                    val safeZ = if (kotlin.math.abs(uz) > 1e-9) uz else 1e-9
                    val a = ((m[0] * dxD + uRowX) / safeZ).coerceIn(0.0, maxX)
                    val b = ((m[3] * dxD + uRowY) / safeZ).coerceIn(0.0, maxY)
                    val i = floor(a).toInt()
                    val j = floor(b).toInt()
                    catmullRomWeights((a - i).toFloat(), wx)
                    catmullRomWeights((b - j).toFloat(), wy)

                    var c0 = 0f
                    var c1 = 0f
                    var c2 = 0f
                    var c3 = 0f
                    for (k in 0 until 4) {
                        val sy = (j + k - 1).coerceIn(0, srcH - 1)
                        val rowOffset = sy * srcW * ch
                        val wK = wy[k]
                        var r0 = 0f
                        var r1 = 0f
                        var r2 = 0f
                        var r3 = 0f
                        for (l in 0 until 4) {
                            val sx = (i + l - 1).coerceIn(0, srcW - 1)
                            val base = rowOffset + sx * ch
                            val wl = wx[l]
                            r0 += srcFb.get(base) * wl
                            if (ch >= 2) r1 += srcFb.get(base + 1) * wl
                            if (ch >= 3) r2 += srcFb.get(base + 2) * wl
                            if (ch >= 4) r3 += srcFb.get(base + 3) * wl
                        }
                        c0 += r0 * wK
                        if (ch >= 2) c1 += r1 * wK
                        if (ch >= 3) c2 += r2 * wK
                        if (ch >= 4) c3 += r3 * wK
                    }
                    c0 = c0.coerceIn(0f, 1f)
                    c1 = c1.coerceIn(0f, 1f)
                    c2 = c2.coerceIn(0f, 1f)
                    if (applyRawTransfer && ch >= 3) {
                        transferRgb(c0, c1, c2, inverse = false, out = transferOut, outOffset = 0)
                        c0 = transferOut[0]
                        c1 = transferOut[1]
                        c2 = transferOut[2]
                    }
                    val dstBase = dx * ch
                    dstRow[dstBase] = c0
                    if (ch >= 2) dstRow[dstBase + 1] = c1
                    if (ch >= 3) dstRow[dstBase + 2] = c2
                    if (ch >= 4) dstRow[dstBase + 3] = c3.coerceIn(0f, 1f)
                }
                dst.writeRow(dy, dstRow)
            }
            return dst
        } catch (t: Throwable) {
            runCatching { dst.close() }
            throw t
        }
    }

    internal fun warpBitmapGpu(
        src: Bitmap,
        plan: WarpPlan,
        cancelled: () -> Boolean = { false },
    ): Bitmap {
        PerspectiveWarpGpu.warpBitmap(src, plan, cancelled)
            .let { return it }
    }
}

private const val PERSPECTIVE_WARP_SHADER_RGBA8 = """#version 310 es
precision highp float;
precision highp int;
layout(local_size_x = 8, local_size_y = 8) in;
uniform highp sampler2D srcTex;
layout(std430, binding = 0) writeonly buffer Result { uint pixels[]; };
uniform ivec2 srcSize;
uniform ivec2 dstSize;
uniform int stripeTop;
uniform int stripeRows;
uniform mat3 backMat;

vec4 catmullRomWeights(float t) {
    float s = t * t;
    float r = s * t;
    return vec4(
        -0.5 * t + s - 0.5 * r,
        1.0 - 2.5 * s + 1.5 * r,
        0.5 * t + 2.0 * s - 1.5 * r,
        0.5 * r - 0.5 * s
    );
}

void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= dstSize.x || p.y >= stripeRows) return;
    int dy = stripeTop + p.y;
    vec3 u = backMat * vec3(float(p.x), float(dy), 1.0);
    float z = abs(u.z) > 1e-7 ? u.z : 1e-7;
    float a = clamp(u.x / z, 0.0, float(srcSize.x - 1));
    float b = clamp(u.y / z, 0.0, float(srcSize.y - 1));
    int i = int(floor(a));
    int j = int(floor(b));
    vec4 wx = catmullRomWeights(a - float(i));
    vec4 wy = catmullRomWeights(b - float(j));
    vec3 sum = vec3(0.0);
    for (int k = 0; k < 4; k++) {
        int row = clamp(j + k - 1, 0, srcSize.y - 1);
        vec3 rowSum = vec3(0.0);
        for (int l = 0; l < 4; l++) {
            int col = clamp(i + l - 1, 0, srcSize.x - 1);
            rowSum += texelFetch(srcTex, ivec2(col, row), 0).rgb * wx[l];
        }
        sum += rowSum * wy[k];
    }
    vec3 rgb = clamp(sum, 0.0, 1.0);
    uvec3 q = uvec3(round(rgb * 255.0));
    pixels[p.y * dstSize.x + p.x] = q.r | (q.g << 8u) | (q.b << 16u) | (0xFFu << 24u);
}
"""

private const val PERSPECTIVE_WARP_VERT_300 = """#version 300 es
layout(location = 0) in vec2 aPos;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

private const val PERSPECTIVE_WARP_FRAG_RGBA8 = """#version 300 es
precision highp float;
precision highp int;
uniform highp sampler2D srcTex;
uniform ivec2 srcSize;
uniform int stripeTop;
uniform mat3 backMat;
out vec4 fragColor;

vec4 catmullRomWeights(float t) {
    float s = t * t;
    float r = s * t;
    return vec4(
        -0.5 * t + s - 0.5 * r,
        1.0 - 2.5 * s + 1.5 * r,
        0.5 * t + 2.0 * s - 1.5 * r,
        0.5 * r - 0.5 * s
    );
}

void main() {
    ivec2 p = ivec2(floor(gl_FragCoord.xy));
    int dy = stripeTop + p.y;
    vec3 u = backMat * vec3(float(p.x), float(dy), 1.0);
    float z = abs(u.z) > 1e-7 ? u.z : 1e-7;
    float a = clamp(u.x / z, 0.0, float(srcSize.x - 1));
    float b = clamp(u.y / z, 0.0, float(srcSize.y - 1));
    int i = int(floor(a));
    int j = int(floor(b));
    vec4 wx = catmullRomWeights(a - float(i));
    vec4 wy = catmullRomWeights(b - float(j));
    vec3 sum = vec3(0.0);
    for (int k = 0; k < 4; k++) {
        int row = clamp(j + k - 1, 0, srcSize.y - 1);
        vec3 rowSum = vec3(0.0);
        for (int l = 0; l < 4; l++) {
            int col = clamp(i + l - 1, 0, srcSize.x - 1);
            rowSum += texelFetch(srcTex, ivec2(col, row), 0).rgb * wx[l];
        }
        sum += rowSum * wy[k];
    }
    fragColor = vec4(clamp(sum, 0.0, 1.0), 1.0);
}
"""

private object PerspectiveWarpGpu {
    private const val MAX_SSBO_BYTES = 16 * 1024 * 1024

    fun warpBitmap(
        src: Bitmap,
        plan: WarpPlan,
        cancelled: () -> Boolean,
    ): Bitmap {
        val srcW = src.width
        val srcH = src.height
        val dstW = plan.dstWidth
        val dstH = plan.dstHeight
        val maxStripeRows = max(1, min(dstH, MAX_SSBO_BYTES / (dstW * 4)))

        val uploadBuf = ByteBuffer.allocateDirect(srcW * srcH * 4).order(ByteOrder.nativeOrder())
        val argbBitmap = if (src.config == Bitmap.Config.ARGB_8888) {
            src
        } else {
            src.copy(Bitmap.Config.ARGB_8888, false)
        }
        try {
            argbBitmap.copyPixelsToBuffer(uploadBuf)
            uploadBuf.position(0)
        } finally {
            if (argbBitmap !== src) {
                argbBitmap.recycle()
            }
        }

        val outBitmap = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        val stripeRowBytes = dstW * 4
        val stripeScratch = ByteArray(dstW * maxStripeRows * 4)

        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        var program = 0
        val textures = IntArray(2) // [0]=srcTex, [1]=fboColorTex
        val buffers = IntArray(1)  // SSBO or VBO
        val fbos = IntArray(1)
        val vaos = IntArray(1)

        var oldDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var oldContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var oldRead: EGLSurface = EGL14.EGL_NO_SURFACE
        var oldDraw: EGLSurface = EGL14.EGL_NO_SURFACE
        var madeCurrent = false

        try {
            checkCancellation(cancelled)
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, null, 0, null, 0)) {
                "EGL initialize failed"
            }
            val choices = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            check(
                EGL14.eglChooseConfig(
                    display,
                    intArrayOf(
                        EGL14.EGL_RENDERABLE_TYPE, 0x40,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_NONE,
                    ),
                    0, choices, 0, 1, count, 0,
                ) && count[0] > 0
            ) { "No GLES3 EGL config" }

            context = EGL14.eglCreateContext(
                display,
                choices[0],
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE),
                0,
            )
            check(context != EGL14.EGL_NO_CONTEXT) { "No GLES3 EGL context" }
            surface = EGL14.eglCreatePbufferSurface(
                display,
                choices[0],
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
                0,
            )
            check(surface != EGL14.EGL_NO_SURFACE) { "No EGL pbuffer surface" }

            oldDisplay = EGL14.eglGetCurrentDisplay()
            oldContext = EGL14.eglGetCurrentContext()
            oldRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
            oldDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
            check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "EGL makeCurrent failed" }
            madeCurrent = true

            val major = IntArray(1)
            val minor = IntArray(1)
            GL.glGetIntegerv(GL.GL_MAJOR_VERSION, major, 0)
            GL.glGetIntegerv(GL.GL_MINOR_VERSION, minor, 0)
            check(major[0] >= 3) { "OpenGL ES 3.0+ required, got ${major[0]}.${minor[0]}" }
            val hasCompute = major[0] > 3 || (major[0] == 3 && minor[0] >= 1)

            val maxTex = IntArray(1)
            GL.glGetIntegerv(GL.GL_MAX_TEXTURE_SIZE, maxTex, 0)
            check(srcW <= maxTex[0] && srcH <= maxTex[0] && dstW <= maxTex[0]) {
                "Dimensions ${srcW}x$srcH -> ${dstW}x$dstH exceed GL_MAX_TEXTURE_SIZE=${maxTex[0]}"
            }

            GL.glGenTextures(2, textures, 0)
            GL.glBindTexture(GL.GL_TEXTURE_2D, textures[0])
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, GL.GL_NEAREST)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, GL.GL_NEAREST)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_S, GL.GL_CLAMP_TO_EDGE)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_T, GL.GL_CLAMP_TO_EDGE)
            GL.glPixelStorei(GL.GL_UNPACK_ALIGNMENT, 1)
            GL.glTexImage2D(GL.GL_TEXTURE_2D, 0, GL.GL_RGBA8, srcW, srcH, 0, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, uploadBuf)

            val outRowBuf = ByteBuffer.allocateDirect(dstW * dstH * 4).order(ByteOrder.nativeOrder())

            if (hasCompute) {
                program = compileComputeProgram(PERSPECTIVE_WARP_SHADER_RGBA8)
                val ssboBytes = dstW * maxStripeRows * 4
                GL.glGenBuffers(1, buffers, 0)
                GL.glBindBuffer(GL.GL_SHADER_STORAGE_BUFFER, buffers[0])
                GL.glBufferData(GL.GL_SHADER_STORAGE_BUFFER, ssboBytes, null, GL.GL_STREAM_READ)
                checkGl()

                GL.glUseProgram(program)
                GL.glActiveTexture(GL.GL_TEXTURE0)
                GL.glBindTexture(GL.GL_TEXTURE_2D, textures[0])
                GL.glBindBufferBase(GL.GL_SHADER_STORAGE_BUFFER, 0, buffers[0])
                GL.glUniform1i(GL.glGetUniformLocation(program, "srcTex"), 0)
                GL.glUniform2i(GL.glGetUniformLocation(program, "srcSize"), srcW, srcH)
                GL.glUniform2i(GL.glGetUniformLocation(program, "dstSize"), dstW, dstH)
                GL.glUniformMatrix3fv(
                    GL.glGetUniformLocation(program, "backMat"),
                    1,
                    false,
                    plan.back.toColumnMajorFloatArray(),
                    0,
                )

                val locStripeTop = GL.glGetUniformLocation(program, "stripeTop")
                val locStripeRows = GL.glGetUniformLocation(program, "stripeRows")

                var top = 0
                while (top < dstH) {
                    checkCancellation(cancelled)
                    val rows = min(maxStripeRows, dstH - top)
                    val readBytes = rows * stripeRowBytes
                    GL.glUniform1i(locStripeTop, top)
                    GL.glUniform1i(locStripeRows, rows)
                    GL.glDispatchCompute((dstW + 7) / 8, (rows + 7) / 8, 1)
                    GL.glMemoryBarrier(GL.GL_BUFFER_UPDATE_BARRIER_BIT or GL.GL_SHADER_STORAGE_BARRIER_BIT)
                    waitFence(cancelled)
                    checkGl()

                    GL.glBindBuffer(GL.GL_SHADER_STORAGE_BUFFER, buffers[0])
                    val mapped = GL.glMapBufferRange(GL.GL_SHADER_STORAGE_BUFFER, 0, readBytes, GL.GL_MAP_READ_BIT)
                        as? ByteBuffer ?: error("Perspective readback unavailable")
                    try {
                        mapped.position(0)
                        mapped.get(stripeScratch, 0, readBytes)
                        outRowBuf.position(top * stripeRowBytes)
                        outRowBuf.put(stripeScratch, 0, readBytes)
                    } finally {
                        check(GL.glUnmapBuffer(GL.GL_SHADER_STORAGE_BUFFER))
                    }
                    checkGl()
                    top += rows
                }
            } else {
                // GLES 3.0 fragment FBO fallback
                val fragStripeRows = min(maxStripeRows, maxTex[0])
                program = compileGraphicsProgram(PERSPECTIVE_WARP_VERT_300, PERSPECTIVE_WARP_FRAG_RGBA8)

                GL.glBindTexture(GL.GL_TEXTURE_2D, textures[1])
                GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, GL.GL_NEAREST)
                GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, GL.GL_NEAREST)
                GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_S, GL.GL_CLAMP_TO_EDGE)
                GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_T, GL.GL_CLAMP_TO_EDGE)
                GL.glTexImage2D(GL.GL_TEXTURE_2D, 0, GL.GL_RGBA8, dstW, fragStripeRows, 0, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, null)

                GL.glGenFramebuffers(1, fbos, 0)
                GL.glBindFramebuffer(GL.GL_FRAMEBUFFER, fbos[0])
                GL.glFramebufferTexture2D(GL.GL_FRAMEBUFFER, GL.GL_COLOR_ATTACHMENT0, GL.GL_TEXTURE_2D, textures[1], 0)
                val fboStatus = GL.glCheckFramebufferStatus(GL.GL_FRAMEBUFFER)
                check(fboStatus == GL.GL_FRAMEBUFFER_COMPLETE) { "FBO incomplete: 0x${Integer.toHexString(fboStatus)}" }

                val quadVerts = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
                val vboBuf = ByteBuffer.allocateDirect(quadVerts.size * 4).order(ByteOrder.nativeOrder())
                vboBuf.asFloatBuffer().put(quadVerts)
                vboBuf.position(0)
                GL.glGenVertexArrays(1, vaos, 0)
                GL.glBindVertexArray(vaos[0])
                GL.glGenBuffers(1, buffers, 0)
                GL.glBindBuffer(GL.GL_ARRAY_BUFFER, buffers[0])
                GL.glBufferData(GL.GL_ARRAY_BUFFER, quadVerts.size * 4, vboBuf, GL.GL_STATIC_DRAW)
                GL.glEnableVertexAttribArray(0)
                GL.glVertexAttribPointer(0, 2, GL.GL_FLOAT, false, 8, 0)

                GL.glDisable(GL.GL_DEPTH_TEST)
                GL.glDisable(GL.GL_BLEND)
                GL.glDisable(GL.GL_CULL_FACE)
                GL.glUseProgram(program)
                GL.glActiveTexture(GL.GL_TEXTURE0)
                GL.glBindTexture(GL.GL_TEXTURE_2D, textures[0])
                GL.glUniform1i(GL.glGetUniformLocation(program, "srcTex"), 0)
                GL.glUniform2i(GL.glGetUniformLocation(program, "srcSize"), srcW, srcH)
                GL.glUniformMatrix3fv(
                    GL.glGetUniformLocation(program, "backMat"),
                    1,
                    false,
                    plan.back.toColumnMajorFloatArray(),
                    0,
                )
                val locStripeTop = GL.glGetUniformLocation(program, "stripeTop")
                val readBuf = ByteBuffer.allocateDirect(dstW * fragStripeRows * 4).order(ByteOrder.nativeOrder())
                GL.glPixelStorei(GL.GL_PACK_ALIGNMENT, 1)

                var top = 0
                while (top < dstH) {
                    checkCancellation(cancelled)
                    val rows = min(fragStripeRows, dstH - top)
                    val readBytes = rows * stripeRowBytes
                    GL.glViewport(0, 0, dstW, rows)
                    GL.glUniform1i(locStripeTop, top)
                    GL.glDrawArrays(GL.GL_TRIANGLE_STRIP, 0, 4)
                    waitFence(cancelled)
                    readBuf.position(0)
                    GL.glReadPixels(0, 0, dstW, rows, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, readBuf)
                    checkGl()
                    readBuf.position(0)
                    readBuf.get(stripeScratch, 0, readBytes)
                    outRowBuf.position(top * stripeRowBytes)
                    outRowBuf.put(stripeScratch, 0, readBytes)
                    top += rows
                }
            }

            outRowBuf.position(0)
            outBitmap.copyPixelsFromBuffer(outRowBuf)
            return outBitmap
        } catch (t: Throwable) {
            runCatching { outBitmap.recycle() }
            throw t
        } finally {
            if (madeCurrent) {
                runCatching {
                    if (vaos[0] != 0) GL.glDeleteVertexArrays(1, vaos, 0)
                    if (fbos[0] != 0) GL.glDeleteFramebuffers(1, fbos, 0)
                    if (textures[0] != 0 || textures[1] != 0) GL.glDeleteTextures(2, textures, 0)
                    if (buffers[0] != 0) GL.glDeleteBuffers(1, buffers, 0)
                    if (program != 0) GL.glDeleteProgram(program)
                }
                runCatching {
                    if (oldDisplay != EGL14.EGL_NO_DISPLAY) {
                        EGL14.eglMakeCurrent(oldDisplay, oldDraw, oldRead, oldContext)
                    } else {
                        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    }
                }
            }
            if (context != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(display, context) }
            if (surface != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(display, surface) }
            if (display != EGL14.EGL_NO_DISPLAY) runCatching { EGL14.eglTerminate(display) }
        }
    }

    private fun compileComputeProgram(source: String): Int {
        val shader = GL.glCreateShader(GL.GL_COMPUTE_SHADER)
        try {
            GL.glShaderSource(shader, source)
            GL.glCompileShader(shader)
            val status = IntArray(1)
            GL.glGetShaderiv(shader, GL.GL_COMPILE_STATUS, status, 0)
            check(status[0] != 0) { "Perspective compute shader compile: ${GL.glGetShaderInfoLog(shader)}" }
            val program = GL.glCreateProgram()
            GL.glAttachShader(program, shader)
            GL.glLinkProgram(program)
            GL.glGetProgramiv(program, GL.GL_LINK_STATUS, status, 0)
            check(status[0] != 0) { "Perspective compute shader link: ${GL.glGetProgramInfoLog(program)}" }
            return program
        } finally {
            GL.glDeleteShader(shader)
        }
    }

    private fun compileGraphicsProgram(vertSrc: String, fragSrc: String): Int {
        val vs = GL.glCreateShader(GL.GL_VERTEX_SHADER)
        val fs = GL.glCreateShader(GL.GL_FRAGMENT_SHADER)
        try {
            val status = IntArray(1)
            GL.glShaderSource(vs, vertSrc)
            GL.glCompileShader(vs)
            GL.glGetShaderiv(vs, GL.GL_COMPILE_STATUS, status, 0)
            check(status[0] != 0) { "Perspective vertex shader compile: ${GL.glGetShaderInfoLog(vs)}" }
            GL.glShaderSource(fs, fragSrc)
            GL.glCompileShader(fs)
            GL.glGetShaderiv(fs, GL.GL_COMPILE_STATUS, status, 0)
            check(status[0] != 0) { "Perspective fragment shader compile: ${GL.glGetShaderInfoLog(fs)}" }
            val program = GL.glCreateProgram()
            GL.glAttachShader(program, vs)
            GL.glAttachShader(program, fs)
            GL.glLinkProgram(program)
            GL.glGetProgramiv(program, GL.GL_LINK_STATUS, status, 0)
            check(status[0] != 0) { "Perspective fragment program link: ${GL.glGetProgramInfoLog(program)}" }
            return program
        } finally {
            GL.glDeleteShader(vs)
            GL.glDeleteShader(fs)
        }
    }

    private fun waitFence(cancelled: () -> Boolean) {
        val fence = GL.glFenceSync(GL.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        check(fence != 0L) { "GPU fence failed" }
        try {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (true) {
                checkCancellation(cancelled)
                val status = GL.glClientWaitSync(fence, GL.GL_SYNC_FLUSH_COMMANDS_BIT, 1_000_000L)
                if (status == GL.GL_ALREADY_SIGNALED || status == GL.GL_CONDITION_SATISFIED) break
                check(status != GL.GL_WAIT_FAILED && System.nanoTime() < deadline) {
                    "GPU wait failed or timed out"
                }
            }
        } finally {
            GL.glDeleteSync(fence)
        }
    }

    private fun checkGl() {
        val err = GL.glGetError()
        check(err == GL.GL_NO_ERROR) { "OpenGL error 0x${Integer.toHexString(err)}" }
    }

    private fun checkCancellation(cancelled: () -> Boolean) {
        if (Thread.currentThread().isInterrupted || cancelled()) {
            throw CancellationException("已取消")
        }
    }
}

/**
 * High-level Perspective engine coordinating LSD+VP pose analysis, LP crop bounds validation,
 * RAW rational transfer, and GLES 3.1 / CPU Catmull-Rom 4x4 warp with R3 diagnostics.
 */
internal object PerspectiveEngine {
    fun analyze(
        context: Context,
        bitmap: Bitmap,
        focalLengthMm: Float = 35f,
    ): StageResult<PerspectivePose?> {
        val result = PoseEstimator.analyzeBitmap(bitmap, focalLengthMm, recordDiagnostic = false)
        return StageResult(result.value, result.diagnostics)
    }

    fun applyPreview(
        context: Context,
        bitmap: Bitmap,
        config: PerspectiveConfig,
        cachedPose: PerspectivePose? = null,
        focalLengthMm: Float = 35f,
        useGpu: Boolean = true,
        forceGpuFailureForTest: Boolean = false,
        cancelled: () -> Boolean = { false },
    ): StageResult<PerspectiveOutput> {
        if (!config.isActive) {
            return StageResult(PerspectiveOutput(bitmap, PerspectiveConfig(), cachedPose))
        }
        val diagnostics = ArrayList<ExperimentalDiagnosticItem>()

        var resolvedPose = cachedPose
        if (config.needsPoseAnalysis && resolvedPose == null) {
            if (Thread.currentThread().isInterrupted || cancelled()) {
                throw CancellationException("已取消")
            }
            val analysis = PoseEstimator.analyzeBitmap(bitmap, focalLengthMm, recordDiagnostic = false)
            resolvedPose = analysis.value
            diagnostics.addAll(analysis.diagnostics)
        } else if (resolvedPose == null) {
            resolvedPose = PerspectivePose(
                focalLengthPx = ProxyFrame.focalLengthForSize(
                    bitmap.width,
                    bitmap.height,
                    focalLengthMm.toDouble(),
                ).toFloat()
            )
        } else if (resolvedPose.focalLengthPx <= 0f) {
            resolvedPose = resolvedPose.copy(
                focalLengthPx = ProxyFrame.focalLengthForSize(
                    bitmap.width,
                    bitmap.height,
                    focalLengthMm.toDouble(),
                ).toFloat()
            )
        }

        val plan = CropBoundsSolver.buildWarpPlan(
            srcWidth = bitmap.width,
            srcHeight = bitmap.height,
            pose = resolvedPose,
            config = config,
        )
        if (!plan.isSafeWarp) {
            diagnostics.add(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.PERSPECTIVE_DEGENERATE_WARP,
                    stage = "geometry",
                    severity = DiagnosticSeverity.ERROR,
                    userMessage = "透视矫正参数导致画面退化，已安全回退原图几何",
                    detail = plan.failureReason,
                )
            )
            return StageResult(
                value = PerspectiveOutput(
                    bitmap = bitmap,
                    effectivePerspective = PerspectiveConfig(),
                    pose = resolvedPose,
                ),
                diagnostics = diagnostics,
            )
        }

        val warped = if (useGpu) {
            try {
                if (forceGpuFailureForTest) {
                    error("Injected GPU perspective warp failure")
                }
                PerspectiveWarp.warpBitmapGpu(bitmap, plan, cancelled)
            } catch (t: Throwable) {
                ExperimentalDiagnostic.rethrowIfCancellation(t)
                diagnostics.add(
                    ExperimentalDiagnosticItem(
                        code = DiagnosticCodes.GPU_COMPUTE_FAILED,
                        stage = "geometry",
                        severity = DiagnosticSeverity.ERROR,
                        userMessage = "GPU 着色器阶段 (geometry) 失败，已安全回退 (${ExperimentalDiagnostic.describeError(t)})",
                        detail = t.message ?: t::class.java.simpleName,
                    )
                )
                PerspectiveWarp.warpBitmapCpu(bitmap, plan, cancelled)
            }
        } else {
            PerspectiveWarp.warpBitmapCpu(bitmap, plan, cancelled)
        }

        return StageResult(
            value = PerspectiveOutput(
                bitmap = warped,
                effectivePerspective = config,
                pose = resolvedPose,
            ),
            diagnostics = diagnostics,
        )
    }

    /**
     * Executes Stage 4 Perspective on an off-heap [ExperimentalLinearFrame].
     * When [isRaw] is true, runs `transfer(inverse = true)` before warp and `transfer(inverse = false)`
     * on the warped output, matching `PhotoBackend.swift` L173/L289/L373.
     */
    fun applyLinearFrame(
        frame: ExperimentalLinearFrame,
        config: PerspectiveConfig,
        cachedPose: PerspectivePose? = null,
        focalLengthMm: Float = 35f,
        isRaw: Boolean = false,
        cacheDir: File? = null,
        cancelled: () -> Boolean = { false },
    ): StageResult<LinearPerspectiveResult> {
        if (!config.isActive) {
            return StageResult(
                LinearPerspectiveResult(
                    frame = frame,
                    effectivePerspective = PerspectiveConfig(),
                    pose = cachedPose,
                    ownsNewFrame = false,
                )
            )
        }

        val diagnostics = ArrayList<ExperimentalDiagnosticItem>()
        var resolvedPose = cachedPose
        if (config.needsPoseAnalysis && resolvedPose == null) {
            if (Thread.currentThread().isInterrupted || cancelled()) {
                throw CancellationException("已取消")
            }
            val analysis = PoseEstimator.analyzeLinearFrame(frame, focalLengthMm, recordDiagnostic = false)
            resolvedPose = analysis.value
            diagnostics.addAll(analysis.diagnostics)
        } else if (resolvedPose == null) {
            resolvedPose = PerspectivePose(
                focalLengthPx = ProxyFrame.focalLengthForSize(
                    frame.width,
                    frame.height,
                    focalLengthMm.toDouble(),
                ).toFloat()
            )
        } else if (resolvedPose.focalLengthPx <= 0f) {
            resolvedPose = resolvedPose.copy(
                focalLengthPx = ProxyFrame.focalLengthForSize(
                    frame.width,
                    frame.height,
                    focalLengthMm.toDouble(),
                ).toFloat()
            )
        }

        val plan = CropBoundsSolver.buildWarpPlan(
            srcWidth = frame.width,
            srcHeight = frame.height,
            pose = resolvedPose,
            config = config,
        )
        if (!plan.isSafeWarp) {
            diagnostics.add(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.PERSPECTIVE_DEGENERATE_WARP,
                    stage = "geometry",
                    severity = DiagnosticSeverity.ERROR,
                    userMessage = "透视矫正参数导致画面退化，已安全回退原图几何",
                    detail = plan.failureReason,
                )
            )
            return StageResult(
                value = LinearPerspectiveResult(
                    frame = frame,
                    effectivePerspective = PerspectiveConfig(),
                    pose = resolvedPose,
                    ownsNewFrame = false,
                ),
                diagnostics = diagnostics,
            )
        }

        if (isRaw) {
            PerspectiveWarp.applyTransferInPlace(frame, inverse = true, cancelled = cancelled)
        }
        val warpedFrame = try {
            PerspectiveWarp.warpLinearFrameCpu(
                src = frame,
                plan = plan,
                cacheDir = cacheDir,
                applyRawTransfer = isRaw,
                cancelled = cancelled,
            )
        } catch (t: Throwable) {
            ExperimentalDiagnostic.rethrowIfCancellation(t)
            if (isRaw) {
                // Restore original encoded domain if warp aborted before finishing.
                runCatching { PerspectiveWarp.applyTransferInPlace(frame, inverse = false) { false } }
            }
            diagnostics.add(
                ExperimentalDiagnosticItem(
                    code = DiagnosticCodes.PERSPECTIVE_DEGENERATE_WARP,
                    stage = "geometry",
                    severity = DiagnosticSeverity.ERROR,
                    userMessage = "透视矫正渲染失败，已安全回退原图 (${ExperimentalDiagnostic.describeError(t)})",
                    detail = t.message ?: t::class.java.simpleName,
                )
            )
            return StageResult(
                value = LinearPerspectiveResult(
                    frame = frame,
                    effectivePerspective = PerspectiveConfig(),
                    pose = resolvedPose,
                    ownsNewFrame = false,
                ),
                diagnostics = diagnostics,
            )
        }

        return StageResult(
            value = LinearPerspectiveResult(
                frame = warpedFrame,
                effectivePerspective = config,
                pose = resolvedPose,
                ownsNewFrame = true,
            ),
            diagnostics = diagnostics,
        )
    }
}
