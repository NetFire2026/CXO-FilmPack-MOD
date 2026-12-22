#pragma once

// Exact scalar port of RawHsvFilmRenderer.renderQ15 (core/RawHsvFilmRenderer.kt)
// for the branch without the optional RawScaleFilterStage. Every binary32
// operation order is preserved so the native output matches the Kotlin gold
// reference bit for bit. Callers must compile with -fno-fast-math
// -ffp-contract=off -frounding-math and run under FE_TONEAREST.
#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace cxorawhsv {

// Repaired grid in [S17,H91,V12,component3] order with V fastest, exactly the
// layout RawHsvFilmRenderer interpolates.
constexpr int kGridFloats = 17 * 91 * 12 * 3;
constexpr int kPostSamples = 32769;
constexpr float kQ15 = 32767.f;
constexpr float kRecip = 1.f / 32767.f;
constexpr float kEps = 1.1920928955078125e-7f;  // 2^-23, RawHsvFilmRenderer.EPS

// kotlin.math.sqrt(Float) = java.lang.Math.sqrt(x.toDouble()).toFloat().
// FSQRT.S is correctly rounded and binary64 holds more than 2*24+2 bits of a
// binary32 sqrt, so rounding the double result to float cannot double-round:
// the float instruction is bit-identical and roughly twice the throughput.
inline float sqrtF(float value) {
    return ::sqrtf(value);
}

inline float maxF(float a, float b) { return a > b ? a : b; }
inline float minF(float a, float b) { return a < b ? a : b; }

// Kotlin coerceIn(0f, 1f). NaN collapses to 0 instead of passing through:
// encode() below casts the scaled value to int, and a NaN reaching that cast
// is undefined behaviour. Non-NaN values keep the exact same result (including
// -0.0, which stays -0.0).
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

// Trilinear gather of all three components at once. The eight corner pointers
// are resolved once per pixel and each corner is read as three adjacent floats,
// which keeps the working set at eight cache lines instead of twenty-four
// independent loads.
inline void interpolate3(const float* grid, int base, float fs, float fh, float fv,
                         float* out) {
    constexpr int kShiftH = 12 * 3;
    constexpr int kShiftS = 91 * 12 * 3;
    const float* s0h0v0 = grid + base;
#if defined(__aarch64__)
    // One 128-bit load per corner covers all three components; lane 3 over-reads
    // into the post curve that always follows the grid and is discarded. Every
    // lane keeps the scalar multiply/add order, so no FMA is introduced.
    const float32x4_t c0 = vld1q_f32(s0h0v0);
    const float32x4_t c1 = vld1q_f32(s0h0v0 + 3);
    const float32x4_t c2 = vld1q_f32(s0h0v0 + kShiftH);
    const float32x4_t c3 = vld1q_f32(s0h0v0 + kShiftH + 3);
    const float32x4_t c4 = vld1q_f32(s0h0v0 + kShiftS);
    const float32x4_t c5 = vld1q_f32(s0h0v0 + kShiftS + 3);
    const float32x4_t c6 = vld1q_f32(s0h0v0 + kShiftS + kShiftH);
    const float32x4_t c7 = vld1q_f32(s0h0v0 + kShiftS + kShiftH + 3);
    const float32x4_t vv = vdupq_n_f32(fv);
    const float32x4_t iv = vdupq_n_f32(1.f - fv);
    const float32x4_t hh = vdupq_n_f32(fh);
    const float32x4_t ih = vdupq_n_f32(1.f - fh);
    const float32x4_t ss = vdupq_n_f32(fs);
    const float32x4_t is = vdupq_n_f32(1.f - fs);
    const float32x4_t s0h0 = vaddq_f32(vmulq_f32(c1, vv), vmulq_f32(c0, iv));
    const float32x4_t s0h1 = vaddq_f32(vmulq_f32(c3, vv), vmulq_f32(c2, iv));
    const float32x4_t s1h0 = vaddq_f32(vmulq_f32(c5, vv), vmulq_f32(c4, iv));
    const float32x4_t s1h1 = vaddq_f32(vmulq_f32(c7, vv), vmulq_f32(c6, iv));
    const float32x4_t h0 = vaddq_f32(vmulq_f32(s0h1, hh), vmulq_f32(s0h0, ih));
    const float32x4_t h1 = vaddq_f32(vmulq_f32(s1h1, hh), vmulq_f32(s1h0, ih));
    vst1q_f32(out, vaddq_f32(vmulq_f32(h1, ss), vmulq_f32(h0, is)));
#else
    const float* s0h0v1 = s0h0v0 + 3;
    const float* s0h1v0 = s0h0v0 + kShiftH;
    const float* s0h1v1 = s0h1v0 + 3;
    const float* s1h0v0 = s0h0v0 + kShiftS;
    const float* s1h0v1 = s1h0v0 + 3;
    const float* s1h1v0 = s1h0v0 + kShiftH;
    const float* s1h1v1 = s1h1v0 + 3;
    // Kotlin spells each factor as (1f - f) inside the product; hoisting the
    // subtraction cannot change a binary32 value.
    const float iv = 1.f - fv;
    const float ih = 1.f - fh;
    const float is = 1.f - fs;
    for (int c = 0; c < 3; ++c) {
        const float s0h0 = s0h0v1[c] * fv + s0h0v0[c] * iv;
        const float s0h1 = s0h1v1[c] * fv + s0h1v0[c] * iv;
        const float s1h0 = s1h0v1[c] * fv + s1h0v0[c] * iv;
        const float s1h1 = s1h1v1[c] * fv + s1h1v0[c] * iv;
        const float h0 = s0h1 * fh + s0h0 * ih;
        const float h1 = s1h1 * fh + s1h0 * ih;
        out[c] = h1 * fs + h0 * is;
    }
#endif
}

// (table[i] + (p - i) * (table[i+1] - table[i])) * RECIP
inline float samplePost(float x, const float* table) {
    // Clamp before the int cast: a non-finite or out-of-range x must never
    // index the curve with an undefined conversion.
    const float p = clamp01(x) * kQ15;
    const int i = static_cast<int>(p);
    return (table[i] + (p - static_cast<float>(i)) * (table[i + 1] - table[i])) * kRecip;
}

struct Tables {
    const float* grid;
    const float* postR;  // shared post curve, or per-channel R
    const float* postG;
    const float* postB;
    bool channelPost;    // true => three independent post curves
    bool runtimeBw;
};

inline void applyPixel(const Tables& t, float r, float g, float b, short* out,
                       float strength) {
    const float hi = maxF(r, maxF(g, b));
    const float lo = minF(r, minF(g, b));
    const float delta = hi - lo;
    const float divisor = delta == 0.f ? 1.f : delta;
    float hue = (hi == r ? (g - b) / divisor
        : (hi == g ? 2.f + (b - r) / divisor : 4.f + (r - g) / divisor)) * 60.f;
    if (hue < 0.f) hue += 360.f;
    const float saturation = delta / (hi == 0.f ? 1.f : hi);
    // Only the lookup coordinates are clamped; reconstruction uses raw S/V.
    const float sc = clamp01(saturation) * 15.f;
    const float hc = hue * .25f;
    const float vc = clamp01(hi) * 10.f;
    const int si = std::min(static_cast<int>(sc), 15);
    const int hiIndex = std::min(static_cast<int>(hc), 89);
    const int vi = std::min(static_cast<int>(vc), 10);
    const float sf = sc - static_cast<float>(si);
    const float hf = hc - static_cast<float>(hiIndex);
    const float vf = vc - static_cast<float>(vi);
    const int base = ((si * 91 + hiIndex) * 12 + vi) * 3;

    float keys[4];  // the ARM64 path stores a full 128-bit lane group
    interpolate3(t.grid, base, sf, hf, vf, keys);
    hue += keys[0];
    const float sat = saturation * keys[1];
    const float value = hi * keys[2];

    hue = std::fmod(hue, 360.f);
    if (hue < 0.f) hue += 360.f;
    const float sector = hue / 60.f;
    const int whole = static_cast<int>(std::floor(sector));
    const float f = sector - static_cast<float>(whole);
    const float p = value * (1.f - sat);
    const float q = value * (1.f - sat * f);
    const float tv = value * (1.f - sat * (1.f - f));
    float rr, gg, bb;
    // Kotlin `when (whole % 6)`: a negative remainder falls through to else.
    switch (whole % 6) {
        case 0: rr = value; gg = tv; bb = p; break;
        case 1: rr = q; gg = value; bb = p; break;
        case 2: rr = p; gg = value; bb = tv; break;
        case 3: rr = p; gg = q; bb = value; break;
        case 4: rr = tv; gg = p; bb = value; break;
        default: rr = value; gg = p; bb = q; break;
    }
    const float cr = clamp01(rr);
    const float cg = clamp01(gg);
    const float cb = clamp01(bb);

    float pr, pg, pb;
    if (!t.channelPost) {
        // Shared curve: remap the [first,last] extent, not a per-channel lookup.
        const float first = minF(cr, minF(cg, cb));
        const float last = maxF(cr, maxF(cg, cb));
        const float a = samplePost(first, t.postR);
        const float z = samplePost(last, t.postR);
        const float extent = z - a;
        const float span = maxF(last - first, kEps);
        pr = clamp01(a + extent * ((cr - first) / span));
        pg = clamp01(a + extent * ((cg - first) / span));
        pb = clamp01(a + extent * ((cb - first) / span));
    } else {
        pr = samplePost(cr, t.postR);
        pg = samplePost(cg, t.postG);
        pb = samplePost(cb, t.postB);
    }

    if (strength < 1.f) {
        // The no-stage branch blends against the untouched source RGB.
        pr = clamp01(r + (pr - r) * strength);
        pg = clamp01(g + (pg - g) * strength);
        pb = clamp01(b + (pb - b) * strength);
    }
    if (t.runtimeBw) {
        const float gray = (pr * .390625f + 0.f + pg * .546875f) + pb * .0625f;
        pr = gray;
        pg = gray;
        pb = gray;
    }
    const float nlo = minF(pr, minF(pg, pb));
    const float nhi = maxF(pr, maxF(pg, pb));
    const float na = nlo * 11.f / (1.f + nlo * 10.f);
    const float nz = nhi * 11.f / (1.f + nhi * 10.f);
    const float rootLow = sqrtF(nlo);
    const float rootSpan = maxF(sqrtF(nhi) - rootLow, kEps);
    const float span = nz - na;
    out[0] = encode(na + span * ((sqrtF(pr) - rootLow) / rootSpan));
    out[1] = encode(na + span * ((sqrtF(pg) - rootLow) / rootSpan));
    out[2] = encode(na + span * ((sqrtF(pb) - rootLow) / rootSpan));
}

inline void renderQ15(const Tables& t, const short* source, short* destination,
                      std::size_t pixels, float strength) {
    for (std::size_t i = 0, base = 0; i < pixels; ++i, base += 3) {
        const float r = static_cast<float>(source[base]) * kRecip;
        const float g = static_cast<float>(source[base + 1]) * kRecip;
        const float b = static_cast<float>(source[base + 2]) * kRecip;
        applyPixel(t, r, g, b, destination + base, strength);
    }
}

}  // namespace cxorawhsv
