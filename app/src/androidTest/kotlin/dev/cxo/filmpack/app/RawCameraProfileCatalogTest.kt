package dev.cxo.filmpack.app

import android.test.InstrumentationTestCase
import org.json.JSONObject

@Suppress("DEPRECATION")
class RawCameraProfileCatalogTest : InstrumentationTestCase() {
    fun testEveryBatchProfileLoadsThroughProductionCatalog() {
        val context = instrumentation.targetContext
        val catalog = context.assets.open("raw/batch-generated/cameras.json")
            .bufferedReader().use { JSONObject(it.readText()) }
        assertEquals("CXOCAMERAS1", catalog.getString("schema"))
        val rows = catalog.getJSONArray("cameras")
        assertEquals(catalog.getInt("generatedCameraCount"), rows.length())
        assertTrue("Expected the native-validated camera batch", rows.length() > 400)
        // Source counts exclude the decrypted external payloads merged below;
        // generated counts add the supplemental bodies and drop excluded ones.
        // Summing generatedSourceCounts must reproduce the emitted row count.
        val sourceCounts = catalog.getJSONObject("sourceCounts")
        val generatedCounts = catalog.getJSONObject("generatedSourceCounts")
        assertEquals(53, sourceCounts.getInt("external_dxoCB"))
        assertEquals(67, generatedCounts.getInt("external_dxoCB"))
        var generatedSum = 0
        for (key in generatedCounts.keys()) generatedSum += generatedCounts.getInt(key)
        var sourceSum = 0
        for (key in sourceCounts.keys()) sourceSum += sourceCounts.getInt(key)
        assertEquals("generatedSourceCounts must sum to the emitted rows", rows.length(), generatedSum)
        assertEquals("sourceCounts must sum to sourceCandidateCount", catalog.getInt("sourceCandidateCount"), sourceSum)
        val supplemental = catalog.getJSONObject("supplementalProfiles").getJSONArray("addedBodyIds")
        val excluded = catalog.getJSONArray("excludedNoOfficialModelAliasBodyIds")
        val skipped = catalog.getJSONArray("skippedExistingBodyIds")
        assertEquals(
            "generated external count = source external + supplemental - excluded",
            sourceCounts.getInt("external_dxoCB") + supplemental.length() - excluded.length(),
            generatedCounts.getInt("external_dxoCB"),
        )
        assertEquals(
            "generated rows = source total + supplemental - excluded - skipped",
            sourceSum + supplemental.length() - excluded.length() - skipped.length(),
            rows.length(),
        )

        val profiles = RawCameraProfiles(context)
        val bodyIds = HashSet<Int>()
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            val bodyId = row.getInt("bodyId")
            assertTrue("Duplicate batch body ID $bodyId", bodyIds.add(bodyId))
            val models = row.getJSONArray("models")
            assertTrue("Body $bodyId has no EXIF model alias", models.length() > 0)
            val model = models.getString(0)
            val camera = profiles.forModel(model)
            assertNotNull("Could not resolve batch alias $model", camera)
            assertEquals(row.getString("id"), camera!!.id)
            assertTrue(camera.exposureBiasEv.isFinite())
            assertTrue(camera.fidelity.sensorToWorking(5000f).all { it.isFinite() })
        }
        assertEquals(rows.length(), bodyIds.size)

        val externalBody = profiles.forModel("DC-S1M2")
        assertNotNull("External Panasonic S1II profile did not load", externalBody)
        assertEquals("body-5071", externalBody!!.id)
    }
}
