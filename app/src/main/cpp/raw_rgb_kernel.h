#pragma once

// Exact scalar/NEON port of RawRgbFilmRenderer.renderQ15 (core/RawRgbFilmRenderer.kt)
// for the RGB0 65^3 B65,G65,R65,C4 grid (R fastest, alpha padding 0).
// Every binary32 operation order is preserved so the native output matches the
// Kotlin reference bit for bit. Callers must compile with -fno-fast-math
// -ffp-contract=off -frounding-math and run under FE_TONEAREST.
#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace cxorawrgb {

constexpr int kGridEdge = 65;
constexpr int kGridFloats = kGridEdge * kGridEdge * kGridEdge * 4;
constexpr int kRedStep = 4;
constexpr int kGreenStep = kGridEdge * 4;
constexpr int kBlueStep = kGridEdge * kGridEdge * 4;
constexpr float kQ15 = 32767.f;
constexpr float kRecip = 1.f / 32767.f;
constexpr float kEps = 1.1920928955078125e-7f;  // 2^-23, RawRgbFilmRenderer.EPS

// Same proofs as raw_hsv_kernel.h: FSQRT.S is correctly rounded and cannot
// double-round through binary64; the float instruction is bit-identical.
inline float sqrtF(float value) { return ::sqrtf(value); }

inline float maxF(float a, float b) { return a > b ? a : b; }
inline float minF(float a, float b) { return a < b ? a : b; }

// Kotlin coerceIn(0f, 1f); NaN collapses to 0 so encode() never casts NaN.
inline float clamp01(float v) {
    if (!(v >= 0.f)) return 0.f;
    if (v > 1.f) return 1.f;
    return v;
}

// Math.rint((x.coerceIn(0f, 1f) * 32767f).toDouble()).toInt().toShort()
inline short encode(float x) {
    const double rounded = std::nearbyint(static_cast<double>(clamp01(x) * kQ15));
    return static_cast<short>(static_cast<int>(rounded));
}

// Trilinear gather of all three components at once; the eight corners keep the
// exact per-channel multiply/add order of the Kotlin interpolate3.
inline void interpolate3(const float* grid, int red, int green, int blue,
                         float rf, float gf, float bf, float* out) {
    const float* base = grid + ((blue * kGridEdge + green) * kGridEdge + red) * 4;
    const float ib = 1.f - bf;
    const float ig = 1.f - gf;
    const float ir = 1.f - rf;
#if defined(__aarch64__)
    // One 128-bit load per corner covers all three components; lane 3 is the
    // zero alpha padding and is discarded. Every lane keeps the scalar order,
    // so no FMA is introduced.
    const float32x4_t c000 = vld1q_f32(base);
    const float32x4_t c001 = vld1q_f32(base + kBlueStep);
    const float32x4_t c010 = vld1q_f32(base + kGreenStep);
    const float32x4_t c011 = vld1q_f32(base + kGreenStep + kBlueStep);
    const float32x4_t c100 = vld1q_f32(base + kRedStep);
    const float32x4_t c101 = vld1q_f32(base + kRedStep + kBlueStep);
    const float32x4_t c110 = vld1q_f32(base + kRedStep + kGreenStep);
    const float32x4_t c111 = vld1q_f32(base + kRedStep + kGreenStep + kBlueStep);
    const float32x4_t vbf = vdupq_n_f32(bf);
    const float32x4_t vib = vdupq_n_f32(ib);
    const float32x4_t vgf = vdupq_n_f32(gf);
    const float32x4_t vig = vdupq_n_f32(ig);
    const float32x4_t vrf = vdupq_n_f32(rf);
    const float32x4_t vir = vdupq_n_f32(ir);
    const float32x4_t b00 = vaddq_f32(vmulq_f32(c000, vib), vmulq_f32(c001, vbf));
    const float32x4_t b01 = vaddq_f32(vmulq_f32(c011, vbf), vmulq_f32(c010, vib));
    const float32x4_t b10 = vaddq_f32(vmulq_f32(c101, vbf), vmulq_f32(c100, vib));
    const float32x4_t b11 = vaddq_f32(vmulq_f32(c111, vbf), vmulq_f32(c110, vib));
    const float32x4_t g1 = vaddq_f32(vmulq_f32(b11, vgf), vmulq_f32(b10, vig));
    const float32x4_t g0 = vaddq_f32(vmulq_f32(b01, vgf), vmulq_f32(b00, vig));
    vst1q_f32(out, vaddq_f32(vmulq_f32(g1, vrf), vmulq_f32(g0, vir)));
#else
    const float* c000 = base;
    const float* c001 = base + kBlueStep;
    const float* c010 = base + kGreenStep;
    const float* c011 = base + kGreenStep + kBlueStep;
    const float* c100 = base + kRedStep;
    const float* c101 = base + kRedStep + kBlueStep;
    const float* c110 = base + kRedStep + kGreenStep;
    const float* c111 = base + kRedStep + kGreenStep + kBlueStep;
    for (int c = 0; c < 3; ++c) {
        const float b00 = c000[c] * ib + c001[c] * bf;
        const float b01 = c011[c] * bf + ib * c010[c];
        const float b10 = c101[c] * bf + ib * c100[c];
        const float b11 = c111[c] * bf + ib * c110[c];
        const float g1 = b11 * gf + ig * b10;
        const float g0 = b01 * gf + ig * b00;
        out[c] = g1 * rf + ir * g0;
    }
#endif
}

inline void applyPixel(const float* grid, bool runtimeBw, const short* src,
                       short* out, float strength) {
    // Kotlin: source.toFloat() * RECIP, then * RECIP * 63f for the index.
    const float baseR = static_cast<float>(src[0]) * kRecip;
    const float baseG = static_cast<float>(src[1]) * kRecip;
    const float baseB = static_cast<float>(src[2]) * kRecip;
    const float red = baseR * 63.f;
    const float green = baseG * 63.f;
    const float blue = baseB * 63.f;
    // The producer (RawSensorToWorking) guarantees nonnegative Q15. Clamp the
    // index to the valid range defensively so a bad caller cannot index out of
    // bounds; valid inputs always land in 0..63.
    int redIndex = static_cast<int>(red);
    int greenIndex = static_cast<int>(green);
    int blueIndex = static_cast<int>(blue);
    if (redIndex < 0) redIndex = 0; else if (redIndex > 63) redIndex = 63;
    if (greenIndex < 0) greenIndex = 0; else if (greenIndex > 63) greenIndex = 63;
    if (blueIndex < 0) blueIndex = 0; else if (blueIndex > 63) blueIndex = 63;
    const float rf = red - static_cast<float>(redIndex);
    const float gf = green - static_cast<float>(greenIndex);
    const float bf = blue - static_cast<float>(blueIndex);
    float keys[4];
    interpolate3(grid, redIndex, greenIndex, blueIndex, rf, gf, bf, keys);
    float rr = keys[0];
    float gg = keys[1];
    float bb = keys[2];
    if (strength < 1.f) {
        rr = baseR + (rr - baseR) * strength;
        gg = baseG + (gg - baseG) * strength;
        bb = baseB + (bb - baseB) * strength;
    }
    rr = clamp01(rr);
    gg = clamp01(gg);
    bb = clamp01(bb);
    if (runtimeBw) {
        const float gray = (rr * .390625f + 0.f + gg * .546875f) + bb * .0625f;
        rr = gray;
        gg = gray;
        bb = gray;
    }
    const float low = minF(rr, minF(gg, bb));
    const float high = maxF(rr, maxF(gg, bb));
    const float mappedLow = low * 11.f / (1.f + low * 10.f);
    const float mappedHigh = high * 11.f / (1.f + high * 10.f);
    const float rootLow = sqrtF(low);
    const float rootSpan = maxF(sqrtF(high) - rootLow, kEps);
    const float span = mappedHigh - mappedLow;
    out[0] = encode(mappedLow + span * ((sqrtF(rr) - rootLow) / rootSpan));
    out[1] = encode(mappedLow + span * ((sqrtF(gg) - rootLow) / rootSpan));
    out[2] = encode(mappedLow + span * ((sqrtF(bb) - rootLow) / rootSpan));
}

inline void renderQ15(const float* grid, bool runtimeBw, const short* source,
                      short* destination, std::size_t pixels, float strength) {
    for (std::size_t i = 0, base = 0; i < pixels; ++i, base += 3) {
        applyPixel(grid, runtimeBw, source + base, destination + base, strength);
    }
}

}  // namespace cxorawrgb
