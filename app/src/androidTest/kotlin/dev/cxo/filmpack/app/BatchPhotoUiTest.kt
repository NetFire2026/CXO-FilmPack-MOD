package dev.cxo.filmpack.app

import android.app.Activity
import android.app.AlertDialog
import android.app.Instrumentation
import android.content.ClipData
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.View
import android.view.ViewGroup
import android.widget.GridView
import android.widget.Spinner
import dev.cxo.filmpack.app.post.*
import dev.cxo.filmpack.core.NativeGrain8Geometry
import dev.cxo.filmpack.core.PostProcessSettings
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** Verifies Lightroom-style Library Grid, persistent catalog, Copy/Paste Settings, and per-photo SAF batch export. */
@Suppress("DEPRECATION")
class BatchPhotoUiTest : ForegroundEditorTest() {
    private val authority = "dev.cxo.filmpack.app.test.batch"
    private val tree get() = DocumentsContract.buildTreeDocumentUri(authority, "root")
    private fun outputs(): List<Uri> = buildList {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, "root")
        instrumentation.targetContext.contentResolver.query(
            uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null
        )!!.use { cursor ->
            while (cursor.moveToNext()) add(DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0)))
        }
    }

    private lateinit var catalogBackup: File
    private var savedPreferences: Map<String, *> = emptyMap<String, Any>()
    private var originalCatalogNames = emptyList<String>()
    private var snapshotReady = false
    private var launchedEditor: MainActivity? = null

    private fun catalogFiles(): List<File> = instrumentation.targetContext.filesDir.listFiles().orEmpty()
        .filter { it.name.startsWith("photo-library-v1") || it.name == "library-thumbs" }

    private fun clearCatalog() {
        catalogFiles().forEach { check(it.deleteRecursively()) { "Cannot clear fixture catalog ${it.name}" } }
    }

    /** Save the user's files before installing an empty test catalog. The whole prefix
     * includes committed, last-good, tmp and quarantined files from recovery tests. */
    private fun snapshotCatalogAndPreferences() {
        catalogBackup = File(instrumentation.targetContext.cacheDir, "batch-ui-original-${System.nanoTime()}")
        check(catalogBackup.mkdirs())
        val originals = catalogFiles()
        originalCatalogNames = originals.map { it.name }
        for (source in originals) {
            check(source.copyRecursively(File(catalogBackup, source.name))) { "Cannot back up ${source.name}" }
        }
        savedPreferences = instrumentation.targetContext.getSharedPreferences("photo-settings", 0).all
            .mapValues { (_, value) -> if (value is Set<*>) value.toSet() else value }
        snapshotReady = true
    }

    private fun restoreCatalogAndPreferences() {
        if (!snapshotReady) return
        clearCatalog()
        val dir = instrumentation.targetContext.filesDir
        for (name in originalCatalogNames) {
            check(File(catalogBackup, name).copyRecursively(File(dir, name))) { "Cannot restore $name; backup: $catalogBackup" }
        }
        val edit = instrumentation.targetContext.getSharedPreferences("photo-settings", 0).edit().clear()
        for ((key, value) in savedPreferences) when (value) {
            is String -> edit.putString(key, value)
            is Boolean -> edit.putBoolean(key, value)
            is Int -> edit.putInt(key, value)
            is Long -> edit.putLong(key, value)
            is Float -> edit.putFloat(key, value)
            is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
            else -> error("Unsupported saved preference type for $key")
        }
        check(edit.commit()) { "Cannot restore photo-settings; catalog backup retained: $catalogBackup" }
        snapshotReady = false
        check(catalogBackup.deleteRecursively())
    }

    private fun finishEditorAndAwaitWorkers() {
        val a = launchedEditor ?: return
        instrumentation.runOnMainSync { if (!a.isFinishing && !a.isDestroyed) a.finish() }
        instrumentation.waitForIdleSync()
        // onPause persists recipes and onDestroy cancels and closes worker resources.
        // Do not restore the user's catalog while a fixture Activity can still save it.
        val deadline = SystemClock.elapsedRealtime() + 30000L
        while (!a.isDestroyed && SystemClock.elapsedRealtime() < deadline) {
            instrumentation.waitForIdleSync()
            SystemClock.sleep(30)
        }
        check(a.isDestroyed) { "Fixture Activity did not stop; original backup retained at $catalogBackup" }
        for (name in listOf("worker", "thumbExecutor", "histogramExecutor")) {
            val executor = field(a, name) as ExecutorService
            val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            check(executor.awaitTermination(remaining, TimeUnit.MILLISECONDS)) {
                "Fixture $name did not stop; original backup retained at $catalogBackup"
            }
        }
        instrumentation.waitForIdleSync()
    }

    override fun setUp() {
        super.setUp()
        snapshotCatalogAndPreferences()
        try {
            clearCatalog()
            // MIUI rejects startActivity() from an instrumentation process as a
            // background launch, so the grant activity never runs. Start it through
            // the shell (same path as ForegroundEditorTest launching MainActivity).
            val component = "${instrumentation.context.packageName}/${BatchFixtureGrantActivity::class.java.name}"
            android.os.ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("am start -W -n $component")
            ).use { it.readBytes() }
            val deadline = SystemClock.elapsedRealtime() + 10000
            while (runCatching { outputs() }.isFailure) {
                check(SystemClock.elapsedRealtime() < deadline) { "Test provider tree grant unavailable" }
                SystemClock.sleep(50)
            }
            check(instrumentation.targetContext.getSharedPreferences("photo-settings", 0).edit().clear().commit())
            outputs().forEach { DocumentsContract.deleteDocument(instrumentation.targetContext.contentResolver, it) }
        } catch (failure: Throwable) {
            // JUnit does not call tearDown when setUp fails.
            runCatching { restoreCatalogAndPreferences() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    override fun tearDown() {
        try {
            finishEditorAndAwaitWorkers()
            try {
                outputs().forEach { DocumentsContract.deleteDocument(instrumentation.targetContext.contentResolver, it) }
            } finally {
                restoreCatalogAndPreferences()
            }
        } finally {
            super.tearDown()
        }
    }

    private fun find(view: View, tag: String): View? {
        if (view.tag == tag) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i), tag)?.let { return it }
        return null
    }

    private fun waitFor(label: String, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 90000
        while (SystemClock.elapsedRealtime() < end) {
            instrumentation.waitForIdleSync()
            var ready = false
            instrumentation.runOnMainSync { ready = condition() }
            if (ready) return
            SystemClock.sleep(80)
        }
        fail("Timeout: $label")
    }

    private fun field(a: MainActivity, name: String): Any? = MainActivity::class.java.getDeclaredField(name).let {
        it.isAccessible = true; it.get(a)
    }

    private fun set(a: MainActivity, name: String, value: Any) = MainActivity::class.java.getDeclaredField(name).let {
        it.isAccessible = true; it.set(a, value)
    }

    private fun fixture(name: String) = File(instrumentation.targetContext.cacheDir, name).also { target ->
        instrumentation.context.assets.open("photo-mosaic.png").use { input -> target.outputStream().use { input.copyTo(it) } }
    }

    private fun ready(): MainActivity = activity.also { a ->
        launchedEditor = a
        waitFor("initialize") { find(a.window.decorView, "library_import")?.isEnabled == true }
    }

    fun testLibraryImportCopyPasteAndPerPhotoSafBatchExport() {
        val a = ready()
        val sources = listOf(fixture("batch-ui-first.png"), fixture("batch-ui-second.png"))
        val uris = sources.map(Uri::fromFile)
        val selection = Intent().apply {
            clipData = ClipData.newRawUri("photos", uris[0]).apply {
                addItem(ClipData.Item(uris[1]))
                addItem(ClipData.Item(uris[0])) // duplicate must be deduped
            }
        }
        val picker = Instrumentation.ActivityMonitor(
            IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); addDataType("*/*")
            },
            Instrumentation.ActivityResult(Activity.RESULT_OK, selection),
            true
        )
        val folder = Instrumentation.ActivityMonitor(
            IntentFilter(Intent.ACTION_OPEN_DOCUMENT_TREE),
            Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(tree)),
            true
        )
        instrumentation.addMonitor(picker)
        instrumentation.addMonitor(folder)
        try {
            // 1. Import 2 photos from files into persistent Library Grid
            instrumentation.runOnMainSync { find(a.window.decorView, "library_import")!!.performClick() }
            waitFor("import source sheet") { (field(a, "importSourceDialog") as? AlertDialog)?.isShowing == true }
            instrumentation.runOnMainSync {
                val sheet = (field(a, "importSourceDialog") as AlertDialog).window!!.decorView
                find(sheet, "import_from_files")!!.performClick()
            }
            waitFor("library populated") { picker.hits == 1 && (field(a, "libraryPhotos") as List<*>).size == 2 }
            assertEquals(2, PhotoLibraryStore(instrumentation.targetContext).load().size)

            // 2. Open first photo in Editor, apply recipe, Copy Settings, return to Library
            val post = PostEditingSettings(
                PostProcessSettings(exposureEv = -.8f, contrast = 25, saturation = -10),
                EdgeDefectSettings("fuitelum1", 63, EdgePosition.LEFT, 72)
            )
            val grain = GrainSettings(true, "KodakPortra400", 60, NativeGrain8Geometry.Format.MANUAL, 1f, 17)
            instrumentation.runOnMainSync {
                val grid = find(a.window.decorView, "library_grid") as GridView
                grid.performItemClick(grid.getChildAt(0), 0, 0)
            }
            waitFor("editor rendered") { find(a.window.decorView, "export_photo")!!.isEnabled }
            val film = field(a, "selectedFilm") as FilmChoice
            instrumentation.runOnMainSync {
                set(a, "postSettings", post)
                set(a, "grainSettings", grain)
                set(a, "intensity", 73)
                // Open Recipe menu -> Copy Settings
                find(a.window.decorView, "editor_recipe_menu")!!.performClick()
            }
            waitFor("recipe menu") { (field(a, "recipeMenuDialog") as? AlertDialog)?.isShowing == true }
            instrumentation.runOnMainSync {
                val menu = (field(a, "recipeMenuDialog") as AlertDialog).window!!.decorView
                find(menu, "recipe_copy")!!.performClick()
            }
            waitFor("copy mask sheet") { (field(a, "copyMaskDialog") as? AlertDialog)?.isShowing == true }
            instrumentation.runOnMainSync {
                val mask = (field(a, "copyMaskDialog") as AlertDialog).window!!.decorView
                find(mask, "confirm_copy_settings")!!.performClick()
            }
            waitFor("copied") { field(a, "copiedRecipe") != null }

            // Return to Library, select all, Paste Settings onto all photos
            instrumentation.runOnMainSync { find(a.window.decorView, "editor_back_library")!!.performClick() }
            waitFor("library visible") { find(a.window.decorView, "library_screen")!!.visibility == View.VISIBLE }
            instrumentation.runOnMainSync {
                find(a.window.decorView, "library_select")!!.performClick()
                find(a.window.decorView, "library_select_all")!!.performClick()
                find(a.window.decorView, "library_paste")!!.performClick()
            }
            waitFor("pasted and persisted") {
                val persisted = PhotoLibraryStore(instrumentation.targetContext).load()
                persisted.size == 2 && persisted.all { it.edited && it.recipe.intensity == 73 && it.recipe.grain == grain && it.recipe.post == post }
            }

            // 3. Re-enter multi-select, select all, batch export via SAF as TIFF
            instrumentation.runOnMainSync {
                find(a.window.decorView, "library_select")!!.performClick()
                find(a.window.decorView, "library_select_all")!!.performClick()
                find(a.window.decorView, "library_export")!!.performClick()
            }
            waitFor("batch export settings") { (field(a, "exportSettingsDialog") as? AlertDialog)?.isShowing == true }
            val sheet = (field(a, "exportSettingsDialog") as AlertDialog).window!!.decorView
            instrumentation.runOnMainSync {
                if (Build.VERSION.SDK_INT >= 29) {
                    (find(sheet, "export_destination") as Spinner).setSelection(1) // SAF folder
                }
                (find(sheet, "export_format") as Spinner).setSelection(ExportFormat.TIFF.ordinal)
                (find(sheet, "export_resolution") as Spinner).setSelection(6) // 1080 cap
            }
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync { find(sheet, "export_confirm")!!.performClick() }
            waitFor("batch SAF completion") {
                folder.hits == 1 && field(a, "batchExporting") == false &&
                    (field(a, "batchProgressDialog") as? AlertDialog)?.isShowing == true &&
                    find((field(a, "batchProgressDialog") as AlertDialog).window!!.decorView, "batch_progress_action")!!.isEnabled
            }
            instrumentation.runOnMainSync {
                val progressSheet = (field(a, "batchProgressDialog") as AlertDialog).window!!.decorView
                find(progressSheet, "batch_progress_action")!!.performClick()
            }
            assertEquals(2, outputs().size)

            val expected = File(instrumentation.targetContext.cacheDir, "batch-ui-expected.tif")
            try {
                PhotoProcessor(instrumentation.targetContext).use { engine ->
                    GrainPackStore(instrumentation.targetContext).use { store ->
                        val preview = engine.decodeGrainPreview(uris[0])
                        val layer = try {
                            store.prepare(
                                engine.grainRequest(
                                    preview, film, grain.identifier, grain.format,
                                    grain.manualSize, grain.intensity, grain.seed, fullResolution = true
                                )
                            )
                        } finally {
                            preview.bitmap.recycle()
                        }
                        engine.export(
                            uris[0], film, Uri.fromFile(expected), {}, { false },
                            intensity = 73, grain = layer, post = post,
                            settings = ExportSettings(ExportFormat.TIFF, maxLongEdge = 1080)
                        )
                    }
                }
                for (uri in outputs()) {
                    instrumentation.targetContext.contentResolver.openInputStream(uri)!!.use {
                        assertTrue("SAF batch must match per-photo recipe", expected.readBytes().contentEquals(it.readBytes()))
                    }
                }
                assertTrue(sources.all { it.isFile })
            } finally {
                expected.delete()
            }
        } finally {
            instrumentation.removeMonitor(picker)
            instrumentation.removeMonitor(folder)
            sources.forEach(File::delete)
        }
    }

    fun testPasteEnabledGrainReloadsMetadataAndFinishesPrecisePreview() {
        val a = ready()
        val input = fixture("batch-ui-grain-paste.png")
        try {
            instrumentation.runOnMainSync { a.loadPhoto(Uri.fromFile(input)) }
            waitFor("initial no-grain precise frame") { find(a.window.decorView, "export_photo")!!.isEnabled }
            assertNull("New no-grain photo must not have grain metadata", field(a, "grainPreview"))
            val grain = GrainSettings(true, "KodakPortra400", 65, NativeGrain8Geometry.Format.MANUAL, 1f, 123)
            val film = field(a, "selectedFilm") as FilmChoice
            instrumentation.runOnMainSync {
                set(a, "copiedRecipe", PhotoRecipe(filmToken = film.token, intensity = 100, grain = grain))
                set(a, "copiedMask", CopySettingsMask(includeFilm = false, includeGrain = true, includePost = false))
                find(a.window.decorView, "editor_recipe_menu")!!.performClick()
            }
            waitFor("paste menu") { (field(a, "recipeMenuDialog") as? AlertDialog)?.isShowing == true }
            instrumentation.runOnMainSync {
                val menu = (field(a, "recipeMenuDialog") as AlertDialog).window!!.decorView
                find(menu, "recipe_paste")!!.performClick()
            }
            waitFor("grain paste precise preview") {
                field(a, "grainPreview") != null && find(a.window.decorView, "export_photo")!!.isEnabled
            }
            assertEquals(grain, field(a, "grainSettings"))
            val persisted = PhotoLibraryStore(instrumentation.targetContext).load()
            assertEquals(1, persisted.size)
            assertEquals(grain, persisted.single().recipe.grain)
            assertTrue("Original source retained", input.isFile)
        } finally {
            input.delete()
        }
    }

    fun testLibraryPasteToActivePhotoSurvivesLaterRecipePersistence() {
        val a = ready()
        val input = fixture("batch-ui-active-paste.png")
        try {
            instrumentation.runOnMainSync { a.loadPhoto(Uri.fromFile(input)) }
            waitFor("active photo precise frame") { find(a.window.decorView, "export_photo")!!.isEnabled }
            assertEquals(100, field(a, "intensity"))
            val activeId = field(a, "activePhotoId") as String
            val film = field(a, "selectedFilm") as FilmChoice
            instrumentation.runOnMainSync {
                find(a.window.decorView, "editor_back_library")!!.performClick()
                set(a, "copiedRecipe", PhotoRecipe(filmToken = film.token, intensity = 73))
                set(a, "copiedMask", CopySettingsMask(includeFilm = true, includeGrain = false, includePost = false))
                find(a.window.decorView, "library_select")!!.performClick()
                find(a.window.decorView, "library_select_all")!!.performClick()
                find(a.window.decorView, "library_paste")!!.performClick()
            }
            waitFor("pasted recipe persisted") {
                PhotoLibraryStore(instrumentation.targetContext).load().single { it.id == activeId }.recipe.intensity == 73
            }
            // This is the same persistence entry called by onPause/onSaveInstanceState.
            // An old hidden editor recipe must not overwrite the just-pasted library recipe.
            instrumentation.runOnMainSync {
                MainActivity::class.java.getDeclaredMethod("persistActiveRecipe", Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }.invoke(a, false)
            }
            val persisted = PhotoLibraryStore(instrumentation.targetContext).load().single { it.id == activeId }
            assertEquals("Hidden active editor overwrote library paste", 73, persisted.recipe.intensity)
            assertTrue(input.isFile)
        } finally {
            input.delete()
        }
    }

    fun testCancelledImportUnlocksLibrary() {
        val a = ready()
        val picker = Instrumentation.ActivityMonitor(
            IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); addDataType("*/*")
            },
            Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null),
            true
        )
        instrumentation.addMonitor(picker)
        try {
            instrumentation.runOnMainSync { find(a.window.decorView, "library_import")!!.performClick() }
            waitFor("import sheet") { (field(a, "importSourceDialog") as? AlertDialog)?.isShowing == true }
            instrumentation.runOnMainSync {
                val sheet = (field(a, "importSourceDialog") as AlertDialog).window!!.decorView
                find(sheet, "import_from_files")!!.performClick()
            }
            waitFor("picker cancelled") { picker.hits == 1 && find(a.window.decorView, "library_import")!!.isEnabled }
            assertEquals(false, field(a, "choosingDestination"))
            assertTrue((field(a, "libraryPhotos") as List<*>).isEmpty())
        } finally {
            instrumentation.removeMonitor(picker)
        }
    }

    fun testAlbumImportAddsToLibrary() {
        val a = ready()
        val uri = Uri.fromFile(fixture("batch-album.png"))
        // The album path deliberately uses SAF (ACTION_OPEN_DOCUMENT, image/*)
        // rather than the system photo picker, so the picker monitor must match
        // the intent the app actually launches.
        val filter = IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            addDataType("image/*")
        }
        val monitor = Instrumentation.ActivityMonitor(
            filter,
            Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().apply {
                clipData = ClipData.newRawUri("photos", uri).apply { addItem(ClipData.Item(uri)) }
            }),
            true
        )
        instrumentation.addMonitor(monitor)
        try {
            instrumentation.runOnMainSync { find(a.window.decorView, "library_import")!!.performClick() }
            waitFor("import sheet") { (field(a, "importSourceDialog") as? AlertDialog)?.isShowing == true }
            instrumentation.runOnMainSync {
                val sheet = (field(a, "importSourceDialog") as AlertDialog).window!!.decorView
                find(sheet, "import_from_album")!!.performClick()
            }
            waitFor("album imported") { monitor.hits == 1 && (field(a, "libraryPhotos") as List<*>).size == 1 }
            assertEquals(1, PhotoLibraryStore(instrumentation.targetContext).load().size)
        } finally {
            instrumentation.removeMonitor(monitor)
            File(uri.path!!).delete()
        }
    }
}
