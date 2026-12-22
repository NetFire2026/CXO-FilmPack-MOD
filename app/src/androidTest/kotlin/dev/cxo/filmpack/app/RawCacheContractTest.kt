package dev.cxo.filmpack.app

import android.net.Uri
import android.graphics.Color
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.core.FixedWideGamutToSrgb
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

@Suppress("DEPRECATION")
class RawCacheContractTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext
    private fun fixture(name: String) = File(context.cacheDir, "raw-fixtures/$name").also { file ->
        if (!file.isFile) {
            file.parentFile!!.mkdirs()
            android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
                "cat /data/local/tmp/$name")).use { input -> file.outputStream().use { input.copyTo(it) } }
        }
        assertTrue("Stage actual RAW fixture $name", file.length() > 0)
    }

    fun testCameraCacheReopensAfterHandleCloseButHonorsCancellationAndDomain() {
        val uri = Uri.fromFile(fixture("P1035087.RW2"))
        RawPhotoStore(context).use { store ->
            val firstId: String
            val firstRow: ShortArray
            val firstCache: File
            requireNotNull(store.openCameraIfRaw(uri)).use { first ->
                firstId = first.decodeId
                firstCache = first.cacheFile
                firstRow = ShortArray(first.width * 3).also { first.readRows(first.height / 2, 1, it) }
            }
            requireNotNull(store.openCameraIfRaw(uri)).use { reopened ->
                assertEquals(firstId, reopened.decodeId)
                val row = ShortArray(firstRow.size)
                reopened.readRows(reopened.height / 2, 1, row)
                assertTrue(firstRow.contentEquals(row))
            }
            try { store.openCameraIfRaw(uri) { true }; fail("Cached RAW still honors cancellation") }
            catch (_: CancellationException) { }
            requireNotNull(store.openIfRaw(uri)).use { srgb ->
                assertEquals("srgb_encoded", srgb.colorDomain)
            }
            // Camera caches are keyed by provider identity, so the same source keeps
            // the same decode id across both domains and must reopen camera-linear
            // rows rather than the sRGB rendering just written.
            requireNotNull(store.openCameraIfRaw(uri)).use { camera ->
                assertEquals("camera_linear_rgb16", camera.metadata.optString("colorDomain"))
                assertEquals("Camera cache keeps its identity-derived decode id", firstId, camera.decodeId)
                val row = ShortArray(firstRow.size)
                camera.readRows(camera.height / 2, 1, row)
                assertTrue("sRGB cache must never masquerade as camera-linear", firstRow.contentEquals(row))
            }
            assertTrue("Camera cache file exists before invalidation", firstCache.isFile)
            store.invalidate()
            assertFalse("Invalidate removes the previous camera cache", firstCache.exists())
            requireNotNull(store.openCameraIfRaw(uri)).use { refreshed ->
                assertEquals("camera_linear_rgb16", refreshed.metadata.optString("colorDomain"))
                val row = ShortArray(firstRow.size)
                refreshed.readRows(refreshed.height / 2, 1, row)
                assertTrue("Refreshed decode reproduces camera-linear rows", firstRow.contentEquals(row))
            }
        }
    }

    fun testReimportOfReusedUriRevalidatesChangedCameraMetadata() {
        val input = File(context.cacheDir, "reimport-same-uri.NEF")
        val uri = Uri.fromFile(input)
        try {
            fixture("DSC_3271.NEF").copyTo(input, overwrite = true)
            PhotoProcessor(context).use { engine ->
                engine.decodePreview(uri, 64).recycle()
                assertEquals("First import is a calibrated body",
                    PixelSource.Kind.CalibratedRaw, engine.lastPixelSource?.kind)
                // Same URI, same byte length, new content: the cached calibrated decode
                // must not answer for the uncalibrated body that replaced it.
                Thread.sleep(1_100)
                fixture("unknown-camera.NEF").copyTo(input, overwrite = true)
                engine.decodePreview(uri, 64).recycle()
                assertEquals("Re-imported uncalibrated body must not reuse the calibrated cache",
                    PixelSource.Kind.GenericRaw, engine.lastPixelSource?.kind)
                Thread.sleep(1_100)
                fixture("DSC_3271.NEF").copyTo(input, overwrite = true)
                engine.decodePreview(uri, 64).recycle()
                assertEquals("Restored calibrated body must return to the calibrated route",
                    PixelSource.Kind.CalibratedRaw, engine.lastPixelSource?.kind)
            }
        } finally { input.delete() }
    }

    fun testReducedPreviewMatchesFullWidthRenderingBeforeSampling() {
        val uri = Uri.fromFile(fixture("P1035087.RW2"))
        val cmm = FixedWideGamutToSrgb.read(context.assets.open("films/output-cmm/widegamut-to-srgb.lcmsbin").use { it.readBytes() })
        PhotoProcessor(context).use { engine ->
            RawPhotoStore(context).use { store ->
                requireNotNull(store.openCameraIfRaw(uri)).use { raw ->
                    val pipeline = RawRenderPipeline(context)
                    val choices = listOf(null) + listOf("KodakEliteColor400", "FujiSuperia200E6", "KodakEIR", "DigitalFujiMonochromeRedFilter")
                        .map { token -> engine.films.single { it.token == token } }
                    val width = 13; val height = 9
                    for (film in choices) {
                        val plan = pipeline.prepareRows(raw, film, 50) { false }
                        val actual = pipeline.renderPreview(raw, film, width, (width * height).toLong(), { false }, 50,
                            targetDisplaySize = width to height)
                        try {
                            val input = ShortArray(raw.width * 3); val normalized = ShortArray(input.size)
                            val working = ShortArray(input.size); val encoded = ShortArray(input.size)
                            val floats = FloatArray(input.size)
                            for (y in 0 until height) {
                                raw.readRows(y * raw.height / height, 1, input)
                                plan(input, normalized, working, encoded)
                                for (i in floats.indices) floats[i] = encoded[i].toInt() / 32767f
                                cmm.render(floats, floats)
                                for (x in 0 until width) {
                                    val offset = x * raw.width / width * 3
                                    fun q(i: Int) = (floats[offset + i].coerceIn(0f, 1f) * 255f + .5f).toInt()
                                    assertEquals("${film?.token ?: "Original"} at $x,$y", Color.rgb(q(0), q(1), q(2)), actual.getPixel(x, y))
                                }
                            }
                        } finally { actual.recycle() }
                    }
                }
            }
        }
    }
}
