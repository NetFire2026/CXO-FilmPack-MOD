#include <jni.h>
#ifdef __aarch64__
#include <arm_neon.h>
#include <algorithm>

// ARM64 NEON port of RawSensorToWorking.renderQ15 (see SensorPass.kt).
// Four independent pixels, preserving Kotlin Float arithmetic order (no FMA)
// and Q15 ties-to-even rounding. Matrix and shoulder parameters come from
// RawSensorToWorking.kernelParameters(). The Kotlin reference stays the
// fallback for non-ARM64 ABIs, a failed load, `debug.cxo.sensor=kotlin`,
// negative inputs or a shape mismatch.
namespace {
using V = float32x4_t;

int16x4x3_t sensor(int16x4x3_t in, const float* m) {
    auto linear = [](int16x4_t x) { return vcvtq_f32_s32(vmovl_s16(x)) * (1.f/32767.f); };
    V r = linear(in.val[0]), g = linear(in.val[1]), b = linear(in.val[2]);
    V first = vminq_f32(r, vminq_f32(g, b)), last = vmaxq_f32(r, vmaxq_f32(g, b));
    const auto* k = m + 9;
    auto exposure = [k](V x) {
        V d = x - k[3];
        V shoulder = k[4] + d * ((k[2] + d * k[6]) - k[4]) / ((k[1] + d * k[5]) - k[3]);
        return vbslq_f32(vcltq_f32(x, vdupq_n_f32(k[3])), x * k[0], shoulder);
    };
    V lo = exposure(first), range = exposure(last) - lo;
    V divisor = vmaxq_f32(last - first, vdupq_n_f32(0x1p-23f));
    V er = lo + range * ((r - first) / divisor);
    V eg = lo + range * ((g - first) / divisor);
    V eb = lo + range * ((b - first) / divisor);
    auto dot = [&](int i) { return ((er * m[i] + 0.f) + eg * m[i + 1]) + eb * m[i + 2]; };
    V mr = dot(0), mg = dot(3), mb = dot(6);
    V gray = ((mr * .34375f + 0.f) + mg * .40625f) + mb * .25f;
    V dr = mr - gray, dg = mg - gray, db = mb - gray;
    V eps = vdupq_n_f32(0x1p-16f);
    V pos = 1.f / vmaxq_f32(1.f - gray, eps), neg = -1.f / vmaxq_f32(gray, eps);
    auto square = [&](V d) {
        V n = d * vbslq_f32(vcltzq_f32(d), neg, pos);
        return n * n;
    };
    V rr = square(dr), gg = square(dg), bb = square(db);
    V radius = vsqrtq_f32(vsqrtq_f32((gg * gg + rr * rr) + bb * bb));
    auto neutral = vcleq_f32(radius, vdupq_n_f32(k[7]));
    V one = vdupq_n_f32(1.f);
    V inv = one / vbslq_f32(neutral, one, radius);
    V factor = vbslq_f32(neutral, one, vbslq_f32(vcgeq_f32(radius, vdupq_n_f32(k[8])),
        inv, (k[10] + radius * k[9]) + inv * k[11]));
    auto q15 = [&](V d) {
        V v = vminq_f32(one, vmaxq_f32(vdupq_n_f32(0.f), gray + d * factor));
        return vmovn_s32(vcvtnq_s32_f32(v * 32767.f));
    };
    return {{q15(dr), q15(dg), q15(db)}};
}
}
#endif

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_SensorPass_convert(JNIEnv* env, jobject, jshortArray src,
                                             jshortArray dst, jfloatArray params) {
#ifdef __aarch64__
    const int n = env->GetArrayLength(src);
    if (n % 3 || n != env->GetArrayLength(dst) || env->GetArrayLength(params) != 21) return false;
    float m[21];
    env->GetFloatArrayRegion(params, 0, 21, m);
    if (env->ExceptionCheck()) return false;
    bool same = env->IsSameObject(src, dst);
    auto* in = env->GetShortArrayElements(src, nullptr);
    if (!in) return false;
    if (n && *std::min_element(in, in + n) < 0) {
        env->ReleaseShortArrayElements(src, in, JNI_ABORT);
        return false;
    }
    auto* out = same ? in : env->GetShortArrayElements(dst, nullptr);
    if (!out) { env->ReleaseShortArrayElements(src, in, JNI_ABORT); return false; }
    int i = 0;
    for (; n - i >= 12; i += 12) vst3_s16(out + i, sensor(vld3_s16(in + i), m));
    if (i < n) {
        int16_t tail[12]{};
        std::copy(in + i, in + n, tail);
        vst3_s16(tail, sensor(vld3_s16(tail), m));
        std::copy_n(tail, n - i, out + i);
    }
    if (!same) env->ReleaseShortArrayElements(dst, out, 0);
    env->ReleaseShortArrayElements(src, in, same ? 0 : JNI_ABORT);
    return true;
#else
    (void)env; (void)src; (void)dst; (void)params;
    return false;
#endif
}
