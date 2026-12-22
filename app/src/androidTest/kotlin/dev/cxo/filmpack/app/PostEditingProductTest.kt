package dev.cxo.filmpack.app

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Spinner
import dev.cxo.filmpack.app.post.*
import dev.cxo.filmpack.app.ui.CatalogGlassSlider
import dev.cxo.filmpack.core.PostProcessSettings
import dev.cxo.filmpack.core.PostProcessTransform
import dev.cxo.filmpack.core.FixedWideGamutToSrgb
import dev.cxo.filmpack.core.DngRenderingProfile
import java.io.File
import android.os.ParcelFileDescriptor

class PostEditingProductTest : ForegroundEditorTest() {
    private fun find(v:View,tag:String):View? {
        if(v.tag==tag)return v
        if(v is ViewGroup)for(i in 0 until v.childCount)find(v.getChildAt(i),tag)?.let {return it}
        return null
    }
    private fun waitFor(label:String,condition:()->Boolean) {
        val end=SystemClock.uptimeMillis()+90000
        while(SystemClock.uptimeMillis()<end) {
            instrumentation.waitForIdleSync();var ready=false
            instrumentation.runOnMainSync {ready=condition()}
            if(ready)return
            SystemClock.sleep(80)
        }
        fail(label)
    }
    private fun dialog(a:MainActivity)=MainActivity::class.java.getDeclaredField("postDialog").let {it.isAccessible=true;it.get(a) as? AlertDialog}
    private fun settings(a:MainActivity)=MainActivity::class.java.getDeclaredField("postSettings").let {it.isAccessible=true;it.get(a) as PostEditingSettings}
    private fun screenshot(name:String) {
        instrumentation.waitForIdleSync();SystemClock.sleep(350)
        val bitmap=instrumentation.uiAutomation.takeScreenshot()!!
        try {instrumentation.targetContext.contentResolver.openOutputStream(Uri.parse("content://dev.cxo.filmpack.app.test.photos/post-$name.png"),"w")!!.use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}} finally {bitmap.recycle()}
    }
    fun testSeparateModuleInlineSettingsAndReset() {
        val a=activity;val root=a.window.decorView
        waitFor("initialization") {find(root,"choose_film")?.isEnabled==true}
        val original=settings(a)
        try {
            // The 1.1.0 startup screen is the library; enter the editor through
            // an actual photo before asserting module layout or controls.
            instrumentation.runOnMainSync {
                a.loadPhoto(Uri.parse("content://dev.cxo.filmpack.app.test.photos/photo-mosaic.png"))
            }
            waitFor("editor ready") {find(root,"export_photo")!!.isEnabled && find(root,"module_post")!!.isShown}
            instrumentation.runOnMainSync {find(root,"module_post")!!.performClick()}
            waitFor("post module") {find(root,"post_tools")!!.visibility==View.VISIBLE}
            assertFalse("Film controls must not share post page",find(root,"choose_film")!!.isShown)
            screenshot("module")
            instrumentation.runOnMainSync {find(root,"post_light")!!.performClick()}
            waitFor("inline light settings") {find(root,"post_exposure")!=null}
            instrumentation.runOnMainSync {(find(root,"post_exposure") as CatalogGlassSlider).progress=400}
            assertEquals(1f,settings(a).development.exposureEv)
            assertEquals(original.edge,settings(a).edge)
            screenshot("light")
            instrumentation.runOnMainSync {find(root,"post_light")!!.performClick()}
            assertEquals(View.GONE,find(root,"post_light_content")!!.visibility)
            assertEquals(1f,settings(a).development.exposureEv)
            instrumentation.runOnMainSync {find(root,"post_edge")!!.performClick()}
            waitFor("inline edge settings") {find(root,"post_edge_source")!=null}
            instrumentation.runOnMainSync {(find(root,"post_edge_source") as Spinner).setSelection(1)}
            waitFor("edge applied") {settings(a).edge.id.isNotEmpty()}
            screenshot("edge")
            assertEquals(1f,settings(a).development.exposureEv)
            instrumentation.runOnMainSync {find(root,"post_reset")!!.performClick()}
            assertTrue(settings(a).isIdentity)
        } finally {
            instrumentation.runOnMainSync {MainActivity::class.java.getDeclaredField("postSettings").let {it.isAccessible=true;it.set(a,original)};original.save(a.getSharedPreferences("photo-settings",0))}
        }
    }
    fun testPreviewAndStreamingExportContainSamePostEffects() {
        val context=instrumentation.targetContext
        val processor=PhotoProcessor(context)
        val uri=Uri.parse("content://dev.cxo.filmpack.app.test.photos/photo-mosaic.png")
        val output=Uri.parse("content://dev.cxo.filmpack.app.test.photos/post-export.jpg")
        val source=processor.decodePreview(uri)
        val film=processor.films.first {it.token=="KodakPortra400"}
        val post=PostEditingSettings(PostProcessSettings(exposureEv=.7f,contrast=30,saturation=-20),
            EdgeDefectSettings(EdgeDefects.catalog(context).first().id,70,EdgePosition.LEFT,52))
        val baseline=processor.render(source,film,{}, {false})
        val expected=processor.render(source,film,{}, {false},post=post)
        val default=processor.render(source,film,{}, {false},post=PostEditingSettings())
        try {
            assertTrue("Default must preserve original film output",baseline.sameAs(default))
            assertFalse("Enabled post must change pixels",baseline.sameAs(expected))
            processor.export(uri,film,output,{}, {false},post=post)
            val exported=context.contentResolver.openInputStream(output)!!.use {BitmapFactory.decodeStream(it)}!!
            try {
                assertEquals(expected.width,exported.width);assertEquals(expected.height,exported.height)
                var sum=0L;var count=0
                for(y in 4 until expected.height-4 step 13)for(x in 4 until expected.width-4 step 13) {
                    val a=expected.getPixel(x,y);val b=exported.getPixel(x,y)
                    for(shift in listOf(0,8,16)){sum+=kotlin.math.abs((a ushr shift and 255)-(b ushr shift and 255));count++}
                }
                assertTrue("Preview/export differ beyond JPEG tolerance: ${sum.toDouble()/count}",sum.toDouble()/count<4.0)
            } finally {exported.recycle()}
        } finally {baseline.recycle();default.recycle();expected.recycle();source.recycle();processor.close();context.contentResolver.delete(output,null,null)}
    }
    fun testOutputDecorationDoesNotApplyDevelopmentTwice() {
        val context=instrumentation.targetContext
        val edge=EdgeDefectSettings("fuitelum1",75,EdgePosition.LEFT,123)
        val plain=Bitmap.createBitmap(320,240,Bitmap.Config.ARGB_8888).apply {eraseColor(0xff807050.toInt())}
        val other=plain.copy(Bitmap.Config.ARGB_8888,true)
        try {
            applyPostEditing(context,plain,PostEditingSettings(edge=edge)) {false}
            applyPostEditing(context,other,PostEditingSettings(
                PostProcessSettings(exposureEv=-2f,hue=90,contrast=80),edge)) {false}
            assertTrue("Only output decoration belongs after film/CMM",plain.sameAs(other))
        } finally {plain.recycle();other.recycle()}
    }

    fun testRgbDevelopmentIsAppliedBeforeNonlinearFilm() {
        val context=instrumentation.targetContext
        PhotoProcessor(context).use {processor ->
            val source=Bitmap.createBitmap(256,8,Bitmap.Config.ARGB_8888)
            val ramp=IntArray(256*8) {i ->
                val x=i%256; android.graphics.Color.rgb(x,(x*3/4+20).coerceAtMost(255),(255-x)/2)
            }
            source.setPixels(ramp,0,256,0,0,256,8)
            val film=processor.films.first {it.token=="KodakPortra400"}
            val development=PostProcessSettings(exposureEv=-1.2f,saturation=-35,contrast=45)
            val edited=processor.render(source,film,{}, {false},post=PostEditingSettings(development))
            val legacy=processor.render(source,film,{}, {false})
            val input=source.copy(Bitmap.Config.ARGB_8888,true)
            try {
                applyLegacyDevelopment(legacy,development)
                assertFalse("Film and development are not interchangeable nodes",legacy.sameAs(edited))
                // Independent source-before-film construction through the 8-bit
                // utility is only an approximate reference for the RGB16 path.
                applyLegacyDevelopment(input,development)
                val expected=processor.render(input,film,{}, {false})
                try {
                    var error=0L
                    for(x in 8 until 248)for(shift in listOf(0,8,16))
                        error+=kotlin.math.abs((expected.getPixel(x,3) ushr shift and 255)-(edited.getPixel(x,3) ushr shift and 255))
                    assertTrue("RGB16 source adjustment diverged from pre-film reference: ${error/720.0}",error/720.0<3)
                } finally {expected.recycle()}
            } finally {edited.recycle();legacy.recycle();input.recycle();source.recycle()}
        }
    }

    private fun applyLegacyDevelopment(bitmap:Bitmap,development:PostProcessSettings) {
        val pixels=IntArray(bitmap.width*bitmap.height)
        bitmap.getPixels(pixels,0,bitmap.width,0,0,bitmap.width,bitmap.height)
        PostProcessTransform(development).applyArgbInPlace(pixels)
        bitmap.setPixels(pixels,0,bitmap.width,0,0,bitmap.width,bitmap.height)
    }

    fun testRawPreviewAndFullSizeExportPostProcessing() {
        val context=instrumentation.targetContext
        val source=java.io.File(context.cacheDir,"raw-fixtures/P1035087.RW2")
        if(!source.isFile) {
            source.parentFile!!.mkdirs()
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                "cat /data/local/tmp/P1035087.RW2")).use {input -> source.outputStream().use {input.copyTo(it)}}
        }
        assertTrue("Stage actual S9 RAW fixture",source.length()>1_000_000)
        val uri=Uri.fromFile(source)
        val output=java.io.File(context.cacheDir,"post-raw-export.jpg")
        val post=PostEditingSettings(PostProcessSettings(exposureEv=.4f,temperature=15,contrast=25),
            EdgeDefectSettings("fuitelum1",65,EdgePosition.LEFT,72))
        PhotoProcessor(context).use {processor ->
            val film=processor.films.first {it.token=="KodakPortra400"}
            val placeholder=Bitmap.createBitmap(160,100,Bitmap.Config.ARGB_8888)
            // The first render after a cold decode samples the full frame, while
            // later renders sample the 1280 preview grid whose rows are nearest-
            // decimated (853 rows: row 8 comes from row 37, not 40). Warm the grid
            // so the compared renders below take the same path on any cache state.
            processor.render(placeholder,film,{}, {false},rawUri=uri).recycle()
            val plain=processor.render(placeholder,film,{}, {false},rawUri=uri)
            val edited=processor.render(placeholder,film,{}, {false},rawUri=uri,post=post)
            val legacy=plain.copy(Bitmap.Config.ARGB_8888,true)
            try {
                applyLegacyDevelopment(legacy,post.development)
                applyPostEditing(context,legacy,post) {false}
                assertFalse("RAW adjustments must precede the film instead of editing its 8-bit result",legacy.sameAs(edited))
                assertFalse(plain.sameAs(edited))
                val identity=processor.render(placeholder,film,{}, {false},rawUri=uri,post=PostEditingSettings())
                try {assertTrue("RAW identity must retain the existing film output",plain.sameAs(identity))} finally {identity.recycle()}
                val result=processor.export(uri,film,Uri.fromFile(output),{}, {false},post=post)
                assertFalse(result.resized)
                RawPhotoStore(context).use {store ->
                    requireNotNull(store.openCameraIfRaw(uri)).use {camera ->
                        requireNotNull(RegionSrgbPhoto.open(context,Uri.fromFile(output))).use {jpeg ->
                            assertEquals(camera.width,jpeg.width);assertEquals(camera.height,jpeg.height)
                            val cmm=dev.cxo.filmpack.core.FixedWideGamutToSrgb.read(context.assets.open("films/output-cmm/widegamut-to-srgb.lcmsbin").use {it.readBytes()})
                            val input=ShortArray(camera.width*3);val normalized=ShortArray(input.size)
                            val working=ShortArray(input.size);val encoded=ShortArray(input.size)
                            val floats=FloatArray(input.size);val pixels=IntArray(camera.width);val actual=IntArray(camera.width)
                            val renderer=PostEditingRenderer(context,post,camera.width,camera.height,camera.orientation)
                            val pipeline=RawRenderPipeline(context);var error=0L;var count=0
                            for(y in listOf(camera.height/5,camera.height/2,camera.height*4/5)) {
                                camera.readRows(y,1,input)
                                pipeline.renderRows(camera,film,input,normalized,working,encoded,development=post.development) {false}
                                for(i in floats.indices)floats[i]=encoded[i].toInt()/32767f
                                cmm.render(floats,floats)
                                for(x in pixels.indices) {
                                    fun channel(c:Int)=kotlin.math.round(floats[x*3+c].coerceIn(0f,1f)*255f).toInt()
                                    pixels[x]=android.graphics.Color.rgb(channel(0),channel(1),channel(2))
                                }
                                renderer.apply(pixels,y);jpeg.readRows(y,1,actual)
                                for(x in 4 until pixels.size-4 step 17)for(shift in listOf(0,8,16)) {
                                    error+=kotlin.math.abs((pixels[x] ushr shift and 255)-(actual[x] ushr shift and 255));count++
                                }
                            }
                            assertTrue("RAW export post error ${error.toDouble()/count}",error.toDouble()/count<4.0)
                        }
                    }
                }
            } finally {plain.recycle();edited.recycle();legacy.recycle();placeholder.recycle();output.delete()}
        }
    }
    fun testProRawDevelopmentPrecedesFilmAndMatchesExportRows() {
        val context=instrumentation.targetContext
        val source=File(context.cacheDir,"post-IMG_3046.DNG")
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "cat /data/local/tmp/IMG_3046.DNG")).use {input -> source.outputStream().use {input.copyTo(it)}}
        assertEquals("Stage the actual Apple RAW fixture",74_225_382L,source.length())
        val uri=Uri.fromFile(source)
        val output=File(context.cacheDir,"post-proraw-export.jpg")
        val post=PostEditingSettings(PostProcessSettings(exposureEv=-1f,temperature=12,highlights=-45,saturation=-15),
            EdgeDefectSettings("fuitelum1",50,EdgePosition.LEFT,19))
        try {
            PhotoProcessor(context).use {processor ->
                val film=processor.films.first {it.token=="KodakPortra400"}
                val placeholder=Bitmap.createBitmap(120,160,Bitmap.Config.ARGB_8888)
                val plain=processor.render(placeholder,film,{}, {false},rawUri=uri)
                val edited=processor.render(placeholder,film,{}, {false},rawUri=uri,post=post)
                val identity=processor.render(placeholder,film,{}, {false},rawUri=uri,post=PostEditingSettings())
                val legacy=plain.copy(Bitmap.Config.ARGB_8888,true)
                try {
                    assertTrue("ProRAW identity must be exact",plain.sameAs(identity))
                    applyLegacyDevelopment(legacy,post.development)
                    applyPostEditing(context,legacy,post) {false}
                    assertFalse("ProRAW must develop before the recovered RAW film provider",legacy.sameAs(edited))
                    assertFalse(plain.sameAs(edited))
                    val result=processor.export(uri,film,Uri.fromFile(output),{}, {false},post=post)
                    assertFalse(result.resized)
                    RawPhotoStore(context).use {store ->
                        requireNotNull(store.openAppleProRaw(uri)).use {raw ->
                            requireNotNull(RegionSrgbPhoto.open(context,Uri.fromFile(output))).use {jpeg ->
                                assertEquals(raw.width,jpeg.width);assertEquals(raw.height,jpeg.height)
                                assertEquals(raw.orientation,jpeg.orientation)
                                val cmm=FixedWideGamutToSrgb.read(context.assets.open("films/output-cmm/widegamut-to-srgb.lcmsbin").use {it.readBytes()})
                                val apply=RawRenderPipeline(context).prepareDngRows(raw,film,100,
                                    DngRenderingProfile.sensorToWorking(),DngRenderingProfile.filmExtraMatrix(),
                                    DngRenderingProfile.originalRenderer(),{false},development=post.development)
                                val edge=PostEditingRenderer(context,post,raw.width,raw.height,raw.orientation)
                                val input=ShortArray(raw.width*3);val floats=FloatArray(input.size)
                                val expected=IntArray(raw.width);val actual=IntArray(raw.width)
                                var error=0L;var count=0
                                for(y in listOf(raw.height/5,raw.height/2,raw.height*4/5)) {
                                    raw.readRows(y,1,input);apply(input,floats,raw.width,0);cmm.render(floats,floats)
                                    for(x in expected.indices) {
                                        fun channel(c:Int)=(floats[x*3+c].coerceIn(0f,1f)*255f).let {kotlin.math.round(it).toInt()}
                                        expected[x]=android.graphics.Color.rgb(channel(0),channel(1),channel(2))
                                    }
                                    edge.apply(expected,y);jpeg.readRows(y,1,actual)
                                    for(x in 4 until raw.width-4 step 17)for(shift in listOf(0,8,16)) {
                                        error+=kotlin.math.abs((expected[x] ushr shift and 255)-(actual[x] ushr shift and 255));count++
                                    }
                                }
                                assertTrue("ProRAW development export error ${error.toDouble()/count}",error.toDouble()/count<4)
                            }
                        }
                    }
                } finally {plain.recycle();edited.recycle();identity.recycle();legacy.recycle();placeholder.recycle()}
            }
        } finally {source.delete();output.delete()}
    }

}
