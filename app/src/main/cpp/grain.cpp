#include <jni.h>

#include <cfenv>
#include <cmath>
#include <cstdint>
#include <cstring>

#include "grain_kernel.h"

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

// Packed kernel snapshot layout (native byte order):
//   0  int32 patchWidth
//   4  int32 period
//   8  int32 monochrome (0/1)
//  12  int32 patchBytes (patchWidth*patchHeight*3)
//  16  int32 amplitude[256]
// 1040  uint8 pixels[patchBytes] padded to a 4-byte multiple
constexpr jlong kHeaderBytes = 16;
constexpr jlong kAmplitudeBytes = 256 * static_cast<jlong>(sizeof(int32_t));
constexpr jlong kPixelsOffset = kHeaderBytes + kAmplitudeBytes;

bool unpackKernel(JNIEnv* env, jobject tablesBuffer, cxograin::Kernel* kernel) {
    if (tablesBuffer == nullptr) {
        fail(env, "java/lang/IllegalArgumentException", "Grain tables are required");
        return false;
    }
    const void* address = env->GetDirectBufferAddress(tablesBuffer);
    const jlong capacity = env->GetDirectBufferCapacity(tablesBuffer);
    if (address == nullptr || reinterpret_cast<uintptr_t>(address) % alignof(int32_t) != 0) {
        fail(env, "java/lang/IllegalArgumentException", "Expected aligned grain tables");
        return false;
    }
    if (capacity < kPixelsOffset) {
        fail(env, "java/lang/IllegalArgumentException", "Grain tables are truncated");
        return false;
    }
    const int32_t* header = static_cast<const int32_t*>(address);
    const int32_t patchWidth = header[0];
    const int32_t period = header[1];
    const int32_t monochrome = header[2];
    const int32_t patchBytes = header[3];
    if (patchWidth <= 0 || period <= 0 || period > patchWidth || (monochrome != 0 && monochrome != 1) ||
        patchBytes <= 0 || patchWidth > 2147483647 / 9) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid grain kernel header");
        return false;
    }
    // The kernel gathers pixels from rows [0, period) with row stride patchWidth,
    // so the declared payload must cover at least period rows. Without this a
    // short patchBytes passes the capacity check and the renderer reads past
    // the direct buffer.
    if (static_cast<int64_t>(patchBytes) < 3LL * patchWidth * period) {
        fail(env, "java/lang/IllegalArgumentException", "Grain kernel patch is smaller than the period window");
        return false;
    }
    const int64_t padded = (static_cast<int64_t>(patchBytes) + 3) & ~static_cast<int64_t>(3);
    if (capacity != kPixelsOffset + padded) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid grain table payload size");
        return false;
    }
    const int32_t* amplitude = header + 4;
    for (int i = 0; i < 256; ++i) {
        if (amplitude[i] < 0 || amplitude[i] > 2147483647 / 128) {
            fail(env, "java/lang/IllegalArgumentException", "Invalid grain amplitude table");
            return false;
        }
    }
    kernel->patchWidth = patchWidth;
    kernel->period = period;
    kernel->monochrome = monochrome != 0;
    kernel->amplitude = amplitude;
    kernel->pixels = static_cast<const uint8_t*>(address) + kPixelsOffset;
    return true;
}

// Kotlin's `in 0f..1f` accepts -0.0f (both comparisons are true) and rejects
// NaN, infinities and everything outside the closed range.
inline bool normalizedBit(uint32_t bits) {
    return bits <= 0x3F800000u || bits == 0x80000000u;
}

bool allNormalized(const jfloat* values, jsize size) {
    for (jsize i = 0; i < size; ++i) {
        uint32_t bits;
        std::memcpy(&bits, values + i, sizeof(bits));
        if (!normalizedBit(bits)) return false;
    }
    return true;
}

bool allNonnegative(const jshort* values, jsize size) {
    for (jsize i = 0; i < size; ++i) {
        if (values[i] < 0) return false;
    }
    return true;
}

bool validQ15Shape(JNIEnv* env, jsize size, jsize destinationSize, jint width,
                   jint xOffset, jint yOffset, jint* heightOut) {
    if (size % 3 != 0 || destinationSize != size) {
        fail(env, "java/lang/IllegalArgumentException", "Expected equal packed RGB buffers");
        return false;
    }
    if (width <= 0 || (size / 3) % width != 0) {
        fail(env, "java/lang/IllegalArgumentException", "Width must divide the pixel count");
        return false;
    }
    const int32_t height = size / 3 / width;
    if (xOffset < 0 || yOffset < 0 ||
        static_cast<int64_t>(xOffset) + width - 1 > 2147483647LL ||
        static_cast<int64_t>(yOffset) + (height > 0 ? height - 1 : 0) > 2147483647LL) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid global coordinates");
        return false;
    }
    *heightOut = height;
    return true;
}

bool validSourceLayout(JNIEnv* env, jsize components, jint width, jint sourceWidth, jint sourceHeight,
                       jint orientation, jint x, jint y, jint* heightOut,
                       jint* dwOut, jint* dhOut, jint* oxOut, jint* oyOut) {
    if (width <= 0 || components <= 0 || components % 3 != 0 || (components / 3) % width != 0) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid source tile shape");
        return false;
    }
    const int32_t height = components / 3 / width;
    if (sourceWidth <= 0 || sourceHeight <= 0 || orientation < 0 || orientation > 7 ||
        x < 0 || y < 0 ||
        static_cast<int64_t>(x) + width > sourceWidth ||
        static_cast<int64_t>(y) + height > sourceHeight) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid source tile coordinates");
        return false;
    }
    const int32_t dw = orientation >= 4 ? height : width;
    const int32_t dh = orientation >= 4 ? width : height;
    int32_t ox;
    switch (orientation) {
        case 0: case 3: ox = x; break;
        case 1: case 2: ox = sourceWidth - x - width; break;
        case 4: case 7: ox = y; break;
        default: ox = sourceHeight - y - height; break;
    }
    int32_t oy;
    switch (orientation) {
        case 0: case 1: oy = y; break;
        case 2: case 3: oy = sourceHeight - y - height; break;
        case 4: case 5: oy = x; break;
        default: oy = sourceWidth - x - width; break;
    }
    *heightOut = height;
    *dwOut = dw;
    *dhOut = dh;
    *oxOut = ox;
    *oyOut = oy;
    return true;
}

template <bool Normalized>
void dispatchLayout(const cxograin::Kernel& kernel, const void* source, void* destination,
                    int32_t width, int32_t height, int32_t orientation,
                    int32_t dw, int32_t dh, int32_t ox, int32_t oy) {
    if (kernel.monochrome) {
        cxograin::renderSourceLayoutOriented<true, Normalized>(kernel, source, destination, width, height,
                                                               orientation, dw, dh, ox, oy);
    } else {
        cxograin::renderSourceLayoutOriented<false, Normalized>(kernel, source, destination, width, height,
                                                                orientation, dw, dh, ox, oy);
    }
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_core_NativeGrain8Bridge_isAArch64(JNIEnv*, jobject) {
#if defined(__aarch64__)
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

// renderRgbQ15(patch, source, destination, width, xOffset, yOffset, kernel)
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_NativeGrain8Bridge_renderQ15(
    JNIEnv* env, jobject, jobject tablesBuffer, jshortArray source, jshortArray destination,
    jint width, jint xOffset, jint yOffset, jint kernel) {
    if (source == nullptr || destination == nullptr) {
        fail(env, "java/lang/IllegalArgumentException", "Grain arrays are required");
        return;
    }
    cxograin::Kernel tables;
    if (!unpackKernel(env, tablesBuffer, &tables)) return;
    const jsize size = env->GetArrayLength(source);
    if (size != env->GetArrayLength(destination)) {
        fail(env, "java/lang/IllegalArgumentException", "Expected equal packed RGB buffers");
        return;
    }
    jint height = 0;
    if (!validQ15Shape(env, size, env->GetArrayLength(destination), width, xOffset, yOffset, &height)) return;
#if !defined(__aarch64__)
    (void)kernel;
    fail(env, "java/lang/UnsupportedOperationException", "The exact native grain kernel requires ARM64");
    return;
#else
    if (kernel != 0 && kernel != 1) {
        fail(env, "java/lang/IllegalArgumentException", "Unknown grain kernel");
        return;
    }
#endif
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
    const jshort* input = static_cast<const jshort*>(sourceCritical);
    if (!allNonnegative(input, size)) {
        env->ReleasePrimitiveArrayCritical(source, sourceCritical, JNI_ABORT);
        if (!inPlace) env->ReleasePrimitiveArrayCritical(destination, destinationCritical, JNI_ABORT);
        fail(env, "java/lang/IllegalArgumentException", "Expected nonnegative Q15 input");
        return;
    }
    if (tables.monochrome) {
        cxograin::dispatchQ15<true>(tables, kernel, input, static_cast<jshort*>(destinationCritical),
                                    width, height, xOffset, yOffset);
    } else {
        cxograin::dispatchQ15<false>(tables, kernel, input, static_cast<jshort*>(destinationCritical),
                                     width, height, xOffset, yOffset);
    }
    env->ReleasePrimitiveArrayCritical(source, sourceCritical, inPlace ? 0 : JNI_ABORT);
    if (!inPlace) env->ReleasePrimitiveArrayCritical(destination, destinationCritical, 0);
}

// renderNormalizedRgb(patch, source, destination, width, xOffset, yOffset, kernel)
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_NativeGrain8Bridge_renderNormalized(
    JNIEnv* env, jobject, jobject tablesBuffer, jfloatArray source, jfloatArray destination,
    jint width, jint xOffset, jint yOffset, jint kernel) {
    if (source == nullptr || destination == nullptr) {
        fail(env, "java/lang/IllegalArgumentException", "Grain arrays are required");
        return;
    }
    cxograin::Kernel tables;
    if (!unpackKernel(env, tablesBuffer, &tables)) return;
    const jsize size = env->GetArrayLength(source);
    if (size % 3 != 0 || env->GetArrayLength(destination) != size) {
        fail(env, "java/lang/IllegalArgumentException", "Expected equal packed RGB buffers");
        return;
    }
    jint height = 0;
    if (!validQ15Shape(env, size, env->GetArrayLength(destination), width, xOffset, yOffset, &height)) return;
#if !defined(__aarch64__)
    (void)kernel;
    fail(env, "java/lang/UnsupportedOperationException", "The exact native grain kernel requires ARM64");
    return;
#else
    if (kernel != 0 && kernel != 1) {
        fail(env, "java/lang/IllegalArgumentException", "Unknown grain kernel");
        return;
    }
#endif
    const RoundToNearest rounding;
    if (!rounding.valid()) {
        fail(env, "java/lang/IllegalStateException", "Cannot set exact grain rounding mode");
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
    const jfloat* input = static_cast<const jfloat*>(sourceCritical);
    if (!allNormalized(input, size)) {
        env->ReleasePrimitiveArrayCritical(source, sourceCritical, JNI_ABORT);
        if (!inPlace) env->ReleasePrimitiveArrayCritical(destination, destinationCritical, JNI_ABORT);
        fail(env, "java/lang/IllegalArgumentException", "Expected normalized internal RGB");
        return;
    }
    if (tables.monochrome) {
        cxograin::renderNormalized<true>(tables, input, static_cast<jfloat*>(destinationCritical),
                                         width, height, xOffset, yOffset);
    } else {
        cxograin::renderNormalized<false>(tables, input, static_cast<jfloat*>(destinationCritical),
                                          width, height, xOffset, yOffset);
    }
    env->ReleasePrimitiveArrayCritical(source, sourceCritical, inPlace ? 0 : JNI_ABORT);
    if (!inPlace) env->ReleasePrimitiveArrayCritical(destination, destinationCritical, 0);
}

// renderRgbQ15InSourceLayout(patch, source, destination, width, sourceWidth, sourceHeight,
//                            orientation, xOffset, yOffset, kernel)
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_NativeGrain8Bridge_renderSourceLayoutQ15(
    JNIEnv* env, jobject, jobject tablesBuffer, jshortArray source, jshortArray destination,
    jint width, jint sourceWidth, jint sourceHeight, jint orientation,
    jint xOffset, jint yOffset, jint kernel) {
    if (source == nullptr || destination == nullptr) {
        fail(env, "java/lang/IllegalArgumentException", "Grain arrays are required");
        return;
    }
    cxograin::Kernel tables;
    if (!unpackKernel(env, tablesBuffer, &tables)) return;
    const jsize components = env->GetArrayLength(source);
    if (components != env->GetArrayLength(destination)) {
        fail(env, "java/lang/IllegalArgumentException", "Expected equal packed RGB buffers");
        return;
    }
    jint height = 0, dw = 0, dh = 0, ox = 0, oy = 0;
    if (!validSourceLayout(env, components, width, sourceWidth, sourceHeight, orientation,
                           xOffset, yOffset, &height, &dw, &dh, &ox, &oy)) return;
#if !defined(__aarch64__)
    (void)kernel;
    fail(env, "java/lang/UnsupportedOperationException", "The exact native grain kernel requires ARM64");
    return;
#else
    if (kernel != 0 && kernel != 1) {
        fail(env, "java/lang/IllegalArgumentException", "Unknown grain kernel");
        return;
    }
#endif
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
    const jshort* input = static_cast<const jshort*>(sourceCritical);
    if (!allNonnegative(input, components)) {
        env->ReleasePrimitiveArrayCritical(source, sourceCritical, JNI_ABORT);
        if (!inPlace) env->ReleasePrimitiveArrayCritical(destination, destinationCritical, JNI_ABORT);
        fail(env, "java/lang/IllegalArgumentException", "Expected nonnegative Q15 input");
        return;
    }
    // Each source pixel is read and written in one iteration, so in-place
    // needs no scratch copy (unlike the Kotlin reference's gather tile).
    dispatchLayout<false>(tables, input, destinationCritical,
                          width, height, orientation, dw, dh, ox, oy);
    env->ReleasePrimitiveArrayCritical(source, sourceCritical, inPlace ? 0 : JNI_ABORT);
    if (!inPlace) env->ReleasePrimitiveArrayCritical(destination, destinationCritical, 0);
}

// renderNormalizedRgbInSourceLayout(patch, source, destination, width, sourceWidth, sourceHeight,
//                                   orientation, xOffset, yOffset, kernel)
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_NativeGrain8Bridge_renderSourceLayoutNormalized(
    JNIEnv* env, jobject, jobject tablesBuffer, jfloatArray source, jfloatArray destination,
    jint width, jint sourceWidth, jint sourceHeight, jint orientation,
    jint xOffset, jint yOffset, jint kernel) {
    if (source == nullptr || destination == nullptr) {
        fail(env, "java/lang/IllegalArgumentException", "Grain arrays are required");
        return;
    }
    cxograin::Kernel tables;
    if (!unpackKernel(env, tablesBuffer, &tables)) return;
    const jsize components = env->GetArrayLength(source);
    if (components != env->GetArrayLength(destination)) {
        fail(env, "java/lang/IllegalArgumentException", "Expected equal packed RGB buffers");
        return;
    }
    jint height = 0, dw = 0, dh = 0, ox = 0, oy = 0;
    if (!validSourceLayout(env, components, width, sourceWidth, sourceHeight, orientation,
                           xOffset, yOffset, &height, &dw, &dh, &ox, &oy)) return;
#if !defined(__aarch64__)
    (void)kernel;
    fail(env, "java/lang/UnsupportedOperationException", "The exact native grain kernel requires ARM64");
    return;
#else
    if (kernel != 0 && kernel != 1) {
        fail(env, "java/lang/IllegalArgumentException", "Unknown grain kernel");
        return;
    }
#endif
    const RoundToNearest rounding;
    if (!rounding.valid()) {
        fail(env, "java/lang/IllegalStateException", "Cannot set exact grain rounding mode");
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
    const jfloat* input = static_cast<const jfloat*>(sourceCritical);
    if (!allNormalized(input, components)) {
        env->ReleasePrimitiveArrayCritical(source, sourceCritical, JNI_ABORT);
        if (!inPlace) env->ReleasePrimitiveArrayCritical(destination, destinationCritical, JNI_ABORT);
        fail(env, "java/lang/IllegalArgumentException", "Expected normalized internal RGB");
        return;
    }
    dispatchLayout<true>(tables, input, destinationCritical,
                         width, height, orientation, dw, dh, ox, oy);
    env->ReleasePrimitiveArrayCritical(source, sourceCritical, inPlace ? 0 : JNI_ABORT);
    if (!inPlace) env->ReleasePrimitiveArrayCritical(destination, destinationCritical, 0);
}
