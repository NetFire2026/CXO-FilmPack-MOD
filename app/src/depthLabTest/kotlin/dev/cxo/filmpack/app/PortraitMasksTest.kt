package dev.cxo.filmpack.app

import dev.cxo.filmpack.app.portrait.Point2F
import dev.cxo.filmpack.app.portrait.PortraitBodyGeometry
import dev.cxo.filmpack.app.portrait.PortraitFaceGeometry
import dev.cxo.filmpack.app.portrait.PortraitMaskBuilder
import dev.cxo.filmpack.app.portrait.PortraitWarpSolver
import dev.cxo.filmpack.app.portrait.RectFNorm
import dev.cxo.filmpack.app.portrait.PortraitAnalyzer
import kotlin.math.abs

class PortraitMasksTest : junit.framework.TestCase() {
    fun testMasks() {
        fun u8Array(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

        fun assertInvalidArgument(block: () -> Unit) {
            var threw = false
            try {
                block()
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            check(threw) { "Expected IllegalArgumentException" }
        }

        // Resample identity & defensive copy with unsigned values > 127
        val identitySrc = u8Array(0, 127, 128, 255)
        val identityOut = PortraitMasks.resample(identitySrc, 2, 2, 2, 2)
        check(identityOut.contentEquals(identitySrc))
        check(identityOut !== identitySrc)

        // Resample half-away-from-zero rounding and unsigned values
        check(
            PortraitMasks.resample(u8Array(0, 1), 2, 1, 3, 1).contentEquals(u8Array(0, 1, 1))
        )
        check(
            PortraitMasks.resample(u8Array(2, 3), 2, 1, 3, 1).contentEquals(u8Array(2, 3, 3))
        )
        check(
            PortraitMasks.resample(u8Array(200, 255), 2, 1, 3, 1).contentEquals(u8Array(200, 228, 255))
        )
        check(
            PortraitMasks.resample(u8Array(254, 255), 2, 1, 3, 1).contentEquals(u8Array(254, 255, 255))
        )

        // Resample 2D bilinear upsampling & downsampling & 1x1 boundaries
        check(
            PortraitMasks.resample(u8Array(0, 255, 255, 0), 2, 2, 3, 3)
                .contentEquals(u8Array(0, 128, 255, 128, 128, 128, 255, 128, 0))
        )
        check(
            PortraitMasks.resample(u8Array(200), 1, 1, 2, 2)
                .contentEquals(u8Array(200, 200, 200, 200))
        )
        check(
            PortraitMasks.resample(u8Array(180, 190, 200, 210), 2, 2, 1, 1)
                .contentEquals(u8Array(180))
        )
        check(
            PortraitMasks.resample(u8Array(10, 20, 30, 40, 50, 60, 70, 80, 90), 3, 3, 2, 2)
                .contentEquals(u8Array(10, 30, 70, 90))
        )

        // Blur no-op guards (r < 1, w <= 1, h <= 1) & defensive copy
        val noopSrc = u8Array(128, 200, 255, 0)
        val noopOut = PortraitMasks.blur(noopSrc, 2, 2, 0)
        check(noopOut.contentEquals(noopSrc))
        check(noopOut !== noopSrc)
        check(PortraitMasks.blur(noopSrc, 2, 2, -2).contentEquals(noopSrc))
        check(PortraitMasks.blur(u8Array(200, 100), 1, 2, 2).contentEquals(u8Array(200, 100)))
        check(PortraitMasks.blur(u8Array(200, 100), 2, 1, 2).contentEquals(u8Array(200, 100)))

        // Blur constant high-byte plane remains constant
        val const255 = ByteArray(9) { 255.toByte() }
        check(PortraitMasks.blur(const255, 3, 3, 1).contentEquals(const255))
        val const200 = ByteArray(9) { 200.toByte() }
        check(PortraitMasks.blur(const200, 3, 3, 2).contentEquals(const200))

        // Blur 2-pass impulse with edge clamping and integer truncation
        val impulse = u8Array(255, 0, 0, 0, 0, 0, 0, 0, 0)
        check(
            PortraitMasks.blur(impulse, 3, 3, 1)
                .contentEquals(u8Array(113, 56, 0, 56, 28, 0, 0, 0, 0))
        )

        // Blur with radius larger than dimensions
        check(
            PortraitMasks.blur(u8Array(200, 100, 100, 200), 2, 2, 3)
                .contentEquals(u8Array(150, 148, 148, 150))
        )

        // Size validation
        assertInvalidArgument { PortraitMasks.resample(ByteArray(3), 2, 2, 2, 2) }
        assertInvalidArgument { PortraitMasks.resample(ByteArray(5), 2, 2, 2, 2) }
        assertInvalidArgument { PortraitMasks.resample(ByteArray(0), 0, 2, 2, 2) }
        assertInvalidArgument { PortraitMasks.resample(ByteArray(0), 2, 0, 2, 2) }
        assertInvalidArgument { PortraitMasks.resample(ByteArray(4), 2, 2, 0, 2) }
        assertInvalidArgument { PortraitMasks.resample(ByteArray(4), 2, 2, 2, 0) }
        assertInvalidArgument { PortraitMasks.resample(ByteArray(4), 2, 2, 65536, 65536) }
        assertInvalidArgument { PortraitMasks.blur(ByteArray(3), 2, 2, 1) }
        assertInvalidArgument { PortraitMasks.blur(ByteArray(5), 2, 2, 1) }
        assertInvalidArgument { PortraitMasks.blur(ByteArray(0), 0, 2, 1) }
        assertInvalidArgument { PortraitMasks.blur(ByteArray(0), 2, -1, 1) }
    }

    fun testMaskLayoutCheekReferenceAndWarpSolvers() {
        // 1. 512px max-edge calculation
        check(PortraitMasks.maskSize(1000, 2000) == (256 to 512))
        check(PortraitMasks.maskSize(300, 200) == (300 to 200))

        // 2. Canonical face synthesis -> 512px RGBA8 maskA / maskB / maskC channel layout
        val face = PortraitAnalyzer.synthesizeCanonicalFace(
            midX = 0.5f,
            midY = 0.42f,
            iodNormX = 0.16f,
            aspect = 1.0f,
        )
        val mw = 256
        val mh = 256
        val personPlane = PortraitMaskPlane(
            width = 64,
            height = 64,
            bytes = ByteArray(64 * 64) { i ->
                val x = i % 64
                if (x in 16..48) 220.toByte() else 0
            },
        )
        val packed = PortraitMaskBuilder.buildMasks(
            faces = listOf(face),
            personMask = personPlane,
            biSeNetSkin = null,
            biSeNetLips = null,
            width = mw,
            height = mh,
        )
        fun ch(rgba: ByteArray, nx: Float, ny: Float, channel: Int): Int {
            val x = (nx * mw).toInt().coerceIn(0, mw - 1)
            val y = (ny * mh).toInt().coerceIn(0, mh - 1)
            return rgba[(y * mw + x) * 4 + channel].toInt() and 0xFF
        }

        // maskA: R=skin, G=darkCircles, B=smileLines, A=iris
        check(ch(packed.maskA, 0.38f, 0.50f, 0) > 120) { "Cheek skin should be active in maskA.r" }
        val leftPupil = requireNotNull(face.leftPupil)
        check(ch(packed.maskA, leftPupil.x, leftPupil.y, 0) < 20) { "Eye pupil must be excluded from maskA.r" }
        check(ch(packed.maskA, leftPupil.x, leftPupil.y, 3) > 80) { "Iris should be active in maskA.a" }
        check(ch(packed.maskA, leftPupil.x, leftPupil.y + 0.045f, 1) > 20) { "Under-eye darkCircles should be active in maskA.g" }
        check(ch(packed.maskA, 0.445f, 0.555f, 2) > 20) { "Nasolabial smileLines should be active in maskA.b" }

        // maskB: R=teeth, G=sclera, B=slimGuard, A=lips
        val mouthCenterY = 0.42f + 1.04f * 0.16f
        val lowerLipY = 0.42f + (1.04f + 0.10f) * 0.16f
        check(ch(packed.maskB, 0.5f, mouthCenterY, 0) > 20) { "Open mouth teeth should be active in maskB.r" }
        check(ch(packed.maskB, 0.5f, mouthCenterY, 3) < 80) { "Inner mouth cavity should be excluded from maskB.a" }
        check(ch(packed.maskB, 0.5f, lowerLipY, 3) > 100) { "Lower lip should be active in maskB.a" }
        check(ch(packed.maskB, 0.5f, 0.5f, 2) > 150) { "Face center should be guarded in maskB.b" }
        check(ch(packed.maskB, 0.05f, 0.05f, 2) == 0) { "Far corner outside face must be 0 in maskB.b" }

        // maskC: R=wrinkles, G=personMask, B=0, A=0
        check(ch(packed.maskC, 0.5f, 0.32f, 0) > 30) { "Forehead wrinkles should be active in maskC.r" }
        check(ch(packed.maskC, 0.5f, 0.5f, 1) > 150) { "Person mask should be active in maskC.g" }
        check(ch(packed.maskC, 0.05f, 0.5f, 1) == 0) { "Background outside personMask must be 0 in maskC.g" }
        for (i in 0 until mw * mh) {
            check(packed.maskC[i * 4 + 2].toInt() == 0 && packed.maskC[i * 4 + 3].toInt() == 0)
        }

        // 3. sampleReferenceCheekSkin gating: y in 0.18..0.88 && r > b
        ExperimentalLinearFrame(100, 100, channels = 3).use { frame ->
            for (y in 0 until 100) {
                for (x in 0 until 100) {
                    // Skin-like sRGB (0.78, 0.56, 0.44): y ≈ 0.613, r > b
                    frame.setPixel(x, y, 0.78f, 0.56f, 0.44f)
                }
            }
            val ref = PortraitMaskBuilder.sampleReferenceCheekSkin(frame, listOf(face))
            check(ref.valid == 1f)
            check(abs(ref.r - 0.78f) < 1e-4f && abs(ref.g - 0.56f) < 1e-4f && abs(ref.b - 0.44f) < 1e-4f)

            // Non-skin blue frame (r < b) should return INVALID
            for (y in 0 until 100) {
                for (x in 0 until 100) {
                    frame.setPixel(x, y, 0.2f, 0.4f, 0.8f)
                }
            }
            val invalidRef = PortraitMaskBuilder.sampleReferenceCheekSkin(frame, listOf(face))
            check(invalidRef.valid == 0f)
        }

        // 4. buildFaceWarpPoints: <= 6 faces, <= 60 points, eyeEnlarge capped <= 0.12f
        val manyFaces = List(8) { idx ->
            PortraitAnalyzer.synthesizeCanonicalFace(0.15f + (idx % 4) * 0.22f, 0.3f + (idx / 4) * 0.4f, 0.08f, 1f)
        }
        val warpConfig = PortraitConfig(
            enabled = true,
            faceSlim = 100,
            vFace = 100,
            cheekboneSlim = 100,
            eyeEnlarge = 100,
        )
        val warps = PortraitWarpSolver.buildFaceWarpPoints(manyFaces, warpConfig, 1000, 1000)
        check(warps.size == 60) { "Expected 6 faces * 10 points = 60, got ${warps.size}" }
        val eyeWarps = warps.filter { it.kind == 1 }
        check(eyeWarps.size == 12)
        check(eyeWarps.all { it.deltaX in 0f..0.12001f }) { "eyeEnlarge must be capped <= 0.12f" }

        // 5. buildBodyBones & buildLegBands + face-anchored headShrink fallback
        val body = PortraitBodyGeometry(
            nose = Point2F(0.5f, 0.18f),
            neck = Point2F(0.5f, 0.24f),
            leftShoulder = Point2F(0.38f, 0.28f),
            rightShoulder = Point2F(0.62f, 0.28f),
            leftElbow = Point2F(0.34f, 0.42f),
            rightElbow = Point2F(0.66f, 0.42f),
            leftWrist = Point2F(0.32f, 0.54f),
            rightWrist = Point2F(0.68f, 0.54f),
            root = Point2F(0.5f, 0.52f),
            leftHip = Point2F(0.42f, 0.52f),
            rightHip = Point2F(0.58f, 0.52f),
            leftKnee = Point2F(0.42f, 0.72f),
            rightKnee = Point2F(0.58f, 0.72f),
            leftAnkle = Point2F(0.42f, 0.90f),
            rightAnkle = Point2F(0.58f, 0.90f),
        )
        check(body.hasUsableSkeleton)
        val bodyConfig = PortraitConfig(
            enabled = true,
            bodySlim = 80,
            waistSlim = 70,
            legLengthen = 60,
            headShrink = 100,
            limbSlim = 50,
        )
        val bones = PortraitWarpSolver.buildBodyBones(listOf(body), listOf(face), bodyConfig, 1000, 1500)
        check(bones.size == 10) { "Expected 1 waist + 8 limbs + 1 headShrink = 10, got ${bones.size}" }
        check(bones.first { it.kind == 1 }.strength <= 0.08001f)
        val bands = PortraitWarpSolver.buildLegBands(listOf(body), bodyConfig)
        check(bands.size == 1 && bands[0].hipY == 0.52f && bands[0].ankleY == 0.90f)

        // Face-anchored headShrink when bodies empty
        val fallbackBones = PortraitWarpSolver.buildBodyBones(emptyList(), listOf(face), bodyConfig, 1000, 1500)
        check(fallbackBones.size == 1 && fallbackBones[0].kind == 1)

        // 6. PortraitGeometryKey invalidation boundaries
        val k1 = PortraitConfig().geometryKey(1080, 1440, PerspectiveConfig())
        val k2 = PortraitConfig(enabled = true, smooth = 90, acne = 75, skinTone = 30).geometryKey(1080, 1440, PerspectiveConfig())
        val k3 = PortraitConfig().geometryKey(1080, 1440, PerspectiveConfig(mode = PerspectiveMode.MANUAL, roll = 3f))
        val k4 = PortraitConfig().geometryKey(720, 960, PerspectiveConfig())
        check(k1 == k2) { "Pixel-only sliders must preserve PortraitGeometryKey" }
        check(k1 != k3 && k1 != k4) { "Perspective/size edits must change PortraitGeometryKey" }
    }
}
