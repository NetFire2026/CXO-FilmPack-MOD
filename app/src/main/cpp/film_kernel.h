#pragma once

// Exact scalar port of HsvFilmLut.applyUnchecked (core/HsvFilmLut.kt).
// Every binary32 operation order and constant is preserved so the native
// output matches the Kotlin gold reference bit for bit. Callers must compile
// with -fno-fast-math -ffp-contract=off -frounding-math and use FE_TONEAREST.
#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace cxofilm {

constexpr int kGridFloats = 17 * 91 * 12 * 3;
constexpr int kCurveSamples = 32769;
constexpr int kTableFloats = kGridFloats + 3 * kCurveSamples;  // grid + inverse + post + forward
constexpr float kQ15 = 32767.f;
constexpr uint32_t kEpsilonBits = 0x34000000u;  // Float.fromBits -> 2^-23

inline float fromBits(uint32_t bits) {
    float value;
    std::memcpy(&value, &bits, sizeof(value));
    return value;
}

inline float epsilon() { return fromBits(kEpsilonBits); }

// kotlin.math.sqrt(Float) = java.lang.Math.sqrt(x.toDouble()).toFloat().
// FSQRT.S is correctly rounded and binary64 holds more than 2*24+2 bits of a
// binary32 sqrt, so rounding the double result to float cannot double-round:
// the float instruction is bit-identical (same proof as raw_hsv_kernel.h).
inline float sqrtF(float value) {
    return ::sqrtf(value);
}

inline float maxF(float a, float b) { return a > b ? a : b; }
inline float minF(float a, float b) { return a < b ? a : b; }
inline float clamp01(float v) { return std::min(1.f, std::max(0.f, v)); }
inline float clampQ15(float v) { return std::min(kQ15, std::max(-32768.f, v)); }
inline float maxEps(float v) { return v > epsilon() ? v : epsilon(); }

// Kotlin Math.rint(value.toDouble()).toFloat(). All call sites feed finite
// values of magnitude far below 2^23 (Q15-encoded [0, 32767]), where the
// binary32 and binary64 nearest-even roundings are the same integer and that
// integer is exactly representable as binary32; FRINTN is bit-identical.
inline float nearestEven(float value) {
    return std::nearbyint(value);
}

// Tables: grid[G], inverse[curve], post[curve], forward[curve],
// optional channelPost[3][curve] when channelPostCount == 3.
struct Tables {
    const float* grid;
    const float* inverse;
    const float* post;
    const float* forward;
    const float* channelPostR;
    const float* channelPostG;
    const float* channelPostB;  // nullptr => shared post curve
    int toneMode;               // 0 or 1
    bool runtimeBw;
};

inline void rational(float* x, bool inverseMode) {
    int lo = 0, mid = 1, hi = 2;
    if (x[lo] > x[mid]) std::swap(lo, mid);
    if (x[mid] > x[hi]) std::swap(mid, hi);
    if (x[lo] > x[mid]) std::swap(lo, mid);
    const float low = x[lo], middle = x[mid], high = x[hi];
    float a, b, mappedMid;
    if (inverseMode) {
        a = low / (11.f - 10.f * low);
        b = high / (11.f - 10.f * high);
        const float t = (middle - low) / maxEps(high - low);
        const float root = sqrtF(a) + (sqrtF(b) - sqrtF(a)) * t;
        mappedMid = root * root;
    } else {
        a = 11.f * low / (1.f + 10.f * low);
        b = 11.f * high / (1.f + 10.f * high);
        const float t = (sqrtF(middle) - sqrtF(low)) /
            maxEps(sqrtF(high) - sqrtF(low));
        mappedMid = a + (b - a) * t;
    }
    x[lo] = a; x[mid] = mappedMid; x[hi] = b;
}

// (table[i] + (p-i)*(table[i+1]-table[i])) * INV_Q15;
// INV_Q15 = (1.0/32767.0).toFloat() (double division rounded to binary32).
inline float curve(float value, const float* table, float invQ15) {
    const float p = std::min(1.f, std::max(0.f, value)) * kQ15;
    const int i = static_cast<int>(p);
    return (table[i] + (p - static_cast<float>(i)) * (table[i + 1] - table[i])) * invQ15;
}

inline void commonCurve(float* x, const float* table, float invQ15) {
    int lo = 0, mid = 1, hi = 2;
    if (x[lo] > x[mid]) std::swap(lo, mid);
    if (x[mid] > x[hi]) std::swap(mid, hi);
    if (x[lo] > x[mid]) std::swap(lo, mid);
    const float a = x[lo], b = x[mid], c = x[hi];
    const float mappedLo = curve(a, table, invQ15);
    const float mappedHi = curve(c, table, invQ15);
    const float mappedMid = mappedLo + (mappedHi - mappedLo) * ((b - a) / maxEps(c - a));
    x[lo] = mappedLo; x[mid] = mappedMid; x[hi] = mappedHi;
}

// Kotlin `value % 360f` then negative wrap. fmod is exact and equal to value
// whenever |value| < 360, so the common hue range skips the libm call; the
// general path stays for out-of-range hues. (-0.0 keeps its sign: `< 0` false.)
inline float modulo360(float value) {
    if (value > -360.f && value < 360.f) return value < 0.f ? value + 360.f : value;
    const float remainder = std::fmod(value, 360.f);
    return remainder < 0.f ? remainder + 360.f : remainder;
}

inline void rgbToHsv(float* x) {
    const float r = x[0], g = x[1], b = x[2];
    const float hi = maxF(r, maxF(g, b));
    const float lo = minF(r, minF(g, b));
    const float delta = hi - lo;
    const float safe = maxEps(delta);
    // Branchless sector: one division of the selected numerator, then the same
    // constant add as the reference per branch. When hi == r the original
    // result is num/safe with no add, so keep it unmodified (bit-exact).
    const bool isR = hi == r;
    const bool isG = hi == g;
    const float num = isR ? (g - b) : (isG ? (b - r) : (r - g));
    const float scaled = num / safe;
    const float sector = isR ? scaled : (isG ? scaled + 2.f : scaled + 4.f);
    x[0] = delta > 0.f ? modulo360(sector * 60.f) : 0.f;
    x[1] = hi > 0.f ? delta / maxEps(hi) : 0.f;
    x[2] = hi;
}

inline void hsvToRgb(float* x) {
    const float h = modulo360(x[0]) / 60.f;
    const float s = x[1], v = x[2];
    const int i = static_cast<int>(std::floor(h));
    const float f = h - static_cast<float>(i);
    const float p = v * (1.f - s);
    const float q = v * (1.f - s * f);
    const float t = v * (1.f - s * (1.f - f));
    // Kotlin `when (i % 6)`: negative remainders fall through to else.
    // Branchless selects keep the exact same outputs as the switch (pure
    // selection of already-computed p/q/t/v, no arithmetic reordering) so
    // random pixel hues do not mispredict a jump/branch per pixel.
    const int k = i % 6;
    x[0] = k == 0 ? v : (k == 1 ? q : ((k == 2 || k == 3) ? p : (k == 4 ? t : v)));
    x[1] = k == 0 ? t : ((k == 1 || k == 2) ? v : (k == 3 ? q : (k == 4 ? p : p)));
    x[2] = (k == 0 || k == 1) ? p : (k == 2 ? t : ((k == 3 || k == 4) ? v : q));
}

// Trilinear HSV grid interpolation, all three components at once.
// Scalar order is preserved bit for bit: every corner weight is (sw*hw)*vw
// with the same scalar formulas, corners accumulate in the same (ds,dh,dv)
// order, and the NEON path (ARM64) uses separate vmul/vadd (no FMA). One
// 128-bit load per corner covers all three components; lane 3 over-reads into
// the inverse curve that always follows the packed grid and is discarded.
inline void lutInterp3(const float* grid, int si, int hi, int vi,
                       float fs, float fh, float fv, float* out) {
    const int base = ((si * 91 + hi) * 12 + vi) * 3;
#if defined(__aarch64__)
    constexpr int kShiftH = 12 * 3;
    constexpr int kShiftS = 91 * 12 * 3;
    const float* p = grid + base;
    const float is = 1.f - fs, ih = 1.f - fh, iv = 1.f - fv;
    float32x4_t acc = vdupq_n_f32(0.f);
    auto addCorner = [&](const float* corner, float scale, float height, float depth) {
        const float weight = (scale * height) * depth;
        acc = vaddq_f32(acc, vmulq_f32(vld1q_f32(corner), vdupq_n_f32(weight)));
    };
    addCorner(p, is, ih, iv);
    addCorner(p + 3, is, ih, fv);
    addCorner(p + kShiftH, is, fh, iv);
    addCorner(p + kShiftH + 3, is, fh, fv);
    addCorner(p + kShiftS, fs, ih, iv);
    addCorner(p + kShiftS + 3, fs, ih, fv);
    addCorner(p + kShiftS + kShiftH, fs, fh, iv);
    addCorner(p + kShiftS + kShiftH + 3, fs, fh, fv);
    float lanes[4];
    vst1q_f32(lanes, acc);
    out[0] = lanes[0];
    out[1] = lanes[1];
    out[2] = lanes[2];
#else
    out[0] = 0.f;
    out[1] = 0.f;
    out[2] = 0.f;
    for (int ds = 0; ds <= 1; ++ds) {
        for (int dh = 0; dh <= 1; ++dh) {
            for (int dv = 0; dv <= 1; ++dv) {
                const float sw = ds == 0 ? 1.f - fs : fs;
                const float hw = dh == 0 ? 1.f - fh : fh;
                const float vw = dv == 0 ? 1.f - fv : fv;
                const float weight = (sw * hw) * vw;
                const int corner = (((si + ds) * 91 + hi + dh) * 12 + vi + dv) * 3;
                for (int c = 0; c < 3; ++c) out[c] += grid[corner + c] * weight;
            }
        }
    }
#endif
}

// Three-channel Q15 encode/decode: nearestEven(v*kQ15)/kQ15. FRINTN matches
// the scalar rounding for the finite Q15 domain; vdivq is correctly rounded
// like scalar FDIV.
inline void quantizeRgbQ15(float& r, float& g, float& b) {
#if defined(__aarch64__)
    const float32x4_t q15 = vdupq_n_f32(kQ15);
    const float32x4_t values = vdivq_f32(
        vrndnq_f32(vmulq_n_f32(float32x4_t{r, g, b, 0.f}, kQ15)), q15);
    float lanes[4];
    vst1q_f32(lanes, values);
    r = lanes[0];
    g = lanes[1];
    b = lanes[2];
#else
    r = nearestEven(r * kQ15) / kQ15;
    g = nearestEven(g * kQ15) / kQ15;
    b = nearestEven(b * kQ15) / kQ15;
#endif
}

// Final Q15 encode with clampQ15: clampQ15(nearestEven(encoded*kQ15))/kQ15.
// Vector order matches the scalar sequence exactly (mul, round, clamp, div).
inline void finishRgbQ15(float e0, float e1, float e2, float* out) {
#if defined(__aarch64__)
    const float32x4_t q15 = vdupq_n_f32(kQ15);
    float32x4_t rounded = vrndnq_f32(vmulq_n_f32(float32x4_t{e0, e1, e2, 0.f}, kQ15));
    rounded = vminq_f32(q15, vmaxq_f32(vdupq_n_f32(-32768.f), rounded));
    float lanes[4];
    vst1q_f32(lanes, vdivq_f32(rounded, q15));
    out[0] = lanes[0];
    out[1] = lanes[1];
    out[2] = lanes[2];
#else
    out[0] = clampQ15(nearestEven(e0 * kQ15)) / kQ15;
    out[1] = clampQ15(nearestEven(e1 * kQ15)) / kQ15;
    out[2] = clampQ15(nearestEven(e2 * kQ15)) / kQ15;
#endif
}

// Uniform per-tile parameters (tone mode, channel post curve presence,
// runtime BW, strength == 1) are template parameters so the hot per-pixel loop
// no longer branches on them. Each instantiation keeps the exact scalar
// operation order of the reference implementation.
template <bool kTone1, bool kChannelPost, bool kRuntimeBw, bool kBlend>
__attribute__((always_inline)) inline void applyPixelImpl(const Tables& t, float r, float g, float b, float* out, float strength) {
    (void)strength;
    float x[9];
    const float invQ15 = static_cast<float>(1.0 / 32767.0);
    quantizeRgbQ15(r, g, b);
    x[0] = r; x[1] = g; x[2] = b;
    if constexpr (kTone1) {
        // Entry's Q15 normalization can yield -32768/32767, just below zero.
        // rational() takes sqrt(), so keep the domain inside [0,1].
        for (int c = 0; c < 3; ++c) x[c] = clamp01(x[c]);
        rational(x, true);
        for (int c = 0; c < 3; ++c) x[c] = clamp01(x[c]);
    } else {
        for (int c = 0; c < 3; ++c) x[c] = curve(x[c], t.inverse, invQ15);
    }
    const float originalR = x[0], originalG = x[1], originalB = x[2];
    rgbToHsv(x);
    const float h = x[0], s = x[1], v = x[2];
    const float cs = s * 15.f, ch = h * .25f, cv = v * 10.f;
    int si = static_cast<int>(std::floor(cs));
    int hi = static_cast<int>(std::floor(ch));
    int vi = static_cast<int>(std::floor(cv));
    si = std::min(15, std::max(0, si));
    hi = std::min(89, std::max(0, hi));
    vi = std::min(10, std::max(0, vi));
    const float fs = cs - static_cast<float>(si);
    const float fh = ch - static_cast<float>(hi);
    const float fv = cv - static_cast<float>(vi);
    lutInterp3(t.grid, si, hi, vi, fs, fh, fv, &x[3]);
    x[0] = h + x[3]; x[1] = s * x[4]; x[2] = v * x[5];
    hsvToRgb(x);
    for (int c = 0; c < 3; ++c) x[c] = clamp01(x[c]);
    if constexpr (kChannelPost) {
        x[0] = curve(x[0], t.channelPostR, invQ15);
        x[1] = curve(x[1], t.channelPostG, invQ15);
        x[2] = curve(x[2], t.channelPostB, invQ15);
    } else {
        commonCurve(x, t.post, invQ15);
    }
    for (int c = 0; c < 3; ++c) x[c] = clamp01(x[c]);
    // De-saturate before the strength blend so the slider really fades BW in;
    // blending first would force 100% BW at every strength below 100.
    if constexpr (kRuntimeBw) {
        const float gray = (x[0] * .390625f + 0.f + x[1] * .546875f) + x[2] * .0625f;
        x[0] = gray; x[1] = gray; x[2] = gray;
    }
    if constexpr (kBlend) {
        x[0] = clamp01(originalR + (x[0] - originalR) * strength);
        x[1] = clamp01(originalG + (x[1] - originalG) * strength);
        x[2] = clamp01(originalB + (x[2] - originalB) * strength);
    }
    if constexpr (kTone1) {
        for (int c = 0; c < 3; ++c) x[c] = clamp01(x[c]);
        rational(x, false);
        for (int c = 0; c < 3; ++c) x[c] = clamp01(x[c]);
    }
    float encoded[3];
    if constexpr (kTone1) {
        encoded[0] = x[0]; encoded[1] = x[1]; encoded[2] = x[2];
    } else {
        for (int c = 0; c < 3; ++c) encoded[c] = curve(x[c], t.forward, invQ15);
    }
    finishRgbQ15(encoded[0], encoded[1], encoded[2], out);
}

template <bool kTone1, bool kChannelPost, bool kRuntimeBw>
inline void renderMode(const Tables& t, const float* source, float* destination,
    std::size_t pixels, float strength) {
    if (strength == 1.f) {
        for (std::size_t i = 0, base = 0; i < pixels; ++i, base += 3) {
            applyPixelImpl<kTone1, kChannelPost, kRuntimeBw, false>(
                t, source[base], source[base + 1], source[base + 2], destination + base, strength);
        }
    } else {
        for (std::size_t i = 0, base = 0; i < pixels; ++i, base += 3) {
            applyPixelImpl<kTone1, kChannelPost, kRuntimeBw, true>(
                t, source[base], source[base + 1], source[base + 2], destination + base, strength);
        }
    }
}

inline void render(const Tables& t, const float* source, float* destination, std::size_t pixels, float strength) {
#define CXOFILM_DISPATCH(TONE1) \
    if (t.channelPostR != nullptr) { \
        if (t.runtimeBw) renderMode<TONE1, true, true>(t, source, destination, pixels, strength); \
        else renderMode<TONE1, true, false>(t, source, destination, pixels, strength); \
    } else { \
        if (t.runtimeBw) renderMode<TONE1, false, true>(t, source, destination, pixels, strength); \
        else renderMode<TONE1, false, false>(t, source, destination, pixels, strength); \
    }
    if (t.toneMode == 1) {
        CXOFILM_DISPATCH(true)
    } else {
        CXOFILM_DISPATCH(false)
    }
#undef CXOFILM_DISPATCH
}

}  // namespace cxofilm
