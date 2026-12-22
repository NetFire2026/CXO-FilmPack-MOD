package dev.cxo.filmpack.app

import android.app.Activity
import android.app.AlertDialog
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.MotionEvent
import dev.cxo.filmpack.app.ui.CatalogGlassButton as Button
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.EditText
import android.widget.ListView
import java.io.File
import java.util.concurrent.CancellationException

/** Product-path tests. They intentionally use the platform runner only. */
class FilmPackInstrumentationTest :
    ForegroundEditorTest() {

    private val timeoutMillis = 120_000L

    fun testAllFilmsLoadTheirProductionAssetsAndRenderOpaquePixels() {
        val processor = PhotoProcessor(instrumentation.targetContext)
        assertEquals(153, processor.films.size)
        assertEquals(146, processor.films.count { !it.experimental })
        assertEquals(7, processor.films.count { it.experimental })

        val decoded = processor.decodePreview(fixtureUri())
        val source = Bitmap.createScaledBitmap(decoded, 32, 16, true)
        decoded.recycle()
        try {
            processor.films.forEach { film ->
              for (intensity in listOf(0,100,200)) {
                val rendered = processor.render(source, film, {}, { false },intensity)
                try {
                    assertTrue("${film.token} rendered no pixels", rendered.width > 0 && rendered.height > 0)
                    val pixels = IntArray(rendered.width * rendered.height)
                    rendered.getPixels(pixels, 0, rendered.width, 0, 0, rendered.width, rendered.height)
                    assertTrue("${film.token} rendered transparent pixels", pixels.all { (it ushr 24) == 0xFF })
                    assertTrue("${film.token} rendered a blank image", pixels.any { (it and 0x00FFFFFF) != 0 })
                } finally {
                    rendered.recycle()
                }
              }
            }
        } finally {
            source.recycle()
        }
    }

    fun testRealPhotoActivityImportCompareAndExportCancellationRecovery() {
        val context = instrumentation.targetContext
        // The editor now lives behind a persistent library catalog. Snapshot the
        // device's catalog and settings, run the flow from an empty library and
        // put the user's files back once the fixture activity has stopped.
        val catalogBackup = File(context.cacheDir, "fp-ui-original-${System.nanoTime()}")
        val catalogNames = catalogFiles(context).map { it.name }
        val savedPreferences = context.getSharedPreferences("photo-settings", 0).all
            .mapValues { (_, value) -> if (value is Set<*>) value.toSet() else value }
        catalogBackup.mkdirs()
        catalogFiles(context).forEach { source ->
            check(source.copyRecursively(File(catalogBackup, source.name), overwrite = true)) {
                "Cannot back up catalog file ${source.name}"
            }
        }
        var editor: MainActivity? = null
        try {
            catalogFiles(context).forEach { check(it.deleteRecursively()) }
            check(context.getSharedPreferences("photo-settings", 0).edit().clear().commit())
            // The first import asks for this permission when it is missing; grant
            // it up front so the system dialog cannot block the instrumentation.
            runCatching {
                android.os.ParcelFileDescriptor.AutoCloseInputStream(
                    instrumentation.uiAutomation.executeShellCommand(
                        "pm grant ${context.packageName} android.Manifest.permission.ACCESS_MEDIA_LOCATION"
                    )
                ).use { it.readBytes() }
            }
            val app = activity.also { editor = it }
            assertTrue("library did not initialize", waitUntil {
                findTagged(app, "library_import")?.isEnabled == true
            })

            val sourceUri = fixtureUri()
            val importMonitor = Instrumentation.ActivityMonitor(
                IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    addDataType("*/*")
                },
                Instrumentation.ActivityResult(Activity.RESULT_OK,
                    Intent().setData(sourceUri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)), true)
            instrumentation.addMonitor(importMonitor)
            try {
                instrumentation.runOnMainSync { findTagged(app, "library_import")!!.performClick() }
                assertTrue("import source sheet did not open", waitUntil {
                    (dialogField(app, "importSourceDialog") as? AlertDialog)?.isShowing == true
                })
                instrumentation.runOnMainSync {
                    val sheet = dialogField(app, "importSourceDialog")!!.window!!.decorView
                    findTagged(sheet, "import_from_files")!!.performClick()
                }
                assertTrue("ACTION_OPEN_DOCUMENT was not intercepted", waitUntil { importMonitor.hits == 1 })
            } finally { instrumentation.removeMonitor(importMonitor) }

            // The picker result lands asynchronously; wait for the catalog to
            // hold the fixture, then enter the editor explicitly. If the library
            // was already non-empty the app only adds the entry and stays in the
            // grid, so relying on the empty-library auto-open would race.
            assertTrue("import did not reach the library", waitUntil {
                val photos = MainActivity::class.java.getDeclaredField("libraryPhotos").let {
                    it.isAccessible = true; it.get(app) as List<*>
                }
                photos.any { photo ->
                    photo?.let { entry ->
                        runCatching { entry.javaClass.getMethod("getUriString").invoke(entry) }
                            .getOrNull() == sourceUri.toString()
                    } == true
                }
            })
            instrumentation.runOnMainSync { app.loadPhoto(sourceUri) }
            assertTrue("photo did not decode and render", waitUntil {
                findTagged(app, "export_photo")?.isEnabled == true
            })
            val preview = findTagged(app, "photo_preview") as ImageView
            assertEquals("胶片效果预览", preview.contentDescription)
            // Original comparison is a photo hold gesture; no visible compare button remains.
            val downTime = SystemClock.uptimeMillis()
            instrumentation.runOnMainSync {
                MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN,
                    preview.width / 2f, preview.height / 2f, 0).let { event ->
                    try { preview.dispatchTouchEvent(event) } finally { event.recycle() }
                }
            }
            try {
                // Sleep on the instrumentation thread so the main-loop 500ms callback can run.
                SystemClock.sleep(550)
                assertTrue("photo hold did not show original", waitUntil {
                    preview.contentDescription == "原图预览"
                })
            } finally {
                instrumentation.runOnMainSync {
                    MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP,
                        preview.width / 2f, preview.height / 2f, 0).let { event ->
                        try { preview.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                }
            }
            assertTrue("hold release did not return to effect", waitUntil {
                preview.contentDescription == "胶片效果预览"
            })

            // Inspect only the app's own dialog field; no hidden Android window APIs.
            instrumentation.runOnMainSync { findTagged(app, "choose_film")!!.performClick() }
            assertTrue("film sheet did not attach", waitUntil {
                val dialog = dialogField(app, "filmDialog")
                dialog?.isShowing == true && dialog.window?.decorView?.let { view ->
                    findTagged(view, "film_search") != null && findTagged(view, "film_results") != null
                } == true
            })
            val filmDialog = dialogField(app, "filmDialog")!!
            val search = findTagged(filmDialog.window!!.decorView, "film_search") as EditText
            val results = findTagged(filmDialog.window!!.decorView, "film_results") as ListView
            instrumentation.runOnMainSync { search.setText("Kodak EIR") }
            assertTrue("film search did not filter", waitUntil {
                results.adapter.count == 1 && results.childCount > 0
            })
            instrumentation.runOnMainSync { results.performItemClick(results.getChildAt(0), 0, 0) }
            assertTrue("film selection did not update preview", waitUntil {
                (findTagged(app, "choose_film") as Button).text.contains("Kodak EIR") &&
                    preview.contentDescription == "胶片效果预览" &&
                    findTagged(app, "export_photo")?.isEnabled == true
            })

            val exportedFile = File(context.cacheDir, "activity-export.jpg")
            exportedFile.delete()
            val exportMonitor = Instrumentation.ActivityMonitor(
                IntentFilter(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    addDataType("image/jpeg")
                },
                Instrumentation.ActivityResult(Activity.RESULT_OK,
                    Intent().setData(Uri.fromFile(exportedFile))),
                true
            )
            instrumentation.addMonitor(exportMonitor)
            try {
                instrumentation.runOnMainSync { findTagged(app, "export_photo")!!.performClick() }
                assertTrue("export sheet did not open", waitUntil {
                    (dialogField(app, "exportSettingsDialog") as? AlertDialog)?.isShowing == true
                })
                instrumentation.runOnMainSync {
                    val sheet = dialogField(app, "exportSettingsDialog")!!.window!!.decorView
                    findTagged(sheet, "export_confirm")!!.performClick()
                }
                assertTrue("ACTION_CREATE_DOCUMENT was not intercepted", waitUntil {
                    exportMonitor.hits == 1 && exportedFile.isFile && exportedFile.length() > 0 &&
                        findTagged(app, "export_photo")?.isEnabled == true
                })
            } finally { instrumentation.removeMonitor(exportMonitor) }
            val exported = BitmapFactory.decodeFile(exportedFile.absolutePath)
            assertNotNull("export was not a decodable JPEG", exported)
            assertEquals(1024, exported!!.width)
            assertEquals(1024, exported.height)
            assertFalse("JPEG export unexpectedly has alpha", exported.hasAlpha())
            exported.recycle()
            exportedFile.delete()

            PhotoProcessor(context).use { processor ->
                val source = processor.decodePreview(fixtureUri())
                val cancelledOutput = File(context.cacheDir, "instrumented-cancelled.jpg")
                cancelledOutput.delete()
                cancelledOutput.writeBytes(byteArrayOf(1, 2, 3))
                val cancelled = booleanArrayOf(false)
                try {
                    try {
                        processor.export(
                            fixtureUri(),
                            processor.films.first { it.token == "KodakPortra400" },
                            Uri.fromFile(cancelledOutput),
                            { value -> if (value >= 10) cancelled[0] = true },
                            { cancelled[0] }
                        )
                        fail("cancelled export unexpectedly completed")
                    } catch (_: CancellationException) {
                        // Expected: PhotoProcessor must remove a partially-created output.
                    }
                    assertFalse("cancelled export left output behind", cancelledOutput.exists())
                    val recovered = processor.render(source, processor.films.first(), {}, { false })
                    recovered.recycle()
                } finally {
                    source.recycle()
                    cancelledOutput.delete()
                }
            }
        } finally {
            try {
                editor?.let(::finishEditorAndAwaitWorkers)
            } finally {
                catalogFiles(context).forEach { runCatching { it.deleteRecursively() } }
                catalogNames.forEach { name ->
                    val backup = File(catalogBackup, name)
                    if (backup.exists()) backup.copyRecursively(File(context.filesDir, name), overwrite = true)
                }
                val edit = context.getSharedPreferences("photo-settings", 0).edit().clear()
                for ((key, value) in savedPreferences) when (value) {
                    is String -> edit.putString(key, value)
                    is Boolean -> edit.putBoolean(key, value)
                    is Int -> edit.putInt(key, value)
                    is Long -> edit.putLong(key, value)
                    is Float -> edit.putFloat(key, value)
                    is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
                }
                edit.commit()
                catalogBackup.deleteRecursively()
            }
        }
    }

    fun testRepresentativeFilmsWritePullablePngs() {
        val processor = PhotoProcessor(instrumentation.targetContext)
        val source = processor.decodePreview(fixtureUri())
        val tokens = listOf(
            "KodakPortra400", "KodakEIR", "FujiAstia100", "Astia", "FujiSuperia200E6",
            "KodakTriX400", "KodakHIEFiltre", "RolleiIR400"
        )
        try {
            tokens.forEach { token ->
                val film = processor.films.firstOrNull { it.token == token }
                assertNotNull("missing representative film token $token", film)
                val selected = film ?: return@forEach
                val rendered = processor.render(source, selected, {}, { false })
                try {
                    val output = File(instrumentation.targetContext.cacheDir, "quality-$token.png")
                    output.delete()
                    output.outputStream().use { stream ->
                        assertTrue("$token PNG encode failed", rendered.compress(Bitmap.CompressFormat.PNG, 100, stream))
                    }
                    assertTrue("$token PNG was not written", output.isFile && output.length() > 0L)
                } finally {
                    rendered.recycle()
                }
            }
        } finally {
            source.recycle()
        }
    }

    private fun dialogField(app: MainActivity, name: String): AlertDialog? =
        MainActivity::class.java.getDeclaredField(name).let {
            it.isAccessible = true
            it.get(app) as? AlertDialog
        }

    private fun catalogFiles(context: android.content.Context): List<File> =
        context.filesDir.listFiles().orEmpty()
            .filter { it.name.startsWith("photo-library-v1") || it.name == "library-thumbs" }

    private fun finishEditorAndAwaitWorkers(app: MainActivity) {
        instrumentation.runOnMainSync { if (!app.isFinishing && !app.isDestroyed) app.finish() }
        instrumentation.waitForIdleSync()
        val deadline = SystemClock.elapsedRealtime() + 30_000L
        while (!app.isDestroyed && SystemClock.elapsedRealtime() < deadline) {
            instrumentation.waitForIdleSync()
            SystemClock.sleep(30)
        }
        check(app.isDestroyed) { "Fixture Activity did not stop" }
        for (name in listOf("worker", "thumbExecutor", "histogramExecutor", "librarySaveExecutor")) {
            val executor = runCatching {
                MainActivity::class.java.getDeclaredField(name).let { it.isAccessible = true; it.get(app) }
            }.getOrNull() as? java.util.concurrent.ExecutorService ?: continue
            executor.awaitTermination((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L),
                java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        instrumentation.waitForIdleSync()
    }

    private fun fixtureUri(): Uri {
        val target = File(instrumentation.targetContext.cacheDir, "instrumented-photo-mosaic.png")
        if (!target.isFile || target.length() == 0L) {
            instrumentation.context.assets.open("photo-mosaic.png").use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        }
        return Uri.fromFile(target)
    }

    private fun findTagged(root: Activity, tag: String): View? = findTagged(root.window.decorView, tag)

    private fun findTagged(view: View, tag: String): View? {
        if (view.tag == tag) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) findTagged(view.getChildAt(index), tag)?.let { return it }
        }
        return null
    }

    private fun <T : View> findType(view: View, type: Class<T>): T? {
        if (type.isInstance(view)) return type.cast(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            findType(view.getChildAt(index), type)?.let { return it }
        }
        return null
    }

    private fun waitUntil(description: String = "product operation", condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        while (SystemClock.elapsedRealtime() < deadline) {
            instrumentation.waitForIdleSync()
            if (condition()) return true
            SystemClock.sleep(100)
        }
        fail("timed out: $description")
        return false
    }
}
