package dev.cxo.filmpack.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.post.EdgeDefectSettings
import dev.cxo.filmpack.app.post.EdgePosition
import dev.cxo.filmpack.app.post.PostEditingSettings
import dev.cxo.filmpack.core.NativeGrain8Geometry
import dev.cxo.filmpack.core.PostProcessSettings
import dev.cxo.filmpack.core.ToneCurvePreset
import java.io.File

@Suppress("DEPRECATION")
class PersistenceAndCopySyncTest : InstrumentationTestCase() {

    fun testExperimentalBuildMetadataAndLenses() {
        val context = instrumentation.targetContext
        assertTrue("Expected ExperimentalLab available in performance depthLab build", ExperimentalLab.isAvailable)
        val pkg = context.packageManager.getPackageInfo(context.packageName, 0)
        assertEquals("2.0.0", pkg.versionName)
        val code = if (Build.VERSION.SDK_INT >= 28) pkg.longVersionCode else @Suppress("DEPRECATION") pkg.versionCode.toLong()
        assertEquals(41L, code)
        val lenses = ExperimentalLab.facade.availableLenses()
        assertEquals(6, lenses.size)
        assertTrue(lenses.any { it.id == "SUMMILUX_50" })
        assertTrue(lenses.any { it.id == "ZEISS_BIOTAR" })
    }

    fun testV110CatalogBackwardsCompatibleDecode() {
        val context = instrumentation.targetContext
        val dir = File(context.cacheDir, "v110-compat-${System.nanoTime()}").apply { mkdirs() }
        try {
            // load() drops file:// entries whose target is unreadable, so the fixture must be a real file.
            val legacyFile = File(dir, "old.jpg").apply { writeBytes(ByteArray(8)) }
            val catalog = File(dir, "photo-library-v1.json")
            catalog.writeText(
                """
                {
                  "version": 1,
                  "photos": [
                    {
                      "id": "p1",
                      "uri": "file://${legacyFile.absolutePath}",
                      "displayName": "old.jpg",
                      "isRaw": false,
                      "addedAt": 12345,
                      "edited": true,
                      "recipe": {
                        "filmToken": "k-p400",
                        "intensity": 90,
                        "grain": {
                          "enabled": true,
                          "identifier": "",
                          "intensity": 60,
                          "format": "SMALL",
                          "manualSize": 1.0,
                          "seed": 17
                        },
                        "post": {
                          "lens": { "profile": "SUMMILUX_50", "f": 2.0, "x": 0.4, "y": 0.6 },
                          "ev": 0.5,
                          "brightness": 10,
                          "contrast": -5,
                          "curve": "LINEAR",
                          "edgeId": "",
                          "edgeIntensity": 50,
                          "edgePosition": "ALL",
                          "edgeSeed": 0
                        }
                      }
                    }
                  ]
                }
                """.trimIndent(),
            )
            val loaded = PhotoLibraryStore(context, dir).load()
            assertEquals(1, loaded.size)
            val recipe = loaded.single().recipe
            assertEquals("k-p400", recipe.filmToken)
            assertEquals(90, recipe.intensity)
            val lens = recipe.post.lens!!
            assertTrue(lens.enabled)
            assertEquals(0.14f, lens.dofWidth, 1e-4f)
            assertNull(lens.catEye)
            assertTrue(recipe.post.experimental.isIdentity)
        } finally {
            dir.deleteRecursively()
        }
    }

    fun testV120FullRecipeRoundTripInCatalogAndSharedPrefs() {
        val context = instrumentation.targetContext
        val dir = File(context.cacheDir, "v120-roundtrip-${System.nanoTime()}").apply { mkdirs() }
        val prefsName = "exp-prefs-${System.nanoTime()}"
        try {
            val fullRecipe = PhotoRecipe(
                filmToken = "kodak-portra-400",
                intensity = 125,
                grain = GrainSettings(
                    enabled = true,
                    identifier = "tri-x",
                    intensity = 80,
                    format = NativeGrain8Geometry.Format.MEDIUM,
                    manualSize = 1.5f,
                    seed = 999L,
                ),
                post = PostEditingSettings(
                    development = PostProcessSettings(
                        exposureEv = 0.75f,
                        brightness = 8,
                        contrast = 12,
                        curve = ToneCurvePreset.entries.last(),
                    ),
                    // Must be an edge id shipped by assets/edge-defects/catalog.json;
                    // load() switches off ids this build no longer ships.
                    edge = EdgeDefectSettings("fuitelum1", 65, EdgePosition.BOTTOM, 42L),
                    lens = LensRecipe(
                        profile = "ZEISS_BIOTAR",
                        aperture = 1.4f,
                        x = 0.35f,
                        y = 0.42f,
                        enabled = true,
                        dofWidth = 0.28f,
                        catEye = 0.70f,
                        swirl = 0.88f,
                        highlightBoost = 0.90f,
                        chromatic = 0.45f,
                    ),
                    experimental = ExperimentalSettings(
                        portrait = PortraitConfig(
                            enabled = true,
                            acne = 35,
                            freckles = 15,
                            deShine = 40,
                            wrinkles = 20,
                            blemishSpots = listOf(BlemishSpot(0.45f, 0.52f, 0.016f, "s1")),
                            darkCircles = 25,
                            smileLines = 18,
                            smoothMode = PortraitSmoothMode.FREQUENCY_SEPARATION,
                            smooth = 48,
                            texture = 72,
                            skinTone = 12,
                            skinEven = 30,
                            skinRosy = 22,
                            faceSlim = 14,
                            vFace = 10,
                            cheekboneSlim = 8,
                            eyeEnlarge = 12,
                            eyeBrighten = 20,
                            teethWhiten = 18,
                            lipTint = 24,
                            bodySlim = 15,
                            waistSlim = 12,
                            legLengthen = 10,
                            headShrink = 6,
                            limbSlim = 9,
                        ),
                        perspective = PerspectiveConfig(
                            mode = PerspectiveMode.FULL,
                            pitch = -3.5f,
                            yaw = 2.0f,
                            roll = 1.25f,
                            straighten = -0.8f,
                            quarterTurns = 1,
                            strength = 80,
                            autoCrop = true,
                            aspect = PerspectiveAspect.R_65_24,
                            zoom = 1.2f,
                            panX = 0.05f,
                            panY = -0.04f,
                            cropBox = NormalizedRect(0.05f, 0.1f, 0.9f, 0.8f),
                        ),
                        denoise = DenoiseConfig(
                            enabled = true,
                            model = DenoiseModel.NAFNET,
                            lumaStrength = 0.45f,
                            chromaStrength = 0.90f,
                            k = 12f,
                        ),
                        superRes = SuperResConfig(enabled = true, detail = 0.82f),
                        watermark = WatermarkOptions(
                            style = WatermarkStyle.FILM_135,
                            stripOrientation = StripOrientation.VERTICAL,
                            caption = "TOKYO 2026",
                            dateText = "2026.12.16",
                            cameraText = "M6",
                            exposureText = "35mm f/1.4",
                        ),
                        contactSheet = ContactSheetOptions(
                            format = SheetFormat.F120,
                            sheetColumns = 3,
                            sheetVertical = true,
                        ),
                        indigoColorMode = IndigoColorMode.ADOBE_SDR,
                        sheetCrop = SheetCropMode.FIT,
                        sheetCropFraming = SheetCrop(x = 0.25f, y = -0.15f, zoom = 1.35f, mode = SheetCropMode.FIT),
                        sheetVertical = true,
                    ),
                ),
            )

            // load() drops file:// entries whose target is unreadable, so the fixture must be a real file.
            val photoFile = File(dir, "r1.dng").apply { writeBytes(ByteArray(8)) }
            val store = PhotoLibraryStore(context, dir)
            store.load()
            store.save(listOf(LibraryPhoto("r1", "file://${photoFile.absolutePath}", "r1.dng", true, 100L, true, fullRecipe)))
            val reloaded = PhotoLibraryStore(context, dir).load().single().recipe
            assertEquals(fullRecipe, reloaded)

            val summary = reloaded.summary("Portra 400")
            assertTrue(summary.contains("虚化"))
            assertTrue(summary.contains("人像"))
            assertTrue(summary.contains("构图"))
            assertTrue(summary.contains("降噪"))
            assertTrue(summary.contains("超分"))

            // SharedPreferences save/read & PostEditingSettings.isIdentity contract
            val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            fullRecipe.post.save(prefs)
            val prefRead = PostEditingSettings.read(prefs)
            assertEquals(fullRecipe.post, prefRead)

            val identityDevEdgeWithExp = PostEditingSettings(
                lens = fullRecipe.post.lens,
                experimental = fullRecipe.post.experimental,
            )
            assertTrue("isIdentity must remain true for Post-only reset tests", identityDevEdgeWithExp.isIdentity)
            assertTrue(identityDevEdgeWithExp.hasExperimentalEdits)
        } finally {
            dir.deleteRecursively()
            context.deleteSharedPreferences(prefsName)
        }
    }

    fun testSelectiveCopySettingsMaskGranularity() {
        val src = PhotoRecipe(
            filmToken = "src-film",
            intensity = 140,
            grain = GrainSettings(enabled = true, intensity = 75),
            post = PostEditingSettings(
                development = PostProcessSettings(exposureEv = 1.0f),
                lens = LensRecipe("NOCTILUX_50", 0.95f, 0.3f, 0.7f, enabled = true, dofWidth = 0.2f),
                experimental = ExperimentalSettings(
                    portrait = PortraitConfig(enabled = true, smooth = 50),
                    perspective = PerspectiveConfig(mode = PerspectiveMode.VERTICAL, strength = 90),
                    denoise = DenoiseConfig(enabled = true, model = DenoiseModel.DRUNET),
                    superRes = SuperResConfig(enabled = true, detail = 0.9f),
                    indigoColorMode = IndigoColorMode.ADOBE_SDR,
                    contactSheet = ContactSheetOptions(SheetFormat.F120, sheetColumns = 6, sheetVertical = true),
                    sheetCrop = SheetCropMode.CENTER,
                    sheetVertical = true,
                ),
            ),
        )
        val dst = PhotoRecipe(filmToken = "dst-film", intensity = 80)

        val bokehOnly = CopySettingsMask(includeFilm = false, includeGrain = false, includePost = false, includeBokeh = true)
            .apply(src, dst)
        assertEquals("dst-film", bokehOnly.filmToken)
        assertEquals(src.post.lens, bokehOnly.post.lens)
        assertTrue(bokehOnly.post.experimental.isIdentity)

        val portraitOnly = CopySettingsMask(includeFilm = false, includeGrain = false, includePost = false, includePortrait = true)
            .apply(src, dst)
        assertEquals(src.post.experimental.portrait, portraitOnly.post.experimental.portrait)
        assertNull(portraitOnly.post.lens)
        assertFalse(portraitOnly.post.experimental.perspective.isActive)

        val perspOnly = CopySettingsMask(includeFilm = false, includeGrain = false, includePost = false, includePerspective = true)
            .apply(src, dst)
        assertEquals(src.post.experimental.perspective, perspOnly.post.experimental.perspective)
        assertFalse(perspOnly.post.experimental.denoise.enabled)

        val aiOnly = CopySettingsMask(
            includeFilm = false,
            includeGrain = false,
            includePost = false,
            includeDenoise = true,
            includeSuperRes = true,
            includeIndigoColorMode = true,
            includeSheetLayout = true,
        ).apply(src, dst)
        assertEquals(src.post.experimental.denoise, aiOnly.post.experimental.denoise)
        assertEquals(src.post.experimental.superRes, aiOnly.post.experimental.superRes)
        assertEquals(IndigoColorMode.ADOBE_SDR, aiOnly.post.experimental.indigoColorMode)
        assertEquals(SheetCropMode.CENTER, aiOnly.post.experimental.sheetCrop)
        assertTrue(aiOnly.post.experimental.sheetVertical)
    }

    fun testPreviewBaseCacheKeyAndGrainOrdering() {
        val cache = PreviewBaseCache()
        val src = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(120, 100, 80))
        }
        try {
            var baseRenders = 0
            var editRenders = 0
            val key1 = PreviewBaseCache.PreviewKey(
                image = 1,
                film = "film-a",
                intensity = 100,
                grain = GrainSettings(),
                development = PostProcessSettings(),
                lens = null,
                portrait = PortraitConfig(enabled = true, smooth = 30),
            )
            val b1 = cache.frame(
                key1, src, interactive = false, preserveInputGrid = false, cancelled = { false },
                renderBase = {
                    baseRenders++
                    it.copy(Bitmap.Config.ARGB_8888, true)
                },
                edit = { editRenders++; it },
            )
            // Same key, only EdgeDefect edit changes -> cache HIT on base!
            val b2 = cache.frame(
                key1, src, interactive = false, preserveInputGrid = false, cancelled = { false },
                renderBase = {
                    baseRenders++
                    it.copy(Bitmap.Config.ARGB_8888, true)
                },
                edit = { editRenders++; it },
            )
            assertEquals(1, baseRenders)
            assertEquals(2, editRenders)
            assertNotNull(b2)
            b1.recycle()
            b2.recycle()

            // Changing IndigoColorMode or Denoise invalidates PreviewKey!
            val key2 = key1.copy(indigoColorMode = IndigoColorMode.ADOBE_SDR)
            assertFalse(key1 == key2)
            val b3 = cache.frame(
                key2, src, interactive = false, preserveInputGrid = false, cancelled = { false },
                renderBase = {
                    baseRenders++
                    it.copy(Bitmap.Config.ARGB_8888, true)
                },
                edit = { editRenders++; it },
            )
            assertEquals(2, baseRenders)
            b3.recycle()
        } finally {
            cache.close()
            src.recycle()
        }
    }
}
