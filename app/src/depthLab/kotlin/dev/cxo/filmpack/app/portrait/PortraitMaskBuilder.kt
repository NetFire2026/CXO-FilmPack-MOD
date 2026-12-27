package dev.cxo.filmpack.app.portrait

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import dev.cxo.filmpack.app.ExperimentalLinearFrame
import dev.cxo.filmpack.app.PortraitMaskPlane
import dev.cxo.filmpack.app.PortraitMasks
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Packed RGBA8 portrait masks at compact resolution (<= 512px max edge) matching iOS `PortraitRetouch.swift`
 * L1094-1097 & L1469-1488:
 * - `maskA`: R = skin, G = darkCircles, B = smileLines, A = eyeIris
 * - `maskB`: R = teeth, G = sclera, B = slimGuard, A = lips
 * - `maskC`: R = wrinkles, G = personMask, B = 0, A = 0
 */
internal data class PackedPortraitMasks(
    val width: Int,
    val height: Int,
    val maskA: ByteArray,
    val maskB: ByteArray,
    val maskC: ByteArray,
)

internal data class RefSkinChroma(
    val r: Float,
    val g: Float,
    val b: Float,
    val valid: Float,
) {
    companion object {
        val INVALID = RefSkinChroma(0f, 0f, 0f, 0f)
    }
}

internal object PortraitMaskBuilder {

    // At most one 512px RGBA triplet (~3 MiB). Analysis identity changes
    // when the source, geometry, inference quality or model output changes.
    private class Entry(val analysis: PortraitFaceAnalysis, val masks: PackedPortraitMasks)
    @Volatile private var lastEntry: Entry? = null

    fun clearCache() {
        lastEntry = null
    }

    fun buildMasks(
        analysis: PortraitFaceAnalysis,
        width: Int,
        height: Int,
    ): PackedPortraitMasks {
        val hit = lastEntry
        if (hit != null && hit.analysis === analysis &&
            hit.masks.width == width && hit.masks.height == height
        ) return hit.masks
        val masks = buildMasks(
            faces = analysis.faces,
            personMask = analysis.personMask,
            biSeNetSkin = analysis.biSeNetSkinMask,
            biSeNetLips = analysis.biSeNetLipMask,
            width = width,
            height = height,
        )
        if (max(width, height) <= 512) lastEntry = Entry(analysis, masks)
        return masks
    }

    fun buildMasks(
        faces: List<PortraitFaceGeometry>,
        personMask: PortraitMaskPlane?,
        biSeNetSkin: PortraitMaskPlane?,
        biSeNetLips: PortraitMaskPlane?,
        width: Int,
        height: Int,
    ): PackedPortraitMasks {
        require(width > 0 && height > 0) { "Mask dimensions must be positive: ${width}x$height" }
        val count = width * height
        var skin = ByteArray(count)
        var darkCircles = ByteArray(count)
        var smileLines = ByteArray(count)
        var iris = ByteArray(count)
        var teeth = ByteArray(count)
        val sclera = ByteArray(count)
        var slimGuard = ByteArray(count)
        var lips = ByteArray(count)
        var wrinkles = ByteArray(count)
        var person = ByteArray(count)

        val avgFaceW = if (faces.isEmpty()) {
            width * 0.2f
        } else {
            faces.map { it.bounds.width * width }.average().toFloat()
        }
        val skinBlur = max(2, min(14, (avgFaceW * 0.045f).roundToInt()))

        // Hard protection cut on eyes/lips so feathering never bleeds blur onto eyelashes or lip borders.
        val featureProtect = renderGray(width, height) { canvas, paint ->
            paint.color = Color.WHITE
            paint.strokeJoin = Paint.Join.ROUND
            paint.strokeCap = Paint.Cap.ROUND
            for (face in faces) {
                val fw = face.bounds.width * width
                for (eye in listOf(face.leftEye, face.rightEye)) {
                    if (eye.size < 3) continue
                    val path = polygonPath(eye, width, height, close = true)
                    paint.style = Paint.Style.FILL
                    canvas.drawPath(path, paint)
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = max(1.5f, fw * 0.024f)
                    canvas.drawPath(path, paint)
                }
                if (face.outerLips.size >= 3) {
                    val path = polygonPath(face.outerLips, width, height, close = true)
                    paint.style = Paint.Style.FILL
                    canvas.drawPath(path, paint)
                }
            }
        }
        val protectBlur = PortraitMasks.blur(featureProtect, width, height, max(1, skinBlur / 3))

        // 1. Skin mask: prefer BiSeNet 19-class semantic parsing when available; else polygon + soft neck extension.
        if (biSeNetSkin != null) {
            skin = PortraitMasks.resample(biSeNetSkin, width, height)
        } else if (faces.isNotEmpty()) {
            val rawSkin = renderGray(width, height) { canvas, paint ->
                paint.strokeJoin = Paint.Join.ROUND
                paint.strokeCap = Paint.Cap.ROUND
                for (face in faces) {
                    val fw = face.bounds.width * width
                    val fh = face.bounds.height * height
                    paint.color = Color.WHITE
                    paint.style = Paint.Style.FILL

                    if (face.faceContour.size >= 5) {
                        val pts = toCanvasPoints(face.faceContour, width, height).toMutableList()
                        val first = pts.first()
                        val last = pts.last()
                        val foreheadY = max(0f, face.bounds.minY * height - fh * 0.14f)
                        val midX = (first.first + last.first) * 0.5f
                        val leftTop = (last.first + (first.first - last.first) * 0.18f) to (foreheadY + fh * 0.04f)
                        val topMid = midX to foreheadY
                        val rightTop = (last.first + (first.first - last.first) * 0.82f) to (foreheadY + fh * 0.04f)
                        pts += leftTop
                        pts += topMid
                        pts += rightTop
                        canvas.drawPath(pointsToPath(pts, close = true), paint)
                    } else {
                        val rect = RectF(
                            face.bounds.minX * width,
                            face.bounds.minY * height - fh * 0.10f,
                            face.bounds.minX * width + fw,
                            face.bounds.minY * height - fh * 0.10f + fh * 1.08f,
                        )
                        canvas.drawOval(rect, paint)
                    }

                    // Soft downward neck extension below chin so face-to-neck retouching transitions naturally.
                    val neckRect = RectF(
                        face.bounds.midX * width - fw * 0.28f,
                        face.bounds.maxY * height - fh * 0.08f,
                        face.bounds.midX * width + fw * 0.28f,
                        face.bounds.maxY * height - fh * 0.08f + fh * 0.42f,
                    )
                    val neckGray = (0.72f * 255f).roundToInt()
                    paint.color = Color.rgb(neckGray, neckGray, neckGray)
                    canvas.drawOval(neckRect, paint)

                    // Strict exclusion: eyes (expanded for eyelashes), eyebrows, lips, nostrils.
                    paint.color = Color.BLACK
                    val eyeStroke = max(2.0f, fw * 0.048f)
                    for (eye in listOf(face.leftEye, face.rightEye)) {
                        if (eye.size < 3) continue
                        val path = polygonPath(eye, width, height, close = true)
                        paint.style = Paint.Style.FILL
                        canvas.drawPath(path, paint)
                        paint.style = Paint.Style.STROKE
                        paint.strokeWidth = eyeStroke
                        canvas.drawPath(path, paint)
                    }

                    val browStroke = max(2.0f, fw * 0.055f)
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = browStroke
                    for (brow in listOf(face.leftEyebrow, face.rightEyebrow)) {
                        if (brow.size < 2) continue
                        canvas.drawPath(polygonPath(brow, width, height, close = false), paint)
                    }

                    if (face.outerLips.size >= 3) {
                        val path = polygonPath(face.outerLips, width, height, close = true)
                        paint.style = Paint.Style.FILL
                        canvas.drawPath(path, paint)
                        paint.style = Paint.Style.STROKE
                        paint.strokeWidth = max(1.5f, fw * 0.028f)
                        canvas.drawPath(path, paint)
                    }

                    if (face.nose.size >= 3) {
                        paint.style = Paint.Style.STROKE
                        paint.strokeWidth = max(1.5f, fw * 0.03f)
                        canvas.drawPath(polygonPath(face.nose, width, height, close = false), paint)
                    }
                }
            }
            skin = PortraitMasks.blur(rawSkin, width, height, skinBlur)
        }

        for (i in 0 until count) {
            val keep = 255 - (protectBlur[i].toInt() and 0xFF)
            val s = skin[i].toInt() and 0xFF
            skin[i] = ((s * keep) / 255).toByte()
        }

        if (faces.isNotEmpty()) {
            // 2. Under-eye dark circle tear-trough feathered bands (leaves immediate under-lash ridge intact).
            val rawDark = renderGray(width, height) { canvas, paint ->
                paint.color = Color.WHITE
                paint.style = Paint.Style.STROKE
                paint.strokeCap = Paint.Cap.ROUND
                for (face in faces) {
                    for (eye in listOf(face.leftEye, face.rightEye)) {
                        if (eye.size < 4) continue
                        val pts = toCanvasPoints(eye, width, height)
                        val minX = pts.minOf { it.first }
                        val maxX = pts.maxOf { it.first }
                        val minY = pts.minOf { it.second }
                        val maxY = pts.maxOf { it.second }
                        val ew = max(4f, maxX - minX)
                        val eh = max(3f, maxY - minY)
                        val drop = eh * 0.72f + ew * 0.14f
                        val p0x = minX + ew * 0.08f
                        val p0y = maxY + drop * 0.62f
                        val p1x = (minX + maxX) * 0.5f
                        val p1y = maxY + drop
                        val p2x = maxX - ew * 0.08f
                        val p2y = maxY + drop * 0.58f
                        val path = Path().apply {
                            moveTo(p0x, p0y)
                            quadTo(p1x, p1y, p2x, p2y)
                        }
                        paint.strokeWidth = max(2.0f, ew * 0.24f)
                        canvas.drawPath(path, paint)
                    }
                }
            }
            darkCircles = PortraitMasks.blur(
                rawDark,
                width,
                height,
                max(2, min(12, (avgFaceW * 0.042f).roundToInt())),
            )
            for (i in 0 until count) {
                val keep = 255 - (protectBlur[i].toInt() and 0xFF)
                val d = darkCircles[i].toInt() and 0xFF
                darkCircles[i] = ((d * keep) / 255).toByte()
            }

            // 3. Nasolabial smile line capsules.
            val rawSmile = renderGray(width, height) { canvas, paint ->
                paint.color = Color.WHITE
                paint.style = Paint.Style.STROKE
                paint.strokeCap = Paint.Cap.ROUND
                for (face in faces) {
                    if (face.nose.isEmpty() || face.outerLips.size < 4) continue
                    val fw = face.bounds.width * width
                    val nosePts = toCanvasPoints(face.nose, width, height)
                    val lipPts = toCanvasPoints(face.outerLips, width, height)
                    val noseL = nosePts.minByOrNull { it.first } ?: continue
                    val noseR = nosePts.maxByOrNull { it.first } ?: continue
                    val lipL = lipPts.minByOrNull { it.first } ?: continue
                    val lipR = lipPts.maxByOrNull { it.first } ?: continue
                    paint.strokeWidth = max(2.0f, fw * 0.055f)
                    canvas.drawLine(
                        noseL.first - fw * 0.025f,
                        noseL.second + fw * 0.01f,
                        lipL.first - fw * 0.035f,
                        lipL.second + fw * 0.02f,
                        paint,
                    )
                    canvas.drawLine(
                        noseR.first + fw * 0.025f,
                        noseR.second + fw * 0.01f,
                        lipR.first + fw * 0.035f,
                        lipR.second + fw * 0.02f,
                        paint,
                    )
                }
            }
            smileLines = PortraitMasks.blur(
                rawSmile,
                width,
                height,
                max(2, min(10, (avgFaceW * 0.035f).roundToInt())),
            )
            for (i in 0 until count) {
                val keep = 255 - (protectBlur[i].toInt() and 0xFF)
                val sm = smileLines[i].toInt() and 0xFF
                smileLines[i] = ((sm * keep) / 255).toByte()
            }

            // 4. Eye iris & sclera masks.
            val rawIris = renderGray(width, height) { canvas, paint ->
                paint.color = Color.WHITE
                paint.style = Paint.Style.FILL
                for (face in faces) {
                    val pairs = listOf(face.leftEye to face.leftPupil, face.rightEye to face.rightPupil)
                    for ((eye, pupil) in pairs) {
                        if (eye.size < 3) continue
                        val pts = toCanvasPoints(eye, width, height)
                        val minX = pts.minOf { it.first }
                        val maxX = pts.maxOf { it.first }
                        val ew = max(3f, maxX - minX)
                        val cx: Float
                        val cy: Float
                        if (pupil != null) {
                            cx = pupil.x * width
                            cy = pupil.y * height
                        } else {
                            cx = pts.map { it.first }.average().toFloat()
                            cy = pts.map { it.second }.average().toFloat()
                        }
                        canvas.save()
                        canvas.clipPath(pointsToPath(pts, close = true))
                        val r = ew * 0.27f
                        canvas.drawOval(RectF(cx - r, cy - r, cx + r, cy + r), paint)
                        canvas.restore()
                    }
                }
            }
            iris = PortraitMasks.blur(rawIris, width, height, 1)

            val rawEyeFill = renderGray(width, height) { canvas, paint ->
                paint.color = Color.WHITE
                paint.style = Paint.Style.FILL
                for (face in faces) {
                    for (eye in listOf(face.leftEye, face.rightEye)) {
                        if (eye.size < 3) continue
                        canvas.drawPath(polygonPath(eye, width, height, close = true), paint)
                    }
                }
            }
            val eyeFillSoft = PortraitMasks.blur(rawEyeFill, width, height, 1)
            for (i in 0 until count) {
                val fillV = eyeFillSoft[i].toInt() and 0xFF
                val irisV = iris[i].toInt() and 0xFF
                sclera[i] = max(0, fillV - irisV).toByte()
            }

            // 5. Open-mouth teeth region & lip tint region.
            val rawTeeth = renderGray(width, height) { canvas, paint ->
                paint.color = Color.WHITE
                paint.style = Paint.Style.FILL
                for (face in faces) {
                    if (face.innerLips.size < 4) continue
                    val pts = toCanvasPoints(face.innerLips, width, height)
                    val minY = pts.minOf { it.second }
                    val maxY = pts.maxOf { it.second }
                    val fh = face.bounds.height * height
                    if ((maxY - minY) > max(2.0f, fh * 0.03f)) {
                        canvas.drawPath(pointsToPath(pts, close = true), paint)
                    }
                }
            }
            teeth = PortraitMasks.blur(rawTeeth, width, height, 1)

            if (biSeNetLips != null) {
                lips = PortraitMasks.resample(biSeNetLips, width, height)
            } else {
                val rawLips = renderGray(width, height) { canvas, paint ->
                    paint.style = Paint.Style.FILL
                    for (face in faces) {
                        if (face.outerLips.size < 3) continue
                        paint.color = Color.WHITE
                        canvas.drawPath(polygonPath(face.outerLips, width, height, close = true), paint)
                        if (face.innerLips.size >= 3) {
                            paint.color = Color.BLACK
                            canvas.drawPath(polygonPath(face.innerLips, width, height, close = true), paint)
                        }
                    }
                }
                lips = PortraitMasks.blur(rawLips, width, height, 1)
            }

            // 6. Forehead + crow's feet wrinkle mask.
            val rawWrinkles = renderGray(width, height) { canvas, paint ->
                paint.color = Color.WHITE
                paint.style = Paint.Style.FILL
                paint.strokeCap = Paint.Cap.ROUND
                for (face in faces) {
                    val fw = face.bounds.width * width
                    val fh = face.bounds.height * height
                    val brows = toCanvasPoints(face.leftEyebrow + face.rightEyebrow, width, height)
                    val browTop = brows.minOfOrNull { it.second } ?: (face.bounds.minY * height + fh * 0.18f)
                    val fy = max(0f, browTop - fh * 0.24f)
                    val foreheadBand = RectF(
                        face.bounds.minX * width + fw * 0.14f,
                        fy,
                        face.bounds.minX * width + fw * 0.86f,
                        fy + fh * 0.20f,
                    )
                    canvas.drawOval(foreheadBand, paint)

                    if (face.leftEye.size >= 3) {
                        val pts = toCanvasPoints(face.leftEye, width, height)
                        val outer = pts.minByOrNull { it.first }
                        if (outer != null) {
                            val r = max(3.0f, fw * 0.085f)
                            canvas.drawOval(
                                RectF(outer.first - r * 1.4f, outer.second - r * 0.75f, outer.first, outer.second + r * 0.75f),
                                paint,
                            )
                        }
                    }
                    if (face.rightEye.size >= 3) {
                        val pts = toCanvasPoints(face.rightEye, width, height)
                        val outer = pts.maxByOrNull { it.first }
                        if (outer != null) {
                            val r = max(3.0f, fw * 0.085f)
                            canvas.drawOval(
                                RectF(outer.first, outer.second - r * 0.75f, outer.first + r * 1.4f, outer.second + r * 0.75f),
                                paint,
                            )
                        }
                    }
                }
            }
            wrinkles = PortraitMasks.blur(
                rawWrinkles,
                width,
                height,
                max(2, min(10, (avgFaceW * 0.035f).roundToInt())),
            )
            for (i in 0 until count) {
                val wVal = wrinkles[i].toInt() and 0xFF
                val sVal = skin[i].toInt() and 0xFF
                wrinkles[i] = ((wVal * sVal) / 255).toByte()
            }

            // 7. Cheek/jaw interior slim guard (prevents background straight lines outside the face from bending).
            val rawSlim = renderGray(width, height) { canvas, paint ->
                paint.color = Color.WHITE
                paint.style = Paint.Style.FILL
                for (face in faces) {
                    if (face.faceContour.size >= 5) {
                        canvas.drawPath(polygonPath(face.faceContour, width, height, close = true), paint)
                    } else {
                        canvas.drawOval(
                            RectF(
                                face.bounds.minX * width,
                                face.bounds.minY * height,
                                face.bounds.maxX * width,
                                face.bounds.maxY * height,
                            ),
                            paint,
                        )
                    }
                }
            }
            slimGuard = PortraitMasks.blur(
                rawSlim,
                width,
                height,
                max(3, min(14, (avgFaceW * 0.05f).roundToInt())),
            )
        }

        // 8. Person segmentation mask (for Pass 4 body slimming background anti-warp protection).
        if (personMask != null) {
            person = PortraitMasks.resample(personMask, width, height)
        }

        val zeros = ByteArray(count)
        val maskA = PortraitMasks.packRgba(width, height, skin, darkCircles, smileLines, iris)
        val maskB = PortraitMasks.packRgba(width, height, teeth, sclera, slimGuard, lips)
        val maskC = PortraitMasks.packRgba(width, height, wrinkles, person, zeros, zeros)
        return PackedPortraitMasks(width, height, maskA, maskB, maskC)
    }

    /**
     * Exact port of iOS `PortraitRetouch.swift` L1057-1090 `sampleReferenceCheekSkin`:
     * computes sRGB `[0, 1]` mean RGB across 3 facial cheek/forehead regions gating `y in 0.18..0.88 && r > b`.
     */
    fun sampleReferenceCheekSkin(
        frame: ExperimentalLinearFrame,
        faces: List<PortraitFaceGeometry>,
    ): RefSkinChroma {
        if (faces.isEmpty()) return RefSkinChroma.INVALID
        val w = frame.width
        val h = frame.height
        val pxBuf = FloatArray(frame.channels)
        var accR = 0.0
        var accG = 0.0
        var accB = 0.0
        var count = 0

        for (face in faces.take(4)) {
            val cx = face.bounds.midX
            val cy = face.bounds.midY
            val fw = face.bounds.width
            val fh = face.bounds.height
            val samplePoints = listOf(
                Point2F(cx - fw * 0.24f, cy + fh * 0.06f),
                Point2F(cx + fw * 0.24f, cy + fh * 0.06f),
                Point2F(cx, cy - fh * 0.28f),
            )
            for (pt in samplePoints) {
                val px = min(w - 1, max(0, (pt.x * w).toInt()))
                val py = min(h - 1, max(0, (pt.y * h).toInt()))
                for (dy in -2..2) {
                    val sy = min(h - 1, max(0, py + dy * 2))
                    for (dx in -2..2) {
                        val sx = min(w - 1, max(0, px + dx * 2))
                        frame.getPixel(sx, sy, pxBuf)
                        val r = pxBuf[0]
                        val g = if (frame.channels > 1) pxBuf[1] else r
                        val b = if (frame.channels > 2) pxBuf[2] else r
                        val y = 0.299f * r + 0.587f * g + 0.114f * b
                        if (y > 0.18f && y < 0.88f && r > b) {
                            accR += r
                            accG += g
                            accB += b
                            count++
                        }
                    }
                }
            }
        }
        if (count < 4) return RefSkinChroma.INVALID
        return RefSkinChroma(
            r = (accR / count).toFloat(),
            g = (accG / count).toFloat(),
            b = (accB / count).toFloat(),
            valid = 1f,
        )
    }

    fun sampleReferenceCheekSkin(
        bitmap: Bitmap,
        faces: List<PortraitFaceGeometry>,
    ): RefSkinChroma {
        if (faces.isEmpty()) return RefSkinChroma.INVALID
        val w = bitmap.width
        val h = bitmap.height
        var accR = 0.0
        var accG = 0.0
        var accB = 0.0
        var count = 0

        for (face in faces.take(4)) {
            val cx = face.bounds.midX
            val cy = face.bounds.midY
            val fw = face.bounds.width
            val fh = face.bounds.height
            val samplePoints = listOf(
                Point2F(cx - fw * 0.24f, cy + fh * 0.06f),
                Point2F(cx + fw * 0.24f, cy + fh * 0.06f),
                Point2F(cx, cy - fh * 0.28f),
            )
            for (pt in samplePoints) {
                val px = min(w - 1, max(0, (pt.x * w).toInt()))
                val py = min(h - 1, max(0, (pt.y * h).toInt()))
                for (dy in -2..2) {
                    val sy = min(h - 1, max(0, py + dy * 2))
                    for (dx in -2..2) {
                        val sx = min(w - 1, max(0, px + dx * 2))
                        val argb = bitmap.getPixel(sx, sy)
                        val r = ((argb ushr 16) and 0xFF) / 255f
                        val g = ((argb ushr 8) and 0xFF) / 255f
                        val b = (argb and 0xFF) / 255f
                        val y = 0.299f * r + 0.587f * g + 0.114f * b
                        if (y > 0.18f && y < 0.88f && r > b) {
                            accR += r
                            accG += g
                            accB += b
                            count++
                        }
                    }
                }
            }
        }
        if (count < 4) return RefSkinChroma.INVALID
        return RefSkinChroma(
            r = (accR / count).toFloat(),
            g = (accG / count).toFloat(),
            b = (accB / count).toFloat(),
            valid = 1f,
        )
    }

    private inline fun renderGray(
        w: Int,
        h: Int,
        draw: (Canvas, Paint) -> Unit,
    ): ByteArray {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            bmp.eraseColor(Color.BLACK)
            val canvas = Canvas(bmp)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            draw(canvas, paint)
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            return ByteArray(w * h) { i -> ((pixels[i] ushr 16) and 0xFF).toByte() }
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    private fun toCanvasPoints(pts: List<Point2F>, w: Int, h: Int): List<Pair<Float, Float>> =
        pts.map { (it.x * w) to (it.y * h) }

    private fun polygonPath(pts: List<Point2F>, w: Int, h: Int, close: Boolean): Path =
        pointsToPath(toCanvasPoints(pts, w, h), close)

    private fun pointsToPath(pts: List<Pair<Float, Float>>, close: Boolean): Path = Path().apply {
        if (pts.size < 2) return@apply
        moveTo(pts[0].first, pts[0].second)
        for (i in 1 until pts.size) {
            lineTo(pts[i].first, pts[i].second)
        }
        if (close) close()
    }
}
