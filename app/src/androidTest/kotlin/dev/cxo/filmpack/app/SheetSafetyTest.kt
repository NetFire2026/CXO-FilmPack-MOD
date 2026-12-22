package dev.cxo.filmpack.app

import android.app.AlertDialog
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.Spinner
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** Checks actual clipped button bounds against the navigation/IME area, not just isShown. */
@Suppress("DEPRECATION")
class SheetSafetyTest : ForegroundEditorTest() {
    private lateinit var backup: File
    private var originalNames = emptyList<String>()
    private var preferences: Map<String, *> = emptyMap<String, Any>()
    private var snapshotReady = false
    private var editor: MainActivity? = null
    private val context get() = instrumentation.targetContext

    private fun catalogFiles() = context.filesDir.listFiles().orEmpty().filter {
        it.name.startsWith("photo-library-v1") || it.name == "library-thumbs"
    }
    private fun clearCatalog() = catalogFiles().forEach { check(it.deleteRecursively()) }
    private fun restore() {
        if (!snapshotReady) return
        clearCatalog()
        for (name in originalNames) check(File(backup, name).copyRecursively(File(context.filesDir, name)))
        val edit = context.getSharedPreferences("photo-settings", 0).edit().clear()
        for ((key, value) in preferences) when (value) {
            is String -> edit.putString(key, value)
            is Boolean -> edit.putBoolean(key, value)
            is Int -> edit.putInt(key, value)
            is Long -> edit.putLong(key, value)
            is Float -> edit.putFloat(key, value)
            is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
            else -> error("Unsupported preference $key")
        }
        check(edit.commit())
        snapshotReady = false
        check(backup.deleteRecursively())
    }
    /**
     * A connected/emulated hardware keyboard makes the system refuse
     * showSoftInput() unless "Show on-screen keyboard while a hardware
     * keyboard is connected" is on (Settings.Secure
     * show_ime_with_hard_keyboard). The IME test needs the real keyboard to
     * actually appear, so turn that setting on for the run (via the test
     * shell, the app cannot write secure settings) and restore the previous
     * value afterwards.
     */
    private var originalShowImeWithHardware: String? = null
    private var changedShowImeWithHardware = false

    private fun shellSetting(args: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("settings $args")
        ).use { it.readBytes().toString(Charsets.UTF_8) }.trim()

    private fun enableSoftKeyboardWithHardware() {
        val current = runCatching { shellSetting("get secure show_ime_with_hard_keyboard") }.getOrNull()
        if (current == "1") return
        originalShowImeWithHardware = current
        runCatching { shellSetting("put secure show_ime_with_hard_keyboard 1") }.getOrNull()
        changedShowImeWithHardware = true
    }

    private fun restoreSoftKeyboardSetting() {
        if (!changedShowImeWithHardware) return
        val original = originalShowImeWithHardware
        runCatching {
            if (original.isNullOrEmpty() || original == "null") {
                shellSetting("delete secure show_ime_with_hard_keyboard")
            } else {
                shellSetting("put secure show_ime_with_hard_keyboard $original")
            }
        }
        changedShowImeWithHardware = false
    }

    override fun setUp() {
        super.setUp()
        enableSoftKeyboardWithHardware()
        backup = File(context.cacheDir, "sheet-safety-original-${System.nanoTime()}")
        check(backup.mkdirs())
        val files = catalogFiles()
        originalNames = files.map { it.name }
        for (file in files) check(file.copyRecursively(File(backup, file.name)))
        preferences = context.getSharedPreferences("photo-settings", 0).all.mapValues {
            (_, value) -> if (value is Set<*>) value.toSet() else value
        }
        snapshotReady = true
        try {
            clearCatalog()
            check(context.getSharedPreferences("photo-settings", 0).edit().clear().commit())
        } catch (failure: Throwable) {
            runCatching { restore() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }
    override fun tearDown() {
        try {
            editor?.let { a ->
                ui {
                    val ime = a.getSystemService(InputMethodManager::class.java)
                    (field(a, "exportSettingsDialog") as? AlertDialog)?.window?.decorView?.let {
                        ime.hideSoftInputFromWindow(it.windowToken, 0)
                    }
                    if (!a.isFinishing && !a.isDestroyed) a.finish()
                }
                val end = SystemClock.elapsedRealtime() + 30000
                while (!a.isDestroyed && SystemClock.elapsedRealtime() < end) {
                    instrumentation.waitForIdleSync(); SystemClock.sleep(30)
                }
                check(a.isDestroyed) { "Fixture did not stop; backup retained at $backup" }
                for (name in listOf("worker", "thumbExecutor", "histogramExecutor")) {
                    check((field(a, name) as ExecutorService).awaitTermination(
                        (end - SystemClock.elapsedRealtime()).coerceAtLeast(0), TimeUnit.MILLISECONDS)) {
                        "Fixture $name still active; backup retained at $backup"
                    }
                }
            }
            restore()
        } finally {
            restoreSoftKeyboardSetting()
            super.tearDown()
        }
    }
    private fun ui(block: () -> Unit) {
        var error: Throwable? = null
        instrumentation.runOnMainSync { try { block() } catch (failure: Throwable) { error = failure } }
        error?.let { throw it }
    }
    private fun field(a: MainActivity, name: String): Any? = MainActivity::class.java.getDeclaredField(name).let {
        it.isAccessible = true; it.get(a)
    }
    private fun find(view: View, tag: String): View? {
        if (view.tag == tag) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i), tag)?.let { return it }
        return null
    }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
    private fun waitFor(label: String, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 90000
        while (SystemClock.elapsedRealtime() < end) {
            instrumentation.waitForIdleSync()
            var done = false
            ui { done = predicate() }
            if (done) return
            SystemClock.sleep(60)
        }
        fail("Timeout: $label")
    }
    private fun prepared(): MainActivity = activity.also { a ->
        editor = a
        waitFor("initialization") { find(a.window.decorView, "library_import")?.isEnabled == true }
        ui { a.loadPhoto(Uri.parse("content://dev.cxo.filmpack.app.test.photos/photo-mosaic.png")) }
        waitFor("render") { find(a.window.decorView, "export_photo")?.isEnabled == true }
    }
    private fun dialog(a: MainActivity, name: String) = field(a, name) as? AlertDialog

    private fun assertSafeButton(a: MainActivity, sheet: AlertDialog, tag: String) {
        val decor = sheet.window!!.decorView
        val button = requireNotNull(find(decor, tag)) { "Missing $tag" }
        ui { button.requestRectangleOnScreen(Rect(0, 0, button.width, button.height), true) }
        instrumentation.waitForIdleSync()
        ui {
            val visible = Rect()
            assertTrue("$tag has no visible rectangle", button.getGlobalVisibleRect(visible))
            // getGlobalVisibleRect is in root-view coordinates; dialogs have a screen offset.
            val rootOffset = IntArray(2)
            button.rootView.getLocationOnScreen(rootOffset)
            visible.offset(rootOffset[0], rootOffset[1])
            val position = IntArray(2)
            button.getLocationOnScreen(position)
            val expected = Rect(position[0], position[1], position[0] + button.width, position[1] + button.height)
            assertEquals("$tag is clipped by its sheet/scroll container", expected, visible)
            val metrics = android.util.DisplayMetrics()
            a.windowManager.defaultDisplay.getRealMetrics(metrics)
            val insets = requireNotNull(decor.rootWindowInsets) { "No window insets for $tag" }
            val bottom = if (Build.VERSION.SDK_INT >= 30) {
                maxOf(insets.getInsets(WindowInsets.Type.navigationBars()).bottom,
                    insets.getInsets(WindowInsets.Type.ime()).bottom)
            } else insets.systemWindowInsetBottom
            assertTrue("$tag overlaps system navigation/keyboard: $visible bottomInset=$bottom screen=${metrics.heightPixels}",
                visible.bottom <= metrics.heightPixels - bottom)
            assertTrue("$tag is above the visible screen", visible.top >= 0)
            assertTrue("$tag is not actionable", button.isEnabled && button.isClickable && visible.height() > 0)
        }
    }

    fun testRecipeCancelCanScrollAboveNavigationBar() {
        val a = prepared()
        ui { find(a.window.decorView, "editor_recipe_menu")!!.performClick() }
        waitFor("recipe sheet") { dialog(a, "recipeMenuDialog")?.isShowing == true }
        val sheet = requireNotNull(dialog(a, "recipeMenuDialog"))
        assertSafeButton(a, sheet, "recipe_close")
        ui { find(sheet.window!!.decorView, "recipe_close")!!.performClick() }
        waitFor("recipe closed") { dialog(a, "recipeMenuDialog") == null }
    }

    fun testExportConfirmAndCancelStayReachableWithCustomSizeKeyboard() {
        val a = prepared()
        ui { find(a.window.decorView, "export_photo")!!.performClick() }
        waitFor("export sheet") { dialog(a, "exportSettingsDialog")?.isShowing == true }
        val sheet = requireNotNull(dialog(a, "exportSettingsDialog"))
        val decor = sheet.window!!.decorView
        ui { (find(decor, "export_resolution") as Spinner).setSelection(7) }
        waitFor("custom size") { find(decor, "export_custom_edge")?.visibility == View.VISIBLE }
        ui {
            val input = find(decor, "export_custom_edge") as EditText
            input.requestFocus()
            input.setText("257")
            a.getSystemService(InputMethodManager::class.java).showSoftInput(input, InputMethodManager.SHOW_FORCED)
        }
        waitFor("actual software keyboard") {
            val insets = decor.rootWindowInsets
            if (Build.VERSION.SDK_INT >= 30) insets?.isVisible(WindowInsets.Type.ime()) == true
            else {
                val frame = Rect(); decor.getWindowVisibleDisplayFrame(frame)
                val metrics = android.util.DisplayMetrics(); a.windowManager.defaultDisplay.getRealMetrics(metrics)
                frame.bottom < metrics.heightPixels * .8
            }
        }
        assertSafeButton(a, sheet, "export_confirm")
        assertSafeButton(a, sheet, "export_cancel")
        ui { find(decor, "export_cancel")!!.performClick() }
        waitFor("cancel unlocked editor") { dialog(a, "exportSettingsDialog") == null && find(a.window.decorView, "export_photo")!!.isEnabled }
    }

    fun testExportHelpCannotPaintOverFixedActions() {
        val a = prepared()
        ui { find(a.window.decorView, "export_photo")!!.performClick() }
        waitFor("export sheet") { dialog(a, "exportSettingsDialog")?.isShowing == true }
        val sheet = requireNotNull(dialog(a, "exportSettingsDialog"))
        val decor = sheet.window!!.decorView
        val help = descendants(decor).filterIsInstance<TextView>().single { it.text.startsWith("先完成调色") }
        val scroll = generateSequence(help.parent as? View) { it.parent as? View }
            .filterIsInstance<ScrollView>().first()
        val firstAction = find(decor, "export_to_gallery") ?: find(decor, "export_confirm")!!
        SystemClock.sleep(500)
        instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
            try {
                File(context.getExternalFilesDir(null), "export-sheet-clipping.png").outputStream().use {
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
            } finally { bitmap.recycle() }
        }
        fun assertClippedHelp() {
            ui {
                val viewport = Rect(); assertTrue(scroll.getGlobalVisibleRect(viewport))
                val action = Rect(); assertTrue(firstAction.getGlobalVisibleRect(action))
                val visibleHelp = Rect()
                if (help.getGlobalVisibleRect(visibleHelp)) {
                    assertTrue("Export explanation paints outside its scrolling viewport: help=$visibleHelp viewport=$viewport",
                        viewport.contains(visibleHelp))
                    assertFalse("Export explanation overlaps the fixed actions: help=$visibleHelp action=$action",
                        Rect.intersects(visibleHelp, action))
                }
                assertTrue("Scroll viewport overlaps fixed actions", viewport.bottom <= action.top)
            }
        }
        // Inspect both ends: clipped text must not bleed onto the footer, and all
        // explanation text must remain reachable by scrolling rather than deletion.
        for (format in 0..1) {
            ui {
                (find(decor, "export_format") as Spinner).setSelection(format)
                scroll.scrollTo(0, 0)
            }
            instrumentation.waitForIdleSync()
            assertClippedHelp()
            ui { scroll.scrollTo(0, scroll.getChildAt(0).height) }
            instrumentation.waitForIdleSync()
            assertClippedHelp()
            ui {
                val visible = Rect(); assertTrue(help.getGlobalVisibleRect(visible))
                assertEquals("Last explanation lines cannot be reached", help.height, visible.height())
            }
        }
        assertSafeButton(a, sheet, "export_confirm")
        assertSafeButton(a, sheet, "export_cancel")
        ui { find(decor, "export_cancel")!!.performClick() }
    }

    fun testExportUsesAvailableHeightBeforeScrolling() {
        val a = prepared()
        ui { find(a.window.decorView, "export_photo")!!.performClick() }
        waitFor("export sheet") { dialog(a, "exportSettingsDialog")?.isShowing == true }
        val sheet = requireNotNull(dialog(a, "exportSettingsDialog"))
        val decor = sheet.window!!.decorView
        val help = descendants(decor).filterIsInstance<TextView>().single { it.text.startsWith("先完成调色") }
        val scroll = generateSequence(help.parent as? View) { it.parent as? View }
            .filterIsInstance<ScrollView>().first()
        instrumentation.waitForIdleSync()
        ui {
            val cancel = find(decor, "export_cancel")!!
            val buttonPosition = IntArray(2); cancel.getLocationOnScreen(buttonPosition)
            val windowPosition = IntArray(2); decor.getLocationOnScreen(windowPosition)
            val unused = windowPosition[1] + decor.height - (buttonPosition[1] + cancel.height)
            val insets = decor.rootWindowInsets
            val activityInsets = a.window.decorView.rootWindowInsets
            val navigation = if (Build.VERSION.SDK_INT >= 30) {
                maxOf(insets.getInsets(WindowInsets.Type.navigationBars()).bottom,
                    activityInsets?.getInsets(WindowInsets.Type.navigationBars())?.bottom ?: 0)
            } else maxOf(insets.systemWindowInsetBottom, activityInsets?.systemWindowInsetBottom ?: 0)
            val density = a.resources.displayMetrics.density
            assertTrue("Export content leaves unused height below actions: $unused px",
                unused <= navigation + (48 * density).toInt())
            // The tall portrait layout fits the complete default settings. On a
            // smaller display the same viewport must remain scrollable instead.
            if (a.resources.configuration.screenHeightDp >= 800 &&
                a.resources.configuration.screenWidthDp < a.resources.configuration.screenHeightDp &&
                a.resources.configuration.fontScale <= 1.1f) {
                val visible = Rect(); assertTrue(help.getGlobalVisibleRect(visible))
                assertEquals("Tall portrait sheet unnecessarily hides its explanation", help.height, visible.height())
                assertEquals("Tall portrait default settings should fit without scrolling", 0, scroll.scrollY)
                assertTrue("Settings still overflow despite available portrait space",
                    scroll.getChildAt(0).height <= scroll.height - scroll.paddingTop - scroll.paddingBottom)
            }
        }
        assertSafeButton(a, sheet, "export_cancel")
        ui { find(decor, "export_cancel")!!.performClick() }
    }
}
