#include <jni.h>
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

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NativeArgbPacker_isAArch64(JNIEnv*, jobject) { return JNI_TRUE; }

extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NativeArgbPacker_quantizeF32ToArgb(
    JNIEnv* env, jobject, jfloatArray source, jintArray destination, jint pixels) {
    if (pixels <= 0) return;
    // Both arrays must hold what the loop reads and writes. The only caller
    // sizes them, but a JNI entry does not take that on trust.
    if (static_cast<jlong>(pixels) * 3 > env->GetArrayLength(source) ||
        static_cast<jlong>(pixels) > env->GetArrayLength(destination)) {
        if (!env->ExceptionCheck())
            env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Arrays too small for the pixel count");
        return;
    }
    jfloat* src = env->GetFloatArrayElements(source, nullptr);
    if (src == nullptr) return;
    jint* dst = env->GetIntArrayElements(destination, nullptr);
    if (dst == nullptr) {
        env->ReleaseFloatArrayElements(source, src, JNI_ABORT);
        return;
    }
    for (jint i = 0; i < pixels; ++i) {
        const jfloat* p = src + static_cast<jsize>(i) * 3;
        const jint r = quantize(p[0]);
        const jint g = quantize(p[1]);
        const jint b = quantize(p[2]);
        dst[i] = static_cast<jint>(0xFF000000u) | (r << 16) | (g << 8) | b;
    }
    env->ReleaseIntArrayElements(destination, dst, 0);
    env->ReleaseFloatArrayElements(source, src, JNI_ABORT);
}
