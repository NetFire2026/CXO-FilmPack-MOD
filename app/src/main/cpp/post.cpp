#include <jni.h>

#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>

// Exact native port of PostProcessTransform's per-pixel 65^3 tetrahedral
// evaluator (applyRgb16InPlace / applyLinearQ15InPlace) and the RAW scaled
// cache gain lookup (applyScaledLinearRgb16ToQ15). The Kotlin reference stays
// the gold implementation and the fallback: this file adds a faster evaluator
// with the same binary32 operation order and rounding, no new numeric
// behaviour.
//
// Numeric contract reproduced exactly from PostProcessTransform.kt:
//   * input index = min(trunc(v), 63); fraction = v - index (v >= 0 here);
//   * the six-tetrahedron branch tree selects p1/p2 and f1/f2/f3 exactly as
//     the Kotlin if/else chain;
//   * result[c] = clamp(((t0 + f1*(t1-t0)) + f2*(t2-t1)) + f3*(t3-t2), 0, 1)
//     evaluated left to right with separate multiplies and adds (no FMA);
//   * output code = floor(result * scale + 0.5f) clamped to the carrier range,
//     which is Kotlin Float.roundToInt() for every non-negative finite input.
// The Kotlin `pixels[i].toInt() and 65535` carrier read is the unsigned 16-bit
// value; the Q15 path reads a signed short and clamps negatives to zero
// (`coerceIn(0, 32767)`), and both are reproduced literally below.

namespace {

void fail(JNIEnv* env, const char* type, const char* message) {
    jclass exception = env->FindClass(type);
    if (exception != nullptr) {
        env->ThrowNew(exception, message);
        env->DeleteLocalRef(exception);
    }
}

// Kotlin `64f / 65535f`, rounded to binary32 at compile time on both sides.
constexpr float kRgbScale = 64.0f / 65535.0f;
constexpr jsize kGridFloats = 65 * 65 * 65 * 3;
constexpr jsize kLinearCoordinates = 32768;
constexpr jsize kGainEntries = 65536;

inline void sample(const float* table, float rr, float gg, float bb, float out[3]) {
    int r = static_cast<int>(rr);
    if (r > 63) r = 63;
    int g = static_cast<int>(gg);
    if (g > 63) g = 63;
    int b = static_cast<int>(bb);
    if (b > 63) b = 63;
    const float fr = rr - static_cast<float>(r);
    const float fg = gg - static_cast<float>(g);
    const float fb = bb - static_cast<float>(b);
    const int base = ((r * 65 + g) * 65 + b) * 3;
    constexpr int sr = 12675;
    constexpr int sg = 195;
    constexpr int sb = 3;
    int p1;
    int p2;
    float f1;
    float f2;
    float f3;
    if (fr >= fg) {
        if (fg >= fb) {
            p1 = base + sr; p2 = p1 + sg; f1 = fr; f2 = fg; f3 = fb;
        } else if (fr >= fb) {
            p1 = base + sr; p2 = p1 + sb; f1 = fr; f2 = fb; f3 = fg;
        } else {
            p1 = base + sb; p2 = p1 + sr; f1 = fb; f2 = fr; f3 = fg;
        }
    } else {
        if (fr >= fb) {
            p1 = base + sg; p2 = p1 + sr; f1 = fg; f2 = fr; f3 = fb;
        } else if (fg >= fb) {
            p1 = base + sg; p2 = p1 + sb; f1 = fg; f2 = fb; f3 = fr;
        } else {
            p1 = base + sb; p2 = p1 + sg; f1 = fb; f2 = fg; f3 = fr;
        }
    }
    const int end = base + sr + sg + sb;
    for (int c = 0; c < 3; ++c) {
        const float t0 = table[base + c];
        const float t1 = table[p1 + c];
        const float t2 = table[p2 + c];
        const float t3 = table[end + c];
        float v = t0 + f1 * (t1 - t0);
        v = v + f2 * (t2 - t1);
        v = v + f3 * (t3 - t2);
        if (v < 0.0f) v = 0.0f;
        else if (v > 1.0f) v = 1.0f;
        out[c] = v;
    }
}

// Kotlin `(value * scale).roundToInt().coerceIn(0, maxCode)` for value in
// [0, 1]. Kotlin/JVM roundToInt() is java.lang.Math.round(float): its exact
// bit algorithm, not floor(a + 0.5f), because the float add rounds differently
// just below half-integer boundaries at powers of two (e.g. 0.49999997f).
inline int roundToInt(float a) {
    uint32_t bits;
    std::memcpy(&bits, &a, sizeof(bits));
    const int biasedExponent = static_cast<int>((bits & 0x7F800000u) >> 23);
    const int shift = (24 - 2 + 127) - biasedExponent;
    if ((shift & -32) == 0) {
        uint32_t r = (bits & 0x007FFFFFu) | 0x00800000u;
        const int signedR = (bits & 0x80000000u) != 0u ? -static_cast<int>(r) : static_cast<int>(r);
        return ((signedR >> shift) + 1) >> 1;
    }
    return static_cast<int>(a);
}

inline int16_t encode(float value, float scale, int maxCode) {
    int code = roundToInt(value * scale);
    if (code < 0) code = 0;
    else if (code > maxCode) code = maxCode;
    return static_cast<int16_t>(code);
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_core_NativePostBridge_isAArch64(JNIEnv*, jobject) {
#if defined(__aarch64__)
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

// applyRgb16InPlace: encoded sRGB RGB16 -> tetrahedral grid -> RGB16.
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_NativePostBridge_applyRgb16(
    JNIEnv* env, jobject, jshortArray pixels, jfloatArray grid) {
    if (pixels == nullptr || grid == nullptr) {
        fail(env, "java/lang/IllegalArgumentException", "Post transform pixels and grid are required");
        return;
    }
    const jsize size = env->GetArrayLength(pixels);
    if (size % 3 != 0) {
        fail(env, "java/lang/IllegalArgumentException", "Post transform RGB array must be 3-aligned");
        return;
    }
    if (env->GetArrayLength(grid) != kGridFloats) {
        fail(env, "java/lang/IllegalArgumentException", "Post transform grid must be 65^3 RGB");
        return;
    }
    void* pixelsCritical = env->GetPrimitiveArrayCritical(pixels, nullptr);
    if (pixelsCritical == nullptr) return;
    void* gridCritical = env->GetPrimitiveArrayCritical(grid, nullptr);
    if (gridCritical == nullptr) {
        env->ReleasePrimitiveArrayCritical(pixels, pixelsCritical, JNI_ABORT);
        return;
    }
    const float* table = static_cast<const float*>(gridCritical);
    int16_t* values = static_cast<int16_t*>(pixelsCritical);
    for (jsize i = 0; i < size; i += 3) {
        const float rr = static_cast<float>(static_cast<uint16_t>(values[i])) * kRgbScale;
        const float gg = static_cast<float>(static_cast<uint16_t>(values[i + 1])) * kRgbScale;
        const float bb = static_cast<float>(static_cast<uint16_t>(values[i + 2])) * kRgbScale;
        float out[3];
        sample(table, rr, gg, bb, out);
        values[i] = encode(out[0], 65535.0f, 65535);
        values[i + 1] = encode(out[1], 65535.0f, 65535);
        values[i + 2] = encode(out[2], 65535.0f, 65535);
    }
    env->ReleasePrimitiveArrayCritical(grid, gridCritical, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(pixels, pixelsCritical, 0);
}

// applyLinearQ15InPlace: linear Q15 -> linearCoordinates -> linear grid -> Q15.
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_NativePostBridge_applyLinearQ15(
    JNIEnv* env, jobject, jshortArray pixels, jfloatArray linearGrid, jfloatArray coordinates) {
    if (pixels == nullptr || linearGrid == nullptr || coordinates == nullptr) {
        fail(env, "java/lang/IllegalArgumentException", "Post transform pixels, grid and coordinates are required");
        return;
    }
    const jsize size = env->GetArrayLength(pixels);
    if (size % 3 != 0) {
        fail(env, "java/lang/IllegalArgumentException", "Post transform Q15 array must be 3-aligned");
        return;
    }
    if (env->GetArrayLength(linearGrid) != kGridFloats) {
        fail(env, "java/lang/IllegalArgumentException", "Post transform linear grid must be 65^3 RGB");
        return;
    }
    if (env->GetArrayLength(coordinates) != kLinearCoordinates) {
        fail(env, "java/lang/IllegalArgumentException", "Post transform coordinate table must have 32768 entries");
        return;
    }
    void* pixelsCritical = env->GetPrimitiveArrayCritical(pixels, nullptr);
    if (pixelsCritical == nullptr) return;
    void* gridCritical = env->GetPrimitiveArrayCritical(linearGrid, nullptr);
    if (gridCritical == nullptr) {
        env->ReleasePrimitiveArrayCritical(pixels, pixelsCritical, JNI_ABORT);
        return;
    }
    void* coordinateCritical = env->GetPrimitiveArrayCritical(coordinates, nullptr);
    if (coordinateCritical == nullptr) {
        env->ReleasePrimitiveArrayCritical(linearGrid, gridCritical, JNI_ABORT);
        env->ReleasePrimitiveArrayCritical(pixels, pixelsCritical, JNI_ABORT);
        return;
    }
    const float* table = static_cast<const float*>(gridCritical);
    const float* coord = static_cast<const float*>(coordinateCritical);
    int16_t* values = static_cast<int16_t*>(pixelsCritical);
    for (jsize i = 0; i < size; i += 3) {
        int ir = values[i];
        int ig = values[i + 1];
        int ib = values[i + 2];
        if (ir < 0) ir = 0;
        if (ig < 0) ig = 0;
        if (ib < 0) ib = 0;
        float out[3];
        sample(table, coord[ir], coord[ig], coord[ib], out);
        values[i] = encode(out[0], 32767.0f, 32767);
        values[i + 1] = encode(out[1], 32767.0f, 32767);
        values[i + 2] = encode(out[2], 32767.0f, 32767);
    }
    env->ReleasePrimitiveArrayCritical(coordinates, coordinateCritical, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(linearGrid, gridCritical, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(pixels, pixelsCritical, 0);
}

// applyScaledLinearRgb16ToQ15 gain lookup: destination[i] = gains[c][source[i]].
// Pure integer table lookup; in-place callers pass the same array object.
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_NativePostBridge_applyGains(
    JNIEnv* env, jobject, jshortArray source, jshortArray destination,
    jshortArray gains0, jshortArray gains1, jshortArray gains2) {
    if (source == nullptr || destination == nullptr || gains0 == nullptr ||
        gains1 == nullptr || gains2 == nullptr) {
        fail(env, "java/lang/IllegalArgumentException", "Post transform gain tables and arrays are required");
        return;
    }
    const jsize size = env->GetArrayLength(source);
    if (size != env->GetArrayLength(destination) || size % 3 != 0) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid post transform RGB array shape");
        return;
    }
    if (env->GetArrayLength(gains0) != kGainEntries ||
        env->GetArrayLength(gains1) != kGainEntries ||
        env->GetArrayLength(gains2) != kGainEntries) {
        fail(env, "java/lang/IllegalArgumentException", "Post transform gain table must have 65536 entries");
        return;
    }
    const bool inPlace = env->IsSameObject(source, destination) == JNI_TRUE;
    void* sourceCritical = env->GetPrimitiveArrayCritical(source, nullptr);
    if (sourceCritical == nullptr) return;
    void* destinationCritical = sourceCritical;
    if (!inPlace) {
        destinationCritical = env->GetPrimitiveArrayCritical(destination, nullptr);
        if (destinationCritical == nullptr) {
            env->ReleasePrimitiveArrayCritical(source, sourceCritical, JNI_ABORT);
            return;
        }
    }
    void* gains0Critical = env->GetPrimitiveArrayCritical(gains0, nullptr);
    void* gains1Critical = gains0Critical != nullptr
        ? env->GetPrimitiveArrayCritical(gains1, nullptr) : nullptr;
    void* gains2Critical = gains1Critical != nullptr
        ? env->GetPrimitiveArrayCritical(gains2, nullptr) : nullptr;
    if (gains2Critical == nullptr) {
        if (gains1Critical != nullptr) env->ReleasePrimitiveArrayCritical(gains1, gains1Critical, JNI_ABORT);
        if (gains0Critical != nullptr) env->ReleasePrimitiveArrayCritical(gains0, gains0Critical, JNI_ABORT);
        if (!inPlace) env->ReleasePrimitiveArrayCritical(destination, destinationCritical, JNI_ABORT);
        env->ReleasePrimitiveArrayCritical(source, sourceCritical, JNI_ABORT);
        return;
    }
    const int16_t* src = static_cast<const int16_t*>(sourceCritical);
    int16_t* dst = static_cast<int16_t*>(destinationCritical);
    const int16_t* g0 = static_cast<const int16_t*>(gains0Critical);
    const int16_t* g1 = static_cast<const int16_t*>(gains1Critical);
    const int16_t* g2 = static_cast<const int16_t*>(gains2Critical);
    for (jsize i = 0; i < size; i += 3) {
        const uint16_t r = static_cast<uint16_t>(src[i]);
        const uint16_t g = static_cast<uint16_t>(src[i + 1]);
        const uint16_t b = static_cast<uint16_t>(src[i + 2]);
        dst[i] = g0[r];
        dst[i + 1] = g1[g];
        dst[i + 2] = g2[b];
    }
    env->ReleasePrimitiveArrayCritical(gains2, gains2Critical, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(gains1, gains1Critical, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(gains0, gains0Critical, JNI_ABORT);
    if (!inPlace) env->ReleasePrimitiveArrayCritical(destination, destinationCritical, 0);
    env->ReleasePrimitiveArrayCritical(source, sourceCritical, inPlace ? 0 : JNI_ABORT);
}
