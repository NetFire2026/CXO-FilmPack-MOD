package dev.cxo.filmpack.app

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES31 as GL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException

/** A bounded, synchronous compute pass. The owner serializes calls and keeps the
 * working input intact until readback succeeds. No UI EGL state is retained. */
internal class LensGpu private constructor(private val width: Int, private val height: Int) : AutoCloseable {
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var halfProgram = 0
    private var compositeProgram = 0
    private val buffers = IntArray(1)
    private val textures = IntArray(2)
    private var halfWidth = 0
    private var halfHeight = 0
    private var closed = false
    private var rendererName = ""
    private val bytes = width * height * 8
    private fun compileComputeProgram(source: String, label: String): Int {
        val shader = GL.glCreateShader(GL.GL_COMPUTE_SHADER)
        try {
            GL.glShaderSource(shader, source)
            GL.glCompileShader(shader)
            val status = IntArray(1)
            GL.glGetShaderiv(shader, GL.GL_COMPILE_STATUS, status, 0)
            check(status[0] != 0) { "$label shader: ${GL.glGetShaderInfoLog(shader)}" }
            val prog = GL.glCreateProgram()
            GL.glAttachShader(prog, shader)
            GL.glLinkProgram(prog)
            GL.glGetProgramiv(prog, GL.GL_LINK_STATUS, status, 0)
            if (status[0] == 0) {
                val log = GL.glGetProgramInfoLog(prog)
                GL.glDeleteProgram(prog)
                error("$label link: $log")
            }
            return prog
        } finally {
            GL.glDeleteShader(shader)
        }
    }
    private fun initialize(input: ByteBuffer) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, null, 0, null, 0)) { "EGL initialize" }
        val choices = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, 0x40, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_NONE
        ), 0, choices, 0, 1, count, 0) && count[0] > 0) { "No ES3 config" }
        context = EGL14.eglCreateContext(display, choices[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "No ES3 context" }
        surface = EGL14.eglCreatePbufferSurface(display, choices[0],
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(surface != EGL14.EGL_NO_SURFACE) { "No EGL surface" }
        current {
            rendererName = GL.glGetString(GL.GL_RENDERER) ?: "unknown"
            val minor = IntArray(1)
            GL.glGetIntegerv(GL.GL_MINOR_VERSION, minor, 0)
            val major = IntArray(1)
            GL.glGetIntegerv(GL.GL_MAJOR_VERSION, major, 0)
            check(major[0] > 3 || major[0] == 3 && minor[0] >= 1) { "OpenGL ES 3.1 required" }
            program = compileComputeProgram(LENS_SHADER, "Lens")
            halfProgram = runCatching { compileComputeProgram(LENS_HALF_IMAGE_SHADER, "LensHalf") }.getOrDefault(0)
            compositeProgram = runCatching { compileComputeProgram(LENS_COMPOSITE_SHADER, "LensComposite") }.getOrDefault(0)
            GL.glGenTextures(1, textures, 0)
            GL.glBindTexture(GL.GL_TEXTURE_2D, textures[0])
            for (key in listOf(GL.GL_TEXTURE_MIN_FILTER, GL.GL_TEXTURE_MAG_FILTER))
                GL.glTexParameteri(GL.GL_TEXTURE_2D,key,GL.GL_LINEAR)
            for (key in listOf(GL.GL_TEXTURE_WRAP_S, GL.GL_TEXTURE_WRAP_T))
                GL.glTexParameteri(GL.GL_TEXTURE_2D,key,GL.GL_CLAMP_TO_EDGE)
            GL.glTexImage2D(GL.GL_TEXTURE_2D,0,GL.GL_RGBA16F,width,height,0,GL.GL_RGBA,GL.GL_FLOAT,input)
            GL.glGenBuffers(1,buffers,0)
            GL.glBindBuffer(GL.GL_SHADER_STORAGE_BUFFER,buffers[0])
            GL.glBufferData(GL.GL_SHADER_STORAGE_BUFFER,bytes,null,GL.GL_STREAM_READ)
            checkGl()
            android.util.Log.i("DepthLab","$rendererName ${width}x$height")
        }
    }

    private fun ensureHalfTexture(): Pair<Int, Int> {
        val hw = maxOf(32, width / 2)
        val hh = maxOf(32, height / 2)
        if (textures[1] == 0) {
            val id = IntArray(1)
            GL.glGenTextures(1, id, 0)
            textures[1] = id[0]
            GL.glBindTexture(GL.GL_TEXTURE_2D, textures[1])
            for (key in listOf(GL.GL_TEXTURE_MIN_FILTER, GL.GL_TEXTURE_MAG_FILTER))
                GL.glTexParameteri(GL.GL_TEXTURE_2D, key, GL.GL_LINEAR)
            for (key in listOf(GL.GL_TEXTURE_WRAP_S, GL.GL_TEXTURE_WRAP_T))
                GL.glTexParameteri(GL.GL_TEXTURE_2D, key, GL.GL_CLAMP_TO_EDGE)
            GL.glTexStorage2D(GL.GL_TEXTURE_2D, 1, GL.GL_RGBA16F, hw, hh)
            GL.glBindTexture(GL.GL_TEXTURE_2D, textures[0])
            halfWidth = hw
            halfHeight = hh
        }
        return halfWidth to halfHeight
    }

    private fun setBokehUniforms(
        prog: Int,
        texW: Int,
        texH: Int,
        top: Int,
        fullHeight: Int,
        pad: Int,
        count: Int,
        orientation: Int,
        taps: Int,
        focus: Float,
        radius: Float,
        optics: ResolvedOptics,
    ) {
        fun loc(name: String) = GL.glGetUniformLocation(prog, name)
        GL.glUniform2i(loc("sizePx"), texW, texH)
        GL.glUniform4i(loc("stripe"), top, fullHeight, pad, count)
        GL.glUniform1i(loc("orientation"), orientation)
        GL.glUniform1i(loc("taps"), taps)
        GL.glUniform1f(loc("focusDepth"), focus)
        GL.glUniform1f(loc("dofWidth"), optics.dofWidth)
        GL.glUniform1f(loc("maxRadius"), radius)
        GL.glUniform1f(loc("catEye"), optics.catEye)
        GL.glUniform1f(loc("swirl"), optics.swirl)
        GL.glUniform1f(loc("boost"), optics.boost)
        GL.glUniform1f(loc("chromatic"), optics.chromatic)
        GL.glUniform1f(loc("blades"), optics.blades)
        GL.glUniform1f(loc("roundness"), optics.roundness)
        GL.glUniform1f(loc("ring"), optics.ring)
    }

    fun render(focus: Float, radius: Float, lens: Lens, quick: Boolean, cancelled: () -> Boolean,
               top: Int = 0, fullHeight: Int = height, pad: Int = 0, count: Int = height,
               upload: ByteBuffer? = null, orientation: Int = 1,
               optics: ResolvedOptics = Optics.resolve(lens),
               forceHalfResComposite: Boolean = false,
               consume: (java.nio.ShortBuffer) -> Unit) {
        check(!closed)
        current {
            checkCancellation(cancelled)
            GL.glActiveTexture(GL.GL_TEXTURE0)
            GL.glBindTexture(GL.GL_TEXTURE_2D, textures[0])
            if (upload != null) GL.glTexSubImage2D(GL.GL_TEXTURE_2D,0,0,0,width,height,GL.GL_RGBA,GL.GL_FLOAT,upload)
            val canHalfRes = halfProgram != 0 && compositeProgram != 0 &&
                top == 0 && pad == 0 && count == height && fullHeight == height &&
                (forceHalfResComposite || (quick && maxOf(width, height) in 360..2048))
            if (canHalfRes) {
                val (hw, hh) = ensureHalfTexture()
                GL.glActiveTexture(GL.GL_TEXTURE0)
                GL.glBindTexture(GL.GL_TEXTURE_2D, textures[0])
                GL.glUseProgram(halfProgram)
                GL.glUniform1i(GL.glGetUniformLocation(halfProgram, "scene"), 0)
                GL.glBindImageTexture(0, textures[1], 0, false, 0, GL.GL_WRITE_ONLY, GL.GL_RGBA16F)
                setBokehUniforms(halfProgram, hw, hh, 0, hh, 0, hh, orientation, 20, focus, radius * 0.5f, optics)
                GL.glDispatchCompute((hw + 7) / 8, (hh + 7) / 8, 1)
                GL.glMemoryBarrier(GL.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or GL.GL_TEXTURE_FETCH_BARRIER_BIT)

                GL.glUseProgram(compositeProgram)
                GL.glActiveTexture(GL.GL_TEXTURE0)
                GL.glBindTexture(GL.GL_TEXTURE_2D, textures[0])
                GL.glUniform1i(GL.glGetUniformLocation(compositeProgram, "fullSrcTex"), 0)
                GL.glActiveTexture(GL.GL_TEXTURE1)
                GL.glBindTexture(GL.GL_TEXTURE_2D, textures[1])
                GL.glUniform1i(GL.glGetUniformLocation(compositeProgram, "halfBokehTex"), 1)
                GL.glBindBufferBase(GL.GL_SHADER_STORAGE_BUFFER, 0, buffers[0])
                GL.glUniform2i(GL.glGetUniformLocation(compositeProgram, "sizePx"), width, height)
                GL.glUniform1f(GL.glGetUniformLocation(compositeProgram, "focusDepth"), focus)
                GL.glUniform1f(GL.glGetUniformLocation(compositeProgram, "dofWidth"), optics.dofWidth)
                GL.glUniform1f(GL.glGetUniformLocation(compositeProgram, "maxRadius"), radius)
                GL.glDispatchCompute((width + 7) / 8, (height + 7) / 8, 1)
                GL.glActiveTexture(GL.GL_TEXTURE0)
                GL.glMemoryBarrier(GL.GL_BUFFER_UPDATE_BARRIER_BIT or GL.GL_SHADER_STORAGE_BARRIER_BIT)
            } else {
                GL.glUseProgram(program)
                GL.glUniform1i(GL.glGetUniformLocation(program, "scene"), 0)
                GL.glBindBufferBase(GL.GL_SHADER_STORAGE_BUFFER, 0, buffers[0])
                setBokehUniforms(
                    program, width, height, top, fullHeight, pad, count, orientation,
                    if (quick) 20 else 56, focus, radius, optics,
                )
                GL.glDispatchCompute((width + 7) / 8, (count + 7) / 8, 1)
                GL.glMemoryBarrier(GL.GL_BUFFER_UPDATE_BARRIER_BIT or GL.GL_SHADER_STORAGE_BARRIER_BIT)
            }
            val fence = GL.glFenceSync(GL.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
            check(fence != 0L) { "GPU fence failed" }
            try {
                val deadline = System.nanoTime() + 5_000_000_000L
                while (true) {
                    checkCancellation(cancelled)
                    val status = GL.glClientWaitSync(fence, GL.GL_SYNC_FLUSH_COMMANDS_BIT, 1_000_000L)
                    if (status == GL.GL_ALREADY_SIGNALED || status == GL.GL_CONDITION_SATISFIED) break
                    check(status != GL.GL_WAIT_FAILED && System.nanoTime() < deadline) { "GPU wait failed or timed out" }
                }
            } finally { GL.glDeleteSync(fence) }
            checkGl()
            GL.glBindBuffer(GL.GL_SHADER_STORAGE_BUFFER,buffers[0])
            val mapped = GL.glMapBufferRange(GL.GL_SHADER_STORAGE_BUFFER,0,bytes,GL.GL_MAP_READ_BIT)
                as? ByteBuffer ?: error("Lens readback unavailable")
            try { consume(mapped.order(ByteOrder.nativeOrder()).asShortBuffer()) }
            finally { check(GL.glUnmapBuffer(GL.GL_SHADER_STORAGE_BUFFER)) }
            checkGl()
        }
    }

    private inline fun <T> current(block: () -> T): T {
        val oldDisplay = EGL14.eglGetCurrentDisplay()
        val oldContext = EGL14.eglGetCurrentContext()
        val oldRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        val oldDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "EGL make current failed" }
        try { return block() }
        finally {
            val restored = if (oldDisplay != EGL14.EGL_NO_DISPLAY)
                EGL14.eglMakeCurrent(oldDisplay, oldDraw, oldRead, oldContext)
            else EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            check(restored) { "EGL restore failed" }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            if (context != EGL14.EGL_NO_CONTEXT && surface != EGL14.EGL_NO_SURFACE) current {
                if (textures[0] != 0) GL.glDeleteTextures(1, textures, 0)
                if (textures[1] != 0) GL.glDeleteTextures(1, textures, 1)
                GL.glDeleteBuffers(buffers.size, buffers, 0)
                if (program != 0) GL.glDeleteProgram(program)
                if (halfProgram != 0) GL.glDeleteProgram(halfProgram)
                if (compositeProgram != 0) GL.glDeleteProgram(compositeProgram)
            }
        } finally {
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            if (display != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(display)
        }
    }

    companion object {
        fun create(w: Int, h: Int, input: ByteBuffer) = LensGpu(w,h).also { instance ->
            try { instance.initialize(input) }
            catch (failure: Exception) {
                runCatching { instance.close() }
                throw failure
            }
        }
        private fun checkGl() { check(GL.glGetError() == GL.GL_NO_ERROR) { "OpenGL output error" } }
        private fun checkCancellation(cancelled: () -> Boolean) {
            if (Thread.currentThread().isInterrupted || cancelled()) throw CancellationException("已取消")
        }
    }
}
