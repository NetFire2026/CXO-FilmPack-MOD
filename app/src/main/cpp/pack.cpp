#include <jni.h>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

// Float working RGB -> packed ARGB, matching the Kotlin reference exactly:
// clamp to 0..1, scale by 255, round half up (truncate(x + 0.5f)).
namespace {

inline jint quantize(float f) {
    // NaN maps to 0 exactly like Float.coerceIn + roundToInt in the reference.
    if (!(f > 0.f)) f = 0.f;
    else if (f > 1.f) f = 1.f;
    const float scaled = f * 255.f;
    const jint value = static_cast<jint>(scaled + 0.5f);
    return value < 0 ? 0 : (value > 255 ? 255 : value);
}

#if defined(__aarch64__)
// Four pixels per iteration. maxNum/minNum give the same clamp table as the
// scalar branch: NaN and <=0 map to 0, >1 (and +inf) map to 1. The multiply
// and the +0.5 add stay separate roundings (-ffp-contract=off), and vcvtq
// truncates toward zero exactly like static_cast<jint>.
__attribute__((always_inline)) inline void quantizeArgb4(const float* source, jint* destination) {
    const float32x4x3_t rgb = vld3q_f32(source);
    const float32x4_t zero = vdupq_n_f32(0.f);
    const float32x4_t one = vdupq_n_f32(1.f);
    const float32x4_t half = vdupq_n_f32(0.5f);
    float32x4_t r = vminnmq_f32(vmaxnmq_f32(rgb.val[0], zero), one);
    float32x4_t g = vminnmq_f32(vmaxnmq_f32(rgb.val[1], zero), one);
    float32x4_t b = vminnmq_f32(vmaxnmq_f32(rgb.val[2], zero), one);
    r = vaddq_f32(vmulq_n_f32(r, 255.f), half);
    g = vaddq_f32(vmulq_n_f32(g, 255.f), half);
    b = vaddq_f32(vmulq_n_f32(b, 255.f), half);
    int32x4_t ri = vcvtq_s32_f32(r);
    int32x4_t gi = vcvtq_s32_f32(g);
    int32x4_t bi = vcvtq_s32_f32(b);
    const int32x4_t low = vdupq_n_s32(0);
    const int32x4_t high = vdupq_n_s32(255);
    ri = vminq_s32(vmaxq_s32(ri, low), high);
    gi = vminq_s32(vmaxq_s32(gi, low), high);
    bi = vminq_s32(vmaxq_s32(bi, low), high);
    const uint32x4_t packed = vorrq_u32(vdupq_n_u32(0xFF000000u),
        vorrq_u32(vshlq_n_u32(vreinterpretq_u32_s32(ri), 16),
            vorrq_u32(vshlq_n_u32(vreinterpretq_u32_s32(gi), 8),
                vreinterpretq_u32_s32(bi))));
    vst1q_u32(reinterpret_cast<uint32_t*>(destination), packed);
}
#endif

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NativeArgbPacker_isAArch64(JNIEnv*, jobject) {
#if defined(__aarch64__)
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NativeArgbPacker_quantizeF32ToArgb(
    JNIEnv* env, jobject, jfloatArray source, jintArray destination, jint pixels) {
    if (pixels <= 0) return;
    if (source == nullptr || destination == nullptr) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Arrays must not be null");
        return;
    }
    // Both arrays must hold what the loop reads and writes. The only caller
    // sizes them, but a JNI entry does not take that on trust.
    if (static_cast<jlong>(pixels) * 3 > env->GetArrayLength(source) ||
        static_cast<jlong>(pixels) > env->GetArrayLength(destination)) {
        if (!env->ExceptionCheck())
            env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Arrays too small for the pixel count");
        return;
    }
    // MP9: zero-copy critical region; the kernel performs no JNI calls and no
    // allocation. A failed Get*ArrayCritical raises OutOfMemoryError in JNI.
    void* sourceCritical = env->GetPrimitiveArrayCritical(source, nullptr);
    if (sourceCritical == nullptr) return;
    void* destinationCritical = env->GetPrimitiveArrayCritical(destination, nullptr);
    if (destinationCritical == nullptr) {
        env->ReleasePrimitiveArrayCritical(source, sourceCritical, JNI_ABORT);
        return;
    }
    const jfloat* src = static_cast<const jfloat*>(sourceCritical);
    jint* dst = static_cast<jint*>(destinationCritical);
    jint i = 0;
#if defined(__aarch64__)
    for (; i + 4 <= pixels; i += 4) {
        quantizeArgb4(src + static_cast<jsize>(i) * 3, dst + i);
    }
#endif
    for (; i < pixels; ++i) {
        const jfloat* p = src + static_cast<jsize>(i) * 3;
        const jint r = quantize(p[0]);
        const jint g = quantize(p[1]);
        const jint b = quantize(p[2]);
        dst[i] = static_cast<jint>(0xFF000000u) | (r << 16) | (g << 8) | b;
    }
    env->ReleasePrimitiveArrayCritical(source, sourceCritical, JNI_ABORT);
    env->ReleasePrimitiveArrayCritical(destination, destinationCritical, 0);
}
