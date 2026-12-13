package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.post.EdgeDefectSettings
import dev.cxo.filmpack.app.post.EdgePosition
import dev.cxo.filmpack.app.post.PostEditingSettings
import dev.cxo.filmpack.core.NativeGrain8Geometry
import dev.cxo.filmpack.core.PostProcessSettings
import dev.cxo.filmpack.core.ToneCurvePreset
import java.io.File
import java.io.IOException

/** Uses an isolated directory; never reads or modifies the user's actual catalog. */
@Suppress("DEPRECATION")
class PhotoLibraryStoreTest : InstrumentationTestCase() {
    private lateinit var directory: File
    private val catalog get() = File(directory, "photo-library-v1.json")
    private fun store() = PhotoLibraryStore(instrumentation.targetContext, directory)

    override fun setUp() {
        super.setUp()
        directory = File(instrumentation.targetContext.cacheDir, "catalog-test-${System.nanoTime()}")
        check(directory.mkdirs())
    }

    override fun tearDown() {
        directory.deleteRecursively()
        super.tearDown()
    }

    private fun photo(id: String = "first", ev: Float = -1.25f) = LibraryPhoto(
        id, "content://example/photos/$id", "照片-$id.DNG", true, 1796358000123L, true,
        PhotoRecipe("KodakPortra400", 137,
            GrainSettings(true, "KodakPortra400", 68, NativeGrain8Geometry.Format.LARGE, 2.75f, 0xFFFFFFFFL),
            PostEditingSettings(PostProcessSettings(
                exposureEv = ev, brightness = 13, contrast = -24, temperature = 35, tint = -46,
                hue = 157, saturation = -58, vibrance = 69, highlights = -70, shadows = 81,
                whites = -92, blacks = 3, curve = ToneCurvePreset.MATTE,
            ), EdgeDefectSettings("fuitelum1", 67, EdgePosition.LEFT, 987654321L))),
    )

    private fun expectIo(block: () -> Unit): IOException {
        try { block() } catch (failure: IOException) { return failure }
        throw AssertionError("Expected a visible IOException")
    }

    fun testCompletePerPhotoRecipesSurviveStoreRecreation() {
        val photos = listOf(photo(), photo("second", 2.5f).copy(isRaw = false, edited = false))
        val original = photos.toList()
        store().save(photos)
        val reopened = store()
        assertEquals(original, reopened.load())
        assertNull(reopened.takeLoadWarning())
        assertFalse(reopened.canResetAfterLoadFailure())
        assertFalse("No source photo or XMP is created", directory.walk().any { it.extension == "DNG" || it.extension == "xmp" })
    }

    fun testCorruptCatalogIsArchivedAndPreviousCommittedRecipeRecovered() {
        val first = listOf(photo())
        val second = listOf(photo(ev = .75f))
        val s = store()
        s.save(first)
        s.save(second)
        val bad = "{\"version\":1,\"photos\":[".toByteArray()
        catalog.writeBytes(bad)
        val reopened = store()
        assertEquals(first, reopened.load())
        assertNotNull("Recovery must have a visible notice", reopened.takeLoadWarning())
        assertNull("Notice is consumed once", reopened.takeLoadWarning())
        val archive = directory.listFiles()!!.single { it.name.startsWith("photo-library-v1.corrupt-") }
        assertTrue("Preserve the exact failed file", archive.readBytes().contentEquals(bad))
        assertEquals(first, store().load())
        reopened.save(second)
        assertEquals(second, store().load())
        assertTrue("Later saves retain corruption evidence", archive.readBytes().contentEquals(bad))
    }

    fun testMissingPhotosFieldIsCorruptionRatherThanSilentEmptyLibrary() {
        val first = listOf(photo())
        val s = store()
        s.save(first)
        s.save(listOf(photo("second")))
        catalog.writeText("{\"version\":1}")
        val reopened = store()
        assertEquals(first, reopened.load())
        assertNotNull(reopened.takeLoadWarning())
    }

    fun testNoValidBackupBlocksSaveUntilExplicitRebuildPreservingBadBytes() {
        val bad = "not a catalog".toByteArray()
        catalog.writeBytes(bad)
        val s = store()
        expectIo { s.load() }
        assertTrue(s.canResetAfterLoadFailure())
        expectIo { s.save(listOf(photo())) }
        assertTrue(catalog.readBytes().contentEquals(bad))
        val archive = directory.listFiles()!!.single { it.name.startsWith("photo-library-v1.corrupt-") }
        assertTrue(archive.readBytes().contentEquals(bad))
        s.resetAfterLoadFailure()
        assertFalse(s.canResetAfterLoadFailure())
        assertEquals(emptyList<LibraryPhoto>(), store().load())
        s.save(listOf(photo()))
        assertEquals(listOf(photo()), store().load())
        assertTrue(archive.readBytes().contentEquals(bad))
    }

    fun testFailedTemporaryWritesPreserveExistingCommittedCatalog() {
        val first = listOf(photo())
        val s = store()
        s.save(first)
        // An unwritable temp target deterministically exercises the real I/O failure,
        // without a production-only mock hook or changing the process permissions.
        for (name in listOf("photo-library-v1.json.tmp", "photo-library-v1.json.last-good.tmp")) {
            val obstruction = File(directory, name)
            check(obstruction.mkdir())
            File(obstruction, "keep").writeText("blocked")
            try {
                expectIo { s.save(listOf(photo("replacement"))) }
                assertEquals(first, store().load())
            } finally { obstruction.deleteRecursively() }
        }
        s.save(listOf(photo("replacement")))
        assertEquals(listOf(photo("replacement")), store().load())
    }

    fun testNewerCatalogVersionIsNotRebuiltOrOverwritten() {
        val newer = "{\"version\":2,\"photos\":[]}".toByteArray()
        catalog.writeBytes(newer)
        val s = store()
        val failure = expectIo { s.load() }
        assertTrue(failure.message.orEmpty().contains("版本 2"))
        assertFalse(s.canResetAfterLoadFailure())
        expectIo { s.save(listOf(photo())) }
        assertTrue(catalog.readBytes().contentEquals(newer))
        assertFalse(directory.listFiles()!!.any { it.name.startsWith("photo-library-v1.corrupt-") })
    }

    fun testUncommittedTemporaryFileDoesNotReplaceValidCatalog() {
        val photos = listOf(photo())
        store().save(photos)
        File(directory, "photo-library-v1.json.tmp").writeText("half-written next state")
        assertEquals(photos, store().load())
    }

    fun testOversizedCatalogIsRefusedByLengthAndKeptAside() {
        val huge = ByteArray(16 * 1024 * 1024 + 1) { 'x'.code.toByte() }
        catalog.writeBytes(huge)
        val s = store()
        expectIo { s.load() }
        assertTrue("A refused index must still allow a fresh start", s.canResetAfterLoadFailure())
        val archive = directory.listFiles()!!.single { it.name.startsWith("photo-library-v1.corrupt-") }
        assertTrue("Preserved unread, byte for byte", archive.readBytes().contentEquals(huge))
        s.resetAfterLoadFailure()
        assertEquals(emptyList<LibraryPhoto>(), store().load())
    }

    fun testDeeplyNestedCatalogIsArchivedInsteadOfCrashing() {
        val first = listOf(photo())
        val s = store()
        s.save(first)
        s.save(listOf(photo("second")))
        // The JSON reader recurses per nesting level, so this fails with an
        // Error rather than an Exception.
        catalog.writeBytes(("[".repeat(200_000) + "]".repeat(200_000)).toByteArray())
        val reopened = store()
        assertEquals(first, reopened.load())
        assertNotNull(reopened.takeLoadWarning())
    }

    fun testPathLikeIdIsDamageNotAThumbnailFileName() {
        val first = listOf(photo())
        val s = store()
        s.save(first)
        s.save(listOf(photo("second")))
        catalog.writeBytes("{\"version\":1,\"photos\":[{\"id\":\"../../escape\",\"uri\":\"content://x/1\"}]}".toByteArray())
        val reopened = store()
        assertEquals(first, reopened.load())
        assertNotNull(reopened.takeLoadWarning())
    }

    fun testThumbnailWithoutItsPhotoIsCollectedOnLoad() {
        val photos = listOf(photo(), photo("second"))
        val s = store()
        s.save(photos)
        val kept = s.thumbnailFile("first").apply { writeBytes(ByteArray(16)) }
        val orphan = s.thumbnailFile("gone").apply { writeBytes(ByteArray(16)) }
        assertTrue(orphan.isFile)
        assertEquals(photos, store().load())
        assertTrue(kept.isFile)
        assertFalse(orphan.isFile)
    }

    fun testEdgeEffectThisBuildDoesNotShipComesBackSwitchedOff() {
        val retired = PostEditingSettings(PostProcessSettings(), EdgeDefectSettings("retired-effect", 60, EdgePosition.LEFT, 7L))
        val photos = listOf(photo().copy(recipe = photo().recipe.copy(post = retired)))
        store().save(photos)
        val loaded = store().load().single()
        assertEquals("", loaded.recipe.post.edge.id)
        assertEquals(60, loaded.recipe.post.edge.intensity)
    }
}
