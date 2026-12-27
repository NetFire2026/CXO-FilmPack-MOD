package dev.cxo.filmpack.app
import kotlin.math.*
fun verifyOptics() {
    val lenses = Lens.values()
    check(lenses.size == 6)
    check(lenses.map { it.title } == listOf("Summilux", "夜神", "旋焦", "Planar", "泡泡", "标准"))

    check(
        Lens.SUMMILUX_50.cat == 0.42f &&
            Lens.SUMMILUX_50.swirl == 0.14f &&
            Lens.SUMMILUX_50.boost == 0.45f &&
            Lens.SUMMILUX_50.chromatic == 0.22f &&
            Lens.SUMMILUX_50.blades == 9.0f &&
            Lens.SUMMILUX_50.roundness == 0.72f &&
            Lens.SUMMILUX_50.ring == -0.45f
    )
    check(
        Lens.NOCTILUX_50.cat == 0.80f &&
            Lens.NOCTILUX_50.swirl == 0.34f &&
            Lens.NOCTILUX_50.boost == 0.65f &&
            Lens.NOCTILUX_50.chromatic == 0.42f &&
            Lens.NOCTILUX_50.blades == 11.0f &&
            Lens.NOCTILUX_50.roundness == 0.85f &&
            Lens.NOCTILUX_50.ring == -0.30f
    )
    check(
        Lens.ZEISS_BIOTAR.cat == 0.72f &&
            Lens.ZEISS_BIOTAR.swirl == 0.88f &&
            Lens.ZEISS_BIOTAR.boost == 0.58f &&
            Lens.ZEISS_BIOTAR.chromatic == 0.30f &&
            Lens.ZEISS_BIOTAR.blades == 11.0f &&
            Lens.ZEISS_BIOTAR.roundness == 0.80f &&
            Lens.ZEISS_BIOTAR.ring == 0.32f
    )
    check(
        Lens.ZEISS_PLANAR.cat == 0.28f &&
            Lens.ZEISS_PLANAR.swirl == 0.08f &&
            Lens.ZEISS_PLANAR.boost == 0.35f &&
            Lens.ZEISS_PLANAR.chromatic == 0.15f &&
            Lens.ZEISS_PLANAR.blades == 9.0f &&
            Lens.ZEISS_PLANAR.roundness == 0.60f &&
            Lens.ZEISS_PLANAR.ring == -0.15f
    )
    check(
        Lens.BUBBLE.cat == 0.20f &&
            Lens.BUBBLE.swirl == 0.16f &&
            Lens.BUBBLE.boost == 0.82f &&
            Lens.BUBBLE.chromatic == 0.28f &&
            Lens.BUBBLE.blades == 0.0f &&
            Lens.BUBBLE.roundness == 1.0f &&
            Lens.BUBBLE.ring == 0.92f
    )
    check(
        Lens.STANDARD.cat == 0.12f &&
            Lens.STANDARD.swirl == 0.0f &&
            Lens.STANDARD.boost == 0.30f &&
            Lens.STANDARD.chromatic == 0.08f &&
            Lens.STANDARD.blades == 7.0f &&
            Lens.STANDARD.roundness == 0.25f &&
            Lens.STANDARD.ring == 0.0f
    )

    check(abs(Optics.apertureStrength(0.95f) - 1.0f) < 1e-6f)
    check(abs(Optics.apertureStrength(0.5f) - 1.0f) < 1e-6f)
    check(abs(Optics.apertureStrength(8.0f) - 0.0f) < 1e-6f)
    check(abs(Optics.apertureStrength(16.0f) - 0.0f) < 1e-6f)
    check(Optics.apertureStrength(1.4f) > Optics.apertureStrength(2.8f))
    check(Optics.apertureStrength(2.8f) > Optics.apertureStrength(5.6f))

    check(abs(Optics.radius(300, 400, 0.95f) - 16.0f) < 1e-4f)
    check(abs(Optics.radius(300, 400, 2.0f) - 304.0f / 47.0f) < 1e-4f)
    check(Optics.radius(300, 400, 8.0f) == 0.0f)
    check(Optics.radius(3000, 4000, 0.95f) == 96.0f)
    check(Optics.radius(3000, 4000, 0.5f) == 96.0f)
    check(Optics.radius(0, 100, 1.4f) == 0.0f)
    check(Optics.radius(100, -1, 1.4f) == 0.0f)

    check(Optics.focus(floatArrayOf(), 0, 0, 0.5f, 0.5f) == 0.5f)
    check(Optics.focus(floatArrayOf(0.1f, 0.2f), 2, 2, 0.5f, 0.5f) == 0.5f)
    check(Optics.focus(floatArrayOf(0.73f), 1, 1, 0.5f, 0.5f) == 0.73f)

    val grid2x2 = floatArrayOf(0.0f, 1.0f, 2.0f, 3.0f)
    check(abs(Optics.sample(grid2x2, 2, 2, 0.0f, 0.0f) - 0.0f) < 1e-6f)
    check(abs(Optics.sample(grid2x2, 2, 2, 1.0f, 1.0f) - 3.0f) < 1e-6f)
    check(abs(Optics.sample(grid2x2, 2, 2, 0.5f, 0.5f) - 1.5f) < 1e-6f)
    check(abs(Optics.sample(grid2x2, 2, 2, 0.25f, 0.5f) - 1.25f) < 1e-6f)
    check(abs(Optics.sample(grid2x2, 2, 2, -1.0f, 2.0f) - 2.0f) < 1e-6f)

    val ramp3x3 = floatArrayOf(
        0.0f, 0.5f, 1.0f,
        0.0f, 0.5f, 1.0f,
        0.0f, 0.5f, 1.0f,
    )
    check(abs(Optics.focus(ramp3x3, 3, 3, 0.0f, 0.0f) - 0.0f) < 1e-6f)
    check(abs(Optics.focus(ramp3x3, 3, 3, 0.5f, 0.5f) - 0.5f) < 1e-6f)
    check(abs(Optics.focus(ramp3x3, 3, 3, 1.0f, 1.0f) - 1.0f) < 1e-6f)
    check(abs(Optics.focus(ramp3x3, 3, 3, -0.5f, 0.5f) - 0.0f) < 1e-6f)
    check(abs(Optics.focus(ramp3x3, 3, 3, 1.5f, 0.5f) - 1.0f) < 1e-6f)

    val cornerSpike = floatArrayOf(
        1.0f, 0.2f, 0.2f,
        0.2f, 0.2f, 0.2f,
        0.2f, 0.2f, 0.2f,
    )
    check(abs(Optics.focus(cornerSpike, 3, 3, 0.0f, 0.0f) - 7.0f / 15.0f) < 1e-5f)

    val centerSpike = floatArrayOf(
        0.4f, 0.4f, 0.4f,
        0.4f, 0.99f, 0.4f,
        0.4f, 0.4f, 0.4f,
    )
    check(abs(Optics.focus(centerSpike, 3, 3, 0.5f, 0.5f) - (0.4f * 2.0f / 3.0f + 0.99f / 3.0f)) < 1e-5f)
}
