#include <jni.h>

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <limits>
#include <new>
#include <vector>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

// Exact native port of ExportImageWriter.AreaRows (the pixel-area downscaler
// used for resized exports). The Kotlin implementation stays the reference and
// the fallback; this file reproduces its output bit for bit.
//
// Area samples are averaged in linear light, not in encoded sRGB: the input
// 8-bit code first maps through a 256-entry sRGB->linear table scaled by
// 2^24 (24-bit linear fixed point, supplied by the Kotlin caller together
// with the 255 linear->8-bit thresholds so both languages use identical
// numbers). Then for every output pixel and channel:
//   sum = sum_sy sum_sx wy * wx * linear16(encoded)   (all int64, exact)
//   avg = (sum + (width*height)/2) / (width*height)
//   out = linear-to-sRGB8(avg) via the threshold table
// where the weights are exact integer overlaps of the source/output areas in
// scaled units. Both passes evaluate the same integer sum (addition and
// multiplication of non-negative int64 values, so the order does not change
// the result), then apply the same rounding with an exact correction step so
// no long-running division is needed. 24-bit linear keeps the fixed-point
// error below ~0.002 of an 8-bit code even at the steep dark end, so the
// result tracks a double-precision linear-light reference to within one code.
//
// Bounds: linear16 <= 2^24, so sum <= 2^24 * area; create() refuses areas
// above kLinearMax quotient, and every vertical/horizontal accumulator is
// int64. The Kotlin caller enforces the same bound and re-checks it here.
//
// Two kernels remain accepted for A/B: the scalar reference (kernel 0) and
// the ARM64 entry (kernel 1). Both now evaluate the same int64 accumulation
// because the sRGB table lookup per channel is a gather that NEON cannot
// widen in one instruction; the NEON kernel is kept as an alias so existing
// scalar/NEON differential tests keep exercising both entry points.
//
// Source rows arrive through a java.util.function.Consumer<IntArray> filled
// by the Kotlin caller, always as sequential eight-row strips in ascending
// order (the same pull contract AreaRows has). The strip array is allocated
// once per resampler and reused across batches.

namespace {

constexpr int32_t kStripRows = 8;
constexpr int32_t kMaxDimension = 8000000;
constexpr int64_t kLinearScale = 1LL << 24;

void throwJava(JNIEnv* env, const char* type, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass exception = env->FindClass(type);
    if (exception != nullptr) {
        env->ThrowNew(exception, message);
        env->DeleteLocalRef(exception);
    }
}

// C-14: two-level lookup replacing the 8-step binary search over the
// thresholds (the reference implementation lives in SrgbLinear.encode). The table
// is strictly increasing (thresholds[k-1] = smallest linear with encoded >= k;
// consecutive gaps are at least 5092 units in the 2^24 domain), and linear is
// clamped to the table's domain [0, 2^24]. A 16385-entry directory
// (index = linear >> 10) gives the first threshold that can exceed the query;
// at most one threshold lies in a 1024-unit bucket, so the scan takes one or
// two comparisons. The directory is rebuilt only when the table changes, which
// for a given resampler is once at creation.
struct LinearEncoder {
    static constexpr int kScale = 1 << 24;
    static constexpr int kShift = 10;
    static constexpr int kBucketCount = (kScale >> kShift) + 2;
    const int32_t* thresholds = nullptr;
    std::vector<int32_t> firstAtOrAbove;  // per bucket: count of thresholds < bucket start

    void build(const int32_t* table) {
        thresholds = table;
        firstAtOrAbove.assign(kBucketCount, 0);
        int32_t count = 0;
        for (int b = 0; b < kBucketCount; ++b) {
            const int64_t start = static_cast<int64_t>(b) << kShift;
            while (count < 255 && static_cast<int64_t>(table[count]) < start) ++count;
            firstAtOrAbove[static_cast<size_t>(b)] = count;
        }
    }

    inline int32_t encode(int64_t linear) const {
        if (linear < 0) return 0;
        if (linear >= kScale) return 255;
        int32_t index = firstAtOrAbove[static_cast<size_t>(linear >> kShift)];
        while (index < 255 && static_cast<int64_t>(thresholds[index]) <= linear) ++index;
        return index;
    }
};

struct Resampler {
    int32_t width = 0;
    int32_t height = 0;
    int32_t outWidth = 0;
    int32_t outHeight = 0;
    int64_t area = 0;
    int64_t halfArea = 0;
    double invArea = 0.0;
    // Horizontal maps, one entry per output column. fx == lx covers the
    // single-tap case (only reachable when width == outWidth).
    std::vector<int32_t> fx;
    std::vector<int32_t> lx;
    std::vector<int32_t> wf;
    std::vector<int32_t> wl;
    // Linear-light tables shared with the Kotlin caller.
    std::vector<int32_t> linear;      // 256: sRGB8 -> linear * 2^24
    std::vector<int32_t> thresholds;  // 255: min linear for encoded >= k+1
    LinearEncoder encoder;            // C-14 two-level lookup over thresholds
    // Scratch for the current output row.
    std::vector<int64_t> vr;
    std::vector<int64_t> vg;
    std::vector<int64_t> vb;
    std::vector<int32_t> out;
    jobject reader = nullptr;
    jintArray strip = nullptr;
    jmethodID accept = nullptr;
    int32_t stripTop = -kStripRows;

    ~Resampler() {
        // Global refs are released by free() with the current JNIEnv.
    }
};

void throwOutOfMemory(JNIEnv* env) {
    throwJava(env, "java/lang/OutOfMemoryError", "Cannot allocate area resampler state");
}

// Exact rounded (num + half) / area for num <= 2^24 * area. The double
// estimate is within one unit and the remainder comparison makes the result
// exact (at most one +-1 correction).
inline int64_t finishAverage(int64_t sum, int64_t area, int64_t halfArea, double invArea) {
    const int64_t num = sum + halfArea;
    int64_t quota = static_cast<int64_t>(static_cast<double>(num) * invArea);
    const int64_t rem = num - quota * area;
    if (rem < 0) --quota;
    else if (rem >= area) ++quota;
    return quota;
}

void accumulateRowLinear(const Resampler& s, const jint* row,
    int64_t* vr, int64_t* vg, int64_t* vb, int32_t width, int32_t wy) {
    const int32_t* lut = s.linear.data();
    for (int32_t x = 0; x < width; ++x) {
        const uint32_t p = static_cast<uint32_t>(row[x]);
        vr[x] += static_cast<int64_t>(lut[(p >> 16) & 0xffu]) * wy;
        vg[x] += static_cast<int64_t>(lut[(p >> 8) & 0xffu]) * wy;
        vb[x] += static_cast<int64_t>(lut[p & 0xffu]) * wy;
    }
}

void horizontalRow(const Resampler& s, int32_t* out) {
    const int32_t width = s.width;
    const int32_t outWidth = s.outWidth;
    const int64_t* vr = s.vr.data();
    const int64_t* vg = s.vg.data();
    const int64_t* vb = s.vb.data();
    const LinearEncoder& encoder = s.encoder;
    if (width == outWidth) {
        // Identity horizontal map: wx is width for the single source pixel.
        for (int32_t x = 0; x < outWidth; ++x) {
            const int64_t w = width;
            const int32_t r = encoder.encode(
                finishAverage(w * vr[x], s.area, s.halfArea, s.invArea));
            const int32_t g = encoder.encode(
                finishAverage(w * vg[x], s.area, s.halfArea, s.invArea));
            const int32_t b = encoder.encode(
                finishAverage(w * vb[x], s.area, s.halfArea, s.invArea));
            out[x] = static_cast<int32_t>(0xff000000u) |
                (static_cast<uint32_t>(r) << 16) |
                (static_cast<uint32_t>(g) << 8) | static_cast<uint32_t>(b);
        }
        return;
    }
    for (int32_t x = 0; x < outWidth; ++x) {
        const int32_t first = s.fx[x];
        const int32_t last = s.lx[x];
        const int64_t wFirst = s.wf[x];
        int64_t hr;
        int64_t hg;
        int64_t hb;
        if (first == last) {
            hr = wFirst * vr[first];
            hg = wFirst * vg[first];
            hb = wFirst * vb[first];
        } else {
            const int64_t wLast = s.wl[x];
            hr = wFirst * vr[first] + wLast * vr[last];
            hg = wFirst * vg[first] + wLast * vg[last];
            hb = wFirst * vb[first] + wLast * vb[last];
            // Interior taps carry the constant weight outWidth.
            for (int32_t sx = first + 1; sx < last; ++sx) {
                hr += static_cast<int64_t>(outWidth) * vr[sx];
                hg += static_cast<int64_t>(outWidth) * vg[sx];
                hb += static_cast<int64_t>(outWidth) * vb[sx];
            }
        }
        const int32_t r = encoder.encode(
            finishAverage(hr, s.area, s.halfArea, s.invArea));
        const int32_t g = encoder.encode(
            finishAverage(hg, s.area, s.halfArea, s.invArea));
        const int32_t b = encoder.encode(
            finishAverage(hb, s.area, s.halfArea, s.invArea));
        out[x] = static_cast<int32_t>(0xff000000u) |
            (static_cast<uint32_t>(r) << 16) |
            (static_cast<uint32_t>(g) << 8) | static_cast<uint32_t>(b);
    }
}

bool createState(JNIEnv* env, jint width, jint height, jint outWidth, jint outHeight,
    jobject reader, jint kernel, jintArray linearLut, jintArray thresholds,
    jlong* result) {
    *result = 0;
    if (width < 1 || height < 1 || outWidth < 1 || outHeight < 1 ||
        outWidth > width || outHeight > height ||
        width > kMaxDimension || height > kMaxDimension || reader == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Invalid area resampler dimensions");
        return false;
    }
    if (linearLut == nullptr || thresholds == nullptr ||
        env->GetArrayLength(linearLut) != 256 || env->GetArrayLength(thresholds) != 255) {
        throwJava(env, "java/lang/IllegalArgumentException", "Invalid area resampler linear tables");
        return false;
    }
    if (kernel != 0 && kernel != 1) {
        throwJava(env, "java/lang/IllegalArgumentException", "Unknown area resampler kernel");
        return false;
    }
    const int64_t area = static_cast<int64_t>(width) * static_cast<int64_t>(height);
    if (area <= 0 || area > std::numeric_limits<int64_t>::max() / kLinearScale) {
        throwJava(env, "java/lang/IllegalArgumentException", "Area resampler image area is too large");
        return false;
    }
    jclass consumerClass = env->FindClass("java/util/function/Consumer");
    if (consumerClass == nullptr) return false;
    if (!env->IsInstanceOf(reader, consumerClass)) {
        env->DeleteLocalRef(consumerClass);
        throwJava(env, "java/lang/IllegalArgumentException", "Area resampler source must implement Consumer");
        return false;
    }
    const jmethodID accept = env->GetMethodID(consumerClass, "accept", "(Ljava/lang/Object;)V");
    env->DeleteLocalRef(consumerClass);
    if (accept == nullptr) return false;
    jintArray strip = env->NewIntArray(width * kStripRows);
    if (strip == nullptr) return false;
    jobject readerGlobal = env->NewGlobalRef(reader);
    const auto stripGlobal = static_cast<jintArray>(env->NewGlobalRef(strip));
    env->DeleteLocalRef(strip);
    if (readerGlobal == nullptr || stripGlobal == nullptr) {
        if (readerGlobal != nullptr) env->DeleteGlobalRef(readerGlobal);
        if (stripGlobal != nullptr) env->DeleteGlobalRef(stripGlobal);
        throwOutOfMemory(env);
        return false;
    }
    auto* state = new (std::nothrow) Resampler();
    if (state == nullptr) {
        env->DeleteGlobalRef(readerGlobal);
        env->DeleteGlobalRef(stripGlobal);
        throwOutOfMemory(env);
        return false;
    }
    try {
        state->fx.resize(static_cast<size_t>(outWidth));
        state->lx.resize(static_cast<size_t>(outWidth));
        state->wf.resize(static_cast<size_t>(outWidth));
        state->wl.resize(static_cast<size_t>(outWidth));
        state->linear.resize(256);
        state->thresholds.resize(255);
        state->vr.assign(static_cast<size_t>(width), 0);
        state->vg.assign(static_cast<size_t>(width), 0);
        state->vb.assign(static_cast<size_t>(width), 0);
        state->out.resize(static_cast<size_t>(outWidth) * kStripRows);
    } catch (const std::bad_alloc&) {
        delete state;
        env->DeleteGlobalRef(readerGlobal);
        env->DeleteGlobalRef(stripGlobal);
        throwOutOfMemory(env);
        return false;
    }
    env->GetIntArrayRegion(linearLut, 0, 256, state->linear.data());
    env->GetIntArrayRegion(thresholds, 0, 255, state->thresholds.data());
    if (!env->ExceptionCheck()) state->encoder.build(state->thresholds.data());
    if (env->ExceptionCheck()) {
        delete state;
        env->DeleteGlobalRef(readerGlobal);
        env->DeleteGlobalRef(stripGlobal);
        return false;
    }
    state->width = width;
    state->height = height;
    state->outWidth = outWidth;
    state->outHeight = outHeight;
    state->area = area;
    state->halfArea = area / 2;
    state->invArea = 1.0 / static_cast<double>(area);
    state->reader = readerGlobal;
    state->strip = stripGlobal;
    state->accept = accept;
    state->stripTop = -kStripRows;
    (void)kernel;
    for (int32_t x = 0; x < outWidth; ++x) {
        const int64_t xStart = static_cast<int64_t>(x) * static_cast<int64_t>(width);
        const int64_t xEnd = xStart + static_cast<int64_t>(width);
        const int32_t first = static_cast<int32_t>(xStart / outWidth);
        const int32_t last = static_cast<int32_t>((xEnd - 1) / outWidth);
        int32_t firstWeight;
        int32_t lastWeight;
        if (first == last) {
            firstWeight = static_cast<int32_t>(
                std::min(xEnd, static_cast<int64_t>(first + 1) * outWidth) - xStart);
            lastWeight = firstWeight;
        } else {
            firstWeight = static_cast<int32_t>(
                std::min(xEnd, static_cast<int64_t>(first + 1) * outWidth) - xStart);
            lastWeight = static_cast<int32_t>(xEnd - static_cast<int64_t>(last) * outWidth);
        }
        state->fx[static_cast<size_t>(x)] = first;
        state->lx[static_cast<size_t>(x)] = last;
        state->wf[static_cast<size_t>(x)] = firstWeight;
        state->wl[static_cast<size_t>(x)] = lastWeight;
    }
    *result = static_cast<jlong>(reinterpret_cast<intptr_t>(state));
    return true;
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NativeAreaResamplerBridge_isAArch64(JNIEnv*, jobject) {
#if defined(__aarch64__) && defined(__BYTE_ORDER__) && __BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_cxo_filmpack_app_NativeAreaResamplerBridge_create(JNIEnv* env, jobject,
    jint width, jint height, jint outWidth, jint outHeight, jobject reader, jint kernel,
    jintArray linearLut, jintArray thresholds) {
    jlong handle = 0;
    if (!createState(env, width, height, outWidth, outHeight, reader, kernel,
                     linearLut, thresholds, &handle)) {
        return 0;
    }
    return handle;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NativeAreaResamplerBridge_read(JNIEnv* env, jobject,
    jlong handle, jint top, jint count, jintArray argb) {
    auto* state = reinterpret_cast<Resampler*>(static_cast<intptr_t>(handle));
    if (state == nullptr || argb == nullptr || top < 0 || count < 1 || count > kStripRows ||
        static_cast<int64_t>(top) + count > static_cast<int64_t>(state->outHeight)) {
        throwJava(env, "java/lang/IllegalArgumentException", "Invalid area resampler batch");
        return;
    }
    if (env->GetArrayLength(argb) < state->outWidth * count) {
        throwJava(env, "java/lang/IllegalArgumentException", "Area resampler output buffer is too small");
        return;
    }
    const int32_t width = state->width;
    const int32_t height = state->height;
    const int32_t outHeight = state->outHeight;
    int64_t* vr = state->vr.data();
    int64_t* vg = state->vg.data();
    int64_t* vb = state->vb.data();
    int32_t* out = state->out.data();
    for (int32_t row = 0; row < count; ++row) {
        const int64_t y = static_cast<int64_t>(top + row);
        std::memset(vr, 0, static_cast<size_t>(width) * sizeof(int64_t));
        std::memset(vg, 0, static_cast<size_t>(width) * sizeof(int64_t));
        std::memset(vb, 0, static_cast<size_t>(width) * sizeof(int64_t));
        const int64_t yStart = y * height;
        const int64_t yEnd = yStart + height;
        const int32_t firstY = static_cast<int32_t>(yStart / outHeight);
        const int32_t lastY = static_cast<int32_t>((yEnd - 1) / outHeight);
        int32_t sy = firstY;
        while (sy <= lastY) {
            while (sy >= state->stripTop + kStripRows) {
                state->stripTop += kStripRows;
                env->CallVoidMethod(state->reader, state->accept, state->strip);
                if (env->ExceptionCheck()) return;
            }
            jint* elements = static_cast<jint*>(
                env->GetPrimitiveArrayCritical(state->strip, nullptr));
            if (elements == nullptr) {
                throwOutOfMemory(env);
                return;
            }
            const int32_t limit = std::min(lastY, state->stripTop + kStripRows - 1);
            for (; sy <= limit; ++sy) {
                const int64_t low = std::max(yStart, static_cast<int64_t>(sy) * outHeight);
                const int64_t high = std::min(yEnd, static_cast<int64_t>(sy + 1) * outHeight);
                const int32_t wy = static_cast<int32_t>(high - low);
                const jint* source = elements +
                    static_cast<size_t>(sy - state->stripTop) * static_cast<size_t>(width);
                accumulateRowLinear(*state, source, vr, vg, vb, width, wy);
            }
            env->ReleasePrimitiveArrayCritical(state->strip, elements, JNI_ABORT);
        }
        horizontalRow(*state, out + static_cast<size_t>(row) * static_cast<size_t>(state->outWidth));
    }
    env->SetIntArrayRegion(argb, 0, count * state->outWidth, out);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NativeAreaResamplerBridge_free(JNIEnv* env, jobject, jlong handle) {
    auto* state = reinterpret_cast<Resampler*>(static_cast<intptr_t>(handle));
    if (state == nullptr) return;
    if (state->reader != nullptr) env->DeleteGlobalRef(state->reader);
    if (state->strip != nullptr) env->DeleteGlobalRef(state->strip);
    delete state;
}
