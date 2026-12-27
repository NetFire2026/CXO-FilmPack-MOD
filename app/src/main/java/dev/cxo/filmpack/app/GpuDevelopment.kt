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
import dev.cxo.filmpack.core.PostProcessSettings
import dev.cxo.filmpack.core.PostProcessTransform

/** Serialized, preview-only. The two compute passes share a resident 65³ float grid.
 * Two RGB16 pixels per invocation avoid requiring 16-bit SSBO extensions. */
internal class GpuDevelopment : AutoCloseable {
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private val buffers = IntArray(4)
    private val upload = ByteBuffer.allocateDirect(MAX * 6).order(ByteOrder.nativeOrder())
    private var previous: Pair<PostProcessSettings, Double?>? = null
    private var closed = false
    private var rendererName = ""

    init {
        try { initialize() } catch (failure: Throwable) {
            runCatching { close() }
            throw failure
        }
    }

    private fun initialize() {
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
                check(status[0] != 0) { "Development shader: ${GL.glGetShaderInfoLog(shader)}" }
                program = GL.glCreateProgram()
                GL.glAttachShader(program, shader)
                GL.glLinkProgram(program)
                GL.glGetProgramiv(program, GL.GL_LINK_STATUS, status, 0)
                check(status[0] != 0) { "Development link: ${GL.glGetProgramInfoLog(program)}" }
            } finally { GL.glDeleteShader(shader) }
            GL.glGenBuffers(buffers.size, buffers, 0)
            check(buffers.all { it != 0 })
            val sizes = intArrayOf(MAX*6, 65*65*65*16, MAX*6, 3*65536*2)
            for (i in buffers.indices) {
                bind(i)
                GL.glBufferData(GL.GL_SHADER_STORAGE_BUFFER, sizes[i], null, GL.GL_DYNAMIC_DRAW)
                GL.glBindBufferBase(GL.GL_SHADER_STORAGE_BUFFER, i, buffers[i])
            }
            GL.glUseProgram(program)
            checkGl()
            android.util.Log.i("CXODevelop", "GLES 3.1 $rendererName")
        }
    }

    private fun bind(index: Int) = GL.glBindBuffer(GL.GL_SHADER_STORAGE_BUFFER, buffers[index])
    private fun uniform(name: String) = GL.glGetUniformLocation(program, name)
    private fun put(index: Int, values: ShortArray) {
        upload.clear()
        upload.asShortBuffer().put(values)
        bind(index)
        GL.glBufferSubData(GL.GL_SHADER_STORAGE_BUFFER, 0, values.size * 2, upload)
    }

    fun apply(input: ShortArray, settings: PostProcessSettings, scale: Double?,
              cancelled: () -> Boolean): ShortArray {
        require(input.size % 3 == 0 && input.size <= MAX * 3)
        checkCancellation(cancelled)
        if (input.isEmpty() || (settings.isIdentity && scale == null)) return input.copyOf()
        return current {
            val key = settings to scale
            val raw = scale != null
            val residual = if (raw) settings.copy(exposureEv=0f, temperature=0, tint=0) else settings
            if (key != previous) {
                previous = null
                if (scale != null) put(3, PostProcessTransform.cached(settings).previewGains(scale))
                GL.glUniform1i(uniform("raw"), if (raw) 1 else 0)
                GL.glUniform1i(uniform("bypass"), if (residual.isIdentity) 1 else 0)
                if (!residual.isIdentity) {
                    val channels = PostProcessTransform.cached(residual).previewChannels()
                    GL.glUniform3fv(uniform("channels[0]"),65,FloatArray(195) { channels[it%3][it/3] },0)
                    with(residual) {
                        GL.glUniform4f(uniform("tone"),brightness/100f,shadows/100f,highlights/100f,contrast/100f)
                        GL.glUniform3f(uniform("ends"),blacks/100f,whites/100f,curve.ordinal.toFloat())
                        GL.glUniform3f(uniform("hsl"),hue/360f,saturation/100f,vibrance/100f)
                    }
                    GL.glUniform1i(uniform("baking"),1)
                    GL.glDispatchCompute((65*65*65+127)/128,1,1)
                    GL.glMemoryBarrier(GL.GL_SHADER_STORAGE_BARRIER_BIT)
                    checkGl()
                }
                previous = key
            }
            checkCancellation(cancelled)
            val pixels = input.size/3
            val bytes = ((pixels+1)/2)*12
            put(0,input)
            GL.glUniform1i(uniform("baking"),0)
            GL.glUniform1ui(uniform("pixelCount"),pixels)
            GL.glDispatchCompute((pixels+255)/256,1,1)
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
            val mapped = GL.glMapBufferRange(GL.GL_SHADER_STORAGE_BUFFER, 0, bytes, GL.GL_MAP_READ_BIT)
                as? ByteBuffer ?: error("GPU readback unavailable")
            try {
                val out = ShortArray(input.size)
                mapped.order(ByteOrder.nativeOrder()).asShortBuffer().get(out)
                out
            } finally { check(GL.glUnmapBuffer(GL.GL_SHADER_STORAGE_BUFFER)) }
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
        private const val MAX = 640 * 640
        private fun checkGl() { check(GL.glGetError() == GL.GL_NO_ERROR) { "OpenGL development error" } }
        private fun checkCancellation(cancelled: () -> Boolean) {
            if (Thread.currentThread().isInterrupted || cancelled()) throw CancellationException("已取消")
        }
        private val KERNEL = """
            #version 310 es
            precision highp float;
            precision highp int;
            layout(local_size_x=128) in;
            layout(std430,binding=0) readonly buffer Input { uint src[]; };
            layout(std430,binding=1) buffer Table { vec4 grid[]; };
            layout(std430,binding=2) writeonly buffer Output { uint dst[]; };
            layout(std430,binding=3) readonly buffer Gain { uint gains[]; };
            uniform uint pixelCount;
            uniform bool baking,raw,bypass;
            uniform vec3 channels[65],ends,hsl;
            uniform vec4 tone;
            float contrast(float x,float amount) {
                float v=x-.5;
                return clamp(x+amount*v*(1.-4.*v*v),0.,1.);
            }
            vec3 bake(uint i) {
                vec3 rgb=vec3(channels[i/4225u].r,channels[i/65u%65u].g,channels[i%65u].b);
                float x=dot(rgb,vec3(.2126,.7152,.0722));
                float lo=(1.-x)*(1.-x),hi=x*x;
                float y=x+tone.x*.65*x*(1.-x)+tone.y*.85*x*lo+tone.z*.85*(1.-x)*hi
                        +ends.x*.20*lo*lo+ends.y*.20*hi*hi;
                y=contrast(clamp(y,0.,1.),tone.w*.45);
                if(ends.z==1.) y=contrast(y,.20);
                if(ends.z==2.) y=contrast(y,.45);
                if(ends.z==3.) y=.06+.90*y;
                rgb=clamp(rgb+(y-x),0.,1.);
                if(any(notEqual(hsl,vec3(0.)))) {
                    float high=max(rgb.r,max(rgb.g,rgb.b)),low=min(rgb.r,min(rgb.g,rgb.b));
                    float d=high-low,l=(high+low)*.5;
                    if(d>0.) {
                        float h=high==rgb.r?(rgb.g-rgb.b)/d:
                            (high==rgb.g?(rgb.b-rgb.r)/d+2.:(rgb.r-rgb.g)/d+4.);
                        float f=1.-abs(2.*l-1.);
                        float s=clamp(d/max(f,1e-8)*(1.+hsl.y),0.,1.);
                        s=clamp(s+hsl.z*s*(1.-s),0.,1.);
                        vec3 k=mod(h+6.*hsl.x+vec3(0.,4.,2.),6.);
                        rgb=clamp(l+f*s*(clamp(abs(k-3.)-1.,0.,1.)-.5),0.,1.);
                    }
                }
                if(raw) rgb=mix(pow((rgb+.055)/1.055,vec3(2.4)),rgb/12.92,lessThanEqual(rgb,vec3(.04045)));
                return rgb;
            }
            uint gain(uint i) { return (gains[i/2u]>>((i%2u)*16u))&65535u; }
            uvec3 develop(uvec3 q) {
                vec3 v=vec3(q)/65535.;
                if(raw) {
                    q=uvec3(gain(q.r),gain(q.g+65536u),gain(q.b+131072u));
                    if(bypass) return q;
                    v=vec3(q)/32767.;
                    v=mix(1.055*pow(v,vec3(1./2.4))-.055,12.92*v,lessThanEqual(v,vec3(.0031308)));
                }
                v=clamp(v*64.,0.,64.);
                ivec3 p=min(ivec3(v),ivec3(63));
                vec3 f=v-vec3(p);
                ivec3 stepSize=ivec3(4225,65,1);
                int base=p.x*4225+p.y*65+p.z;
                if(f.x<f.y){f.xy=f.yx;stepSize.xy=stepSize.yx;}
                if(f.y<f.z){f.yz=f.zy;stepSize.yz=stepSize.zy;}
                if(f.x<f.y){f.xy=f.yx;stepSize.xy=stepSize.yx;}
                vec3 a=grid[base].xyz,b=grid[base+stepSize.x].xyz;
                vec3 c=grid[base+stepSize.x+stepSize.y].xyz,d=grid[base+4291].xyz;
                vec3 result=clamp(a+f.x*(b-a)+f.y*(c-b)+f.z*(d-c),0.,1.);
                return uvec3(floor(result*(raw?32767.:65535.)+.5));
            }
            void main() {
                uint i=gl_GlobalInvocationID.x;
                if(baking) {
                    if(i<274625u) grid[i]=vec4(bake(i),1.);
                    return;
                }
                if(i*2u>=pixelCount) return;
                uint j=i*3u;
                uvec3 a=develop(uvec3(src[j]&65535u,src[j]>>16u,src[j+1u]&65535u));
                uvec3 b=uvec3(0u);
                if(i*2u+1u<pixelCount) b=develop(uvec3(src[j+1u]>>16u,src[j+2u]&65535u,src[j+2u]>>16u));
                dst[j]=a.x|(a.y<<16u);
                dst[j+1u]=a.z|(b.x<<16u);
                dst[j+2u]=b.y|(b.z<<16u);
            }
        """.trimIndent()
    }
}

/** Optional accelerator owned by a single photo worker. No driver failure
 * may consume the original sensor grid or disable subsequent CPU rendering. */
internal class PreviewDevelopment(private val create: () -> GpuDevelopment = { GpuDevelopment() }) : AutoCloseable {
    private var gpu: GpuDevelopment? = null
    private var disabled = false
    private val verified = BooleanArray(2)

    fun develop(input: ShortArray, settings: PostProcessSettings, scale: Double?,
                cancelled: () -> Boolean): ShortArray? {
        if (disabled || input.size > 640*640*3 || input.size < 65536*3 || settings.isIdentity) return null
        // WB/EV alone on camera RAW is already three cheap table reads.
        if (scale != null && settings.copy(exposureEv=0f,temperature=0,tint=0).isIdentity) return null
        return guarded {
            verifiedEngine(scale != null, cancelled).apply(input,settings,scale,cancelled)
        }
    }

    fun warmUp(cancelled: () -> Boolean) {
        if (disabled || verified.all { it }) return
        try {
            guarded {
                verifiedEngine(false, cancelled)
                verifiedEngine(true, cancelled)
            }
        } catch (_: CancellationException) {
            // A real request preempted the idle probe.
        }
    }

    private fun verifiedEngine(raw: Boolean, cancelled: () -> Boolean): GpuDevelopment {
        if (cancelled()) throw CancellationException()
        val engine = gpu ?: create().also { gpu = it }
        val mode = if (raw) 1 else 0
        if (!verified[mode]) {
            // Use a tiny fixed probe, independent of the current photograph.
            val probe = ShortArray(513*3) { (it*7919 + (it/3)*331).toShort() }
            val checkSettings = PostProcessSettings(brightness=21, shadows=-14, saturation=17, hue=-30)
            val checkScale = if (raw) 1.0/65535 else null
            val test = engine.apply(probe,checkSettings,checkScale,cancelled)
            val cpu = PostProcessTransform.cached(checkSettings)
            if (checkScale == null) cpu.applyRgb16InPlace(probe)
            else cpu.applyScaledLinearRgb16ToQ15(probe,probe,checkScale)
            check(test.indices.all { kotlin.math.abs((test[it].toInt() and 65535)-(probe[it].toInt() and 65535)) <= 4 }) {
                "Preview shader verification failed"
            }
            verified[mode] = true
        }
        return engine
    }

    private inline fun <T> guarded(action: () -> T): T? {
        try {
            return action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            disable(e)
        } catch (e: OutOfMemoryError) {
            disable(e)
        }
        return null
    }

    private fun disable(error: Throwable) {
        disabled = true
        runCatching { close() }
        android.util.Log.w("CXODevelop","Using CPU preview",error)
    }

    override fun close() {
        val old = gpu
        gpu = null
        runCatching { old?.close() }
    }
}
