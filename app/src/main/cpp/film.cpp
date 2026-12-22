#include <jni.h>

#include <cfenv>
#include <cmath>
#include <cstdint>

#include "film_kernel.h"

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
Java_dev_cxo_filmpack_app_NativeRgbFilmBridge_isAArch64(JNIEnv*, jobject) {
#if defined(__aarch64__)
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

// MP9: validate the packed table snapshot once, when the native film object is
// created, instead of rescanning 154k-252k floats on every render call. The
// render entry below therefore trusts the snapshot; it is a private read-only
// direct buffer created from HsvFilmLut.packTables() and never mutated.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NativeRgbFilmBridge_validate(
    JNIEnv* env, jobject, jobject tablesBuffer, jint postChannels) {
    if (tablesBuffer == nullptr || (postChannels != 1 && postChannels != 3)) {
        fail(env, "java/lang/IllegalArgumentException", "Expected packed HSV film tables");
        return JNI_FALSE;
    }
    const jlong expectedFloats = static_cast<jlong>(cxofilm::kTableFloats) +
        (postChannels == 3 ? 3LL * cxofilm::kCurveSamples : 0LL);
    const jlong capacity = env->GetDirectBufferCapacity(tablesBuffer);
    const void* address = env->GetDirectBufferAddress(tablesBuffer);
    if (capacity != static_cast<jlong>(expectedFloats * sizeof(float)) || address == nullptr ||
        reinterpret_cast<uintptr_t>(address) % alignof(float) != 0) {
        fail(env, "java/lang/IllegalArgumentException", "Expected aligned packed HSV film tables");
        return JNI_FALSE;
    }
    const float* packed = static_cast<const float*>(address);
    // The kernel derives curve indices from table contents, so a non-finite
    // entry would be undefined behaviour. The Kotlin loader already rejects
    // non-finite tables; this is the native defence-in-depth check, paid once.
    for (jlong i = 0; i < expectedFloats; ++i) {
        if (!std::isfinite(packed[i])) {
            fail(env, "java/lang/IllegalArgumentException", "Non-finite HSV film table entry");
            return JNI_FALSE;
        }
    }
    return JNI_TRUE;
}

// tables layout (native-order floats):
//   grid[17*91*12*3] | inverse[32769] | post[32769] | forward[32769]
//   [channelPostR,G,B[32769] each when postChannels == 3]
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NativeRgbFilmBridge_render(
    JNIEnv* env, jobject, jobject tablesBuffer, jfloatArray source,
    jfloatArray destination, jfloat strength, jint toneMode, jboolean runtimeBw,
    jint postChannels) {
    if (tablesBuffer == nullptr || source == nullptr || destination == nullptr) {
        fail(env, "java/lang/IllegalArgumentException", "Film tables and arrays are required");
        return;
    }
    const jsize size = env->GetArrayLength(source);
    if (size % 3 != 0 || size != env->GetArrayLength(destination) || size == 0) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid film RGB tile shape");
        return;
    }
    if (!(strength >= 0.f && strength <= 1.f) || (toneMode != 0 && toneMode != 1) ||
        (postChannels != 1 && postChannels != 3)) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid film strength, tone mode or post channels");
        return;
    }
    const jlong expectedFloats = static_cast<jlong>(cxofilm::kTableFloats) +
        (postChannels == 3 ? 3LL * cxofilm::kCurveSamples : 0LL);
    const jlong capacity = env->GetDirectBufferCapacity(tablesBuffer);
    const void* address = env->GetDirectBufferAddress(tablesBuffer);
    if (capacity != static_cast<jlong>(expectedFloats * sizeof(float)) || address == nullptr ||
        reinterpret_cast<uintptr_t>(address) % alignof(float) != 0) {
        fail(env, "java/lang/IllegalArgumentException", "Expected aligned packed HSV film tables");
        return;
    }
#if !defined(__aarch64__)
    fail(env, "java/lang/UnsupportedOperationException", "The exact native film kernel requires ARM64");
    return;
#endif
    const RoundToNearest rounding;
    if (!rounding.valid()) {
        fail(env, "java/lang/IllegalStateException", "Cannot set exact film rounding mode");
        return;
    }
    const float* packed = static_cast<const float*>(address);
    const float* inverse = packed + cxofilm::kGridFloats;
    const float* post = inverse + cxofilm::kCurveSamples;
    const float* forward = post + cxofilm::kCurveSamples;
    const float* channelPost = postChannels == 3 ? forward + cxofilm::kCurveSamples : nullptr;
    cxofilm::Tables tables{
        packed, inverse, post, forward,
        channelPost,
        channelPost != nullptr ? channelPost + cxofilm::kCurveSamples : nullptr,
        channelPost != nullptr ? channelPost + 2 * cxofilm::kCurveSamples : nullptr,
        toneMode,
        runtimeBw == JNI_TRUE,
    };
    // MP9: the kernel has no JNI calls and no allocation, so it runs inside one
    // critical region instead of copying the tile through GetFloatArrayElements.
    // An in-place call (same array object) shares one region and commits its
    // written result with mode 0; out-of-place calls discard the source region.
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
    const float* src = static_cast<const float*>(sourceCritical);
    float* dst = static_cast<float*>(destinationCritical);
    cxofilm::render(tables, src, dst, static_cast<std::size_t>(size / 3), strength);
    env->ReleasePrimitiveArrayCritical(source, sourceCritical, inPlace ? 0 : JNI_ABORT);
    if (!inPlace) env->ReleasePrimitiveArrayCritical(destination, destinationCritical, 0);
}
