package dev.cxo.filmpack.app
// Ported from Look.swift and LensBokeh.swift, iOS 451bdcc.
import kotlin.math.*

internal enum class Lens(
    val title: String,
    val cat: Float,
    val swirl: Float,
    val boost: Float,
    val chromatic: Float,
    val blades: Float,
    val roundness: Float,
    val ring: Float,
) {
    SUMMILUX_50("Summilux", 0.42f, 0.14f, 0.45f, 0.22f, 9.0f, 0.72f, -0.45f),
    NOCTILUX_50("夜神", 0.80f, 0.34f, 0.65f, 0.42f, 11.0f, 0.85f, -0.30f),
    ZEISS_BIOTAR("旋焦", 0.72f, 0.88f, 0.58f, 0.30f, 11.0f, 0.80f, 0.32f),
    ZEISS_PLANAR("Planar", 0.28f, 0.08f, 0.35f, 0.15f, 9.0f, 0.60f, -0.15f),
    BUBBLE("泡泡", 0.20f, 0.16f, 0.82f, 0.28f, 0.0f, 1.0f, 0.92f),
    STANDARD("标准", 0.12f, 0.0f, 0.30f, 0.08f, 7.0f, 0.25f, 0.0f),
}

internal data class ResolvedOptics(
    val lens: Lens,
    val dofWidth: Float,
    val catEye: Float,
    val swirl: Float,
    val boost: Float,
    val chromatic: Float,
    val blades: Float,
    val roundness: Float,
    val ring: Float,
)

internal object Optics {
    const val MIN_APERTURE: Float = 0.95f
    const val MAX_APERTURE: Float = 8.0f
    const val MAX_RADIUS_PX: Float = 96.0f
    const val MIN_RENDER_RADIUS_PX: Float = 0.8f
    const val DEFAULT_DOF_WIDTH: Float = 0.14f
    const val MIN_DOF_WIDTH: Float = 0.02f
    const val MAX_DOF_WIDTH: Float = 0.45f

    fun resolve(lens: Lens, recipe: LensRecipe? = null): ResolvedOptics {
        val clamped = recipe?.clamped()
        return ResolvedOptics(
            lens = lens,
            dofWidth = clamped?.dofWidth ?: DEFAULT_DOF_WIDTH,
            catEye = clamped?.catEye ?: lens.cat,
            swirl = clamped?.swirl ?: lens.swirl,
            boost = clamped?.highlightBoost ?: lens.boost,
            chromatic = clamped?.chromatic ?: lens.chromatic,
            blades = lens.blades,
            roundness = lens.roundness,
            ring = lens.ring,
        )
    }

    fun resolve(recipe: LensRecipe): ResolvedOptics {
        val lens = Lens.entries.firstOrNull { it.name == recipe.profile } ?: Lens.SUMMILUX_50
        return resolve(lens, recipe)
    }

    fun cocRadius(depth: Float, focusDepth: Float, dofWidth: Float = DEFAULT_DOF_WIDTH, maxRadiusPx: Float): Float {
        val w = if (dofWidth.isFinite()) dofWidth.coerceIn(MIN_DOF_WIDTH, MAX_DOF_WIDTH) else DEFAULT_DOF_WIDTH
        val dist = abs(depth - focusDepth)
        val halfDof = w * 0.5f
        val raw = ((dist - halfDof) / max(0.08f, 1.0f - halfDof)).coerceIn(0.0f, 1.0f)
        val ramp = raw * raw * (3.0f - 2.0f * raw)
        return ramp * maxRadiusPx
    }

    fun apertureStrength(f: Float): Float {
        val apertureClamped = if (f.isNaN()) MIN_APERTURE else f.coerceIn(MIN_APERTURE, MAX_APERTURE)
        val invF = 1.0f / apertureClamped
        val invMin = 1.0f / MIN_APERTURE
        val invMax = 1.0f / MAX_APERTURE
        return ((invF - invMax) / (invMin - invMax)).coerceIn(0.0f, 1.0f)
    }

    fun radius(w: Int, h: Int, f: Float): Float {
        if (w <= 0 || h <= 0) return 0.0f
        val diag = hypot(w.toDouble(), h.toDouble()).toFloat()
        return min(MAX_RADIUS_PX, diag * 0.032f * apertureStrength(f))
    }

    fun sample(z: FloatArray, w: Int, h: Int, x: Float, y: Float): Float {
        if (w <= 0 || h <= 0 || z.size.toLong() != w.toLong() * h.toLong()) return 0.5f
        val maxX = (w - 1).toFloat()
        val maxY = (h - 1).toFloat()
        val nx = if (x.isNaN()) 0.0f else x.coerceIn(0.0f, 1.0f)
        val ny = if (y.isNaN()) 0.0f else y.coerceIn(0.0f, 1.0f)
        val fx = (nx * maxX).coerceIn(0.0f, maxX)
        val fy = (ny * maxY).coerceIn(0.0f, maxY)
        val x0 = fx.toInt()
        val y0 = fy.toInt()
        val x1 = min(w - 1, x0 + 1)
        val y1 = min(h - 1, y0 + 1)
        val dx = fx - x0.toFloat()
        val dy = fy - y0.toFloat()
        val v00 = z[y0 * w + x0]
        val v10 = z[y0 * w + x1]
        val v01 = z[y1 * w + x0]
        val v11 = z[y1 * w + x1]
        val top = v00 * (1.0f - dx) + v10 * dx
        val bot = v01 * (1.0f - dx) + v11 * dx
        return top * (1.0f - dy) + bot * dy
    }

    fun focus(z: FloatArray, w: Int, h: Int, x: Float, y: Float): Float {
        if (w <= 0 || h <= 0 || z.size.toLong() != w.toLong() * h.toLong()) return 0.5f
        val stepX = 1.0f / max(1.0f, w.toFloat())
        val stepY = 1.0f / max(1.0f, h.toFloat())
        val samples = FloatArray(9)
        var i = 0
        for (dy in -1..1) {
            for (dx in -1..1) {
                samples[i++] = sample(z, w, h, x + dx * stepX, y + dy * stepY)
            }
        }
        samples.sort()
        return samples[4]
    }
}
