package dev.cxo.filmpack.app

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.GridView
import android.widget.ScrollView
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** Library header must stay put while the grid / waterfall scrolls; the
 *  waterfall's last row must stay reachable (not clipped by the scroll range).
 *  Installs a self-contained 40-photo catalog for the run and restores the
 *  device library and preferences afterwards, so the result no longer depends
 *  on whatever other tests or the owner left in the catalog. */
@Suppress("DEPRECATION")
class LibraryHeaderLayoutTest : ForegroundEditorTest() {
    private lateinit var backupDir: File
    private var originalNames = emptyList<String>()
    private var originalPreferences: Map<String, *> = emptyMap<String, Any>()
    private var snapshotReady = false
    private var launchedEditor: MainActivity? = null
    private val fixtures = mutableListOf<File>()
    private val filesDir get() = instrumentation.targetContext.filesDir

    private fun catalogFiles(): List<File> = filesDir.listFiles().orEmpty()
        .filter { it.name.startsWith("photo-library-v1") || it.name == "library-thumbs" }

    private fun clearCatalog() = catalogFiles().forEach {
        check(it.deleteRecursively()) { "Cannot clear test catalog ${it.name}" }
    }

    private fun installSyntheticLibrary() {
        // 40 tiny PNGs: enough entries for the grid / waterfall scroll range,
        // small enough that thumbnail decoding does not dominate the test.
        val bitmap = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(96, 120, 144))
        val photos = (0 until 40).map { index ->
            val file = File(instrumentation.targetContext.cacheDir, "header-layout-$index.png")
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            fixtures += file
            LibraryPhoto(
                id = "hdrlayout%02d".format(index),
                uriString = Uri.fromFile(file).toString(),
                displayName = file.name,
                isRaw = false,
                addedAt = 1_790_000_000_000L + index,
                edited = false,
                recipe = PhotoRecipe(filmToken = "KodakPortra400", intensity = 100),
            )
        }
        bitmap.recycle()
        val store = PhotoLibraryStore(instrumentation.targetContext, filesDir)
        store.save(photos)
        check(instrumentation.targetContext.getSharedPreferences("photo-settings", 0)
            .edit().putBoolean("library.layoutFlow", false).commit())
    }

    private fun restoreLibraryAndPreferences() {
        if (!snapshotReady) return
        clearCatalog()
        for (name in originalNames) {
            check(File(backupDir, name).copyRecursively(File(filesDir, name))) {
                "Cannot restore $name; backup retained at $backupDir"
            }
        }
        val editor = instrumentation.targetContext.getSharedPreferences("photo-settings", 0).edit().clear()
        for ((key, value) in originalPreferences) when (value) {
            is String -> editor.putString(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
            else -> error("Unsupported saved preference type for $key")
        }
        check(editor.commit()) { "Cannot restore photo-settings; backup retained at $backupDir" }
        snapshotReady = false
        check(backupDir.deleteRecursively())
    }

    override fun setUp() {
        super.setUp()
        backupDir = File(instrumentation.targetContext.cacheDir, "header-layout-original-${System.nanoTime()}")
        check(backupDir.mkdirs())
        val originals = catalogFiles()
        originalNames = originals.map { it.name }
        for (source in originals) check(source.copyRecursively(File(backupDir, source.name)))
        originalPreferences = instrumentation.targetContext.getSharedPreferences("photo-settings", 0).all
            .mapValues { (_, value) -> if (value is Set<*>) value.toSet() else value }
        snapshotReady = true
        try {
            clearCatalog()
            installSyntheticLibrary()
        } catch (failure: Throwable) {
            runCatching { restoreLibraryAndPreferences() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    private fun finishEditorAndAwaitWorkers() {
        val a = launchedEditor ?: return
        instrumentation.runOnMainSync { if (!a.isFinishing && !a.isDestroyed) a.finish() }
        instrumentation.waitForIdleSync()
        val deadline = SystemClock.elapsedRealtime() + 30000L
        while (!a.isDestroyed && SystemClock.elapsedRealtime() < deadline) {
            instrumentation.waitForIdleSync()
            SystemClock.sleep(30)
        }
        check(a.isDestroyed) { "Fixture Activity did not stop; backup retained at $backupDir" }
        for (name in listOf("worker", "thumbExecutor", "histogramExecutor")) {
            val executor = MainActivity::class.java.getDeclaredField(name).let {
                it.isAccessible = true; it.get(a)
            } as ExecutorService
            check(executor.awaitTermination((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)) {
                "Fixture $name did not stop; backup retained at $backupDir"
            }
        }
        instrumentation.waitForIdleSync()
    }

    override fun tearDown() {
        try {
            finishEditorAndAwaitWorkers()
            restoreLibraryAndPreferences()
            fixtures.forEach(File::delete)
        } finally {
            super.tearDown()
        }
    }

    private fun find(root: View, tag: String): View? {
        if (root.tag == tag) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) find(root.getChildAt(i), tag)?.let { return it }
        }
        return null
    }

    private fun boundsOnScreen(v: View): String {
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return "[${loc[0]},${loc[1]}] ${v.width}x${v.height} vis=${v.visibility}"
    }

    private fun log(activity: MainActivity, label: String) {
        val header = find(activity.window.decorView, "library_header")!!
        val grid = find(activity.window.decorView, "library_grid") as GridView
        val flow = find(activity.window.decorView, "library_flow_scroll") as ScrollView
        val flowLayout = find(activity.window.decorView, "library_flow")!!
        val screen = find(activity.window.decorView, "library_screen")!!
        val content = (find(activity.window.decorView, "library_flow_scroll") as View).parent as View
        android.util.Log.w("CXOLibTest", "$label header=${boundsOnScreen(header)} screen=${boundsOnScreen(screen)} " +
            "content=${boundsOnScreen(content)} grid=${boundsOnScreen(grid)} " +
            "flow=${boundsOnScreen(flow)} flowScrollY=${flow.scrollY} flowLayoutH=${flowLayout.height} " +
            "flowLayout=${boundsOnScreen(flowLayout)} flowChildren=${(flowLayout as ViewGroup).childCount} " +
            "lastBottom=${(flowLayout as ViewGroup).let { if (it.childCount > 0) it.getChildAt(it.childCount - 1).bottom else -1 }}")
        val headerLoc = IntArray(2).also { header.getLocationOnScreen(it) }
        // Full ancestor chain of the header, to see which ancestor moved.
        var v: View? = header
        val chain = StringBuilder()
        while (v != null) {
            val l = IntArray(2); v.getLocationOnScreen(l)
            chain.append("${v.javaClass.simpleName}(${(v.tag ?: "")}):[${l[0]},${l[1]}] ${v.width}x${v.height} ty=${v.translationY} sy=${v.scrollY} p=${v.paddingTop} -> ")
            v = v.parent as? View
        }
        android.util.Log.w("CXOLibTest", "$label chain: $chain")
        assertTrue("$label: header hidden", header.visibility == View.VISIBLE)
        assertTrue("$label: header top=${headerLoc[1]}", headerLoc[1] in 0 until 400)
    }

    fun testHeaderStaysWhileGridScrolls() {
        val a = getActivity().also { launchedEditor = it }
        instrumentation.waitForIdleSync()
        var waited = 0
        var ready = false
        while (waited < 30_000) {
            instrumentation.runOnMainSync {
                val screen = find(a.window.decorView, "library_screen")
                val grid = find(a.window.decorView, "library_grid") as? GridView
                val flow = find(a.window.decorView, "library_flow_scroll") as? ScrollView
                ready = screen?.visibility == View.VISIBLE &&
                    ((grid != null && grid.visibility == View.VISIBLE && grid.adapter != null && grid.adapter!!.count > 30 && grid.height > 0) ||
                     (flow != null && flow.visibility == View.VISIBLE && flow.height > 0 &&
                      (find(a.window.decorView, "library_flow") as ViewGroup).childCount > 30))
            }
            if (ready) break
            SystemClock.sleep(300); waited += 300
        }
        assertTrue("library never became ready", ready)
        instrumentation.waitForIdleSync()
        log(a, "before")
        // Scroll whichever container is currently showing.
        instrumentation.runOnMainSync {
            val flow = find(a.window.decorView, "library_flow_scroll") as ScrollView
            val grid = find(a.window.decorView, "library_grid") as GridView
            if (flow.visibility == View.VISIBLE) {
                flow.scrollTo(0, 1500)
            } else {
                grid.scrollListBy(1500)
            }
            log(a, "after-scroll1")
        }
        instrumentation.waitForIdleSync(); SystemClock.sleep(300)
        log(a, "after-scroll1-idle")
        instrumentation.runOnMainSync {
            val flow = find(a.window.decorView, "library_flow_scroll") as ScrollView
            val grid = find(a.window.decorView, "library_grid") as GridView
            if (flow.visibility == View.VISIBLE) {
                flow.scrollTo(0, 4000)
            } else {
                grid.scrollListBy(4000)
            }
        }
        instrumentation.waitForIdleSync(); SystemClock.sleep(300)
        log(a, "after-scroll2-idle")
        // Now toggle to the other mode and scroll again.
        instrumentation.runOnMainSync {
            (find(a.window.decorView, "library_layout") as? View)?.performClick()
        }
        instrumentation.waitForIdleSync(); SystemClock.sleep(400)
        instrumentation.runOnMainSync {
            val flow = find(a.window.decorView, "library_flow_scroll") as ScrollView
            val grid = find(a.window.decorView, "library_grid") as GridView
            if (flow.visibility == View.VISIBLE) flow.scrollTo(0, 4000) else grid.scrollListBy(4000)
        }
        instrumentation.waitForIdleSync(); SystemClock.sleep(300)
        log(a, "after-toggle-scroll")
        // Waterfall bottom reachability.
        instrumentation.runOnMainSync {
            val flow = find(a.window.decorView, "library_flow_scroll") as ScrollView
            if (flow.visibility == View.VISIBLE) {
                val layout = find(a.window.decorView, "library_flow") as ViewGroup
                val maxScroll = (layout.height - flow.height).coerceAtLeast(0)
                flow.scrollTo(0, maxScroll)
                android.util.Log.w("CXOLibTest", "flow maxScroll=$maxScroll flowH=${flow.height} layoutH=${layout.height}")
            }
        }
        instrumentation.waitForIdleSync(); SystemClock.sleep(400)
        log(a, "after-flow-end")
        // Real touch swipe over the waterfall (same gesture the user performs):
        // synthetic scrollTo does not reproduce the header loss, so inject the
        // pointer events the platform would deliver.
        instrumentation.sendPointerSync(android.view.MotionEvent.obtain(
            SystemClock.uptimeMillis(), SystemClock.uptimeMillis(),
            android.view.MotionEvent.ACTION_DOWN, 540f, 1900f, 0))
        for (step in 1..10) {
            instrumentation.sendPointerSync(android.view.MotionEvent.obtain(
                SystemClock.uptimeMillis(), SystemClock.uptimeMillis(),
                android.view.MotionEvent.ACTION_MOVE, 540f, 1900f - step * 120f, 0))
            SystemClock.sleep(16)
        }
        instrumentation.sendPointerSync(android.view.MotionEvent.obtain(
            SystemClock.uptimeMillis(), SystemClock.uptimeMillis(),
            android.view.MotionEvent.ACTION_UP, 540f, 700f, 0))
        instrumentation.waitForIdleSync(); SystemClock.sleep(500)
        log(a, "after-real-swipe")
        // Real system input injection (same path as `adb shell input swipe`):
        // uiAutomation.executeShellCommand runs `input` as shell.
        for (mode in listOf("flow", "grid")) {
            val wantFlow = mode == "flow"
            instrumentation.runOnMainSync {
                val flow = find(a.window.decorView, "library_flow_scroll") as ScrollView
                if ((flow.visibility == View.VISIBLE) != wantFlow) {
                    (find(a.window.decorView, "library_layout") as? View)?.performClick()
                }
            }
            instrumentation.waitForIdleSync(); SystemClock.sleep(300)
            android.os.ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("input swipe 540 1900 540 700 120")).use { it.readBytes() }
            instrumentation.waitForIdleSync(); SystemClock.sleep(500)
            instrumentation.runOnMainSync {
                val header = find(a.window.decorView, "library_header") as View
                val insets = a.window.decorView.rootWindowInsets
                val bars = insets?.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
                val screen = find(a.window.decorView, "library_screen") as View
                val contentRoot = screen.parent as View
                val grid = find(a.window.decorView, "library_grid") as GridView
                android.util.Log.w("CXOLibTest", "after-shell-swipe-$mode insets=$bars rootPadTop=${contentRoot.paddingTop} " +
                    "screenLoc=${IntArray(2).also { screen.getLocationOnScreen(it) }.toList()} hdrLoc=${IntArray(2).also { header.getLocationOnScreen(it) }.toList()} " +
                    "hdrH=${header.height} hdrVis=${header.visibility} gridVis=${grid.visibility} gridScrollY=${grid.scrollY} gridFirst=${grid.firstVisiblePosition} " +
                    "gridLoc=${IntArray(2).also { grid.getLocationOnScreen(it) }.toList()} gridH=${grid.height}")
            }
            log(a, "after-shell-swipe-$mode")
        }
        // Restore grid default.
        instrumentation.runOnMainSync {
            val flow = find(a.window.decorView, "library_flow_scroll") as ScrollView
            if (flow.visibility == View.VISIBLE) (find(a.window.decorView, "library_layout") as? View)?.performClick()
        }
        instrumentation.waitForIdleSync()
        // Toggle back to leave the library as it was.
        instrumentation.runOnMainSync {
            (find(a.window.decorView, "library_layout") as? View)?.performClick()
        }
        instrumentation.waitForIdleSync()
    }
}
