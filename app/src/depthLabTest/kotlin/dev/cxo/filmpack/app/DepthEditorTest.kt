package dev.cxo.filmpack.app

import android.app.Dialog
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import java.io.File

class DepthEditorTest : ForegroundEditorTest() {
    private fun await(condition: () -> Boolean) {
        repeat(300) {
            var done = false
            instrumentation.runOnMainSync { done = condition() }
            if (done) return
            SystemClock.sleep(100)
        }
        error("Depth editor did not settle")
    }

    fun testRawTapApertureCompareClose() = exercise("P1035087.RW2")
    fun testApplePortrait() = exercise("IMG_3046.DNG")
    private fun exercise(name: String) {
        val a = activity
        fun field(obj: Any, name: String) = obj.javaClass.getDeclaredField(name).apply {
            isAccessible = true
        }.get(obj)
        fun button() = a.window.decorView.findViewWithTag<View>("depth_lab")
        await { a.window.decorView.findViewWithTag<View>("choose_film").isEnabled }
        val file = File.createTempFile("focus", "."+name.substringAfterLast('.'), a.cacheDir)
        try {
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                "cat /data/local/tmp/$name")).use { input -> file.outputStream().use { input.copyTo(it) } }
            instrumentation.runOnMainSync {
                // Exercise the editor without adding a temporary file to the user's library.
                val type = MainActivity::class.java
                type.getDeclaredField("activePhotoId").apply { isAccessible = true }.set(a,null)
                type.getDeclaredField("inEditor").apply { isAccessible = true }.setBoolean(a,true)
                type.getDeclaredMethod("updateScreenVisibility").apply { isAccessible = true }.invoke(a)
                type.getDeclaredMethod("loadPhotoInternal",Uri::class.java).apply {
                    isAccessible = true
                }.invoke(a,Uri.fromFile(file))
            }
            await { button().isShown && button().isEnabled }
            instrumentation.runOnMainSync { button().performClick() }
            val dialog = field(a,"depthDialog") as Dialog
            val root = dialog.window!!.decorView
            fun ready() = root.findViewWithTag<TextView>("depth_status").text == "轻点照片对焦"
            await { ready() }
            val photo = root.findViewWithTag<View>("depth_photo")
            val first = field(dialog,"current") as Bitmap
            val styled = field(dialog,"styled") as Bitmap
            check(first.width == styled.width && first.height == styled.height)
            check(!first.sameAs(styled))
            fun touch(view: View, action: Int) {
                val now = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(now,now,action,view.width*.25f,view.height*.5f,0)
                try { view.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            instrumentation.runOnMainSync {
                touch(photo,MotionEvent.ACTION_DOWN)
                touch(photo,MotionEvent.ACTION_UP)
                check((field(dialog,"point") as Pair<*,*>).first != .5f)
            }
            await { ready() }
            val second = field(dialog,"current") as Bitmap
            check(!first.sameAs(second))
            instrumentation.runOnMainSync {
                val slider = root.findViewWithTag<SeekBar>("depth_aperture")
                for (v in listOf(0,3,6,1,8)) slider.progress = v
            }
            await { ready() }
            check(!second.sameAs(field(dialog,"current") as Bitmap))
            check(styled.sameAs(field(dialog,"current") as Bitmap))
            instrumentation.runOnMainSync {
                root.findViewWithTag<View>("lens_2").performClick()
                root.findViewWithTag<SeekBar>("depth_aperture").progress = 5
            }
            await { ready() }
            check(!styled.sameAs(field(dialog,"current") as Bitmap))
            instrumentation.runOnMainSync {
                val compare = root.findViewWithTag<View>("depth_compare")
                touch(compare,MotionEvent.ACTION_DOWN)
                check(field(dialog,"comparing") == true)
                touch(compare,MotionEvent.ACTION_UP)
                check(field(dialog,"comparing") == false)
                root.findViewWithTag<View>("lens_apply").performClick()
            }
            await { !dialog.isShowing && field(a,"precisePreviewReady") == true }
            check((field(a,"rendered") as Bitmap).sameAs(field(dialog,"current") as Bitmap))
            instrumentation.runOnMainSync { button().performClick() }
            val reopened = field(a,"depthDialog") as Dialog
            val again = reopened.window!!.decorView
            await { again.findViewWithTag<TextView>("depth_status").text == "轻点照片对焦" }
            check(field(reopened,"point") == field(dialog,"point"))
            check(field(reopened,"lens") == Lens.ZEISS_BIOTAR)
            check(field(reopened,"stop") == 5)
            check((field(reopened,"styled") as Bitmap).sameAs(styled))
            instrumentation.runOnMainSync { again.findViewWithTag<View>("lens_clear").performClick() }
            await { !reopened.isShowing && field(a,"precisePreviewReady") == true }
            check((field(a,"rendered") as Bitmap).sameAs(styled))
        } finally { file.delete() }
    }
}
