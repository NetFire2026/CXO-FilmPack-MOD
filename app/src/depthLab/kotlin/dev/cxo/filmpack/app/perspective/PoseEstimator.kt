package dev.cxo.filmpack.app.perspective

import android.graphics.Bitmap
import dev.cxo.filmpack.app.DiagnosticCodes
import dev.cxo.filmpack.app.DiagnosticSeverity
import dev.cxo.filmpack.app.ExperimentalDiagnostic
import dev.cxo.filmpack.app.ExperimentalDiagnosticItem
import dev.cxo.filmpack.app.ExperimentalLinearFrame
import dev.cxo.filmpack.app.PerspectiveConfig
import dev.cxo.filmpack.app.PerspectiveMode
import dev.cxo.filmpack.app.PerspectivePose
import dev.cxo.filmpack.app.StageResult
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.max

/**
 * 2-line RANSAC vanishing-point pose solver ported from `Perspective.swift` (`Lines.vp`, `Lines.solve`)
 * and `EditorModel.swift` (`lockCurrentPoseToManual`).
 */
internal object PoseEstimator {
    private const val DEG = PI / 180.0
    private const val RANSAC_TRIALS = 384
    private const val MIN_CROSS_LEN = 0.025
    private const val MIN_AXIS_COMPONENT = 0.62
    private const val INLIER_TOLERANCE = 0.012

    internal fun vanishingPoint(lines: List<Vec3>, axis: Int, totalLineCount: Int = lines.size): Pair<Vec3, Double>? {
        if (lines.size < 2) return null
        var best = emptyList<Vec3>()
        var seed = 17UL
        val n = lines.size.toULong()

        fun pick(): Vec3 {
            seed = seed * 6364136223846793005UL + 1UL
            val idx = ((seed shr 32) % n).toInt()
            return lines[idx]
        }

        for (trial in 0 until RANSAC_TRIALS) {
            val a = pick()
            val b = pick()
            val d = a.cross(b)
            if (d.length() < MIN_CROSS_LEN) continue
            val v = d.normalized()
            if (abs(v[axis]) < MIN_AXIS_COMPONENT) continue
            val group = lines.filter { abs(it.dot(v)) < INLIER_TOLERANCE }
            if (group.size > best.size) {
                best = group
            }
        }

        if (best.size < 2) return null

        // Least squares in the homogeneous chart v[axis] = 1 (infinite VPs included).
        var aa = 0.0
        var ab = 0.0
        var bb = 0.0
        var ac = 0.0
        var bc = 0.0
        for (l in best) {
            val a = l[1 - axis]
            val b = l.z
            val c = l[axis]
            aa += a * a
            ab += a * b
            bb += b * b
            ac += a * c
            bc += b * c
        }
        val det = aa * bb - ab * ab
        if (det <= 1e-8) return null

        val vOther = (ab * bc - bb * ac) / det
        val vz = (ab * ac - aa * bc) / det
        val v = if (axis == 1) {
            Vec3(vOther, 1.0, vz)
        } else {
            Vec3(1.0, vOther, vz)
        }
        val confidence = best.size.toDouble() / max(4, totalLineCount).toDouble()
        return v.normalized() to confidence
    }

    fun estimatePoseFromLines(
        lines: List<Vec3>,
        fullWidth: Int,
        fullHeight: Int,
        focalLengthMm: Double = 35.0,
        recordDiagnostic: Boolean = true,
    ): StageResult<PerspectivePose> {
        val fullFocal = ProxyFrame.focalLengthForSize(fullWidth, fullHeight, focalLengthMm)
        val verticalLines = lines.filter { abs(it.x) > 0.75 }
        val horizontalLines = lines.filter { abs(it.y) > 0.75 }
        val vertical = vanishingPoint(verticalLines, axis = 1, totalLineCount = lines.size)
        val horizontal = vanishingPoint(horizontalLines, axis = 0, totalLineCount = lines.size)

        if (lines.size < 4 || (vertical == null && horizontal == null)) {
            val item = ExperimentalDiagnosticItem(
                code = DiagnosticCodes.PERSPECTIVE_LOW_LINE_CONFIDENCE,
                stage = "analysis",
                severity = DiagnosticSeverity.WARNING,
                userMessage = "未检测到足够直线特征，请切换手动校正",
                detail = "lines=${lines.size}, vertical=${vertical != null}, horizontal=${horizontal != null}",
            )
            if (recordDiagnostic) {
                ExperimentalDiagnostic.emit(item)
            }
            return StageResult(
                value = PerspectivePose(
                    pitchDeg = 0f,
                    rollDeg = 0f,
                    yawDeg = 0f,
                    focalLengthPx = fullFocal.toFloat(),
                    confidence = 0f,
                    verticalLineCount = verticalLines.size,
                    horizontalLineCount = horizontalLines.size,
                ),
                diagnostics = listOf(item),
            )
        }

        var roll = 0.0
        var pitch = 0.0
        var yawDeg = 0.0
        var confidence = 0.0

        if (vertical != null) {
            val (v, c) = vertical
            roll = atan2(-v.x, v.y)
            pitch = asin(v.z.coerceIn(-1.0, 1.0))
            confidence = c
        } else if (horizontal != null) {
            val (v, _) = horizontal
            roll = atan2(v.y, v.x)
        }

        if (horizontal != null) {
            val (v, c) = horizontal
            val a = Mat3.rotation(0.0, pitch, roll).transpose() * v
            yawDeg = atan2(-a.z, a.x) / DEG
            confidence = if (vertical == null) c else (c + confidence) / 2.0
        }

        return StageResult(
            PerspectivePose(
                pitchDeg = (pitch / DEG).toFloat(),
                rollDeg = (roll / DEG).toFloat(),
                yawDeg = yawDeg.toFloat(),
                focalLengthPx = fullFocal.toFloat(),
                confidence = confidence.toFloat(),
                verticalLineCount = verticalLines.size,
                horizontalLineCount = horizontalLines.size,
            )
        )
    }

    fun estimatePose(
        proxy: ProxyFrame,
        fullWidth: Int = proxy.width,
        fullHeight: Int = proxy.height,
        focalLengthMm: Double = 35.0,
        recordDiagnostic: Boolean = true,
    ): StageResult<PerspectivePose> {
        val lines = LineDetector.detectSegments(proxy)
        return estimatePoseFromLines(
            lines = lines,
            fullWidth = fullWidth,
            fullHeight = fullHeight,
            focalLengthMm = focalLengthMm,
            recordDiagnostic = recordDiagnostic,
        )
    }

    fun analyzeBitmap(
        bitmap: Bitmap,
        focalLengthMm: Float = 35f,
        recordDiagnostic: Boolean = true,
    ): StageResult<PerspectivePose> {
        val proxy = ProxyFrame.fromBitmap(bitmap, focalLengthMm.toDouble())
        return estimatePose(
            proxy = proxy,
            fullWidth = bitmap.width,
            fullHeight = bitmap.height,
            focalLengthMm = focalLengthMm.toDouble(),
            recordDiagnostic = recordDiagnostic,
        )
    }

    fun analyzeLinearFrame(
        frame: ExperimentalLinearFrame,
        focalLengthMm: Float = 35f,
        recordDiagnostic: Boolean = true,
    ): StageResult<PerspectivePose> {
        val proxy = ProxyFrame.fromLinearFrame(frame, focalLengthMm.toDouble())
        return estimatePose(
            proxy = proxy,
            fullWidth = frame.width,
            fullHeight = frame.height,
            focalLengthMm = focalLengthMm.toDouble(),
            recordDiagnostic = recordDiagnostic,
        )
    }

    /**
     * Exact port of `EditorModel.swift` `lockCurrentPoseToManual()`:
     * freezes effective auto/semi-auto perspective angles (scaled by `strength`) into `MANUAL` at 100% strength
     * so preview & export stay identical.
     */
    fun lockCurrentPoseToManual(
        config: PerspectiveConfig,
        pose: PerspectivePose?,
    ): PerspectiveConfig {
        if (pose == null) return config
        val s = if (config.mode == PerspectiveMode.MANUAL) 1f else config.strengthFactor
        val manualPitch = if (abs(config.pitch) > 1e-4f) config.pitch else null
        val manualRoll = if (abs(config.roll) > 1e-4f) config.roll else null
        val manualYaw = if (abs(config.yaw) > 1e-4f) config.yaw else null
        val effPitch = (if (config.mode == PerspectiveMode.HORIZONTAL) 0f else (manualPitch ?: pose.pitchDeg)) * s
        val effRoll = (manualRoll ?: pose.rollDeg) * s
        val effYaw = (if (config.mode == PerspectiveMode.VERTICAL) 0f else (manualYaw ?: pose.yawDeg)) * s
        return config.copy(
            mode = PerspectiveMode.MANUAL,
            strength = 100,
            pitch = effPitch.coerceIn(-45f, 45f),
            roll = effRoll.coerceIn(-45f, 45f),
            yaw = effYaw.coerceIn(-45f, 45f),
        )
    }
}
