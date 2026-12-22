package dev.cxo.filmpack.app

import android.graphics.Bitmap
import android.net.Uri
import android.test.InstrumentationTestCase
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

@Suppress("DEPRECATION")
class RawRoutingAuditTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext
    private val testContext get() = instrumentation.context
    private fun fileUri(name: String): Uri = Uri.fromFile(File(context.cacheDir, "raw-fixtures/$name").also { assertTrue(it.isFile) })
    private fun opaqueUri(name: String, identity: String = "opaque"): Uri = Uri.parse(
        "content://dev.cxo.filmpack.app.test.photos/asset0001?fixture=$name&identity=$identity")

    fun testAllIndexedOfficialNamesAfterLibRawNormalizationResolveToCorrectProfile() {
        val golden = testContext.assets.open("raw-model-routing.golden.json").bufferedReader().use { JSONObject(it.readText()) }
        assertEquals(584, golden.getInt("profileCount"))
        val rows = golden.getJSONArray("pairs")
        assertEquals(1186, rows.length())
        val profiles = RawCameraProfiles(context)
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val make = row.getString("make"); val model = row.getString("model")
            assertEquals("$make / $model", row.getString("expectedId"), profiles.forModel(model, make)?.id)
        }
        assertNull("Do not guess a manufacturer for Leica's short model", profiles.forModel("M9", "Other"))
        assertNull("Do not guess a manufacturer for Fuji's short model", profiles.forModel("X100", "Other"))
    }

    // RawPreview16Cache keeps a 1280 px grid per URI key across runs, and the
    // file URI and the opaque provider URI have different keys. If only one of
    // them hits a leftover grid, its 320 px preview is sampled from the grid
    // while the other is sampled from the full decode, so the two bitmaps are
    // no longer pixel-identical even though both take the calibrated route.
    // Start from an empty grid cache so both sides take the same full decode.
    private fun clearPreview16Grids() {
        context.cacheDir.listFiles()
            ?.filter { it.name.startsWith("raw-preview16-") && it.isDirectory }
            ?.forEach { it.deleteRecursively() }
    }

    fun testRealRw2ArwNefDngAndOpaqueProviderUseSameCalibratedOriginal() {
        clearPreview16Grids()
        for (name in listOf("P1035087.RW2", "P1040758.RW2", "DSC01452.ARW", "DSC07319.ARW", "DSC_3271.NEF", "DSC_5180.dng")) {
            PhotoProcessor(context).use { engine ->
                val expected = engine.decodePreview(fileUri(name), 320)
                try {
                    val actual = engine.decodePreview(opaqueUri(name), 320)
                    try { assertTrue("Opaque $name must preserve calibrated RAW route", actual.sameAs(expected)) }
                    finally { actual.recycle() }
                } finally { expected.recycle() }
            }
        }
    }

    fun testArwMimeIdentityWorksWithoutRawDisplayNameOrPath() {
        RawPhotoStore(context).use { store ->
            requireNotNull(store.openCameraIfRaw(opaqueUri("DSC01452.ARW", "mime"))).use { raw ->
                assertEquals("ILCE-7M5", raw.model)
                assertTrue(RawRenderPipeline(context).supports(raw, null))
            }
        }
    }

    fun testRw2AndArwGrainSourceDoesNotSwitchToRgb() {
        for (name in listOf("P1035087.RW2", "DSC01452.ARW")) {
            PhotoProcessor(context).use { engine ->
                val grain = engine.decodeGrainPreview(opaqueUri(name), maxEdge = 4096, maxPixels = 4_000_000L)
                try {
                    RawPhotoStore(context).use { store ->
                        requireNotNull(store.openCameraIfRaw(fileUri(name))).use { raw ->
                            val expected = RawRenderPipeline(context).renderPreview(raw, null,
                                maxOf(grain.bitmap.width, grain.bitmap.height),
                                grain.bitmap.width.toLong() * grain.bitmap.height, { false },
                                targetDisplaySize = grain.bitmap.width to grain.bitmap.height)
                            try { assertTrue("$name grain source must use calibrated Original", expected.sameAs(grain.bitmap)) }
                            finally { expected.recycle() }
                        }
                    }
                } finally { grain.bitmap.recycle() }
            }
        }
    }

    /** An uncalibrated body is usable but must never masquerade as a calibrated
     * camera: preview, grain and render take the generic sRGB RAW bridge and
     * export still produces a real image instead of an error or a silent
     * calibrated route. */
    fun testUnknownCameraFallsBackToGenericRawWithoutClaimingCalibration() {
        val uri = fileUri("unknown-camera.NEF")
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val output = File(context.cacheDir, "unknown-camera-fallback.jpg").also { it.delete() }
        try {
            PhotoProcessor(context).use { engine ->
                val film = engine.films.single { it.token == "KodakEliteColor400" }
                val preview = engine.decodePreview(uri, 320)
                try {
                    assertEquals(PixelSource.Kind.GenericRaw, engine.lastPixelSource?.kind)
                    assertTrue(preview.width > 0 && preview.height > 0)
                } finally { preview.recycle() }
                val grain = engine.decodeGrainPreview(uri)
                try {
                    assertEquals(PixelSource.Kind.GenericRaw, engine.lastPixelSource?.kind)
                    assertTrue(grain.bitmap.width > 0 && grain.bitmap.height > 0)
                } finally { grain.bitmap.recycle() }
                val rendered = engine.render(bitmap, film, {}, { false }, rawUri = uri)
                try {
                    assertEquals(PixelSource.Kind.GenericRaw, engine.lastPixelSource?.kind)
                    assertTrue(rendered.width > 0 && rendered.height > 0)
                } finally { rendered.recycle() }
                val result = engine.export(uri, film, Uri.fromFile(output), {}, { false })
                assertTrue("Uncalibrated RAW export must produce a real file", output.isFile && output.length() > 0)
                assertTrue("Uncalibrated RAW export must have image dimensions",
                    result.width > 0 && result.height > 0)
            }
        } finally { bitmap.recycle(); output.delete() }
    }

    fun testUnsupportedSonyFilmRejectsPreviewAndExportConsistently() {
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val output = File(context.cacheDir, "unsupported-film-should-not-export.jpg").also { it.delete() }
        try {
            PhotoProcessor(context).use { engine ->
                val film = engine.films.single { it.id == "ColorModeArgentiqueKodakHIEFiltre" }
                val uri = fileUri("DSC01452.ARW")
                expectUnsupported("请更换胶片") { engine.render(bitmap, film, {}, { false }, rawUri = uri).recycle() }
                expectUnsupported("请更换胶片") { engine.export(uri, film, Uri.fromFile(output), {}, { false }) }
                assertFalse(output.exists())
            }
        } finally { bitmap.recycle(); output.delete() }
    }

    fun testOrdinaryTiffAndDisguisedJpegStayOutOfRaw() {
        val directory = File(context.cacheDir, "routing-rgb-fixtures").also { it.mkdirs() }
        try {
            val tiff = File(directory, "rendered.tiff")
            testContext.assets.open("rendered-rgb.tiff").use { input -> tiff.outputStream().use { input.copyTo(it) } }
            val jpeg = File(directory, "image.ARW")
            val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            try { jpeg.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) } }
            finally { bitmap.recycle() }
            RawPhotoStore(context).use { store ->
                assertNull("A valid rendered TIFF is not RAW", store.openCameraIfRaw(Uri.fromFile(tiff)))
                assertNull("A valid JPEG with .ARW suffix stays RGB", store.openCameraIfRaw(Uri.fromFile(jpeg)))
            }
        } finally { directory.deleteRecursively() }
    }

    fun testMetadataProbeHonorsCancellation() {
        try {
            NativeRawBridge.probeRaw(File(context.cacheDir, "raw-fixtures/DSC01452.ARW").path, RawCancellationProbe { true })
            fail("Metadata probe must propagate cancellation")
        } catch (_: CancellationException) { }
    }

    private fun expectUnsupported(message: String, operation: () -> Unit) {
        try { operation(); fail("RAW must report unsupported instead of falling back") }
        catch (failure: IOException) { assertTrue(failure.message, failure.message?.contains(message) == true) }
    }
}
