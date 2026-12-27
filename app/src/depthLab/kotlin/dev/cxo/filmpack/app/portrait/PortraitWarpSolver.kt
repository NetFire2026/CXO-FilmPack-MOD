package dev.cxo.filmpack.app.portrait

import dev.cxo.filmpack.app.PortraitConfig
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Matches `PortraitWarpPoint` in `PortraitRetouch.metal` (32-byte std430 layout). */
internal data class WarpPointGpu(
    val anchorX: Float,
    val anchorY: Float,
    val deltaX: Float,
    val deltaY: Float,
    val radius: Float,
    val aspect: Float,
    val kind: Int, // 0 = directional slim, 1 = radial eye enlarge
    val pad: Float = 0f,
)

/** Matches `PortraitBodyBone` in `PortraitRetouch.metal` (32-byte std430 layout). */
internal data class BodyBoneGpu(
    val p0X: Float,
    val p0Y: Float,
    val p1X: Float,
    val p1Y: Float,
    val radius: Float,
    val strength: Float,
    val aspect: Float,
    val kind: Int, // 0 = capsule slim, 1 = head shrink
)

/** Matches `PortraitLegBand` in `PortraitRetouch.metal` (16-byte std430 layout). */
internal data class LegBandGpu(
    val hipY: Float,
    val ankleY: Float,
    val strength: Float,
    val pad: Float = 0f,
)

/** Matches `PortraitBlemishSpot` in `PortraitRetouch.metal` (16-byte std430 layout). */
internal data class BlemishSpotGpu(
    val centerX: Float,
    val centerY: Float,
    val radius: Float,
    val aspect: Float,
)

/**
 * Verbatim port of `PortraitRetouch.swift` L1553-1812 control-point & bone solvers
 * plus face-anchored `headShrink` fallback when `body_pose.onnx` is absent.
 */
internal object PortraitWarpSolver {
    const val MAX_BLEMISH_SPOTS = 64
    const val MAX_FACES_WARP = 6
    const val MAX_FACE_WARP_POINTS = 60

    fun buildBlemishSpots(
        config: PortraitConfig,
        width: Int,
        height: Int,
    ): List<BlemishSpotGpu> {
        if (config.blemishSpots.isEmpty()) return emptyList()
        val aspect = width.toFloat() / max(1, height).toFloat()
        return config.blemishSpots.asSequence().filter { it.isFinite }.take(MAX_BLEMISH_SPOTS).map { sp ->
            BlemishSpotGpu(
                centerX = sp.x.coerceIn(0f, 1f),
                centerY = sp.y.coerceIn(0f, 1f),
                radius = sp.radius.coerceIn(0.003f, 0.1f),
                aspect = aspect,
            )
        }.toList()
    }

    fun buildFaceWarpPoints(
        faces: List<PortraitFaceGeometry>,
        config: PortraitConfig,
        width: Int,
        height: Int,
    ): List<WarpPointGpu> {
        val slimS = config.faceSlimF.coerceIn(0f, 1f)
        val vFaceS = config.vFaceF.coerceIn(0f, 1f)
        val cheekS = config.cheekboneSlimF.coerceIn(0f, 1f)
        val eyeS = config.eyeEnlargeF.coerceIn(0f, 1f)
        if (slimS <= 0.001f && vFaceS <= 0.001f && cheekS <= 0.001f && eyeS <= 0.001f) {
            return emptyList()
        }
        if (faces.isEmpty()) return emptyList()

        val aspect = width.toFloat() / max(1, height).toFloat()
        val out = ArrayList<WarpPointGpu>(MAX_FACE_WARP_POINTS)

        for (face in faces.take(MAX_FACES_WARP)) {
            if (out.size >= MAX_FACE_WARP_POINTS) break
            val fw = face.bounds.width
            val fh = face.bounds.height
            val cx = face.bounds.midX
            val cy = face.bounds.midY
            val contour = face.faceContour

            fun contourPt(frac: Double, fallback: Point2F): Point2F {
                if (contour.size < 7) return fallback
                val idx = ((contour.size - 1) * frac).roundToInt().coerceIn(0, contour.size - 1)
                return contour[idx]
            }

            fun appendPair(left: Point2F, right: Point2F, target: Point2F, push: Float, rad: Float) {
                if (push <= 1e-5f || out.size + 2 > MAX_FACE_WARP_POINTS) return
                val vL = target - left
                val vR = target - right
                val lenL = vL.length()
                val lenR = vR.length()
                val dirL = if (lenL > 1e-4f) Point2F(vL.x / lenL, vL.y / lenL) else Point2F(1f, 0f)
                val dirR = if (lenR > 1e-4f) Point2F(vR.x / lenR, vR.y / lenR) else Point2F(-1f, 0f)
                out += WarpPointGpu(left.x, left.y, dirL.x * push, dirL.y * push, rad, aspect, kind = 0)
                out += WarpPointGpu(right.x, right.y, dirR.x * push, dirR.y * push, rad, aspect, kind = 0)
            }

            // 1. Cheekbone contour (upper outer face)
            if (cheekS > 0.001f) {
                val pL = contourPt(0.10, Point2F(cx - fw * 0.48f, cy - fh * 0.04f))
                val pR = contourPt(0.90, Point2F(cx + fw * 0.48f, cy - fh * 0.04f))
                appendPair(
                    left = pL,
                    right = pR,
                    target = Point2F(cx, cy - fh * 0.02f),
                    push = fw * 0.042f * cheekS,
                    rad = max(fw * aspect, fh) * 0.28f,
                )
            }

            // 2. Smooth multi-point face slimming (mid cheek + mid-lower jawline)
            if (slimS > 0.001f) {
                val pL1 = contourPt(0.19, Point2F(cx - fw * 0.44f, cy + fh * 0.12f))
                val pR1 = contourPt(0.81, Point2F(cx + fw * 0.44f, cy + fh * 0.12f))
                appendPair(
                    left = pL1,
                    right = pR1,
                    target = Point2F(cx, cy + fh * 0.10f),
                    push = fw * 0.052f * slimS,
                    rad = max(fw * aspect, fh) * 0.30f,
                )

                val pL2 = contourPt(0.29, Point2F(cx - fw * 0.36f, cy + fh * 0.26f))
                val pR2 = contourPt(0.71, Point2F(cx + fw * 0.36f, cy + fh * 0.26f))
                appendPair(
                    left = pL2,
                    right = pR2,
                    target = Point2F(cx, cy + fh * 0.22f),
                    push = fw * 0.046f * slimS,
                    rad = max(fw * aspect, fh) * 0.28f,
                )
            }

            // 3. Lower jaw angle / V-face taper toward chin
            if (vFaceS > 0.001f) {
                val pL = contourPt(0.36, Point2F(cx - fw * 0.26f, cy + fh * 0.36f))
                val pR = contourPt(0.64, Point2F(cx + fw * 0.26f, cy + fh * 0.36f))
                appendPair(
                    left = pL,
                    right = pR,
                    target = Point2F(cx, cy + fh * 0.34f),
                    push = fw * 0.048f * vFaceS,
                    rad = max(fw * aspect, fh) * 0.26f,
                )
            }

            // 4. Natural eye enlargement (strictly capped <= 0.12 to prevent uncanny distortion)
            if (eyeS > 0.001f) {
                val strength = min(0.12f, eyeS * 0.12f)
                val pairs = listOf(face.leftEye to face.leftPupil, face.rightEye to face.rightPupil)
                for ((eye, pupil) in pairs) {
                    if (eye.size < 3 || out.size >= MAX_FACE_WARP_POINTS) continue
                    val minX = eye.minOf { it.x }
                    val maxX = eye.maxOf { it.x }
                    val ew = max(fw * 0.14f, maxX - minX)
                    val center = pupil ?: Point2F(
                        x = eye.map { it.x }.average().toFloat(),
                        y = eye.map { it.y }.average().toFloat(),
                    )
                    val rad = ew * aspect * 1.15f
                    out += WarpPointGpu(
                        anchorX = center.x,
                        anchorY = center.y,
                        deltaX = strength,
                        deltaY = 0f,
                        radius = rad,
                        aspect = aspect,
                        kind = 1,
                    )
                }
            }
        }
        return out
    }

    fun buildBodyBones(
        bodies: List<PortraitBodyGeometry>,
        faces: List<PortraitFaceGeometry>,
        config: PortraitConfig,
        width: Int,
        height: Int,
    ): List<BodyBoneGpu> {
        val bodyS = config.bodySlimF.coerceIn(0f, 1f)
        val effWaist = (config.waistSlimF + bodyS * 0.85f).coerceIn(0f, 1f)
        val effLimb = (config.limbSlimF + bodyS * 0.70f).coerceIn(0f, 1f)
        val effHead = config.headShrinkF.coerceIn(0f, 1f)
        if (effWaist <= 0.001f && effLimb <= 0.001f && effHead <= 0.001f) return emptyList()

        val aspect = width.toFloat() / max(1, height).toFloat()
        val out = ArrayList<BodyBoneGpu>()

        if (bodies.isEmpty()) {
            // Tier 2 safe fallback: face-anchored headShrink works even without body_pose.onnx.
            if (effHead > 0.001f && faces.isNotEmpty()) {
                for (face in faces.take(4)) {
                    val headCenter = Point2F(face.bounds.midX, face.bounds.midY)
                    val neckAnchor = Point2F(face.bounds.midX, min(1f, face.bounds.midY + face.bounds.height * 0.62f))
                    val headRadius = max(face.bounds.width * aspect, face.bounds.height) * 0.95f
                    out += BodyBoneGpu(
                        p0X = headCenter.x,
                        p0Y = headCenter.y,
                        p1X = neckAnchor.x,
                        p1Y = neckAnchor.y,
                        radius = headRadius,
                        strength = min(0.08f, effHead * 0.08f),
                        aspect = aspect,
                        kind = 1,
                    )
                }
            }
            return out
        }

        for (body in bodies.take(4)) {
            val shoulderMid: Point2F? = when {
                body.leftShoulder != null && body.rightShoulder != null ->
                    Point2F(
                        (body.leftShoulder.x + body.rightShoulder.x) * 0.5f,
                        (body.leftShoulder.y + body.rightShoulder.y) * 0.5f,
                    )
                else -> body.neck ?: body.leftShoulder ?: body.rightShoulder
            }
            val hipMid: Point2F? = when {
                body.leftHip != null && body.rightHip != null ->
                    Point2F(
                        (body.leftHip.x + body.rightHip.x) * 0.5f,
                        (body.leftHip.y + body.rightHip.y) * 0.5f,
                    )
                else -> body.root ?: body.leftHip ?: body.rightHip
            }

            val shoulderSpan: Float = when {
                body.leftShoulder != null && body.rightShoulder != null -> {
                    val dx = (body.leftShoulder.x - body.rightShoulder.x) * aspect
                    val dy = body.leftShoulder.y - body.rightShoulder.y
                    max(0.06f, sqrt(dx * dx + dy * dy))
                }
                shoulderMid != null && hipMid != null -> {
                    val dx = (hipMid.x - shoulderMid.x) * aspect
                    val dy = hipMid.y - shoulderMid.y
                    max(0.06f, sqrt(dx * dx + dy * dy) * 0.65f)
                }
                else -> 0.14f
            }

            // 1. Waist Slimming: 40% - 78% segment along shoulderMid -> hipMid
            if (effWaist > 0.001f && shoulderMid != null && hipMid != null) {
                val p0 = shoulderMid + (hipMid - shoulderMid) * 0.40f
                val p1 = shoulderMid + (hipMid - shoulderMid) * 0.78f
                out += BodyBoneGpu(
                    p0X = p0.x,
                    p0Y = p0.y,
                    p1X = p1.x,
                    p1Y = p1.y,
                    radius = shoulderSpan * 0.72f,
                    strength = effWaist * 0.16f,
                    aspect = aspect,
                    kind = 0,
                )
            }

            // 2. Limb Slimming: upper arms, forearms, thighs, calves
            if (effLimb > 0.001f) {
                val armRadius = shoulderSpan * 0.30f
                val thighRadius = shoulderSpan * 0.38f
                val calfRadius = shoulderSpan * 0.30f
                val armStr = effLimb * 0.13f
                val legStr = effLimb * 0.14f

                fun addLimb(a: Point2F?, b: Point2F?, r: Float, s: Float) {
                    if (a != null && b != null) {
                        out += BodyBoneGpu(a.x, a.y, b.x, b.y, r, s, aspect, kind = 0)
                    }
                }
                addLimb(body.leftShoulder, body.leftElbow, armRadius, armStr)
                addLimb(body.rightShoulder, body.rightElbow, armRadius, armStr)
                addLimb(body.leftElbow, body.leftWrist, armRadius * 0.82f, armStr * 0.85f)
                addLimb(body.rightElbow, body.rightWrist, armRadius * 0.82f, armStr * 0.85f)
                addLimb(body.leftHip, body.leftKnee, thighRadius, legStr)
                addLimb(body.rightHip, body.rightKnee, thighRadius, legStr)
                addLimb(body.leftKnee, body.leftAnkle, calfRadius, legStr * 0.90f)
                addLimb(body.rightKnee, body.rightAnkle, calfRadius, legStr * 0.90f)
            }

            // 3. Natural Head Shrink anchored at neck (capped <= 8%)
            if (effHead > 0.001f && body.neck != null) {
                val neck = body.neck
                val matchingFace = faces.minByOrNull { f ->
                    val dx = f.bounds.midX - neck.x
                    val dy = f.bounds.midY - neck.y
                    dx * dx + dy * dy
                }
                val headCenter: Point2F
                val headRadius: Float
                if (matchingFace != null) {
                    headCenter = Point2F(matchingFace.bounds.midX, matchingFace.bounds.midY)
                    headRadius = max(matchingFace.bounds.width * aspect, matchingFace.bounds.height) * 0.95f
                } else if (body.nose != null) {
                    headCenter = body.nose
                    headRadius = shoulderSpan * 0.65f
                } else {
                    headCenter = Point2F(neck.x, max(0f, neck.y - shoulderSpan * 0.42f))
                    headRadius = shoulderSpan * 0.62f
                }
                out += BodyBoneGpu(
                    p0X = headCenter.x,
                    p0Y = headCenter.y,
                    p1X = neck.x,
                    p1Y = neck.y,
                    radius = headRadius,
                    strength = min(0.08f, effHead * 0.08f),
                    aspect = aspect,
                    kind = 1,
                )
            }
        }
        return out
    }

    fun buildLegBands(
        bodies: List<PortraitBodyGeometry>,
        config: PortraitConfig,
    ): List<LegBandGpu> {
        val legS = config.legLengthenF.coerceIn(0f, 1f)
        if (legS <= 0.001f) return emptyList()

        for (body in bodies) {
            val hipY: Float? = when {
                body.leftHip != null && body.rightHip != null -> (body.leftHip.y + body.rightHip.y) * 0.5f
                else -> body.root?.y ?: body.leftHip?.y ?: body.rightHip?.y
            }
            val ankleY: Float? = when {
                body.leftAnkle != null && body.rightAnkle != null -> max(body.leftAnkle.y, body.rightAnkle.y)
                body.leftAnkle != null -> body.leftAnkle.y
                body.rightAnkle != null -> body.rightAnkle.y
                body.leftKnee != null || body.rightKnee != null -> 0.98f
                else -> null
            }
            if (hipY != null && ankleY != null && (ankleY - hipY) > 0.08f) {
                return listOf(
                    LegBandGpu(
                        hipY = min(0.92f, max(0.05f, hipY)),
                        ankleY = min(0.99f, ankleY),
                        strength = legS,
                    )
                )
            }
        }
        return emptyList()
    }
}
