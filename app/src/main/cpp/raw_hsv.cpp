#include <jni.h>

#include <cfenv>
#include <cmath>
#include <cstdint>

#include "raw_hsv_kernel.h"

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
}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_core_RawHsvFilmBridge_isAArch64(JNIEnv*, jobject) {
#if defined(__aarch64__)
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

// MP9: validate the packed table snapshot once, when the native RAW HSV object
// is created, instead of rescanning 88k-154k floats on every render call. The
// render entry below trusts the private read-only direct buffer built by
// RawHsvFilmNative.create from already-validated curves.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_core_RawHsvFilmBridge_validate(
    JNIEnv* env, jobject, jobject tablesBuffer, jboolean channelPost) {
    if (tablesBuffer == nullptr) {
        fail(env, "java/lang/IllegalArgumentException", "Expected packed RAW HSV tables");
        return JNI_FALSE;
    }
    const jlong expectedFloats = static_cast<jlong>(cxorawhsv::kGridFloats) +
        (channelPost == JNI_TRUE ? 3LL : 1LL) * cxorawhsv::kPostSamples;
    const jlong capacity = env->GetDirectBufferCapacity(tablesBuffer);
    const void* address = env->GetDirectBufferAddress(tablesBuffer);
    if (capacity != static_cast<jlong>(expectedFloats * sizeof(float)) || address == nullptr ||
        reinterpret_cast<uintptr_t>(address) % alignof(float) != 0) {
        fail(env, "java/lang/IllegalArgumentException", "Expected aligned packed RAW HSV tables");
        return JNI_FALSE;
    }
    const float* packed = static_cast<const float*>(address);
    for (jlong i = 0; i < expectedFloats; ++i) {
        if (!std::isfinite(packed[i])) {
            fail(env, "java/lang/IllegalArgumentException", "Non-finite RAW HSV table entry");
            return JNI_FALSE;
        }
    }
    return JNI_TRUE;
}

// tables layout (native-order floats):
//   grid[17*91*12*3] | [channelPostR,G,B[32769] each when channelPost]
// A shared post curve reuses the first curve for all three components.
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_RawHsvFilmBridge_render(
    JNIEnv* env, jobject, jobject tablesBuffer, jshortArray source,
    jshortArray destination, jint intensity, jboolean runtimeBw,
    jboolean channelPost) {
    if (tablesBuffer == nullptr || source == nullptr || destination == nullptr) {
        fail(env, "java/lang/IllegalArgumentException", "RAW HSV tables and arrays are required");
        return;
    }
    const jsize size = env->GetArrayLength(source);
    if (size == 0 || size % 3 != 0 || size != env->GetArrayLength(destination)) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid RAW HSV RGB tile shape");
        return;
    }
    if (intensity < 0 || intensity > 200) {
        fail(env, "java/lang/IllegalArgumentException", "Expected rendering intensity in 0..200");
        return;
    }
    const jlong expectedFloats = static_cast<jlong>(cxorawhsv::kGridFloats) +
        (channelPost == JNI_TRUE ? 3LL : 1LL) * cxorawhsv::kPostSamples;
    const jlong capacity = env->GetDirectBufferCapacity(tablesBuffer);
    const void* address = env->GetDirectBufferAddress(tablesBuffer);
    if (capacity != static_cast<jlong>(expectedFloats * sizeof(float)) || address == nullptr ||
        reinterpret_cast<uintptr_t>(address) % alignof(float) != 0) {
        fail(env, "java/lang/IllegalArgumentException", "Expected aligned packed RAW HSV tables");
        return;
    }
#if !defined(__aarch64__)
    fail(env, "java/lang/UnsupportedOperationException", "The exact native RAW HSV kernel requires ARM64");
    return;
#endif
    const RoundToNearest rounding;
    if (!rounding.valid()) {
        fail(env, "java/lang/IllegalStateException", "Cannot set exact RAW HSV rounding mode");
        return;
    }
    const float* packed = static_cast<const float*>(address);
    const float* first = packed + cxorawhsv::kGridFloats;
    const bool channels = channelPost == JNI_TRUE;
    cxorawhsv::Tables tables{
        packed,
        first,
        channels ? first + cxorawhsv::kPostSamples : first,
        channels ? first + 2 * cxorawhsv::kPostSamples : first,
        channels,
        runtimeBw == JNI_TRUE,
    };
    const float strength = static_cast<float>(intensity < 100 ? intensity : 100) / 100.f;
    // MP9: zero-copy critical region; the kernel performs no JNI calls and no
    // allocation. In-place calls share one region and write the result back.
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
    cxorawhsv::renderQ15(tables, static_cast<const short*>(sourceCritical),
        static_cast<short*>(destinationCritical), static_cast<std::size_t>(size / 3), strength);
    env->ReleasePrimitiveArrayCritical(source, sourceCritical, inPlace ? 0 : JNI_ABORT);
    if (!inPlace) env->ReleasePrimitiveArrayCritical(destination, destinationCritical, 0);
}
