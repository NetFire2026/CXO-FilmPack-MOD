package dev.cxo.filmpack.app

import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.post.PostEditingSettings
import java.io.File

@Suppress("DEPRECATION")
class LensExportTest : InstrumentationTestCase() {
    private val post = PostEditingSettings(lens=LensRecipe("SUMMILUX_50",2.8f,.38f,.64f))
    fun testRecipe() {
        val context = instrumentation.targetContext
        val dir = File(context.cacheDir,"lens-${System.nanoTime()}")
        check(dir.mkdir())
        try {
            val recipe = PhotoRecipe(post=post)
            val store = PhotoLibraryStore(context,dir)
            store.load()
            val photoFile = File(dir,"test").apply { writeBytes(ByteArray(8)) }
            store.save(listOf(LibraryPhoto("t","file://${photoFile.absolutePath}","test",false,10,true,recipe)))
            check(PhotoLibraryStore(context,dir).load().single().recipe == recipe)
            check(CopySettingsMask().apply(recipe,PhotoRecipe()).post == post)
            check(CopySettingsMask(includePost=false).apply(recipe,PhotoRecipe()).post.lens == null)
        } finally { dir.deleteRecursively() }
    }

    fun testStripeBoundaries() {
        val w = 320
        val h = 543
        val z = FloatArray(w*h) { (it%w).toFloat()/(w-1) }
        val bytes = java.nio.ByteBuffer.allocateDirect(w*h*16).order(java.nio.ByteOrder.nativeOrder())
        val data = bytes.asFloatBuffer()
        fun code(y:Int) = 1000+(y%17)*3400
        for (i in z.indices) {
            val c = code(i/w)/65535f
            data.put(c).put(c).put(c).put(z[i])
        }
        val recipe = LensRecipe("SUMMILUX_50",.95f,.15f,.5f)
        val ref = IntArray(w*h)
        LensGpu.create(w,h,bytes).use { gpu ->
            gpu.render(Optics.focus(z,w,h,recipe.x,recipe.y), Optics.radius(w,h,.95f),
                Lens.SUMMILUX_50,false,{ false }) { buf ->
                for(i in ref.indices) ref[i] = buf[i*4].toInt() and 65535
            }
        }
        val result = ShortArray(w*h*3)
        StripeReader(Triple(z,w,h),recipe,w,h,1,false,{ y,_,row -> row.fill(code(y).toShort()) },{ false })
            .use { it.read(0,h,result) }
        for (y in listOf(254,255,256,257,510,511,512,513)) for (x in 0 until w) {
            val i = y*w+x
            val error = kotlin.math.abs(ref[i] - (result[i*3].toInt() and 65535))
            check(error <= 256) { "stripe delta $error at $x,$y" }
        }
    }

    fun testFullSize() {
        val context = instrumentation.targetContext
        val dir = File(context.cacheDir,"lens-${System.nanoTime()}")
        check(dir.mkdir())
        try {
            PhotoProcessor(context).use { engine ->
                val film = engine.films.first { it.token == "KodakPortra400" }
                for (name in listOf("P1035087.RW2","IMG_3046.DNG","generated.jpg")) {
                    val file = File(dir,name)
                    if (name != "generated.jpg") {
                        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                            "cat /data/local/tmp/$name")).use { src -> file.outputStream().use { src.copyTo(it) } }
                    }
                    val uri = Uri.fromFile(file)
                    val original = engine.decodePreview(uri)
                    val blurred = engine.render(original,film,{}, {false},rawUri=uri,post=post)
                    val plain = engine.render(original,film,{}, {false},rawUri=uri)
                    check(!blurred.sameAs(plain))
                    original.recycle()
                    blurred.recycle()
                    plain.recycle()
                    val output = File(dir,"$name.jpg")
                    val result = engine.export(uri,film,Uri.fromFile(output),{}, {false},post=post)
                    val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(output.path,info)
                    val size = if (name=="IMG_3046.DNG") 8064*6048 else 6000*4000
                    check(info.outWidth*info.outHeight == size && !result.resized)
                    if(name=="P1035087.RW2") output.copyTo(File(dir,"generated.jpg"))
                    instrumentation.sendStatus(2, android.os.Bundle().apply {
                        putString("lensExport","$name ${info.outWidth}x${info.outHeight} ${result.elapsedMillis} ms")
                    })
                }
            }
        } finally { dir.deleteRecursively() }
    }
}
