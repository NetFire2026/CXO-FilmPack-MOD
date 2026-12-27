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
internal class GlesOutputTransform private constructor() : AutoCloseable {
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private val buffers = IntArray(3)
    private val upload = ByteBuffer.allocateDirect(OutputColorTransform.MAX_PIXELS * 12).order(ByteOrder.nativeOrder())
    private var closed = false
    val renderer: String get() = rendererName
    private var rendererName = ""

    private fun initialize(bytes: ByteArray) {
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
            val shader = GL.glCreateShader(GL.GL_COMPUTE_SHADER)
            try {
                GL.glShaderSource(shader, KERNEL)
                GL.glCompileShader(shader)
                val status = IntArray(1)
                GL.glGetShaderiv(shader, GL.GL_COMPILE_STATUS, status, 0)
                check(status[0] != 0) { "Output shader: ${GL.glGetShaderInfoLog(shader)}" }
                program = GL.glCreateProgram()
                GL.glAttachShader(program, shader)
                GL.glLinkProgram(program)
                GL.glGetProgramiv(program, GL.GL_LINK_STATUS, status, 0)
                check(status[0] != 0) { "Output link: ${GL.glGetProgramInfoLog(program)}" }
            } finally { GL.glDeleteShader(shader) }
            GL.glGenBuffers(3, buffers, 0)
            GL.glBindBuffer(GL.GL_SHADER_STORAGE_BUFFER, buffers[0])
            GL.glBufferData(GL.GL_SHADER_STORAGE_BUFFER, upload.capacity(), null, GL.GL_STREAM_DRAW)
            val grid = ByteBuffer.allocateDirect(33 * 33 * 33 * 3 * 4).order(ByteOrder.nativeOrder())
            val values = grid.asIntBuffer()
            for (i in 44 until bytes.size step 2)
                values.put((bytes[i].toInt() and 255) or ((bytes[i + 1].toInt() and 255) shl 8))
            GL.glBindBuffer(GL.GL_SHADER_STORAGE_BUFFER, buffers[1])
            GL.glBufferData(GL.GL_SHADER_STORAGE_BUFFER, grid.capacity(), grid, GL.GL_STATIC_DRAW)
            GL.glBindBuffer(GL.GL_SHADER_STORAGE_BUFFER, buffers[2])
            GL.glBufferData(GL.GL_SHADER_STORAGE_BUFFER, OutputColorTransform.MAX_PIXELS * 4, null, GL.GL_STREAM_READ)
            checkGl()
        }
    }

    fun pack(source: FloatArray, destination: IntArray, pixels: Int, offset: Int, cancelled: () -> Boolean) {
        check(!closed)
        current {
            checkCancellation(cancelled)
            upload.clear()
            upload.asFloatBuffer().put(source, offset * 3, pixels * 3)
            upload.limit(pixels * 12)
            GL.glBindBuffer(GL.GL_SHADER_STORAGE_BUFFER, buffers[0])
            GL.glBufferSubData(GL.GL_SHADER_STORAGE_BUFFER, 0, pixels * 12, upload)
            for (i in buffers.indices) GL.glBindBufferBase(GL.GL_SHADER_STORAGE_BUFFER, i, buffers[i])
            GL.glUseProgram(program)
            GL.glUniform1ui(GL.glGetUniformLocation(program, "pixelCount"), pixels)
            GL.glDispatchCompute((pixels + 127) / 128, 1, 1)
            GL.glMemoryBarrier(GL.GL_BUFFER_UPDATE_BARRIER_BIT or GL.GL_SHADER_STORAGE_BARRIER_BIT)
            val fence = GL.glFenceSync(GL.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
            check(fence != 0L) { "GPU fence failed" }
            try {
                val deadline = System.nanoTime() + 1_000_000_000L
                while (true) {
                    checkCancellation(cancelled)
                    val status = GL.glClientWaitSync(fence, GL.GL_SYNC_FLUSH_COMMANDS_BIT, 1_000_000L)
                    if (status == GL.GL_ALREADY_SIGNALED || status == GL.GL_CONDITION_SATISFIED) break
                    check(status != GL.GL_WAIT_FAILED && System.nanoTime() < deadline) { "GPU wait failed or timed out" }
                }
            } finally { GL.glDeleteSync(fence) }
            checkGl()
            GL.glBindBuffer(GL.GL_SHADER_STORAGE_BUFFER, buffers[2])
            val mapped = GL.glMapBufferRange(GL.GL_SHADER_STORAGE_BUFFER, 0, pixels * 4, GL.GL_MAP_READ_BIT)
                as? ByteBuffer ?: error("GPU readback unavailable")
            try {
                mapped.order(ByteOrder.nativeOrder()).asIntBuffer().get(destination, offset, pixels)
            } finally { check(GL.glUnmapBuffer(GL.GL_SHADER_STORAGE_BUFFER)) { "GPU readback invalid" } }
            checkGl()
            checkCancellation(cancelled)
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
                GL.glDeleteBuffers(buffers.size, buffers, 0)
                if (program != 0) GL.glDeleteProgram(program)
            }
        } finally {
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            if (display != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(display)
        }
    }

    companion object {
        fun create(bytes: ByteArray): GlesOutputTransform = GlesOutputTransform().also { instance ->
            try { instance.initialize(bytes) }
            catch (failure: Exception) {
                runCatching { instance.close() }
                throw failure
            }
        }
        private fun checkGl() { check(GL.glGetError() == GL.GL_NO_ERROR) { "OpenGL output error" } }
        private fun checkCancellation(cancelled: () -> Boolean) {
            if (Thread.currentThread().isInterrupted || cancelled()) throw CancellationException("已取消")
        }
        private val KERNEL = """
            #version 310 es
            precision highp float;
            precision highp int;
            layout(local_size_x=128) in;
            layout(std430,binding=0) readonly buffer Input { float src[]; };
            layout(std430,binding=1) readonly buffer Table { uint lut[]; };
            layout(std430,binding=2) writeonly buffer Output { uint dst[]; };
            uniform uint pixelCount;
            void main() {
                uint id=gl_GlobalInvocationID.x;
                if(id>=pixelCount) return;
                uvec3 q=uvec3(roundEven(vec3(src[3u*id],src[3u*id+1u],src[3u*id+2u])*32767.0));
                uvec3 encoded=q*2u+(q>>14u);
                uvec3 product=encoded*32u;
                uvec3 positionFixed=product+(product+32767u)/65535u;
                uvec3 stride=uvec3(3267u,99u,3u);
                uint base=(positionFixed.x>>16u)*stride.x+(positionFixed.y>>16u)*stride.y+(positionFixed.z>>16u)*stride.z;
                uvec3 step=uvec3(encoded.x==65535u?0u:3267u,encoded.y==65535u?0u:99u,encoded.z==65535u?0u:3u);
                uvec3 f=positionFixed&65535u;
                uvec3 order;
                if(f.x>=f.y) {
                    if(f.y>=f.z) order=uvec3(0u,1u,2u);
                    else if(f.z>=f.x) order=uvec3(2u,0u,1u);
                    else order=uvec3(0u,2u,1u);
                } else {
                    if(f.x>=f.z) order=uvec3(1u,0u,2u);
                    else if(f.y>=f.z) order=uvec3(1u,2u,0u);
                    else order=uvec3(2u,1u,0u);
                }
                uint pixel=0xff000000u;
                for(uint c=0u;c<3u;++c) {
                    uint index=base+c,first=lut[index],previous=first,rest=0x8001u;
                    for(uint k=0u;k<3u;++k) {
                        uint axis=order[k]; index+=step[axis];
                        uint next=lut[index];rest+=(next-previous)*f[axis];previous=next;
                    }
                    rest+=uint(int(rest)>>16);
                    uint code=(first+uint(int(rest)>>16))&65535u;
                    pixel|=((code+128u)/257u)<<(16u-c*8u);
                }
                dst[id]=pixel;
            }
        """.trimIndent()
    }
}
