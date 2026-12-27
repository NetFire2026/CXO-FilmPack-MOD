package dev.cxo.filmpack.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import junit.framework.TestCase

class LensKernelTest : TestCase() {
    fun testOptics() = verifyOptics()
    fun testFocusAndForegroundOverlap() {
        val w = 320
        val h = 128
        val bytes = ByteBuffer.allocateDirect(w*h*16).order(ByteOrder.nativeOrder())
        val pixels = bytes.asFloatBuffer()
        for (i in 0 until w*h) {
            val near = i%w < w/2
            pixels.put(if (near) 1f else 0f).put(0f).put(if (near) 0f else 1f).put(if (near) 1f else 0f)
        }
        LensGpu.create(w,h,bytes).use { gpu ->
            for (profile in Lens.entries) for (quick in listOf(true,false)) {
                fun red(focus: Float, x: Int): Int {
                    var red = -1
                    gpu.render(focus,10f,profile,quick,{false}) {
                        red = it[(w*(h/2)+x)*4].toInt() and 65535
                    }
                    return red
                }
                check(red(1f,w/2-2)>63000) { "sharp foreground lost: $profile" }
                check(red(0f,w/2+1)>1000) { "missing overlap: $profile" }
            }
        }
    }
}
