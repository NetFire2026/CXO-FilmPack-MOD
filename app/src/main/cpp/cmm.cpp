#include <jni.h>

#include <cfenv>
#include <cmath>
#include <cstddef>
#include <cstdint>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

// Exact native port of dev.cxo.filmpack.core.LcmsOptimizedQ15Transform
// (renderNormalizedQ15ToRgb16): the LittleCMS 2.17 TetrahedralInterp16 integer
// evaluator over the CXOLCMS1 CLUT, bit-identical to the Kotlin reference on
// every input the app can feed it. The Kotlin renderer stays the fallback and
// the gold reference; this file adds no new numeric behaviour.
//
// Two JVM semantics the port must reproduce explicitly:
//   * Kotlin `Int` arithmetic wraps on overflow (the LCMS port relies on it,
//     see the class doc of LcmsOptimizedQ15Transform), while C++ signed
//     overflow is UB. Every potentially overflowing operation therefore goes
//     through uint32_t two's-complement arithmetic and casts back. NEON
//     integer arithmetic (vaddq/vsubq/vmulq s32) wraps natively.
//   * Kotlin `shr` is an arithmetic shift right of the 32-bit pattern; a
//     negative operand must sign-fill, which is implemented by hand because
//     right-shifting a negative int is implementation-defined in C++. NEON
//     `vshrq_n_s32` is arithmetic.
//
// Two kernels produce identical bits: the scalar reference (`renderQ15`,
// kernel 0) and the 4-pixel ARM64 NEON kernel (`renderQ15Neon`, kernel 1).
// Both are checked against the Kotlin reference and the independent golden
// fixture; the scalar kernel is the documented fallback.

namespace {

void fail(JNIEnv* env, const char* type, const char* message) {
    jclass exception = env->FindClass(type);
    if (exception != nullptr) {
        env->ThrowNew(exception, message);
        env->DeleteLocalRef(exception);
    }
}

class RoundToNearest {
public:
    RoundToNearest() : previous_(std::fegetround()), valid_(previous_ != -1 &&
        (previous_ == FE_TONEAREST || std::fesetround(FE_TONEAREST) == 0)) {}
    ~RoundToNearest() { if (valid_ && previous_ != FE_TONEAREST) std::fesetround(previous_); }
    bool valid() const { return valid_; }
private:
    int previous_;
    bool valid_;
};

inline int32_t wrapAdd(int32_t left, int32_t right) {
    return static_cast<int32_t>(static_cast<uint32_t>(left) + static_cast<uint32_t>(right));
}

inline int32_t wrapMul(int32_t left, int32_t right) {
    return static_cast<int32_t>(static_cast<uint32_t>(left) * static_cast<uint32_t>(right));
}

// Kotlin `Int.shr`: sign-filling shift right of the 32-bit bit pattern.
inline int32_t arithmeticShiftRight(int32_t value, int shift) {
    return value < 0
        ? static_cast<int32_t>(~(~static_cast<uint32_t>(value) >> shift))
        : static_cast<int32_t>(static_cast<uint32_t>(value) >> shift);
}

struct Clut {
    int32_t grid[3];
    int32_t stride[3];  // grid[1]*grid[2]*3, grid[2]*3, 3
    const uint16_t* table;
};

// Exact port of LcmsOptimizedQ15Transform.evaluateUnsigned16: the six LCMS
// tetrahedra with equal fractions sharing a face, signed Int wrap and shifts
// included. `input` holds unsigned 16-bit domain values.
void evaluateUnsigned16(const Clut& clut, const int32_t input[3], int32_t output[3]) {
    int32_t base = 0;
    int32_t fractions[3];
    int32_t steps[3];
    for (int c = 0; c < 3; ++c) {
        // _cmsToFixedDomain: product + rounding term, truncating division.
        // Both operands are non-negative and bounded (input <= 0xffff,
        // grid <= 255), so no wrap is reachable here; the wrapAdd keeps the
        // contract explicit.
        const int32_t product = wrapMul(input[c], clut.grid[c] - 1);
        const int32_t fixed = wrapAdd(product, (product + 0x7fff) / 0xffff);
        base += (fixed >> 16) * clut.stride[c];
        fractions[c] = fixed & 0xffff;
        steps[c] = input[c] == 0xffff ? 0 : clut.stride[c];
    }
    const int32_t x = fractions[0];
    const int32_t y = fractions[1];
    const int32_t z = fractions[2];
    int first;
    int second;
    int third;
    if (x >= y) {
        if (y >= z) { first = 0; second = 1; third = 2; }
        else if (z >= x) { first = 2; second = 0; third = 1; }
        else { first = 0; second = 2; third = 1; }
    } else {
        if (x >= z) { first = 1; second = 0; third = 2; }
        else if (y >= z) { first = 1; second = 2; third = 0; }
        else { first = 2; second = 1; third = 0; }
    }
    const int order[3] = { first, second, third };
    for (int channel = 0; channel < 3; ++channel) {
        const int32_t initial = clut.table[base + channel];
        int32_t previous = initial;
        int32_t index = base + channel;
        int32_t rest = 0;
        for (int axisIndex = 0; axisIndex < 3; ++axisIndex) {
            const int axis = order[axisIndex];
            index += steps[axis];
            const int32_t next = clut.table[index];
            rest = wrapAdd(rest, wrapMul(next - previous, fractions[axis]));
            previous = next;
        }
        rest = wrapAdd(rest, 0x8001);
        const int32_t shifted = wrapAdd(rest, arithmeticShiftRight(rest, 16));
        output[channel] = wrapAdd(initial, arithmeticShiftRight(shifted, 16)) & 0xffff;
    }
}

// One pixel of the scalar kernel. The caller has already validated the source
// value; ties-to-even rounding of the Q15 encode matches Math.rint because the
// float product is exact in double and every integer in range is exactly
// representable as float.
void renderQ15Pixel(const Clut& clut, const float* in, float* out) {
    int32_t encoded[3];
    int32_t codes[3];
    for (int c = 0; c < 3; ++c) {
        const int32_t q = static_cast<int32_t>(nearbyintf(in[c] * 32767.0f));
        encoded[c] = 2 * q + (q >> 14);
    }
    evaluateUnsigned16(clut, encoded, codes);
    for (int c = 0; c < 3; ++c) {
        out[c] = static_cast<float>(codes[c]) / 65535.0f;
    }
}

void renderQ15(const Clut& clut, const float* source, float* destination, std::size_t pixels) {
    for (std::size_t pixel = 0; pixel < pixels; ++pixel) {
        renderQ15Pixel(clut, source + pixel * 3, destination + pixel * 3);
    }
}

// Fused working RGB -> opaque ARGB for the preview band path. The CMM codes
// are the same as renderQ15Pixel; the 8-bit quantization mirrors
// NativeArgbPacker.quantize (pack.cpp): clamp to [0, 1], scale by 255, round
// half up by truncating (x + 0.5f), clamp to 0..255, opaque ARGB. Bit-identical
// to render() followed by quantize().
inline jint packCode(int32_t code) {
    float value = static_cast<float>(code) / 65535.0f;
    if (!(value > 0.f)) value = 0.f;
    else if (value > 1.f) value = 1.f;
    const float scaled = value * 255.f;
    const jint rounded = static_cast<jint>(scaled + 0.5f);
    return rounded < 0 ? 0 : (rounded > 255 ? 255 : rounded);
}

void renderQ15PixelArgb(const Clut& clut, const float* in, jint* out) {
    int32_t encoded[3];
    int32_t codes[3];
    for (int c = 0; c < 3; ++c) {
        const int32_t q = static_cast<int32_t>(nearbyintf(in[c] * 32767.0f));
        encoded[c] = 2 * q + (q >> 14);
    }
    evaluateUnsigned16(clut, encoded, codes);
    *out = static_cast<jint>(0xFF000000u)
        | (packCode(codes[0]) << 16)
        | (packCode(codes[1]) << 8)
        | packCode(codes[2]);
}

void renderQ15Argb(const Clut& clut, const float* source, jint* destination, std::size_t pixels) {
    for (std::size_t pixel = 0; pixel < pixels; ++pixel) {
        renderQ15PixelArgb(clut, source + pixel * 3, destination + pixel);
    }
}

#if defined(__aarch64__)

// Vector validation of the closed range [0, 1]: NaN and infinities fail the
// same comparison as the scalar contract, and the destination stays untouched.
bool allNormalizedNeon(const float* values, jsize size) {
    const float32x4_t zero = vdupq_n_f32(0.0f);
    const float32x4_t one = vdupq_n_f32(1.0f);
    jsize i = 0;
    for (; i + 4 <= size; i += 4) {
        const float32x4_t v = vld1q_f32(values + i);
        const uint32x4_t ok = vandq_u32(vcgeq_f32(v, zero), vcleq_f32(v, one));
        if (vminvq_u32(ok) != 0xffffffffu) return false;
    }
    for (; i < size; ++i) {
        if (!(values[i] >= 0.0f && values[i] <= 1.0f)) return false;
    }
    return true;
}

// Four pixels per iteration, lane = pixel. Numerically identical to renderQ15:
//   * encode: vmulq_f32 followed by vcvtnq_s32_f32 (FCVTNS, ties-to-even,
//     independent of the FPCR rounding mode) equals Math.rint on the exact
//     float product; 2*q + (q>>14) via shift and add.
//   * /65535 in _cmsToFixedDomain: exact fold for 0 <= n < 2^25,
//     floor(n/65535) = (n>>16) + ((n&0xffff) + (n>>16) >= 65535 ? 1 : 0),
//     verified exhaustively over grid 2..255 x encoded 0..65535.
//   * tetrahedron choice: the scalar branch tree rewritten as the three
//     comparisons a=(x>=y), b=(y>=z), c=(x>=z) and mutually exclusive masks,
//     then masked selects for the first/second/third axis.
//   * interpolation: wrap-exact vsubq/vmulq/vaddq s32, arithmetic vshrq by 16,
//     and & 0xffff; table gathers stay scalar (4 corners x 3 channels).
//   * output: vcvtq_f32_s32 then vdivq_f32 by 65535 is IEEE correctly rounded,
//     the same value as the scalar `(float)code / 65535.0f`.
void renderQ15Neon(const Clut& clut, const float* source, float* destination, std::size_t pixels) {
    const int32x4_t zero = vdupq_n_s32(0);
    const int32x4_t mask16 = vdupq_n_s32(0xffff);
    const int32x4_t roundBias = vdupq_n_s32(0x7fff);
    const int32x4_t finalBias = vdupq_n_s32(0x8001);
    const int32x4_t fullCode = vdupq_n_s32(0xffff);
    const int32x4_t fieldLimit = vdupq_n_s32(65535);
    const float32x4_t scale = vdupq_n_f32(32767.0f);
    const float32x4_t outScale = vdupq_n_f32(65535.0f);
    int32x4_t span[3];
    int32x4_t stride[3];
    for (int c = 0; c < 3; ++c) {
        span[c] = vdupq_n_s32(clut.grid[c] - 1);
        stride[c] = vdupq_n_s32(clut.stride[c]);
    }
    std::size_t pixel = 0;
    for (; pixel + 4 <= pixels; pixel += 4) {
        const float32x4x3_t rgb = vld3q_f32(source + pixel * 3);
        int32x4_t encoded[3];
        for (int c = 0; c < 3; ++c) {
            const int32x4_t q = vcvtnq_s32_f32(vmulq_f32(rgb.val[c], scale));
            encoded[c] = vaddq_s32(vshlq_n_s32(q, 1), vshrq_n_s32(q, 14));
        }
        int32x4_t base = zero;
        int32x4_t fractions[3];
        int32x4_t steps[3];
        for (int c = 0; c < 3; ++c) {
            const int32x4_t product = vmulq_s32(encoded[c], span[c]);
            const int32x4_t n = vaddq_s32(product, roundBias);
            const int32x4_t high = vshrq_n_s32(n, 16);
            const int32x4_t low = vandq_s32(n, mask16);
            const uint32x4_t carry = vcgeq_s32(vaddq_s32(high, low), fieldLimit);
            // quotient = high + carry (carry lanes are all-ones = -1).
            const int32x4_t quotient = vsubq_s32(high, vreinterpretq_s32_u32(carry));
            const int32x4_t fixed = vaddq_s32(product, quotient);
            base = vaddq_s32(base, vmulq_s32(vshrq_n_s32(fixed, 16), stride[c]));
            fractions[c] = vandq_s32(fixed, mask16);
            steps[c] = vbslq_s32(vceqq_s32(encoded[c], fullCode), zero, stride[c]);
        }
        // Six tetrahedra from a=(x>=y), b=(y>=z), c=(x>=z):
        //   a&b     -> (0,1,2)    a&!b&c  -> (0,2,1)
        //   a&!b&!c -> (2,0,1)    !a&c    -> (1,0,2)
        //   !a&!c&b -> (1,2,0)    !a&!c&!b-> (2,1,0)
        const uint32x4_t a = vcgeq_s32(fractions[0], fractions[1]);
        const uint32x4_t b = vcgeq_s32(fractions[1], fractions[2]);
        const uint32x4_t c = vcgeq_s32(fractions[0], fractions[2]);
        const uint32x4_t na = vmvnq_u32(a);
        const uint32x4_t nb = vmvnq_u32(b);
        const uint32x4_t nc = vmvnq_u32(c);
        const uint32x4_t first0 = vorrq_u32(vandq_u32(a, b), vandq_u32(vandq_u32(a, nb), c));
        const uint32x4_t first1 = vorrq_u32(vandq_u32(na, c), vandq_u32(vandq_u32(na, nc), b));
        const uint32x4_t second0 = vorrq_u32(vandq_u32(vandq_u32(a, nb), nc), vandq_u32(na, c));
        const uint32x4_t second1 = vorrq_u32(vandq_u32(a, b), vandq_u32(vandq_u32(na, nc), nb));
        const uint32x4_t third0 = vandq_u32(na, nc);
        const uint32x4_t third1 = vandq_u32(a, nb);
        const int32x4_t fFirst =
            vbslq_s32(first0, fractions[0], vbslq_s32(first1, fractions[1], fractions[2]));
        const int32x4_t fSecond =
            vbslq_s32(second0, fractions[0], vbslq_s32(second1, fractions[1], fractions[2]));
        const int32x4_t fThird =
            vbslq_s32(third0, fractions[0], vbslq_s32(third1, fractions[1], fractions[2]));
        const int32x4_t sFirst =
            vbslq_s32(first0, steps[0], vbslq_s32(first1, steps[1], steps[2]));
        const int32x4_t sSecond =
            vbslq_s32(second0, steps[0], vbslq_s32(second1, steps[1], steps[2]));
        const int32x4_t sThird =
            vbslq_s32(third0, steps[0], vbslq_s32(third1, steps[1], steps[2]));
        const int32x4_t idx1 = vaddq_s32(base, sFirst);
        const int32x4_t idx2 = vaddq_s32(idx1, sSecond);
        const int32x4_t idx3 = vaddq_s32(idx2, sThird);
        int32_t indexLane[4][4];
        vst1q_s32(indexLane[0], base);
        vst1q_s32(indexLane[1], idx1);
        vst1q_s32(indexLane[2], idx2);
        vst1q_s32(indexLane[3], idx3);
        int32_t corner[4][3][4];
        for (int lane = 0; lane < 4; ++lane) {
            for (int q = 0; q < 4; ++q) {
                const uint16_t* entry = clut.table + indexLane[q][lane];
                corner[q][0][lane] = entry[0];
                corner[q][1][lane] = entry[1];
                corner[q][2][lane] = entry[2];
            }
        }
        const int32x4_t fr[3] = { fFirst, fSecond, fThird };
        float32x4_t out[3];
        for (int channel = 0; channel < 3; ++channel) {
            const int32x4_t initial = vld1q_s32(corner[0][channel]);
            int32x4_t previous = initial;
            int32x4_t rest = zero;
            for (int k = 0; k < 3; ++k) {
                const int32x4_t next = vld1q_s32(corner[k + 1][channel]);
                rest = vaddq_s32(rest, vmulq_s32(vsubq_s32(next, previous), fr[k]));
                previous = next;
            }
            rest = vaddq_s32(rest, finalBias);
            const int32x4_t shifted = vaddq_s32(rest, vshrq_n_s32(rest, 16));
            const int32x4_t code =
                vandq_s32(vaddq_s32(initial, vshrq_n_s32(shifted, 16)), mask16);
            out[channel] = vdivq_f32(vcvtq_f32_s32(code), outScale);
        }
        const float32x4x3_t packed = { { out[0], out[1], out[2] } };
        vst3q_f32(destination + pixel * 3, packed);
    }
    for (; pixel < pixels; ++pixel) {
        renderQ15Pixel(clut, source + pixel * 3, destination + pixel * 3);
    }
}

// Fused CMM + ARGB pack, four pixels per iteration. The integer CMM math is
// the same as renderQ15Neon; the output stage mirrors pack.cpp exactly:
// code/65535, clamp, *255 + 0.5, truncate toward zero, clamp 0..255, opaque ARGB.
void renderQ15NeonArgb(const Clut& clut, const float* source, jint* destination, std::size_t pixels) {
    const int32x4_t zero = vdupq_n_s32(0);
    const int32x4_t mask16 = vdupq_n_s32(0xffff);
    const int32x4_t roundBias = vdupq_n_s32(0x7fff);
    const int32x4_t finalBias = vdupq_n_s32(0x8001);
    const int32x4_t fullCode = vdupq_n_s32(0xffff);
    const int32x4_t fieldLimit = vdupq_n_s32(65535);
    const int32x4_t highChannel = vdupq_n_s32(255);
    const float32x4_t scale = vdupq_n_f32(32767.0f);
    const float32x4_t outScale = vdupq_n_f32(65535.0f);
    const float32x4_t floatZero = vdupq_n_f32(0.0f);
    const float32x4_t floatOne = vdupq_n_f32(1.0f);
    const float32x4_t float255 = vdupq_n_f32(255.0f);
    const float32x4_t half = vdupq_n_f32(0.5f);
    int32x4_t span[3];
    int32x4_t stride[3];
    for (int c = 0; c < 3; ++c) {
        span[c] = vdupq_n_s32(clut.grid[c] - 1);
        stride[c] = vdupq_n_s32(clut.stride[c]);
    }
    std::size_t pixel = 0;
    for (; pixel + 4 <= pixels; pixel += 4) {
        const float32x4x3_t rgb = vld3q_f32(source + pixel * 3);
        int32x4_t encoded[3];
        for (int c = 0; c < 3; ++c) {
            const int32x4_t q = vcvtnq_s32_f32(vmulq_f32(rgb.val[c], scale));
            encoded[c] = vaddq_s32(vshlq_n_s32(q, 1), vshrq_n_s32(q, 14));
        }
        int32x4_t base = zero;
        int32x4_t fractions[3];
        int32x4_t steps[3];
        for (int c = 0; c < 3; ++c) {
            const int32x4_t product = vmulq_s32(encoded[c], span[c]);
            const int32x4_t n = vaddq_s32(product, roundBias);
            const int32x4_t high = vshrq_n_s32(n, 16);
            const int32x4_t low = vandq_s32(n, mask16);
            const uint32x4_t carry = vcgeq_s32(vaddq_s32(high, low), fieldLimit);
            const int32x4_t quotient = vsubq_s32(high, vreinterpretq_s32_u32(carry));
            const int32x4_t fixed = vaddq_s32(product, quotient);
            base = vaddq_s32(base, vmulq_s32(vshrq_n_s32(fixed, 16), stride[c]));
            fractions[c] = vandq_s32(fixed, mask16);
            steps[c] = vbslq_s32(vceqq_s32(encoded[c], fullCode), zero, stride[c]);
        }
        const uint32x4_t a = vcgeq_s32(fractions[0], fractions[1]);
        const uint32x4_t b = vcgeq_s32(fractions[1], fractions[2]);
        const uint32x4_t c = vcgeq_s32(fractions[0], fractions[2]);
        const uint32x4_t na = vmvnq_u32(a);
        const uint32x4_t nb = vmvnq_u32(b);
        const uint32x4_t nc = vmvnq_u32(c);
        const uint32x4_t first0 = vorrq_u32(vandq_u32(a, b), vandq_u32(vandq_u32(a, nb), c));
        const uint32x4_t first1 = vorrq_u32(vandq_u32(na, c), vandq_u32(vandq_u32(na, nc), b));
        const uint32x4_t second0 = vorrq_u32(vandq_u32(vandq_u32(a, nb), nc), vandq_u32(na, c));
        const uint32x4_t second1 = vorrq_u32(vandq_u32(a, b), vandq_u32(vandq_u32(na, nc), nb));
        const uint32x4_t third0 = vandq_u32(na, nc);
        const uint32x4_t third1 = vandq_u32(a, nb);
        const int32x4_t fFirst =
            vbslq_s32(first0, fractions[0], vbslq_s32(first1, fractions[1], fractions[2]));
        const int32x4_t fSecond =
            vbslq_s32(second0, fractions[0], vbslq_s32(second1, fractions[1], fractions[2]));
        const int32x4_t fThird =
            vbslq_s32(third0, fractions[0], vbslq_s32(third1, fractions[1], fractions[2]));
        const int32x4_t sFirst =
            vbslq_s32(first0, steps[0], vbslq_s32(first1, steps[1], steps[2]));
        const int32x4_t sSecond =
            vbslq_s32(second0, steps[0], vbslq_s32(second1, steps[1], steps[2]));
        const int32x4_t sThird =
            vbslq_s32(third0, steps[0], vbslq_s32(third1, steps[1], steps[2]));
        const int32x4_t idx1 = vaddq_s32(base, sFirst);
        const int32x4_t idx2 = vaddq_s32(idx1, sSecond);
        const int32x4_t idx3 = vaddq_s32(idx2, sThird);
        int32_t indexLane[4][4];
        vst1q_s32(indexLane[0], base);
        vst1q_s32(indexLane[1], idx1);
        vst1q_s32(indexLane[2], idx2);
        vst1q_s32(indexLane[3], idx3);
        int32_t corner[4][3][4];
        for (int lane = 0; lane < 4; ++lane) {
            for (int q = 0; q < 4; ++q) {
                const uint16_t* entry = clut.table + indexLane[q][lane];
                corner[q][0][lane] = entry[0];
                corner[q][1][lane] = entry[1];
                corner[q][2][lane] = entry[2];
            }
        }
        const int32x4_t fr[3] = { fFirst, fSecond, fThird };
        int32x4_t channels[3];
        for (int channel = 0; channel < 3; ++channel) {
            const int32x4_t initial = vld1q_s32(corner[0][channel]);
            int32x4_t previous = initial;
            int32x4_t rest = zero;
            for (int k = 0; k < 3; ++k) {
                const int32x4_t next = vld1q_s32(corner[k + 1][channel]);
                rest = vaddq_s32(rest, vmulq_s32(vsubq_s32(next, previous), fr[k]));
                previous = next;
            }
            rest = vaddq_s32(rest, finalBias);
            const int32x4_t shifted = vaddq_s32(rest, vshrq_n_s32(rest, 16));
            const int32x4_t code =
                vandq_s32(vaddq_s32(initial, vshrq_n_s32(shifted, 16)), mask16);
            // code/65535, clamp to [0,1], *255 + 0.5, truncate, clamp 0..255.
            const float32x4_t value = vdivq_f32(vcvtq_f32_s32(code), outScale);
            const float32x4_t clamped = vminnmq_f32(vmaxnmq_f32(value, floatZero), floatOne);
            const float32x4_t rounded = vaddq_f32(vmulq_f32(clamped, float255), half);
            channels[channel] = vminq_s32(vmaxq_s32(vcvtq_s32_f32(rounded), zero), highChannel);
        }
        const uint32x4_t packed = vorrq_u32(vdupq_n_u32(0xFF000000u),
            vorrq_u32(vshlq_n_u32(vreinterpretq_u32_s32(channels[0]), 16),
                vorrq_u32(vshlq_n_u32(vreinterpretq_u32_s32(channels[1]), 8),
                    vreinterpretq_u32_s32(channels[2]))));
        vst1q_u32(reinterpret_cast<uint32_t*>(destination + pixel), packed);
    }
    for (; pixel < pixels; ++pixel) {
        renderQ15PixelArgb(clut, source + pixel * 3, destination + pixel);
    }
}

#endif  // __aarch64__

bool allNormalizedScalar(const float* values, jsize size) {
    for (jsize i = 0; i < size; ++i) {
        const float value = values[i];
        if (!(value >= 0.0f && value <= 1.0f)) return false;
    }
    return true;
}

// Validates the packed table snapshot and fills [clut]. Reports failures
// through [env] with the same messages the original render entry used.
bool loadClut(JNIEnv* env, jobject tablesBuffer, Clut& clut) {
    const void* address = env->GetDirectBufferAddress(tablesBuffer);
    if (address == nullptr || reinterpret_cast<uintptr_t>(address) % alignof(int32_t) != 0) {
        fail(env, "java/lang/IllegalArgumentException", "Expected a direct, aligned output CMM table");
        return false;
    }
    const jlong capacity = env->GetDirectBufferCapacity(tablesBuffer);
    constexpr int64_t kHeaderBytes = 3 * static_cast<int64_t>(sizeof(int32_t));
    if (capacity < kHeaderBytes) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid output CMM table header");
        return false;
    }
    const int32_t* header = static_cast<const int32_t*>(address);
    // Validate every grid dimension before using any of them as a stride: an
    // out-of-range or signed-overflowing header must not reach the math below.
    for (int c = 0; c < 3; ++c) {
        if (header[c] < 2 || header[c] > 255) {
            fail(env, "java/lang/IllegalArgumentException", "Invalid output CMM grid size");
            return false;
        }
    }
    int64_t entries = 3;
    for (int c = 0; c < 3; ++c) entries *= header[c];
    const int64_t expectedBytes = kHeaderBytes + entries * static_cast<int64_t>(sizeof(uint16_t));
    if (static_cast<int64_t>(capacity) != expectedBytes) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid output CMM table payload size");
        return false;
    }
    // Grid dimensions are bounded to 255, so all strides fit int32_t and no
    // overflow is possible here. Only now is it safe to derive them.
    clut.stride[2] = 3;
    clut.stride[1] = header[2] * clut.stride[2];
    clut.stride[0] = header[1] * clut.stride[1];
    for (int c = 0; c < 3; ++c) clut.grid[c] = header[c];
    clut.table = reinterpret_cast<const uint16_t*>(header + 3);
    return true;
}

}  // namespace

// Kernel selectors shared with NativeOutputCmm.kt.
constexpr jint kKernelScalar = 0;
constexpr jint kKernelNeon = 1;

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_core_NativeOutputCmmBridge_isAArch64(JNIEnv*, jobject) {
#if defined(__aarch64__)
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

// tables layout (native order):
//   gridR, gridG, gridB (three jint) | CLUT table (jshort, 0..65535 per entry)
// The buffer is an immutable read-only snapshot; parallel tile workers share
// it without any lock or native handle to free.
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_NativeOutputCmmBridge_render(
    JNIEnv* env, jobject, jobject tablesBuffer, jfloatArray source,
    jfloatArray destination, jint kernel) {
    if (tablesBuffer == nullptr || source == nullptr || destination == nullptr) {
        fail(env, "java/lang/IllegalArgumentException", "Output CMM tables and arrays are required");
        return;
    }
    const jsize size = env->GetArrayLength(source);
    if (size % 3 != 0 || size != env->GetArrayLength(destination)) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid output CMM RGB tile shape");
        return;
    }
    Clut clut;
    if (!loadClut(env, tablesBuffer, clut)) return;
#if !defined(__aarch64__)
    (void)clut;
    (void)kernel;
    fail(env, "java/lang/UnsupportedOperationException", "The exact native output CMM requires ARM64");
    return;
#else
    if (kernel != kKernelScalar && kernel != kKernelNeon) {
        fail(env, "java/lang/IllegalArgumentException", "Unknown output CMM kernel");
        return;
    }
#endif
    const RoundToNearest rounding;
    if (!rounding.valid()) {
        fail(env, "java/lang/IllegalStateException", "Cannot set exact output CMM rounding mode");
        return;
    }
    // In-place callers (render(row, row)) pass the same array object; one
    // critical region covers both roles in that case.
    const bool inPlace = env->IsSameObject(source, destination) == JNI_TRUE;
    void* sourceCritical = env->GetPrimitiveArrayCritical(source, nullptr);
    if (sourceCritical == nullptr) return;
    float* destinationPointer = nullptr;
    if (inPlace) {
        destinationPointer = static_cast<float*>(sourceCritical);
    } else {
        void* target = env->GetPrimitiveArrayCritical(destination, nullptr);
        if (target == nullptr) {
            env->ReleasePrimitiveArrayCritical(source, sourceCritical, JNI_ABORT);
            return;
        }
        destinationPointer = static_cast<float*>(target);
    }
    // The Kotlin reference validates the whole tile before writing anything,
    // so a rejected tile must leave the destination untouched. Validate first,
    // then compute; NaN and infinities fail the same closed-range test.
    const float* values = static_cast<const float*>(sourceCritical);
#if defined(__aarch64__)
    const bool valid = kernel == kKernelNeon ? allNormalizedNeon(values, size)
                                             : allNormalizedScalar(values, size);
#else
    const bool valid = allNormalizedScalar(values, size);
#endif
    if (!valid) {
        env->ReleasePrimitiveArrayCritical(source, sourceCritical, JNI_ABORT);
        if (!inPlace) {
            env->ReleasePrimitiveArrayCritical(destination, destinationPointer, JNI_ABORT);
        }
        fail(env, "java/lang/IllegalArgumentException", "Expected normalized working RGB");
        return;
    }
#if defined(__aarch64__)
    if (kernel == kKernelNeon) {
        renderQ15Neon(clut, values, destinationPointer, static_cast<std::size_t>(size) / 3);
    } else {
        renderQ15(clut, values, destinationPointer, static_cast<std::size_t>(size) / 3);
    }
#else
    renderQ15(clut, values, destinationPointer, static_cast<std::size_t>(size) / 3);
#endif
    env->ReleasePrimitiveArrayCritical(source, sourceCritical, inPlace ? 0 : JNI_ABORT);
    if (!inPlace) {
        env->ReleasePrimitiveArrayCritical(destination, destinationPointer, 0);
    }
}

// Fused working RGB -> opaque ARGB band entry. Same table snapshot and kernel
// selectors as render(); `pixels` pixels are read from source starting at
// sourceOffset (in pixels) and written to destination starting at
// destinationOffset. Output is bit-identical to render() + pack.cpp quantize.
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_NativeOutputCmmBridge_renderArgb(
    JNIEnv* env, jobject, jobject tablesBuffer, jfloatArray source, jintArray destination,
    jint pixels, jint sourceOffset, jint destinationOffset, jint kernel) {
    if (tablesBuffer == nullptr || source == nullptr || destination == nullptr) {
        fail(env, "java/lang/IllegalArgumentException", "Output CMM tables and arrays are required");
        return;
    }
    const jsize sourceLength = env->GetArrayLength(source);
    const jsize destinationLength = env->GetArrayLength(destination);
    if (sourceLength % 3 != 0 || pixels < 0 || sourceOffset < 0 || destinationOffset < 0 ||
        static_cast<int64_t>(sourceOffset) + pixels > sourceLength / 3 ||
        static_cast<int64_t>(destinationOffset) + pixels > destinationLength) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid output CMM ARGB tile shape");
        return;
    }
    Clut clut;
    if (!loadClut(env, tablesBuffer, clut)) return;
#if !defined(__aarch64__)
    (void)clut; (void)kernel; (void)pixels; (void)sourceOffset; (void)destinationOffset;
    fail(env, "java/lang/UnsupportedOperationException", "The exact native output CMM requires ARM64");
    return;
#else
    if (kernel != kKernelScalar && kernel != kKernelNeon) {
        fail(env, "java/lang/IllegalArgumentException", "Unknown output CMM kernel");
        return;
    }
#endif
    const RoundToNearest rounding;
    if (!rounding.valid()) {
        fail(env, "java/lang/IllegalStateException", "Cannot set exact output CMM rounding mode");
        return;
    }
    if (pixels == 0) return;
    void* sourceCritical = env->GetPrimitiveArrayCritical(source, nullptr);
    if (sourceCritical == nullptr) return;
    void* destinationCritical = env->GetPrimitiveArrayCritical(destination, nullptr);
    if (destinationCritical == nullptr) {
        env->ReleasePrimitiveArrayCritical(source, sourceCritical, JNI_ABORT);
        return;
    }
    const float* values = static_cast<const float*>(sourceCritical) +
        static_cast<jsize>(sourceOffset) * 3;
    jint* output = static_cast<jint*>(destinationCritical) + destinationOffset;
    const jsize span = pixels * 3;
#if defined(__aarch64__)
    const bool valid = kernel == kKernelNeon ? allNormalizedNeon(values, span)
                                             : allNormalizedScalar(values, span);
#else
    const bool valid = allNormalizedScalar(values, span);
#endif
    if (!valid) {
        env->ReleasePrimitiveArrayCritical(source, sourceCritical, JNI_ABORT);
        env->ReleasePrimitiveArrayCritical(destination, destinationCritical, JNI_ABORT);
        fail(env, "java/lang/IllegalArgumentException", "Expected normalized working RGB");
        return;
    }
#if defined(__aarch64__)
    if (kernel == kKernelNeon) {
        renderQ15NeonArgb(clut, values, output, static_cast<std::size_t>(pixels));
    } else {
        renderQ15Argb(clut, values, output, static_cast<std::size_t>(pixels));
    }
#else
    renderQ15Argb(clut, values, output, static_cast<std::size_t>(pixels));
#endif
    env->ReleasePrimitiveArrayCritical(source, sourceCritical, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(destination, destinationCritical, 0);
}
