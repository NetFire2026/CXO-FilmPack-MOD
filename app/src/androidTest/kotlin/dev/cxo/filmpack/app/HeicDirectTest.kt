package dev.cxo.filmpack.app

import android.net.Uri
import android.os.ParcelFileDescriptor
import dev.cxo.filmpack.app.post.PostEditingSettings
import java.io.File

/** MP7 real-device checks for the direct HEIC path (no full-size JPEG bridge).
 *
 * Fixtures are pushed to /data/local/tmp/HEIC1..5.heic:
 *   HEIC1  4032x3024 container + irot 270° -> display 3024x4032; full EXIF
 *          (Apple iPhone 12 Pro, Orientation=8 redundant, DateTime, GPS) + XMP
 *   HEIC2  3992x2992, minimal 88-byte Exif (no Make/Model/DateTime)
 *   HEIC3  4032x3024, full EXIF (iPad Air 5) + XMP
 *   HEIC4  4242x2828, no camera metadata
 *   HEIC5  3464x2130, no camera metadata
 */
@Suppress("DEPRECATION")
class HeicDirectTest : ForegroundEditorTest() {
    private val context get() = instrumentation.targetContext

    private fun fixture(name: String, target: File): File {
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("cat /data/local/tmp/$name")
        ).use { input -> target.outputStream().use { input.copyTo(it) } }
        check(target.length() > 1024) { "missing fixture $name" }
        return target
    }

    private fun exif(path: String): Map<String, String> {
        val exif = android.media.ExifInterface(path)
        return listOf(android.media.ExifInterface.TAG_MAKE, android.media.ExifInterface.TAG_MODEL,
            android.media.ExifInterface.TAG_DATETIME_ORIGINAL, android.media.ExifInterface.TAG_GPS_LATITUDE)
            .mapNotNull { tag -> exif.getAttribute(tag)?.let { tag to it } }.toMap()
    }

    fun testDirectPreviewGrainAndMetadata() {
        activity
        val store = HeifJpegStore(context)
        val source = File(context.cacheDir, "heic-direct-preview.heic")
        try {
            // ---- rotated, full-metadata sample: HEIC1 (container irot 270°) ----
            fixture("HEIC1.heic", source)
            val uri = Uri.fromFile(source)
            val header = requireNotNull(store.probe(uri) { false })
            assertEquals("platform decoder applies irot", 3024, header.width)
            assertEquals(4032, header.height)
            val attrs = ExportExif.read(context, uri) { false }
            assertEquals("Apple", attrs[android.media.ExifInterface.TAG_MAKE])
            assertEquals("iPhone 12 Pro", attrs[android.media.ExifInterface.TAG_MODEL])
            assertNotNull(attrs[android.media.ExifInterface.TAG_DATETIME_ORIGINAL])
            assertNotNull("GPS must survive the direct read", attrs[android.media.ExifInterface.TAG_GPS_LATITUDE])

            PhotoProcessor(context).use { engine ->
                val preview = engine.decodePreview(uri, 1280)
                try {
                    assertEquals(960, preview.width)
                    assertEquals(1280, preview.height)
                    assertEquals(PixelSource.Kind.PlainImage, engine.lastPixelSource?.kind)
                } finally { preview.recycle() }
                val geometry = requireNotNull(engine.grainGeometry(uri))
                assertEquals(3024, geometry.sourceWidth)
                assertEquals(4032, geometry.sourceHeight)
                assertEquals("platform output is already display-oriented", 1, geometry.sourceExifOrientation)
                assertEquals(1, geometry.invocationScale)
                val grain = engine.decodeGrainPreview(uri)
                try {
                    assertEquals(1512, grain.bitmap.width)
                    assertEquals(2016, grain.bitmap.height)
                    assertEquals(1, grain.sourceExifOrientation)
                } finally { grain.bitmap.recycle() }
            }
            // No temporary q100 JPEG bridge is produced by any of the direct paths.
            val root = File(context.cacheDir, "heif-jpeg")
            assertFalse(root.walkTopDown().any { it.isFile && it.name.startsWith("cxo-heif-") })
            source.delete()

            // ---- metadata-less sample: HEIC2 (3992x2992, 88-byte Exif) ----
            fixture("HEIC2.heic", source)
            val plain = Uri.fromFile(source)
            val none = ExportExif.read(context, plain) { false }
            assertTrue("minimal Exif has no camera identity", none.isEmpty())
            val header2 = requireNotNull(store.probe(plain) { false })
            assertEquals(3992, header2.width)
            assertEquals(2992, header2.height)
        } finally {
            store.close()
            source.delete()
        }
    }

    fun testDirectExportKeepsMetadataAndFullSizeTiff() {
        activity
        val source = File(context.cacheDir, "heic-direct-export.heic")
        val tiffOut = File(context.cacheDir, "heic-direct-export.tif")
        val smallOut = File(context.cacheDir, "heic-direct-small.jpg")
        try {
            fixture("HEIC1.heic", source)
            val uri = Uri.fromFile(source)
            PhotoProcessor(context).use { engine ->
                val film = engine.films.first { it.token == "KodakPortra400" }
                // Full-size TIFF: direct decode + display orientation 1, no bridge.
                val tiff = engine.export(uri, film, Uri.fromFile(tiffOut), {}, { false },
                    settings = ExportSettings(ExportFormat.TIFF))
                assertEquals(3024, tiff.width)
                assertEquals(4032, tiff.height)
                assertFalse(tiff.resized)
                assertTrue(tiffOut.length() > 3024L * 4032 * 3)
                // Reduced JPEG: 1024 long edge keeps display geometry.
                val small = engine.export(uri, film, Uri.fromFile(smallOut), {}, { false },
                    settings = ExportSettings(ExportFormat.JPEG, 90, 1024))
                assertEquals(768, small.width)
                assertEquals(1024, small.height)
                // Exported JPEG carries the source camera identity, not the temp bridge.
                val written = exif(smallOut.path)
                assertEquals("Apple", written[android.media.ExifInterface.TAG_MAKE])
                assertEquals("iPhone 12 Pro", written[android.media.ExifInterface.TAG_MODEL])
                assertNotNull("GPS carried into export", written[android.media.ExifInterface.TAG_GPS_LATITUDE])
                assertEquals(1, android.media.ExifInterface(smallOut.path)
                    .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, -1))
            }
            val root = File(context.cacheDir, "heif-jpeg")
            assertFalse(root.walkTopDown().any { it.isFile && it.name.startsWith("cxo-heif-") })
        } finally {
            source.delete(); tiffOut.delete(); smallOut.delete()
        }
    }

    fun testDirectDetailTileMatchesPreviewChain() {
        activity
        val source = File(context.cacheDir, "heic-direct-detail.heic")
        try {
            fixture("HEIC3.heic", source)
            val uri = Uri.fromFile(source)
            PhotoProcessor(context).use { engine ->
                val preview = engine.decodePreview(uri, 1280)
                val film = engine.films.first { it.token == "KodakPortra400" }
                try {
                    val drawableWidth = preview.width
                    val drawableHeight = preview.height
                    val view = 61f
                    val window = DetailWindow(
                        (drawableWidth - view) / 2f, (drawableHeight - view) / 2f,
                        (drawableWidth + view) / 2f, (drawableHeight + view) / 2f,
                        7f, drawableWidth, drawableHeight,
                    )
                    val tile = requireNotNull(engine.renderDetail(uri, film, 100, null,
                        PostEditingSettings(), window)) { "HEIC detail tile must be produced" }
                    try {
                        assertTrue(tile.bitmap.width > 0 && tile.bitmap.height > 0)
                        // 1:1 development of the same window must be reproducible.
                        val again = requireNotNull(engine.renderDetail(uri, film, 100, null,
                            PostEditingSettings(), window))
                        try { assertTrue(tile.bitmap.sameAs(again.bitmap)) }
                        finally { again.bitmap.recycle() }
                    } finally { tile.bitmap.recycle() }
                } finally { preview.recycle() }
            }
        } finally { source.delete() }
    }

    fun testBatchExportHeicMatchesSingleAndPreparesGrain() {
        activity
        val dir = File(context.cacheDir, "heic-direct-batch").apply { deleteRecursively(); mkdirs() }
        val first = fixture("HEIC1.heic", File(dir, "first.heic"))
        val second = fixture("HEIC4.heic", File(dir, "second.heic"))
        val single = File(dir, "single.jpg")
        val batchDir = File(dir, "batch").apply { mkdirs() }
        try {
            PhotoProcessor(context).use { engine ->
                GrainPackStore(context).use { grains ->
                    val film = engine.films.first { it.token == "KodakPortra400" }
                    val grain = GrainSettings(enabled = true, identifier = "KodakPortra400")
                    val settings = BatchPhotoSettings(film, 100, grain, PostEditingSettings(),
                        ExportSettings(ExportFormat.JPEG, 92, 2048))
                    // Single export of the first photo is the byte oracle for batch.
                    val layer = engine.grainGeometry(Uri.fromFile(first))?.let { geometry ->
                        grains.prepare(engine.grainRequest(geometry, film, "KodakPortra400",
                            grain.format, grain.manualSize, grain.intensity, grain.seed, fullResolution = true))
                    }
                    assertNotNull("HEIC grain geometry must resolve without a bitmap", layer)
                    val singleResult = engine.export(Uri.fromFile(first), film, Uri.fromFile(single), {}, { false },
                        100, layer, PostEditingSettings(), settings.export)
                    assertEquals(1536, singleResult.width)
                    assertEquals(2048, singleResult.height)
                    val states = mutableListOf<BatchPhotoProgress>()
                    val destination = BatchPhotoDestination { name, _ ->
                        Uri.fromFile(File(batchDir, name).also { check(it.createNewFile()) })
                    }
                    val result = BatchPhotoExporter(context, engine, grains, listOf("KodakPortra400")).run(
                        listOf(Uri.fromFile(first), Uri.fromFile(second)), settings, destination, states::add) { false }
                    assertEquals(2, result.succeeded)
                    assertTrue(result.failures.toString(), result.failures.isEmpty())
                    assertEquals(100, states.last().percent)
                    val outputs = batchDir.listFiles()!!.filter { it.extension == "jpg" }
                    assertEquals(2, outputs.size)
                    val firstOut = outputs.first { it.name.contains("first") }
                    assertTrue("Batch HEIC must match the single export bytes",
                        single.readBytes().contentEquals(firstOut.readBytes()))
                }
            }
            val root = File(context.cacheDir, "heif-jpeg")
            assertFalse(root.walkTopDown().any { it.isFile && it.name.startsWith("cxo-heif-") })
        } finally {
            dir.deleteRecursively()
        }
    }
}
