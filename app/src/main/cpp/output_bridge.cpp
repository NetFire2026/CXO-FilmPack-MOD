#include <jni.h>
#include <cmath>
#include <cstdint>

namespace {
uint32_t load16(const uint8_t *p, uint32_t index) {
    return uint32_t(p[index * 2]) | uint32_t(p[index * 2 + 1]) << 8;
}
int32_t signedShift(uint32_t v) {
    // Spell out arithmetic shift without relying on unsigned-to-signed conversion.
    return int32_t(v >> 16) - ((v & 0x80000000u) ? 65536 : 0);
}
uint32_t channel(const uint8_t *lut, uint32_t base, const uint32_t *step,
                 const uint32_t *fraction, const int *order) {
    const uint32_t first = load16(lut, base);
    uint32_t previous = first, rest = 0x8001u;
    for (int k = 0; k < 3; ++k) {
        const int axis = order[k];
        base += step[axis];
        const uint32_t next = load16(lut, base);
        rest += (next - previous) * fraction[axis];
        previous = next;
    }
    rest += uint32_t(signedShift(rest));
    return ((first + uint32_t(signedShift(rest))) & 65535u);
}
}

extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NativeOutputBridge_pack(JNIEnv *env, jobject, jobject grid,
        jfloatArray source, jintArray destination, jint pixels, jint sourceOffset, jint destinationOffset) {
    auto *table = static_cast<const uint8_t *>(env->GetDirectBufferAddress(grid));
    if (!table || env->GetDirectBufferCapacity(grid) != 44 + 33 * 33 * 33 * 6 ||
        pixels < 0 || pixels > 65536 || sourceOffset < 0 || destinationOffset < 0 ||
        sourceOffset > env->GetArrayLength(source) / 3 - pixels ||
        destinationOffset > env->GetArrayLength(destination) - pixels) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Invalid output color tile");
        return;
    }
    auto *input = env->GetFloatArrayElements(source, nullptr);
    if (!input) return;
    auto *output = env->GetIntArrayElements(destination, nullptr);
    if (!output) { env->ReleaseFloatArrayElements(source, input, JNI_ABORT); return; }
    constexpr uint32_t stride[] = {3267, 99, 3};
    bool valid = true;
    for (int i = 0; i < pixels; ++i) {
        uint32_t base = 0, step[3], fraction[3];
        for (int c = 0; c < 3; ++c) {
            const float value = input[(sourceOffset + i) * 3 + c];
            if (!std::isfinite(value) || value < 0 || value > 1) { valid = false; break; }
            const float scaled = value * 32767.f;
            const auto low = uint32_t(scaled);
            const float part = scaled - float(low);
            const uint32_t q = low + (part > .5f || (part == .5f && (low & 1u)));
            const uint32_t encoded = q * 2 + (q >> 14);
            const uint32_t product = encoded * 32;
            const uint32_t fixed = product + (product + 32767) / 65535;
            base += (fixed >> 16) * stride[c];
            fraction[c] = fixed & 65535;
            step[c] = encoded == 65535 ? 0 : stride[c];
        }
        if (!valid) break;
        const auto x = fraction[0], y = fraction[1], z = fraction[2];
        int order[3];
        if (x >= y) {
            if (y >= z) { order[0]=0; order[1]=1; order[2]=2; }
            else if (z >= x) { order[0]=2; order[1]=0; order[2]=1; }
            else { order[0]=0; order[1]=2; order[2]=1; }
        } else {
            if (x >= z) { order[0]=1; order[1]=0; order[2]=2; }
            else if (y >= z) { order[0]=1; order[1]=2; order[2]=0; }
            else { order[0]=2; order[1]=1; order[2]=0; }
        }
        uint32_t pixel = 0xff000000u;
        for (int c = 0; c < 3; ++c)
            pixel |= ((channel(table + 44, base + c, step, fraction, order) + 128) / 257) << (16 - c * 8);
        output[destinationOffset + i] = static_cast<jint>(pixel);
    }
    env->ReleaseFloatArrayElements(source, input, JNI_ABORT);
    env->ReleaseIntArrayElements(destination, output, valid ? 0 : JNI_ABORT);
    if (!valid) env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Expected normalized working RGB");
}
