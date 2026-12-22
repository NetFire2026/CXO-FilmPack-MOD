#include <jni.h>

#include <cfenv>
#include <cmath>
#include <cstdint>

#include "raw_rgb_kernel.h"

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
Java_dev_cxo_filmpack_core_RawRgbFilmBridge_isAArch64(JNIEnv*, jobject) {
#if defined(__aarch64__)
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

// grid: native-order float snapshot of the B65,G65,R65,C4 grid.
// The Kotlin constructor validates every entry (finite, zero alpha) and the
// buffer is read-only, so unlike raw_hsv.cpp the per-call table scan is
// skipped: scanning 1.1M floats per row call would dwarf the kernel itself.
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_core_RawRgbFilmBridge_render(
    JNIEnv* env, jobject, jobject gridBuffer, jshortArray source,
    jshortArray destination, jint intensity, jboolean runtimeBw) {
    if (gridBuffer == nullptr || source == nullptr || destination == nullptr) {
        fail(env, "java/lang/IllegalArgumentException", "RAW RGB grid and arrays are required");
        return;
    }
    const jsize size = env->GetArrayLength(source);
    if (size % 3 != 0 || size != env->GetArrayLength(destination)) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid RAW RGB tile shape");
        return;
    }
    if (intensity < 0 || intensity > 200) {
        fail(env, "java/lang/IllegalArgumentException", "Expected rendering intensity in 0..200");
        return;
    }
    const jlong capacity = env->GetDirectBufferCapacity(gridBuffer);
    const void* address = env->GetDirectBufferAddress(gridBuffer);
    if (capacity != static_cast<jlong>(cxorawrgb::kGridFloats * sizeof(float)) || address == nullptr ||
        reinterpret_cast<uintptr_t>(address) % alignof(float) != 0) {
        fail(env, "java/lang/IllegalArgumentException", "Expected aligned packed RAW RGB grid");
        return;
    }
#if !defined(__aarch64__)
    fail(env, "java/lang/UnsupportedOperationException", "The exact native RAW RGB kernel requires ARM64");
    return;
#endif
    const RoundToNearest rounding;
    if (!rounding.valid()) {
        fail(env, "java/lang/IllegalStateException", "Cannot set exact RAW RGB rounding mode");
        return;
    }
    const float* grid = static_cast<const float*>(address);
    const float strength = static_cast<float>(intensity < 100 ? intensity : 100) / 100.f;
    // MP9: zero-copy critical region; the kernel performs no JNI calls and no
    // allocation. In-place callers pass the same array object; one region then
    // covers both roles and its written result is committed with mode 0.
    const bool same = env->IsSameObject(source, destination) == JNI_TRUE;
    void* sourceCritical = env->GetPrimitiveArrayCritical(source, nullptr);
    if (sourceCritical == nullptr) return;
    void* destinationCritical = sourceCritical;
    if (!same) {
        destinationCritical = env->GetPrimitiveArrayCritical(destination, nullptr);
        if (destinationCritical == nullptr) {
            env->ReleasePrimitiveArrayCritical(source, sourceCritical, JNI_ABORT);
            return;
        }
    }
    cxorawrgb::renderQ15(grid, runtimeBw == JNI_TRUE,
        static_cast<const short*>(sourceCritical), static_cast<short*>(destinationCritical),
        static_cast<std::size_t>(size / 3), strength);
    env->ReleasePrimitiveArrayCritical(source, sourceCritical, same ? 0 : JNI_ABORT);
    if (!same) env->ReleasePrimitiveArrayCritical(destination, destinationCritical, 0);
}
