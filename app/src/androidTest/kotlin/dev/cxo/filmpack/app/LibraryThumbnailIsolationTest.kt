package dev.cxo.filmpack.app

import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.test.InstrumentationTestCase
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** File-URI RAWs deliberately bypass OS thumbnails and exercise the isolated fallback decoder. */
@Suppress("DEPRECATION")
class LibraryThumbnailIsolationTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext
    private lateinit var directory: File

    override fun setUp() {
        super.setUp()
        directory = File(context.cacheDir, "thumbnail-isolation-${System.nanoTime()}")
        check(directory.mkdirs())
    }

    override fun tearDown() {
        directory.deleteRecursively()
        super.tearDown()
    }

    private fun fixture(name: String): File = File(context.cacheDir, "raw-fixtures/$name").also { file ->
        if (!file.isFile) {
            file.parentFile!!.mkdirs()
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                "cat /data/local/tmp/$name")).use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
        }
        assertTrue("Stage actual RAW fixture $name", file.length() > 1_000_000)
    }

    private fun rawStore(engine: PhotoProcessor): RawPhotoStore =
        PhotoProcessor::class.java.getDeclaredField("rawStoreDelegate").let { field ->
            field.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (field.get(engine) as Lazy<RawPhotoStore>).value
        }

    // Calibrated camera RAWs are published to raw-srgb16/<uuid>/camera/<key>.rgb16le;
    // the old single-slot rgbFile only exists for the sRGB fallback decoder.
    private fun cacheFile(store: RawPhotoStore, uri: Uri): File =
        requireNotNull(store.openCameraIfRaw(uri)).use { it.cacheFile }

    private fun pixels(bitmap: Bitmap) = IntArray(bitmap.width * bitmap.height).also {
        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }

    fun testOtherRawThumbnailLeavesEditorCacheAndRenderingIntact() {
        val editorUri = Uri.fromFile(fixture("P1035087.RW2"))
        val thumbnailUri = Uri.fromFile(fixture("P1040758.RW2"))
        val library = PhotoLibraryStore(context, directory)
        val photo = library.createEntry(thumbnailUri, PhotoRecipe())
        val executor = Executors.newSingleThreadExecutor()
        try {
            PhotoProcessor(context).use { engine ->
                val original = engine.decodePreview(editorUri, maxEdge = 64)
                try {
                    val film = engine.films.first { it.token == "KodakPortra400" }
                    val before = engine.render(original, film, {}, { false }, rawUri = editorUri)
                    val expected = try { pixels(before) } finally { before.recycle() }
                    val store = rawStore(engine)
                    val cache = cacheFile(store, editorUri)
                    val length = cache.length()
                    val decodeId = requireNotNull(store.openCameraIfRaw(editorUri)).use { it.decodeId }

                    // The thumbnail's native decode and close overlap an editor render.
                    val future = executor.submit<Bitmap?> { library.loadOrBuildThumbnail(photo) }
                    val during = engine.render(original, film, {}, { false }, rawUri = editorUri)
                    try { assertTrue(expected.contentEquals(pixels(during))) } finally { during.recycle() }
                    val thumbnail = future.get(120, TimeUnit.SECONDS)
                    assertNotNull("Actual S1RII thumbnail fallback must decode", thumbnail)
                    requireNotNull(thumbnail).let {
                        try { assertTrue(maxOf(it.width, it.height) <= 360) } finally { it.recycle() }
                    }

                    assertTrue("Closing thumbnail decoder must retain editor cache file", cache.isFile)
                    assertEquals(length, cache.length())
                    requireNotNull(store.openCameraIfRaw(editorUri)).use { reopened ->
                        assertEquals("Thumbnail must not force editor RAW to decode again", decodeId, reopened.decodeId)
                    }
                    val after = engine.render(original, film, {}, { false }, rawUri = editorUri)
                    try { assertTrue(expected.contentEquals(pixels(after))) } finally { after.recycle() }
                } finally { original.recycle() }
            }
        } finally {
            executor.shutdownNow()
            assertTrue("Thumbnail worker must finish", executor.awaitTermination(120, TimeUnit.SECONDS))
        }
    }

    fun testCancelledFallbackClosesOnlyItsOwnRawStore() {
        val editorUri = Uri.fromFile(fixture("P1035087.RW2"))
        val thumbnailUri = Uri.fromFile(fixture("P1040758.RW2"))
        val library = PhotoLibraryStore(context, directory)
        val photo = library.createEntry(thumbnailUri, PhotoRecipe())
        PhotoProcessor(context).use { engine ->
            engine.decodePreview(editorUri, maxEdge = 64).recycle()
            val store = rawStore(engine)
            val cache = cacheFile(store, editorUri)
            val decodeId = requireNotNull(store.openCameraIfRaw(editorUri)).use { it.decodeId }
            // cache lives at raw-srgb16/<uuid>/camera/<key>.rgb16le; the decoder
            // creates a sibling <uuid> directory directly under raw-srgb16.
            var root = requireNotNull(cache.parentFile)
            while (root.name != "raw-srgb16" && root.parentFile != null) root = root.parentFile!!
            val existing = root.listFiles()!!.filter { it.isDirectory }.map { it.name }.toSet()
            val cancelledInsideDecoder = AtomicBoolean(false)
            val result = library.loadOrBuildThumbnail(photo) {
                // Cancel only once the independent decoder has created its own RAW directory,
                // rather than returning before fallback starts. Its use/close must clean it up.
                val hasNewStore = root.listFiles()?.any { it.isDirectory && it.name !in existing } == true
                if (hasNewStore) cancelledInsideDecoder.set(true)
                // Must stay cancelled after the decoder deletes its own directory;
                // otherwise the next poll would see no new dir and clear the flag.
                cancelledInsideDecoder.get()
            }
            result?.recycle()
            assertTrue("Cancellation must be exercised inside the fallback decoder", cancelledInsideDecoder.get())
            assertNull(result)
            assertFalse("Cancelled thumbnail must not be cached", library.thumbnailFile(photo.id).exists())
            assertEquals("Cancelled decoder must remove only its own directory", existing,
                root.listFiles()!!.filter { it.isDirectory }.map { it.name }.toSet())
            assertTrue("Editor cache survives thumbnail cancellation", cache.isFile)
            requireNotNull(store.openCameraIfRaw(editorUri)).use { reopened ->
                assertEquals(decodeId, reopened.decodeId)
                val row = ShortArray(reopened.width * 3)
                reopened.readRows(reopened.height / 2, 1, row)
                assertTrue("Editor cache remains readable", row.any { it.toInt() != 0 })
            }
        }
    }

    fun testThumbnailDiskCacheReopensWithoutOriginalOrDecoder() {
        val source = File(directory, "source.png")
        instrumentation.context.assets.open("photo-mosaic.png").use { input ->
            source.outputStream().use { input.copyTo(it) }
        }
        val library = PhotoLibraryStore(context, directory)
        val photo = library.createEntry(Uri.fromFile(source), PhotoRecipe())
        requireNotNull(library.loadOrBuildThumbnail(photo)).recycle()
        assertTrue(library.thumbnailFile(photo.id).isFile)
        assertTrue(source.delete())
        val reopened = PhotoLibraryStore(context, directory).loadOrBuildThumbnail(photo)
        assertNotNull("Reopening an existing thumbnail must not reread the removed source", reopened)
        requireNotNull(reopened).let {
            try { assertTrue(it.width > 0 && it.height > 0 && maxOf(it.width, it.height) <= 360) }
            finally { it.recycle() }
        }
    }
}
