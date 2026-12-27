package dev.cxo.filmpack.app.perspective

import dev.cxo.filmpack.app.ExperimentalLinearFrame
import dev.cxo.filmpack.app.NormalizedRect
import dev.cxo.filmpack.app.PerspectiveAspect
import dev.cxo.filmpack.app.PerspectiveConfig
import dev.cxo.filmpack.app.PerspectiveMode
import dev.cxo.filmpack.app.PerspectivePose
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal class UnsafeWarpException(message: String) : IllegalStateException(message)

internal data class FrameLayout(
    val homography: Mat3,
    val rotBack: Mat3,
    val rotWidth: Double,
    val rotHeight: Double,
    val aspect: Double,
    val best: Vec3,
    val A: List<Vec3>,
    val b: DoubleArray,
    val autoCrop: Boolean,
)

internal data class SolveCropResult(
    val aspect: Double?,
    val zoom: Double,
    val panX: Double,
    val panY: Double,
)

internal data class WarpPlan(
    val srcWidth: Int,
    val srcHeight: Int,
    val dstWidth: Int,
    val dstHeight: Int,
    val homography: Mat3,
    val back: Mat3,
    val sourceCropRect: NormalizedRect,
    val effectiveAspect: Double,
    val effectiveZoom: Double,
    val effectivePanX: Double,
    val effectivePanY: Double,
    val isSafeWarp: Boolean,
    val failureReason: String = "",
)

/**
 * Homography & 4-vertex LP crop-bounds solver ported verbatim from `Perspective.swift` (`Warp`).
 */
internal object CropBoundsSolver {
    private const val DEG = PI / 180.0
    const val MIN_OUTPUT_EDGE_PX = 16

    fun resolvedAspectRatio(
        aspect: PerspectiveAspect,
        rotWidth: Double,
        rotHeight: Double,
    ): Double? = when (aspect) {
        PerspectiveAspect.FREE -> null
        PerspectiveAspect.ORIGINAL -> if (rotHeight > 0.0) rotWidth / rotHeight else null
        else -> aspect.ratio?.toDouble()
    }

    fun computeLayout(
        rawWidth: Double,
        rawHeight: Double,
        pose: PerspectivePose,
        config: PerspectiveConfig,
        explicitAspectOverride: Double? = null,
    ): FrameLayout {
        val qt = config.normalizedQuarterTurns
        val width = if (qt % 2 == 1) rawHeight else rawWidth
        val height = if (qt % 2 == 1) rawWidth else rawHeight
        if (width < 2.0 || height < 2.0) {
            throw UnsafeWarpException("Source dimensions too small: ${width}x$height")
        }

        val aspect = explicitAspectOverride
            ?: resolvedAspectRatio(config.aspect, width, height)
            ?: (width / height)
        val strength = config.strength / 100.0
        val focal = pose.focalLengthPx.toDouble()

        if (strength !in 0.0..1.0 ||
            aspect !in 0.05..20.0 ||
            config.zoom.toDouble() !in 1.0..50.0 ||
            abs(config.panX) > 1.0f ||
            abs(config.panY) > 1.0f ||
            !focal.isFinite() ||
            focal <= 0.0
        ) {
            throw UnsafeWarpException(
                "Invalid warp parameters: strength=$strength aspect=$aspect zoom=${config.zoom} pan=(${config.panX},${config.panY}) focal=$focal"
            )
        }

        val (posePitch, poseYaw, poseRoll) = when (qt) {
            1 -> Triple(-pose.yawDeg.toDouble(), pose.pitchDeg.toDouble(), pose.rollDeg.toDouble())
            2 -> Triple(-pose.pitchDeg.toDouble(), -pose.yawDeg.toDouble(), pose.rollDeg.toDouble())
            3 -> Triple(pose.yawDeg.toDouble(), -pose.pitchDeg.toDouble(), pose.rollDeg.toDouble())
            else -> Triple(pose.pitchDeg.toDouble(), pose.yawDeg.toDouble(), pose.rollDeg.toDouble())
        }

        val manualPitch = if (abs(config.pitch) > 1e-4f) config.pitch.toDouble() else null
        val manualYaw = if (abs(config.yaw) > 1e-4f) config.yaw.toDouble() else null
        val manualRoll = if (abs(config.roll) > 1e-4f) config.roll.toDouble() else null

        val pitch = if (config.correctsPerspective) {
            manualPitch ?: if (config.mode == PerspectiveMode.HORIZONTAL || config.mode == PerspectiveMode.MANUAL) 0.0 else posePitch
        } else 0.0

        val yaw = if (config.correctsPerspective) {
            manualYaw ?: if (config.mode == PerspectiveMode.VERTICAL || config.mode == PerspectiveMode.MANUAL) 0.0 else poseYaw
        } else 0.0

        val roll = if (config.correctsPerspective) {
            manualRoll ?: if (config.mode == PerspectiveMode.MANUAL) 0.0 else poseRoll
        } else 0.0

        val straighten = config.straighten.toDouble()
        if (abs(pitch) > 45.0 || abs(yaw) > 45.0 || abs(roll) > 45.0 || abs(straighten) > 45.0) {
            throw UnsafeWarpException("Perspective angles out of [-45, 45] range")
        }

        val t = (if (config.mode == PerspectiveMode.MANUAL) 1.0 else strength) * DEG
        val r = Mat3.rotation(0.0, 0.0, straighten * DEG) *
            Mat3.rotation(yaw * t, pitch * t, roll * t).transpose()
        val k = Mat3.fromColumns(
            Vec3(focal, 0.0, 0.0),
            Vec3(0.0, focal, 0.0),
            Vec3((width - 1.0) / 2.0, (height - 1.0) / 2.0, 1.0),
        )
        val kInv = k.inverse(1e-12) ?: throw UnsafeWarpException("Degenerate camera intrinsics matrix")
        val m = k * r * kInv
        if (abs(m.determinant()) < 1e-8) {
            throw UnsafeWarpException("Degenerate homography determinant")
        }

        val corners = arrayOf(
            Vec3(0.0, 0.0, 1.0),
            Vec3(width - 1.0, 0.0, 1.0),
            Vec3(width - 1.0, height - 1.0, 1.0),
            Vec3(0.0, height - 1.0, 1.0),
        )
        val quad = ArrayList<Vec3>(4)
        for (p in corners) {
            val a = m * p
            if (!a.z.isFinite() || a.z <= 0.05) {
                throw UnsafeWarpException("Homography pushes corner behind camera (z=${a.z})")
            }
            quad.add(a / a.z)
        }

        // LP variables (center x, center y, half height). Each side bounds
        // the support function of the aspect-locked rectangle. Enumerate vertices.
        val A = ArrayList<Vec3>(4)
        val b = DoubleArray(4)
        for (i in 0 until 4) {
            val p = quad[i]
            val d = quad[(i + 1) % 4] - p
            A.add(Vec3(d.y, -d.x, abs(d.y) * aspect + abs(d.x)))
            b[i] = d.y * p.x - d.x * p.y
        }

        var best = Vec3.ZERO
        if (config.autoCrop) {
            val vertices = ArrayList<Vec3>(4)
            for (i in 0 until 4) {
                val j = (i + 1) % 4
                val l = (i + 2) % 4
                val mat = Mat3.fromRows(A[i], A[j], A[l])
                val inv = mat.inverse(1e-8) ?: continue
                val v = inv * Vec3(b[i], b[j], b[l])
                if (v.z > 0.0 && v.x.isFinite() && v.y.isFinite() && v.z.isFinite() &&
                    (0 until 4).all { idx -> A[idx].dot(v) <= b[idx] + 1e-6 }
                ) {
                    vertices.add(v)
                }
            }
            val largest = vertices.maxOfOrNull { it.z }
            if (largest != null) {
                val ties = vertices.filter { abs(it.z - largest) < 1e-7 }
                var sum = Vec3.ZERO
                for (tie in ties) sum += tie
                best = sum / ties.size.toDouble()
            }
        } else {
            best = Vec3(
                (width - 1.0) / 2.0,
                (height - 1.0) / 2.0,
                min(height - 1.0, (width - 1.0) / aspect) / 2.0,
            )
        }

        if (!best.z.isFinite() || best.z <= 0.0) {
            throw UnsafeWarpException("Degenerate LP crop bounds (best.z=${best.z})")
        }

        val rotBack = when (qt) {
            1 -> Mat3.fromColumns(Vec3(0.0, -1.0, 0.0), Vec3(1.0, 0.0, 0.0), Vec3(0.0, rawHeight - 1.0, 1.0))
            2 -> Mat3.fromColumns(Vec3(-1.0, 0.0, 0.0), Vec3(0.0, -1.0, 0.0), Vec3(rawWidth - 1.0, rawHeight - 1.0, 1.0))
            3 -> Mat3.fromColumns(Vec3(0.0, 1.0, 0.0), Vec3(-1.0, 0.0, 0.0), Vec3(rawWidth - 1.0, 0.0, 1.0))
            else -> Mat3.IDENTITY
        }

        return FrameLayout(
            homography = m,
            rotBack = rotBack,
            rotWidth = width,
            rotHeight = height,
            aspect = aspect,
            best = best,
            A = A,
            b = b,
            autoCrop = config.autoCrop,
        )
    }

    internal fun xPanBounds(layout: FrameLayout, half: Double, atY: Double): Pair<Double, Double> {
        if (layout.autoCrop) {
            var minX = -Double.MAX_VALUE
            var maxX = Double.MAX_VALUE
            for (i in 0 until 4) {
                val rhs = layout.b[i] - layout.A[i].z * half - layout.A[i].y * atY
                val ax = layout.A[i].x
                if (ax > 1e-8) {
                    maxX = min(maxX, rhs / ax)
                } else if (ax < -1e-8) {
                    minX = max(minX, rhs / ax)
                }
            }
            return min(minX, layout.best.x) to max(maxX, layout.best.x)
        } else {
            val halfW = half * layout.aspect
            return min(layout.best.x, halfW) to max(layout.best.x, (layout.rotWidth - 1.0) - halfW)
        }
    }

    internal fun yPanBounds(layout: FrameLayout, half: Double, atX: Double): Pair<Double, Double> {
        if (layout.autoCrop) {
            var minY = -Double.MAX_VALUE
            var maxY = Double.MAX_VALUE
            for (i in 0 until 4) {
                val rhs = layout.b[i] - layout.A[i].z * half - layout.A[i].x * atX
                val ay = layout.A[i].y
                if (ay > 1e-8) {
                    maxY = min(maxY, rhs / ay)
                } else if (ay < -1e-8) {
                    minY = max(minY, rhs / ay)
                }
            }
            return min(minY, layout.best.y) to max(maxY, layout.best.y)
        } else {
            return min(layout.best.y, half) to max(layout.best.y, (layout.rotHeight - 1.0) - half)
        }
    }

    fun resolveCenter(
        layout: FrameLayout,
        half: Double,
        panX: Double,
        panY: Double,
    ): Pair<Double, Double> {
        val (minX, maxX) = xPanBounds(layout, half, layout.best.y)
        val cx = if (panX >= 0.0) {
            layout.best.x + (maxX - layout.best.x) * panX
        } else {
            layout.best.x + (layout.best.x - minX) * panX
        }
        val (minY, maxY) = yPanBounds(layout, half, cx)
        val cy = if (panY >= 0.0) {
            layout.best.y + (maxY - layout.best.y) * panY
        } else {
            layout.best.y + (layout.best.y - minY) * panY
        }
        return cx to cy
    }

    internal fun solvePan(
        layout: FrameLayout,
        half: Double,
        targetCX: Double,
        targetCY: Double,
    ): Pair<Double, Double> {
        val (minX, maxX) = xPanBounds(layout, half, layout.best.y)
        val rawPanX = if (targetCX >= layout.best.x) {
            if (maxX - layout.best.x > 1e-6) (targetCX - layout.best.x) / (maxX - layout.best.x) else 0.0
        } else {
            if (layout.best.x - minX > 1e-6) (targetCX - layout.best.x) / (layout.best.x - minX) else 0.0
        }
        val panX = rawPanX.coerceIn(-1.0, 1.0)
        val resolvedCX = if (panX >= 0.0) {
            layout.best.x + (maxX - layout.best.x) * panX
        } else {
            layout.best.x + (layout.best.x - minX) * panX
        }
        val (minY, maxY) = yPanBounds(layout, half, resolvedCX)
        val rawPanY = if (targetCY >= layout.best.y) {
            if (maxY - layout.best.y > 1e-6) (targetCY - layout.best.y) / (maxY - layout.best.y) else 0.0
        } else {
            if (layout.best.y - minY > 1e-6) (targetCY - layout.best.y) / (layout.best.y - minY) else 0.0
        }
        val panY = rawPanY.coerceIn(-1.0, 1.0)
        return panX to panY
    }

    private fun withEffectivePose(
        sourceWidth: Double,
        sourceHeight: Double,
        pose: PerspectivePose?,
    ): PerspectivePose {
        val p = pose ?: PerspectivePose()
        return if (p.focalLengthPx > 0f && p.focalLengthPx.isFinite()) {
            p
        } else {
            p.copy(
                focalLengthPx = ProxyFrame.focalLengthForSize(
                    sourceWidth.roundToInt().coerceAtLeast(2),
                    sourceHeight.roundToInt().coerceAtLeast(2),
                ).toFloat()
            )
        }
    }

    /**
     * Exact port of `Perspective.swift` `cropBoxInUncroppedFrame`:
     * Maps a cropped `PerspectiveConfig` into a normalized `(x, y, width, height)` crop box
     * inside the uncropped (perspective-corrected & rotated) canvas `[0, 1] x [0, 1]`.
     */
    fun cropBoxInUncroppedFrame(
        sourceWidth: Double,
        sourceHeight: Double,
        pose: PerspectivePose?,
        config: PerspectiveConfig,
    ): NormalizedRect {
        val effectivePose = withEffectivePose(sourceWidth, sourceHeight, pose)
        val baseConfig = config.copy(
            aspect = PerspectiveAspect.FREE,
            zoom = 1f,
            panX = 0f,
            panY = 0f,
            cropBox = null,
        )

        val baseLayout = runCatching {
            computeLayout(sourceWidth, sourceHeight, effectivePose, baseConfig)
        }.getOrNull() ?: return NormalizedRect(0f, 0f, 1f, 1f)

        val cropLayout = runCatching {
            computeLayout(sourceWidth, sourceHeight, effectivePose, config)
        }.getOrNull() ?: return NormalizedRect(0f, 0f, 1f, 1f)

        val baseHalfH = baseLayout.best.z
        val baseHalfW = baseHalfH * baseLayout.aspect
        val baseMinX = baseLayout.best.x - baseHalfW
        val baseMinY = baseLayout.best.y - baseHalfH

        val cropHalfH = cropLayout.best.z / max(1.0, config.zoom.toDouble())
        val cropHalfW = cropHalfH * cropLayout.aspect
        val (cx, cy) = resolveCenter(cropLayout, cropHalfH, config.panX.toDouble(), config.panY.toDouble())

        val nw = min(1.0, max(0.05, cropHalfW / max(1e-6, baseHalfW)))
        val nh = min(1.0, max(0.05, cropHalfH / max(1e-6, baseHalfH)))
        val nx = min(1.0 - nw, max(0.0, ((cx - cropHalfW) - baseMinX) / max(1e-6, 2.0 * baseHalfW)))
        val ny = min(1.0 - nh, max(0.0, ((cy - cropHalfH) - baseMinY) / max(1e-6, 2.0 * baseHalfH)))
        return NormalizedRect(nx.toFloat(), ny.toFloat(), nw.toFloat(), nh.toFloat())
    }

    /**
     * Exact port of `Perspective.swift` `solveCrop`:
     * inverse solver mapping a normalized crop box back to `(aspect, zoom, panX, panY)`.
     */
    fun solveCrop(
        boxMidX: Double,
        boxMidY: Double,
        boxWidth: Double,
        boxHeight: Double,
        sourceWidth: Double,
        sourceHeight: Double,
        pose: PerspectivePose?,
        current: PerspectiveConfig,
        explicitAspect: Double?,
        isFreeAspect: Boolean,
    ): SolveCropResult {
        val bw = boxWidth.coerceIn(0.05, 1.0)
        val bh = boxHeight.coerceIn(0.05, 1.0)
        val ox = boxMidX - 0.5
        val oy = boxMidY - 0.5
        val effectivePose = withEffectivePose(sourceWidth, sourceHeight, pose)

        val oldLayout = runCatching {
            computeLayout(sourceWidth, sourceHeight, effectivePose, current)
        }.getOrNull()

        if (oldLayout != null) {
            val oldAspect = oldLayout.aspect
            val oldHalf = oldLayout.best.z / max(1.0, current.zoom.toDouble())
            val (oldCX, oldCY) = resolveCenter(oldLayout, oldHalf, current.panX.toDouble(), current.panY.toDouble())

            val targetCX = oldCX + ox * (2.0 * oldHalf * oldAspect)
            val targetCY = oldCY + oy * (2.0 * oldHalf)
            val targetHalfH = oldHalf * bh
            val boxAspect = ((bw * oldAspect) / bh).coerceIn(0.05, 20.0)
            val qt = current.normalizedQuarterTurns
            val rotW = if (qt % 2 == 1) sourceHeight else sourceWidth
            val rotH = if (qt % 2 == 1) sourceWidth else sourceHeight
            val currentAspectOpt = resolvedAspectRatio(current.aspect, rotW, rotH)

            val newAspectOpt = when {
                explicitAspect != null -> explicitAspect
                isFreeAspect -> if (abs(boxAspect - oldAspect) < 0.004) null else boxAspect
                else -> currentAspectOpt
            }

            val nextLayout = runCatching {
                computeLayout(
                    sourceWidth,
                    sourceHeight,
                    effectivePose,
                    current,
                    explicitAspectOverride = newAspectOpt,
                )
            }.getOrNull()

            if (nextLayout != null) {
                val nextZoom = (nextLayout.best.z / max(1e-6, targetHalfH)).coerceIn(1.0, 50.0)
                val newHalf = nextLayout.best.z / nextZoom
                val (panX, panY) = solvePan(nextLayout, newHalf, targetCX, targetCY)
                return SolveCropResult(newAspectOpt, nextZoom, panX, panY)
            }
        }

        val scale = min(bw, bh)
        val oldZoom = max(1.0, current.zoom.toDouble())
        val nextZoom = (oldZoom / scale).coerceIn(1.0, 50.0)
        val denom = 1.0 - 1.0 / nextZoom
        val oldSpan = 1.0 - 1.0 / oldZoom
        val panX = if (denom > 1e-6) {
            ((oldSpan * current.panX + 2.0 * ox / oldZoom) / denom).coerceIn(-1.0, 1.0)
        } else 0.0
        val panY = if (denom > 1e-6) {
            ((oldSpan * current.panY + 2.0 * oy / oldZoom) / denom).coerceIn(-1.0, 1.0)
        } else 0.0
        val qt = current.normalizedQuarterTurns
        val rotW = if (qt % 2 == 1) sourceHeight else sourceWidth
        val rotH = if (qt % 2 == 1) sourceWidth else sourceHeight
        return SolveCropResult(
            aspect = explicitAspect ?: resolvedAspectRatio(current.aspect, rotW, rotH),
            zoom = nextZoom,
            panX = panX,
            panY = panY,
        )
    }

    fun buildWarpPlan(
        srcWidth: Int,
        srcHeight: Int,
        pose: PerspectivePose?,
        config: PerspectiveConfig,
    ): WarpPlan {
        fun degenerate(reason: String): WarpPlan = WarpPlan(
            srcWidth = srcWidth,
            srcHeight = srcHeight,
            dstWidth = srcWidth,
            dstHeight = srcHeight,
            homography = Mat3.IDENTITY,
            back = Mat3.IDENTITY,
            sourceCropRect = NormalizedRect(0f, 0f, 1f, 1f),
            effectiveAspect = if (srcHeight > 0) srcWidth.toDouble() / srcHeight.toDouble() else 1.0,
            effectiveZoom = 1.0,
            effectivePanX = 0.0,
            effectivePanY = 0.0,
            isSafeWarp = false,
            failureReason = reason,
        )

        if (srcWidth < MIN_OUTPUT_EDGE_PX || srcHeight < MIN_OUTPUT_EDGE_PX) {
            return degenerate("Source image smaller than ${MIN_OUTPUT_EDGE_PX}px: ${srcWidth}x$srcHeight")
        }

        val effectivePose = withEffectivePose(srcWidth.toDouble(), srcHeight.toDouble(), pose)
        val rawW = srcWidth.toDouble()
        val rawH = srcHeight.toDouble()
        val qt = config.normalizedQuarterTurns
        val rotW = if (qt % 2 == 1) rawH else rawW
        val rotH = if (qt % 2 == 1) rawW else rawH

        var explicitAspectOverride: Double? = null
        var effectiveZoom = config.zoom.toDouble()
        var effectivePanX = config.panX.toDouble()
        var effectivePanY = config.panY.toDouble()

        val cropBox = config.cropBox
        val hasExplicitZoomPan =
            abs(config.zoom - 1f) > 1e-4f || abs(config.panX) > 1e-4f || abs(config.panY) > 1e-4f
        if (cropBox != null && !hasExplicitZoomPan) {
            val clampedBox = cropBox.clamped()
            val baseConfig = config.copy(
                aspect = PerspectiveAspect.FREE,
                zoom = 1f,
                panX = 0f,
                panY = 0f,
                cropBox = null,
            )
            val explicitAspect = resolvedAspectRatio(config.aspect, rotW, rotH)
            val solved = solveCrop(
                boxMidX = clampedBox.x + clampedBox.width * 0.5,
                boxMidY = clampedBox.y + clampedBox.height * 0.5,
                boxWidth = clampedBox.width.toDouble(),
                boxHeight = clampedBox.height.toDouble(),
                sourceWidth = rawW,
                sourceHeight = rawH,
                pose = effectivePose,
                current = baseConfig,
                explicitAspect = explicitAspect,
                isFreeAspect = config.aspect == PerspectiveAspect.FREE,
            )
            explicitAspectOverride = solved.aspect
            effectiveZoom = solved.zoom
            effectivePanX = solved.panX
            effectivePanY = solved.panY
        }

        val layout = try {
            computeLayout(
                rawWidth = rawW,
                rawHeight = rawH,
                pose = effectivePose,
                config = config.copy(
                    zoom = effectiveZoom.toFloat(),
                    panX = effectivePanX.toFloat(),
                    panY = effectivePanY.toFloat(),
                ),
                explicitAspectOverride = explicitAspectOverride,
            )
        } catch (t: Throwable) {
            return degenerate(t.message ?: t::class.java.simpleName)
        }

        val aspect = layout.aspect
        val half = layout.best.z / effectiveZoom
        if (!half.isFinite() || half <= 0.0) {
            return degenerate("Non-positive half height: $half")
        }

        val (cx, cy) = resolveCenter(layout, half, effectivePanX, effectivePanY)
        val scale = min(2.0 * half, min(layout.rotHeight - 1.0, (layout.rotWidth - 1.0) / aspect))
        if (!scale.isFinite() || scale <= 0.0) {
            return degenerate("Non-positive output scale: $scale")
        }

        val outW = max(2, (scale * aspect).roundToInt() + 1)
        val outH = max(2, scale.roundToInt() + 1)
        if (outW < MIN_OUTPUT_EDGE_PX || outH < MIN_OUTPUT_EDGE_PX) {
            return degenerate("Degenerate output dimensions ${outW}x$outH (< ${MIN_OUTPUT_EDGE_PX}px)")
        }
        val outPixels = outW.toLong() * outH.toLong()
        if (outW > 65535 || outH > 65535 ||
            outPixels > ExperimentalLinearFrame.MAX_PIXELS ||
            outPixels * 3L * 4L > Int.MAX_VALUE.toLong()
        ) {
            return degenerate("Output dimensions exceed memory bounds: ${outW}x$outH")
        }

        val hInv = layout.homography.inverse(1e-8)
            ?: return degenerate("Singular homography inverse")
        val x0 = cx - half * aspect
        val y0 = cy - half
        val outToRot = Mat3.fromColumns(
            Vec3(2.0 * half * aspect / (outW - 1).toDouble(), 0.0, 0.0),
            Vec3(0.0, 2.0 * half / (outH - 1).toDouble(), 0.0),
            Vec3(x0, y0, 1.0),
        )
        val back = layout.rotBack * hInv * outToRot
        val backDet = back.determinant()
        if (!backDet.isFinite() || abs(backDet) < 1e-8) {
            return degenerate("Degenerate inverse warp determinant: $backDet")
        }

        // Validate corners project cleanly inside source bounds when autoCrop is enabled.
        val outCorners = arrayOf(
            Vec3(0.0, 0.0, 1.0),
            Vec3((outW - 1).toDouble(), 0.0, 1.0),
            Vec3((outW - 1).toDouble(), (outH - 1).toDouble(), 1.0),
            Vec3(0.0, (outH - 1).toDouble(), 1.0),
        )
        for (corner in outCorners) {
            val u = back * corner
            if (!u.z.isFinite() || u.z <= 1e-5) {
                return degenerate("Output corner maps behind camera (z=${u.z})")
            }
            val sx = u.x / u.z
            val sy = u.y / u.z
            if (!sx.isFinite() || !sy.isFinite()) {
                return degenerate("Non-finite back-projected coordinates")
            }
            if (layout.autoCrop) {
                if (sx < -1.5 || sx > rawW + 0.5 || sy < -1.5 || sy > rawH + 0.5) {
                    return degenerate("Auto-crop corner out of source bounds: ($sx, $sy) for ${srcWidth}x$srcHeight")
                }
            }
        }

        val cropRect = cropBoxInUncroppedFrame(
            sourceWidth = rawW,
            sourceHeight = rawH,
            pose = effectivePose,
            config = config.copy(
                zoom = effectiveZoom.toFloat(),
                panX = effectivePanX.toFloat(),
                panY = effectivePanY.toFloat(),
            ),
        )

        return WarpPlan(
            srcWidth = srcWidth,
            srcHeight = srcHeight,
            dstWidth = outW,
            dstHeight = outH,
            homography = layout.homography,
            back = back,
            sourceCropRect = cropRect,
            effectiveAspect = aspect,
            effectiveZoom = effectiveZoom,
            effectivePanX = effectivePanX,
            effectivePanY = effectivePanY,
            isSafeWarp = true,
        )
    }
}
