#pragma once

// Exact port of dev.cxo.filmpack.core.NativeGrain8Patch (renderRgbQ15 plus the
// normalized / source-layout bridges). The arithmetic is integer except for a
// single float<->Q15 rounding step (ties-to-even), so the output matches the
// Kotlin reference bit for bit on every input the Kotlin API accepts. Callers
// must compile with -fno-fast-math -ffp-contract=off -frounding-math and run
// under FE_TONEAREST.
#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace cxograin {

struct Kernel {
    int32_t patchWidth;
    int32_t period;
    bool monochrome;
    const uint8_t* pixels;    // packed RGB8 patch, patchWidth*patchHeight*3 bytes
    const int32_t* amplitude; // 256 nonnegative entries
};

// Kotlin `Int.shr 1`: sign-filling shift right of the 32-bit pattern.
inline int32_t arithmeticShiftRight1(int32_t value) {
    return value < 0 ? ~(~value >> 1) : value >> 1;
}

inline int16_t clampQ15(int32_t value) {
    if (value < 0) return 0;
    if (value > 32767) return 32767;
    return static_cast<int16_t>(value);
}

// One pixel of renderRgbQ15: luma index, 256-entry amplitude LUT and the
// 3-channel patch gather. `red/green/blue` are the Q15 input values.
template <bool Monochrome>
inline void applyPixel(const Kernel& kernel, int32_t red, int32_t green, int32_t blue,
                       int32_t patchX, int32_t patchY, int16_t* out) {
    const int32_t luma = (77 * red + 153 * green + 26 * blue) >> 15;
    if (luma < 1) {
        out[0] = static_cast<int16_t>(red);
        out[1] = static_cast<int16_t>(green);
        out[2] = static_cast<int16_t>(blue);
        return;
    }
    const int32_t index = (patchY * kernel.patchWidth + patchX) * 3;
    const int32_t strength = kernel.amplitude[luma];
    const int32_t gr = static_cast<int32_t>(kernel.pixels[index + 1]) - 127;
    const int32_t rr = Monochrome ? gr : static_cast<int32_t>(kernel.pixels[index]) - 127;
    const int32_t br = Monochrome ? gr : static_cast<int32_t>(kernel.pixels[index + 2]) - 127;
    // strength <= Int.MAX_VALUE/128 and |rr| <= 128, so the product fits in
    // int32; widen so the multiply is unambiguously defined, then keep the
    // Kotlin 32-bit `shr 1` semantics on the low 32 bits.
    const int32_t dr = static_cast<int32_t>(static_cast<int64_t>(strength) * rr);
    const int32_t dg = static_cast<int32_t>(static_cast<int64_t>(strength) * gr);
    const int32_t db = static_cast<int32_t>(static_cast<int64_t>(strength) * br);
    out[0] = clampQ15(red + arithmeticShiftRight1(dr));
    out[1] = clampQ15(green + arithmeticShiftRight1(dg));
    out[2] = clampQ15(blue + arithmeticShiftRight1(db));
}

// Scalar reference kernel. Phase (xOffset+column) % period and
// (yOffset+row) % period are incremental wrap counters: one modulo per call
// instead of one per pixel, identical to the Kotlin remainder because the
// coordinates are validated nonnegative.
template <bool Monochrome>
void renderQ15Scalar(const Kernel& kernel, const int16_t* source, int16_t* destination,
                     int32_t width, int32_t height, int32_t xOffset, int32_t yOffset) {
    int32_t patchY = yOffset % kernel.period;
    for (int32_t row = 0; row < height; ++row) {
        int32_t phase = xOffset % kernel.period;
        const int32_t rowPatchBase = patchY * kernel.patchWidth * 3;
        int64_t index = static_cast<int64_t>(row) * width * 3;
        for (int32_t column = 0; column < width; ++column, index += 3) {
            const int32_t red = source[index];
            const int32_t green = source[index + 1];
            const int32_t blue = source[index + 2];
            const int32_t luma = (77 * red + 153 * green + 26 * blue) >> 15;
            if (luma < 1) {
                destination[index] = static_cast<int16_t>(red);
                destination[index + 1] = static_cast<int16_t>(green);
                destination[index + 2] = static_cast<int16_t>(blue);
            } else {
                const int32_t patchIndex = rowPatchBase + phase * 3;
                const int32_t strength = kernel.amplitude[luma];
                const int32_t gr = static_cast<int32_t>(kernel.pixels[patchIndex + 1]) - 127;
                const int32_t rr = Monochrome ? gr : static_cast<int32_t>(kernel.pixels[patchIndex]) - 127;
                const int32_t br = Monochrome ? gr : static_cast<int32_t>(kernel.pixels[patchIndex + 2]) - 127;
                const int32_t dr = static_cast<int32_t>(static_cast<int64_t>(strength) * rr);
                const int32_t dg = static_cast<int32_t>(static_cast<int64_t>(strength) * gr);
                const int32_t db = static_cast<int32_t>(static_cast<int64_t>(strength) * br);
                destination[index] = clampQ15(red + arithmeticShiftRight1(dr));
                destination[index + 1] = clampQ15(green + arithmeticShiftRight1(dg));
                destination[index + 2] = clampQ15(blue + arithmeticShiftRight1(db));
            }
            if (++phase == kernel.period) phase = 0;
        }
        if (++patchY == kernel.period) patchY = 0;
    }
}

// ARM64 kernel: vld3q_s16 deinterleaves eight pixels and the luma dot product
// runs on two s32x4 halves; the per-pixel amplitude LUT and patch gather stay
// scalar (AArch64 has no gather). Both halves keep the scalar integer
// semantics, so the output is bit-identical to renderQ15Scalar.
#if defined(__aarch64__)
template <bool Monochrome>
void renderQ15Neon(const Kernel& kernel, const int16_t* source, int16_t* destination,
                   int32_t width, int32_t height, int32_t xOffset, int32_t yOffset) {
    const int32_t period = kernel.period;
    const int32_t patchWidth = kernel.patchWidth;
    int32_t patchY = yOffset % period;
    for (int32_t row = 0; row < height; ++row) {
        int32_t phase = xOffset % period;
        const int32_t rowPatchBase = patchY * patchWidth * 3;
        int64_t rowIndex = static_cast<int64_t>(row) * width * 3;
        int32_t column = 0;
        // Eight pixels at a time: 24 shorts fit one vld3q_s16, so the inputs
        // are loaded before any output of the group is written (in-place safe).
        for (; column + 8 <= width; column += 8) {
            const int16_t* base = source + rowIndex;
            int16x8x3_t rgb = vld3q_s16(base);
            const int32x4_t k77 = vdupq_n_s32(77);
            const int32x4_t k153 = vdupq_n_s32(153);
            const int32x4_t k26 = vdupq_n_s32(26);
            int32x4_t lo = vaddq_s32(vaddq_s32(vmulq_s32(vmovl_s16(vget_low_s16(rgb.val[0])), k77),
                                               vmulq_s32(vmovl_s16(vget_low_s16(rgb.val[1])), k153)),
                                      vmulq_s32(vmovl_s16(vget_low_s16(rgb.val[2])), k26));
            int32x4_t hi = vaddq_s32(vaddq_s32(vmulq_s32(vmovl_s16(vget_high_s16(rgb.val[0])), k77),
                                               vmulq_s32(vmovl_s16(vget_high_s16(rgb.val[1])), k153)),
                                      vmulq_s32(vmovl_s16(vget_high_s16(rgb.val[2])), k26));
            int32_t luma[8];
            vst1q_s32(luma, vshrq_n_s32(lo, 15));
            vst1q_s32(luma + 4, vshrq_n_s32(hi, 15));
            // Store the deinterleaved planes to the stack instead of lane
            // extraction: a variable vgetq_lane lowers to a slow move.
            int16_t planeR[8];
            int16_t planeG[8];
            int16_t planeB[8];
            vst1q_s16(planeR, rgb.val[0]);
            vst1q_s16(planeG, rgb.val[1]);
            vst1q_s16(planeB, rgb.val[2]);
            int64_t index = rowIndex;
            for (int32_t i = 0; i < 8; ++i, index += 3) {
                const int32_t red = planeR[i];
                const int32_t green = planeG[i];
                const int32_t blue = planeB[i];
                const int32_t value = luma[i];
                if (value < 1) {
                    destination[index] = static_cast<int16_t>(red);
                    destination[index + 1] = static_cast<int16_t>(green);
                    destination[index + 2] = static_cast<int16_t>(blue);
                } else {
                    const int32_t patchIndex = rowPatchBase + phase * 3;
                    const int32_t strength = kernel.amplitude[value];
                    const int32_t gr = static_cast<int32_t>(kernel.pixels[patchIndex + 1]) - 127;
                    const int32_t rr = Monochrome ? gr : static_cast<int32_t>(kernel.pixels[patchIndex]) - 127;
                    const int32_t br = Monochrome ? gr : static_cast<int32_t>(kernel.pixels[patchIndex + 2]) - 127;
                    const int32_t dr = static_cast<int32_t>(static_cast<int64_t>(strength) * rr);
                    const int32_t dg = static_cast<int32_t>(static_cast<int64_t>(strength) * gr);
                    const int32_t db = static_cast<int32_t>(static_cast<int64_t>(strength) * br);
                    destination[index] = clampQ15(red + arithmeticShiftRight1(dr));
                    destination[index + 1] = clampQ15(green + arithmeticShiftRight1(dg));
                    destination[index + 2] = clampQ15(blue + arithmeticShiftRight1(db));
                }
                if (++phase == period) phase = 0;
            }
            rowIndex += 24;
        }
        for (; column < width; ++column, rowIndex += 3) {
            const int32_t red = source[rowIndex];
            const int32_t green = source[rowIndex + 1];
            const int32_t blue = source[rowIndex + 2];
            const int32_t luma = (77 * red + 153 * green + 26 * blue) >> 15;
            if (luma < 1) {
                destination[rowIndex] = static_cast<int16_t>(red);
                destination[rowIndex + 1] = static_cast<int16_t>(green);
                destination[rowIndex + 2] = static_cast<int16_t>(blue);
            } else {
                const int32_t patchIndex = rowPatchBase + phase * 3;
                const int32_t strength = kernel.amplitude[luma];
                const int32_t gr = static_cast<int32_t>(kernel.pixels[patchIndex + 1]) - 127;
                const int32_t rr = Monochrome ? gr : static_cast<int32_t>(kernel.pixels[patchIndex]) - 127;
                const int32_t br = Monochrome ? gr : static_cast<int32_t>(kernel.pixels[patchIndex + 2]) - 127;
                const int32_t dr = static_cast<int32_t>(static_cast<int64_t>(strength) * rr);
                const int32_t dg = static_cast<int32_t>(static_cast<int64_t>(strength) * gr);
                const int32_t db = static_cast<int32_t>(static_cast<int64_t>(strength) * br);
                destination[rowIndex] = clampQ15(red + arithmeticShiftRight1(dr));
                destination[rowIndex + 1] = clampQ15(green + arithmeticShiftRight1(dg));
                destination[rowIndex + 2] = clampQ15(blue + arithmeticShiftRight1(db));
            }
            if (++phase == period) phase = 0;
        }
        if (++patchY == period) patchY = 0;
    }
}
#endif

template <bool Monochrome>
inline void dispatchQ15(const Kernel& kernel, int32_t which, const int16_t* source, int16_t* destination,
                        int32_t width, int32_t height, int32_t xOffset, int32_t yOffset) {
#if defined(__aarch64__)
    if (which == 1) {
        renderQ15Neon<Monochrome>(kernel, source, destination, width, height, xOffset, yOffset);
        return;
    }
#else
    (void)which;
#endif
    renderQ15Scalar<Monochrome>(kernel, source, destination, width, height, xOffset, yOffset);
}

// Math.rint((value * 32767f).toDouble()).toInt().toShort()
// value*32767f is a binary32 exactly representable in binary64, so rounding it
// to an integer in FE_TONEAREST with lrintf (a single FCVTNS on ARM64) is the
// same integer as rint(double). Validated bit for bit against the Kotlin
// reference in NativeGrainKernelTest.
inline int16_t quantize(float value) {
    return static_cast<int16_t>(static_cast<int32_t>(std::lrintf(value * 32767.f)));
}

// Q15 short -> Float / 32767f, as in the Kotlin bridge.
inline float dequantize(int16_t value) {
    return static_cast<float>(value) / 32767.f;
}

// One-pass normalized bridge: quantize, apply the integer kernel and
// dequantize without materializing the Kotlin reference's temporary Q15 array.
template <bool Monochrome>
void renderNormalized(const Kernel& kernel, const float* source, float* destination,
                      int32_t width, int32_t height, int32_t xOffset, int32_t yOffset) {
    int32_t patchY = yOffset % kernel.period;
    for (int32_t row = 0; row < height; ++row) {
        int32_t phase = xOffset % kernel.period;
        int64_t index = static_cast<int64_t>(row) * width * 3;
        for (int32_t column = 0; column < width; ++column, index += 3) {
            const int16_t red = quantize(source[index]);
            const int16_t green = quantize(source[index + 1]);
            const int16_t blue = quantize(source[index + 2]);
            int16_t out[3];
            applyPixel<Monochrome>(kernel, red, green, blue, phase, patchY, out);
            destination[index] = dequantize(out[0]);
            destination[index + 1] = dequantize(out[1]);
            destination[index + 2] = dequantize(out[2]);
            if (++phase == kernel.period) phase = 0;
        }
        if (++patchY == kernel.period) patchY = 0;
    }
}

// Source-layout gather coordinates: the same `when` tables as Kotlin
// renderInSourceLayout, evaluated at compile time per orientation so the
// per-pixel loop has no switch (C-16).
template <int Orientation>
inline int32_t sourceX(int32_t dx, int32_t dy, int32_t width) {
    static_assert(Orientation >= 0 && Orientation <= 7, "orientation 0..7");
    if constexpr (Orientation == 0 || Orientation == 3) return dx;
    else if constexpr (Orientation == 1 || Orientation == 2) return width - 1 - dx;
    else if constexpr (Orientation == 4 || Orientation == 5) return dy;
    else return width - 1 - dy;
}

template <int Orientation>
inline int32_t sourceY(int32_t dx, int32_t dy, int32_t height) {
    static_assert(Orientation >= 0 && Orientation <= 7, "orientation 0..7");
    if constexpr (Orientation == 0 || Orientation == 1) return dy;
    else if constexpr (Orientation == 2 || Orientation == 3) return height - 1 - dy;
    else if constexpr (Orientation == 4 || Orientation == 7) return dx;
    else return height - 1 - dx;
}

// Pointwise source-layout pass. The Kotlin reference gathers the oriented
// tile into a scratch array, runs renderRgbQ15 on it and scatters it back;
// grain is pointwise, so applying the kernel directly to each source pixel at
// its display coordinate (dx,dy) is the same mapping. Each source pixel is
// read and written in the same iteration, so in-place operation is safe.
template <bool Monochrome, bool Normalized, int Orientation>
void renderSourceLayout(const Kernel& kernel, const void* source, void* destination,
                        int32_t width, int32_t height,
                        int32_t dw, int32_t dh, int32_t ox, int32_t oy) {
    const int16_t* srcQ15 = static_cast<const int16_t*>(source);
    int16_t* dstQ15 = static_cast<int16_t*>(destination);
    const float* srcF = static_cast<const float*>(source);
    float* dstF = static_cast<float*>(destination);
    int32_t patchY = oy % kernel.period;
    for (int32_t dy = 0; dy < dh; ++dy) {
        int32_t phase = ox % kernel.period;
        for (int32_t dx = 0; dx < dw; ++dx) {
            const int32_t sx = sourceX<Orientation>(dx, dy, width);
            const int32_t sy = sourceY<Orientation>(dx, dy, height);
            // Source-layout pixel (sx,sy) keeps its slot; it receives the grain
            // of its display coordinate (dx,dy), matching the Kotlin gather,
            // renderRgbQ15 on the display tile, and scatter back.
            const int64_t index = (static_cast<int64_t>(sy) * width + sx) * 3;
            if (Normalized) {
                const int16_t red = quantize(srcF[index]);
                const int16_t green = quantize(srcF[index + 1]);
                const int16_t blue = quantize(srcF[index + 2]);
                int16_t out[3];
                applyPixel<Monochrome>(kernel, red, green, blue, phase, patchY, out);
                dstF[index] = dequantize(out[0]);
                dstF[index + 1] = dequantize(out[1]);
                dstF[index + 2] = dequantize(out[2]);
            } else {
                int16_t out[3];
                applyPixel<Monochrome>(kernel, srcQ15[index], srcQ15[index + 1], srcQ15[index + 2],
                                       phase, patchY, out);
                dstQ15[index] = out[0];
                dstQ15[index + 1] = out[1];
                dstQ15[index + 2] = out[2];
            }
            if (++phase == kernel.period) phase = 0;
        }
        if (++patchY == kernel.period) patchY = 0;
    }
}

// Runtime orientation -> compile-time instance. The orientation was validated
// to 0..7 by the caller (validSourceLayout); the default is unreachable.
template <bool Monochrome, bool Normalized>
inline void renderSourceLayoutOriented(const Kernel& kernel, const void* source, void* destination,
                                       int32_t width, int32_t height, int32_t orientation,
                                       int32_t dw, int32_t dh, int32_t ox, int32_t oy) {
    switch (orientation) {
        case 0: renderSourceLayout<Monochrome, Normalized, 0>(kernel, source, destination, width, height, dw, dh, ox, oy); break;
        case 1: renderSourceLayout<Monochrome, Normalized, 1>(kernel, source, destination, width, height, dw, dh, ox, oy); break;
        case 2: renderSourceLayout<Monochrome, Normalized, 2>(kernel, source, destination, width, height, dw, dh, ox, oy); break;
        case 3: renderSourceLayout<Monochrome, Normalized, 3>(kernel, source, destination, width, height, dw, dh, ox, oy); break;
        case 4: renderSourceLayout<Monochrome, Normalized, 4>(kernel, source, destination, width, height, dw, dh, ox, oy); break;
        case 5: renderSourceLayout<Monochrome, Normalized, 5>(kernel, source, destination, width, height, dw, dh, ox, oy); break;
        case 6: renderSourceLayout<Monochrome, Normalized, 6>(kernel, source, destination, width, height, dw, dh, ox, oy); break;
        case 7: renderSourceLayout<Monochrome, Normalized, 7>(kernel, source, destination, width, height, dw, dh, ox, oy); break;
        default: renderSourceLayout<Monochrome, Normalized, 0>(kernel, source, destination, width, height, dw, dh, ox, oy); break;
    }
}

}  // namespace cxograin
