package dev.cxo.filmpack.app

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.test.InstrumentationTestCase
import dev.cxo.filmpack.app.post.PostEditingSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import kotlin.math.abs

@Suppress("DEPRECATION")
class LensBokehParityTest : InstrumentationTestCase() {

    fun testLensRecipeDefaultsAndOpticsOverrides() {
        val base = LensRecipe("SUMMILUX_50", 1.4f, 0.5f, 0.5f)
        check(base.enabled)
        check(abs(base.dofWidth - 0.14f) < 1e-6f)
        check(base.catEye == null && base.swirl == null && base.highlightBoost == null && base.chromatic == null)
        check(base.isActive)

        val disabled = base.copy(enabled = false)
        check(!disabled.isActive)

        val custom = LensRecipe(
            profile = "ZEISS_BIOTAR",
            aperture = 2.0f,
            x = 0.25f,
            y = 0.75f,
            enabled = true,
            dofWidth = 0.04f,
            catEye = 0.91f,
            swirl = 0.12f,
            highlightBoost = 0.88f,
            chromatic = 0.05f,
        )
        val resolved = Optics.resolve(custom)
        check(resolved.lens == Lens.ZEISS_BIOTAR)
        check(abs(resolved.dofWidth - 0.04f) < 1e-6f)
        check(abs(resolved.catEye - 0.91f) < 1e-6f)
        check(abs(resolved.swirl - 0.12f) < 1e-6f)
        check(abs(resolved.boost - 0.88f) < 1e-6f)
        check(abs(resolved.chromatic - 0.05f) < 1e-6f)

        // CoC matches LensBokeh.metal cocRadius()
        check(Optics.cocRadius(0.50f, 0.50f, 0.14f, 32f) == 0f)
        check(Optics.cocRadius(0.56f, 0.50f, 0.14f, 32f) == 0f)
        check(Optics.cocRadius(0.65f, 0.50f, 0.02f, 32f) > Optics.cocRadius(0.65f, 0.50f, 0.26f, 32f))
    }

    fun testCocDofWidthAndHalfResCompositeGpu() {
        val w = 384
        val h = 192
        val bytes = ByteBuffer.allocateDirect(w * h * 16).order(ByteOrder.nativeOrder())
        val pixels = bytes.asFloatBuffer()
        for (y in 0 until h) {
            for (x in 0 until w) {
                val isCenterBand = x in (w / 3) until (2 * w / 3)
                val depth = if (isCenterBand) 0.5f else 0.15f
                val stripe = if (!isCenterBand && ((x + y) % 2 == 0)) 1f else 0f
                if (isCenterBand) {
                    pixels.put(1f).put(0f).put(0f).put(depth)
                } else {
                    pixels.put(stripe).put(stripe).put(stripe).put(depth)
                }
            }
        }

        val gpu = try {
            LensGpu.create(w, h, bytes)
        } catch (t: IllegalStateException) {
            if (t.message?.contains("OpenGL ES 3.1") == true) {
                // Emulator without ES 3.1 compute support: verify Optics.cocRadius math parity instead.
                check(Optics.cocRadius(0.15f, 0.5f, 0.04f, 18f) > Optics.cocRadius(0.15f, 0.5f, 0.45f, 18f))
                return
            }
            throw t
        }
        gpu.use { g ->
            val narrow = Optics.resolve(Lens.STANDARD, LensRecipe("STANDARD", 1.4f, 0.5f, 0.5f, dofWidth = 0.04f))
            val wide = Optics.resolve(Lens.STANDARD, LensRecipe("STANDARD", 1.4f, 0.5f, 0.5f, dofWidth = 0.45f))

            var narrowBg = -1
            var wideBg = -1
            g.render(0.5f, 18f, Lens.STANDARD, quick = false, cancelled = { false }, optics = narrow) { buf ->
                narrowBg = buf[(w * (h / 2) + 12) * 4].toInt() and 65535
            }
            g.render(0.5f, 18f, Lens.STANDARD, quick = false, cancelled = { false }, optics = wide) { buf ->
                wideBg = buf[(w * (h / 2) + 12) * 4].toInt() and 65535
            }
            // With wide dofWidth (0.45, halfDof=0.225), dist=0.35 -> smaller CoC than narrow dofWidth (0.04, halfDof=0.02),
            // so checkerboard contrast is blurred differently.
            check(narrowBg != wideBg) { "dofWidth had no effect on GPU CoC ($narrowBg vs $wideBg)" }

            // Interactive half-res composite pass (cxoLensBokehComposite)
            var sharpCenter = -1
            var blurredBg = -1
            g.render(
                focus = 0.5f,
                radius = 18f,
                lens = Lens.SUMMILUX_50,
                quick = true,
                cancelled = { false },
                optics = narrow,
                forceHalfResComposite = true,
            ) { buf ->
                sharpCenter = buf[(w * (h / 2) + (w / 2)) * 4].toInt() and 65535
                blurredBg = buf[(w * (h / 2) + 12) * 4].toInt() and 65535
            }
            check(sharpCenter > 63000) { "Half-res composite washed out sharp center: $sharpCenter" }
            check(blurredBg in 1000..64000) { "Half-res composite did not blur background: $blurredBg" }
        }
    }

    fun testDepthFallbackChainXmpAndCancellation() {
        val context = instrumentation.targetContext
        val bmp = Bitmap.createBitmap(128, 96, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(120, 160, 200))
        }
        try {
            // 1. Cancellation propagates cleanly
            var cancelled = false
            try {
                DepthFrame.infer(context, bmp) { true }
            } catch (_: CancellationException) {
                cancelled = true
            }
            check(cancelled) { "DepthFrame.infer must throw CancellationException when cancelled" }

            // 2. Deterministic Tier 3 planar fallback
            val planarA = DepthFrame.planarFallbackDepth(128, 96, focusX = 0.3f, focusY = 0.4f)
            val planarB = DepthFrame.planarFallbackDepth(128, 96, focusX = 0.3f, focusY = 0.4f)
            check(planarA.source == DepthSource.PLANAR_FALLBACK)
            check(planarA.values.contentEquals(planarB.values))
            check(planarA.values.all { it in 0.05f..0.95f })

            // 3. Tier 2 person-seg + ground-plane synthesis
            val segMask = FloatArray(64 * 48) { idx ->
                val x = idx % 64
                if (x in 20..44) 1f else 0f
            }
            val segDepth = DepthFrame.synthesizeDepthFromPersonMask(segMask, 64, 48)
            check(segDepth[24 * 64 + 32] > segDepth[2 * 64 + 2]) {
                "Person foreground must be closer than upper background"
            }

            // 4. Optional XMP GDepth extraction
            val xmp = """<rdf:Description GDepth:Format="RangeInverse" GDepth:Data="QUJDREVGRw=="/>"""
            check(DepthFrame.extractGDepthBase64(xmp) == "QUJDREVGRw==")

            // 5. Missing person_seg.onnx falls back safely (non-crash)
            val res = DepthFrame.inferWithFallback(context, bmp, cancelled = { false })
            check(res.width > 0 && res.height > 0 && res.values.size == res.width * res.height)
            check(res.values.all { it.isFinite() && it in 0f..1f })
        } finally {
            bmp.recycle()
        }
    }

    fun testNonRawBitmapBokehAndSkipGrain() {
        val context = instrumentation.targetContext
        val bmp = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
        for (y in 0 until 120) {
            for (x in 0 until 160) {
                bmp.setPixel(x, y, if (x < 80) Color.rgb(220, 40, 40) else Color.rgb(30, 80, 220))
            }
        }
        PhotoProcessor(context).use { engine ->
            val film = engine.films.first { it.token == "KodakPortra400" }
            val input = LensInput(
                worker = java.util.concurrent.Executor { it.run() },
                engine = engine,
                uri = Uri.EMPTY,
                film = film,
                strength = 100,
                post = PostEditingSettings(),
                grain = { null },
            )
            val activeRecipe = LensRecipe("SUMMILUX_50", 1.4f, 0.25f, 0.5f, enabled = true, dofWidth = 0.08f)
            val bypassedRecipe = activeRecipe.copy(enabled = false)

            val blurred = LensPort.preview(context, bmp, input, activeRecipe, quick = false, skipGrain = true) { false }
            val bypassed = LensPort.preview(context, bmp, input, bypassedRecipe, quick = false, skipGrain = true) { false }
            try {
                check(blurred.width == 160 && blurred.height == 120)
                check(bypassed.width == 160 && bypassed.height == 120)
                check(!blurred.sameAs(bypassed)) { "Active non-RAW bokeh should differ from disabled bokeh" }
            } finally {
                blurred.recycle()
                bypassed.recycle()
                bmp.recycle()
            }
        }
    }
}
