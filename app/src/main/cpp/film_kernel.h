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
inline float sqrtF(float value) {
    return static_cast<float>(std::sqrt(static_cast<double>(value)));
}

inline float maxF(float a, float b) { return a > b ? a : b; }
inline float minF(float a, float b) { return a < b ? a : b; }
inline float clamp01(float v) { return std::min(1.f, std::max(0.f, v)); }
inline float clampQ15(float v) { return std::min(kQ15, std::max(-32768.f, v)); }
inline float maxEps(float v) { return v > epsilon() ? v : epsilon(); }

// Kotlin Math.rint(value.toDouble()).toFloat()
inline float nearestEven(float value) {
    return static_cast<float>(std::nearbyint(static_cast<double>(value)));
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

inline float modulo360(float value) {
    const float remainder = std::fmod(value, 360.f);
    return remainder < 0.f ? remainder + 360.f : remainder;
}

inline void rgbToHsv(float* x) {
    const float r = x[0], g = x[1], b = x[2];
    const float hi = maxF(r, maxF(g, b));
    const float lo = minF(r, minF(g, b));
    const float delta = hi - lo;
    const float safe = maxEps(delta);
    const float sector = hi == r ? (g - b) / safe
        : (hi == g ? (b - r) / safe + 2.f : (r - g) / safe + 4.f);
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
    switch (i % 6) {
        case 0: x[0] = v; x[1] = t; x[2] = p; break;
        case 1: x[0] = q; x[1] = v; x[2] = p; break;
        case 2: x[0] = p; x[1] = v; x[2] = t; break;
        case 3: x[0] = p; x[1] = q; x[2] = v; break;
        case 4: x[0] = t; x[1] = p; x[2] = v; break;
        default: x[0] = v; x[1] = p; x[2] = q; break;
    }
}

inline void applyPixel(const Tables& t, float r, float g, float b, float* out, float strength) {
    float x[9];
    const float invQ15 = static_cast<float>(1.0 / 32767.0);
    x[0] = nearestEven(r * kQ15) / kQ15;
    x[1] = nearestEven(g * kQ15) / kQ15;
    x[2] = nearestEven(b * kQ15) / kQ15;
    if (t.toneMode == 1) rational(x, true);
    else for (int c = 0; c < 3; ++c) x[c] = curve(x[c], t.inverse, invQ15);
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
    x[3] = 0.f; x[4] = 0.f; x[5] = 0.f;
    for (int ds = 0; ds <= 1; ++ds) {
        for (int dh = 0; dh <= 1; ++dh) {
            for (int dv = 0; dv <= 1; ++dv) {
                // Kotlin evaluates the three factors strictly left to right.
                const float sw = ds == 0 ? 1.f - fs : fs;
                const float hw = dh == 0 ? 1.f - fh : fh;
                const float vw = dv == 0 ? 1.f - fv : fv;
                const float weight = (sw * hw) * vw;
                const int base = (((si + ds) * 91 + hi + dh) * 12 + vi + dv) * 3;
                for (int c = 0; c < 3; ++c) x[3 + c] += t.grid[base + c] * weight;
            }
        }
    }
    x[0] = h + x[3]; x[1] = s * x[4]; x[2] = v * x[5];
    hsvToRgb(x);
    for (int c = 0; c < 3; ++c) x[c] = clamp01(x[c]);
    if (t.channelPostR == nullptr) commonCurve(x, t.post, invQ15);
    else {
        x[0] = curve(x[0], t.channelPostR, invQ15);
        x[1] = curve(x[1], t.channelPostG, invQ15);
        x[2] = curve(x[2], t.channelPostB, invQ15);
    }
    for (int c = 0; c < 3; ++c) x[c] = clamp01(x[c]);
    if (strength != 1.f) {
        x[0] = clamp01(originalR + (x[0] - originalR) * strength);
        x[1] = clamp01(originalG + (x[1] - originalG) * strength);
        x[2] = clamp01(originalB + (x[2] - originalB) * strength);
    }
    if (t.runtimeBw) {
        const float gray = (x[0] * .390625f + 0.f + x[1] * .546875f) + x[2] * .0625f;
        x[0] = gray; x[1] = gray; x[2] = gray;
    }
    if (t.toneMode == 1) rational(x, false);
    for (int c = 0; c < 3; ++c) {
        const float encoded = t.toneMode == 0 ? curve(x[c], t.forward, invQ15) : x[c];
        out[c] = clampQ15(nearestEven(encoded * kQ15)) / kQ15;
    }
}

inline void render(const Tables& t, const float* source, float* destination, std::size_t pixels, float strength) {
    for (std::size_t i = 0, base = 0; i < pixels; ++i, base += 3) {
        applyPixel(t, source[base], source[base + 1], source[base + 2], destination + base, strength);
    }
}

}  // namespace cxofilm
