#include <jni.h>
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <pthread.h>
#include <unistd.h>
#include <vector>
#ifdef __aarch64__
#include <arm_neon.h>
#endif

// Exact native port of the full-frame RAW scene statistics sample:
// RawColorIntentEstimator.meanDownsampleQ15 over the post-process transform
// (PostProcessTransform.applyScaledLinearRgb16ToQ15 / applyLinearQ15InPlace).
//
// The Kotlin implementation stays the gold reference and the fallback. This
// kernel reproduces it bit for bit:
//   * unsigned 16-bit cache codes index the scaled gains table; without gains
//     a code above 32767 maps to 0, matching Kotlin's signed coerceIn(0, 32767)
//   * the 65^3 residual grid uses the same tetrahedral axis precedence, float
//     evaluation order and round-half-up to Q15 (lround) as PostProcessTransform.sample
//   * the mean windows and integer division match meanDownsampleQ15, including
//     its rowStride population (rowsRead * windowWidth)
// Inputs the Kotlin reference would reject (a negative Q15 code without a
// grid, a short read) return false so the caller falls back to Kotlin.
namespace {

struct Scene {
    int fd, width, ow, oh, stride;
    std::vector<jint> xs, ys;
    std::vector<jshort> gains, result;
    std::vector<float> coordinates, grid;
    std::atomic<int> next{0};
    std::atomic<bool> stop{false};

    void accumulate(const uint16_t* pixel, int64_t* sum) const {
        int q[3];
        for (int c = 0; c < 3; ++c)
            q[c] = gains.empty() ? (pixel[c] > 32767 ? 0 : pixel[c]) : gains[c * 65536 + pixel[c]];
        if (grid.empty()) {
            for (int c = 0; c < 3; ++c) sum[c] += q[c];
            return;
        }
        constexpr int strideAxis[] = {12675, 195, 3};
        int base = 0;
        float f[3];
        for (int c = 0; c < 3; ++c) {
            float pos = coordinates[q[c]];
            int i = std::min(int(pos), 63);
            base += i * strideAxis[c];
            f[c] = pos - i;
        }
        // Match PostProcessTransform.sample, including axis precedence at ties.
        int a = 0, b = 1, d = 2;
        if (f[a] < f[b]) std::swap(a, b);
        if (f[b] < f[d]) std::swap(b, d);
        if (f[a] < f[b]) std::swap(a, b);
        const float* p = grid.data() + base;
        const float* u = p + strideAxis[a];
        const float* v = u + strideAxis[b];
        const float* w = v + strideAxis[d];
        for (int c = 0; c < 3; ++c) {
            float value = p[c] + f[a] * (u[c] - p[c]) + f[b] * (v[c] - u[c]) + f[d] * (w[c] - v[c]);
            sum[c] += std::lround(std::clamp(value, 0.f, 1.f) * 32767.f);
        }
    }

    void run(JNIEnv* env = nullptr, jobject probe = nullptr, jmethodID method = nullptr) {
        std::vector<uint16_t> row(size_t(width) * 3);
        std::vector<int64_t> sums(ow * 3);
        while (!stop.load()) {
            if (env != nullptr) {
                const bool cancelled = env->CallBooleanMethod(probe, method);
                if (cancelled || env->ExceptionCheck()) { stop = true; return; }
            }
            int y = next++;
            if (y >= oh) return;
            std::fill(sums.begin(), sums.end(), 0);
            const int yStart = ys[y * 2], yEnd = ys[y * 2 + 1];
            int rowsRead = 0;
            for (int r = yStart; r < yEnd; r += stride) {
                if (stop.load()) return;
                const size_t bytes = row.size() * 2;
                if (pread64(fd, row.data(), bytes, int64_t(r) * int64_t(bytes)) != ssize_t(bytes)) {
                    stop = true;
                    return;
                }
                if (grid.empty() && gains.empty() &&
                    *std::max_element(row.begin(), row.end()) > 32767) { stop = true; return; }
                for (int x = 0; x < ow; ++x) {
                    int i = xs[2 * x], end = xs[2 * x + 1];
                    auto* sum = &sums[3 * x];
#ifdef __aarch64__
                    if (grid.empty() && gains.empty()) {
                        for (; i + 8 <= end; i += 8) {
                            auto rgb = vld3q_u16(row.data() + 3 * i);
                            for (int c = 0; c < 3; ++c) sum[c] += vaddlvq_u16(rgb.val[c]);
                        }
                    }
#endif
                    for (; i < end; ++i) accumulate(row.data() + 3 * i, sum);
                }
                ++rowsRead;
            }
            for (int x = 0; x < ow; ++x) {
                int64_t count = int64_t(rowsRead) * (xs[2 * x + 1] - xs[2 * x]);
                for (int c = 0; c < 3; ++c) {
                    auto mean = sums[3 * x + c] / count;
                    if (mean > 32767) { stop = true; return; }
                    result[(y * ow + x) * 3 + c] = jshort(mean);
                }
            }
        }
    }
};

bool bounds(JNIEnv* env, jintArray array, int size, std::vector<jint>& out) {
    int n = env->GetArrayLength(array);
    if (n < 2 || n > 640 || n % 2) return false;
    out.resize(n);
    env->GetIntArrayRegion(array, 0, n, out.data());
    if (env->ExceptionCheck()) return false;
    for (int i = 0; i < n; i += 2)
        if (out[i] < 0 || out[i + 1] > size || out[i] >= out[i + 1]) return false;
    return true;
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NativeScene_isAArch64(JNIEnv*, jobject) {
#if defined(__aarch64__)
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NativeScene_compute(JNIEnv* env, jobject, jint fd, jint width, jint height,
        jint rowStride, jintArray xs, jintArray ys, jshortArray gains, jfloatArray coordinates,
        jfloatArray grid, jshortArray result, jobject probe) {
    Scene scene;
    if (fd < 0 || width <= 0 || width > 65536 || height <= 0 || rowStride < 1 || rowStride > 64 ||
        !bounds(env, xs, width, scene.xs) || !bounds(env, ys, height, scene.ys)) return false;
    scene.fd = fd;
    scene.width = width;
    scene.stride = rowStride;
    scene.ow = int(scene.xs.size() / 2);
    scene.oh = int(scene.ys.size() / 2);
    int n = env->GetArrayLength(gains), m = env->GetArrayLength(grid);
    if ((n && n != 3 * 65536) || (m && m != 65 * 65 * 65 * 3) ||
        env->GetArrayLength(coordinates) != 32768 ||
        env->GetArrayLength(result) != scene.ow * scene.oh * 3) return false;
    scene.result.resize(scene.ow * scene.oh * 3);
    scene.gains.resize(n);
    scene.grid.resize(m);
    scene.coordinates.resize(32768);
    if (n) env->GetShortArrayRegion(gains, 0, n, scene.gains.data());
    if (m) env->GetFloatArrayRegion(grid, 0, m, scene.grid.data());
    env->GetFloatArrayRegion(coordinates, 0, 32768, scene.coordinates.data());
    if (env->ExceptionCheck()) return false;
    for (auto v : scene.gains) if (v < 0) return false;
    for (auto v : scene.coordinates) if (!(v >= 0 && v <= 65)) return false;
    auto method = env->GetMethodID(env->GetObjectClass(probe), "isCancelled", "()Z");
    if (method == nullptr) return false;
    pthread_t workers[3];
    int started = 0;
    auto worker = [](void* p) -> void* { static_cast<Scene*>(p)->run(); return nullptr; };
    while (started < std::min(3, scene.oh - 1) &&
           pthread_create(&workers[started], nullptr, worker, &scene) == 0) ++started;
    scene.run(env, probe, method);
    for (int i = 0; i < started; ++i) pthread_join(workers[i], nullptr);
    if (scene.stop) return false;
    env->SetShortArrayRegion(result, 0, jsize(scene.result.size()), scene.result.data());
    if (env->ExceptionCheck()) return false;
    return true;
}
