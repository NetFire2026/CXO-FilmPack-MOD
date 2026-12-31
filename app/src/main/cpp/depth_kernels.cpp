// Native kernels for the depthLab export pipeline (dev.cxo.filmpack.app.FastKernels):
//
//  * Denoise tiles: 16-bit log-domain LUT encode into planar NCHW, and the
//    feathered rolling-band accumulate (decode LUT + shadow gain + per-axis
//    weight product) that used to be the per-pixel Kotlin hot loop.
//  * PurePhoto-SPAN tiles: sRGB LUT prep into NCHW, L16 perceptual luminance
//    conversion of the 4x output, and the target-scale bilinear blit into the
//    luminance buffer.
//
// Each kernel mirrors the Kotlin reference arithmetic order: same IEEE single
// ops in the same sequence, no fast-math, no FMA contraction, so the native
// result reproduces the Kotlin loops bit for bit. The Kotlin loops stay as the
// reference and as the fallback (other ABIs, or if the library is missing).
//
// JNI access discipline: at most one primitive-array critical section is held
// at a time (only for the large reused working buffers); the smaller arrays use
// Get*ArrayElements, which on ART returns a direct pointer for the pinned
// object without requiring a nested critical section.
#include <jni.h>

#include <cmath>
#include <cstddef>
#include <cstdint>

namespace {

constexpr int kLutSize = 65536;

inline float finiteOrZero(float v) {
    return std::isfinite(v) ? v : 0.0f;
}

inline float clamp01(float v) {
    if (v < 0.0f) return 0.0f;
    if (v > 1.0f) return 1.0f;
    return v;
}

/** `SrgbLut.quantize`: clamp to [0,1], scale to 16-bit, round, clamp. */
inline int quantizeCode(float v) {
    // Kotlin's Float.toInt() maps NaN to 0; C++ static_cast<int>(NaN) is UB.
    // ±Inf still follow clamp01 as in Kotlin.
    if (std::isnan(v)) return 0;
    const float c = clamp01(v);
    const int idx = static_cast<int>(c * 65535.0f + 0.5f);
    if (idx < 0) return 0;
    if (idx > kLutSize - 1) return kLutSize - 1;
    return idx;
}

/** `DenoiseLut.decode`: clamped interpolated expm1 table lookup. */
inline float decodeLut(float y, const float *lut) {
    if (!std::isfinite(y)) return 0.0f;
    const float pos = clamp01(y) * 65535.0f;
    int i0 = static_cast<int>(pos);
    if (i0 < 0) i0 = 0;
    else if (i0 > kLutSize - 1) i0 = kLutSize - 1;
    const int i1 = i0 + 1 < kLutSize ? i0 + 1 : kLutSize - 1;
    const float f = pos - static_cast<float>(i0);
    return lut[i0] + (lut[i1] - lut[i0]) * f;
}

/** `DenoiseLut.encode`: exact-for-16-bit LUT fast path, analytic fallback. */
inline float encodeOne(float x, float k, double scale, float invDenom, const float *encodeLn) {
    if (!std::isfinite(x)) return 0.0f;
    if (x < 0.0f) return 0.0f;
    if (x <= 1.0f) {
        const int idx = static_cast<int>(x * 65535.0f + 0.5f);
        if (idx >= 0 && idx < kLutSize) {
            const float q = static_cast<float>(idx) / 65535.0f;
            if (x == q) return encodeLn[idx] * invDenom;
        }
    }
    const float kx = k * (x > 0.0f ? x : 0.0f);
    return static_cast<float>(std::log1p(static_cast<double>(kx)) / scale);
}

/** GetFloatArrayElements RAII; commits changes only when marked dirty. */
class FloatElements {
public:
    FloatElements(JNIEnv *env, jfloatArray array) : env_(env), array_(array) {
        if (array_ != nullptr) {
            data_ = env_->GetFloatArrayElements(array_, nullptr);
        }
    }
    ~FloatElements() {
        if (data_ != nullptr) {
            env_->ReleaseFloatArrayElements(array_, data_, dirty_ ? 0 : JNI_ABORT);
        }
    }
    FloatElements(const FloatElements &) = delete;
    FloatElements &operator=(const FloatElements &) = delete;
    float *data() const { return data_; }
    bool ok() const { return data_ != nullptr; }
    void markDirty() { dirty_ = true; }

private:
    JNIEnv *env_;
    jfloatArray array_;
    float *data_ = nullptr;
    bool dirty_ = false;
};

/** GetShortArrayElements RAII (read-only use). */
class ShortElements {
public:
    ShortElements(JNIEnv *env, jshortArray array) : env_(env), array_(array) {
        if (array_ != nullptr) {
            data_ = env_->GetShortArrayElements(array_, nullptr);
        }
    }
    ~ShortElements() {
        if (data_ != nullptr) {
            env_->ReleaseShortArrayElements(array_, data_, JNI_ABORT);
        }
    }
    ShortElements(const ShortElements &) = delete;
    ShortElements &operator=(const ShortElements &) = delete;
    const jshort *data() const { return data_; }
    bool ok() const { return data_ != nullptr; }

private:
    JNIEnv *env_;
    jshortArray array_;
    jshort *data_ = nullptr;
};

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_FastKernels_nativeAvailable(JNIEnv *, jobject) {
    return JNI_TRUE;
}

/**
 * DenoiseLut.encode over one tile: planar NCHW input for the model.
 * dst layout: [3][area] (+ optional sigma plane when channels == 4).
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_FastKernels_nativeEncodeTile(
    JNIEnv *env, jobject, jfloatArray src_array, jfloatArray dst_array, jfloatArray encode_ln_array,
    jfloat k, jdouble scale, jfloat inv_denom, jint area, jint channels, jfloat sigma) {
    if (src_array == nullptr || dst_array == nullptr || encode_ln_array == nullptr) return JNI_FALSE;
    if (!(k > 0.0f) || !(scale > 0.0) || !std::isfinite(inv_denom)) return JNI_FALSE;
    if (!std::isfinite(sigma)) return JNI_FALSE;
    if (area <= 0 || (channels != 3 && channels != 4)) return JNI_FALSE;
    if (env->GetArrayLength(src_array) < static_cast<int64_t>(area) * 3) return JNI_FALSE;
    if (env->GetArrayLength(dst_array) < static_cast<int64_t>(area) * channels) return JNI_FALSE;
    if (env->GetArrayLength(encode_ln_array) < kLutSize) return JNI_FALSE;

    FloatElements src(env, src_array);
    FloatElements dst(env, dst_array);
    FloatElements encode_ln(env, encode_ln_array);
    if (!src.ok() || !dst.ok() || !encode_ln.ok()) return JNI_FALSE;

    const float *s = src.data();
    float *d = dst.data();
    const float *lut = encode_ln.data();
    const int n = static_cast<int>(area);
    for (int p = 0; p < n; ++p) {
        const int base = p * 3;
        d[p] = encodeOne(s[base], k, scale, inv_denom, lut);
        d[n + p] = encodeOne(s[base + 1], k, scale, inv_denom, lut);
        d[2 * n + p] = encodeOne(s[base + 2], k, scale, inv_denom, lut);
    }
    if (channels == 4) {
        for (int p = 0; p < n; ++p) d[3 * n + p] = sigma;
    }
    dst.markDirty();
    return JNI_TRUE;
}

/**
 * Denoise feathering accumulate for one tile into the rolling band.
 * Returns 0 on success, -1 if a decoded value is non-finite (the Kotlin loop
 * throws the same error), -2 on invalid arguments.
 */
extern "C" JNIEXPORT jint JNICALL
Java_dev_cxo_filmpack_app_FastKernels_nativeAccumulateBand(
    JNIEnv *env, jobject, jfloatArray band_array, jint row_floats, jfloatArray tile_src_array,
    jfloatArray model_out_array, jfloatArray gain_array, jfloatArray decode_lut_array,
    jfloatArray ax_win_array, jfloatArray ax_sum_array,
    jfloatArray ay_win_array, jfloatArray ay_sum_array,
    jint area, jint tile, jint tx, jint ty, jint x0, jint x1, jint y0, jint y1) {
    if (band_array == nullptr || tile_src_array == nullptr || decode_lut_array == nullptr ||
        ax_win_array == nullptr || ax_sum_array == nullptr || ay_win_array == nullptr ||
        ay_sum_array == nullptr) {
        return -2;
    }
    if (row_floats <= 0 || tile <= 0 ||
        static_cast<int64_t>(area) != static_cast<int64_t>(tile) * tile) return -2;
    if (x0 < 0 || x1 > row_floats / 3 || x0 >= x1 || y0 < 0 || y1 <= y0) return -2;
    if (env->GetArrayLength(decode_lut_array) < kLutSize) return -2;
    if (env->GetArrayLength(tile_src_array) < static_cast<int64_t>(area) * 3) return -2;
    if (env->GetArrayLength(band_array) < static_cast<int64_t>(y1 - y0) * row_floats) return -2;
    if (env->GetArrayLength(ax_win_array) < tile || env->GetArrayLength(ay_win_array) < tile) {
        return -2;
    }
    if (env->GetArrayLength(ax_sum_array) < x1) return -2;
    if (env->GetArrayLength(ay_sum_array) < y1) return -2;
    // Tile window coordinates must stay inside [0, tile): a tile start may be
    // negative (the first tile row/column is offset by -32 to cover the edge).
    if (x0 - tx < 0 || (x1 - 1) - tx >= tile) return -2;
    if (y0 - ty < 0 || (y1 - 1) - ty >= tile) return -2;
    const bool has_model = model_out_array != nullptr;
    const bool has_gain = gain_array != nullptr;
    if (has_model && env->GetArrayLength(model_out_array) < static_cast<int64_t>(area) * 3) return -2;
    if (has_gain && env->GetArrayLength(gain_array) < static_cast<int64_t>(area)) return -2;

    // Pin the small inputs first: JNI calls (including Get*ArrayElements) must
    // not run while the critical section on `band` is held.
    FloatElements tile_src(env, tile_src_array);
    FloatElements model_out(env, model_out_array);
    FloatElements gain(env, gain_array);
    FloatElements decode_lut(env, decode_lut_array);
    FloatElements ax_win(env, ax_win_array);
    FloatElements ax_sum(env, ax_sum_array);
    FloatElements ay_win(env, ay_win_array);
    FloatElements ay_sum(env, ay_sum_array);
    if (!tile_src.ok() || !decode_lut.ok() || !ax_win.ok() || !ax_sum.ok() ||
        !ay_win.ok() || !ay_sum.ok() || (has_model && !model_out.ok()) ||
        (has_gain && !gain.ok())) {
        return -2;
    }
    // Guard every divisor used by the inner loop before entering the critical section.
    const float *ax_s = ax_sum.data();
    const float *ay_s = ay_sum.data();
    for (int j = y0; j < y1; ++j) {
        if (ay_s[j] == 0.0f) return -2;
    }
    for (int i = x0; i < x1; ++i) {
        if (ax_s[i] == 0.0f) return -2;
    }

    jfloat *band_data = static_cast<jfloat *>(env->GetPrimitiveArrayCritical(band_array, nullptr));
    if (band_data == nullptr) return -2;

    const int area_n = static_cast<int>(area);
    const int tile_n = static_cast<int>(tile);
    const int row_stride = static_cast<int>(row_floats);
    const float *src = tile_src.data();
    const float *mo = has_model ? model_out.data() : nullptr;
    const float *mg = has_gain ? gain.data() : nullptr;
    const float *lut = decode_lut.data();
    const float *ax_w = ax_win.data();
    const float *ay_w = ay_win.data();
    const size_t n_area = static_cast<size_t>(area_n);
    float *band_base = band_data;
    int status = 0;

    for (int j = y0; j < y1 && status == 0; ++j) {
        const float wy = ay_w[j - ty] / ay_s[j];
        float *band_row = band_base + static_cast<size_t>(j - y0) * static_cast<size_t>(row_stride);
        const size_t tile_row_base = static_cast<size_t>(j - ty) * static_cast<size_t>(tile_n);
        for (int i = x0; i < x1; ++i) {
            const size_t t_idx = tile_row_base + static_cast<size_t>(i - tx);
            const float weight = (ax_w[i - tx] / ax_s[i]) * wy;
            const float s0 = finiteOrZero(src[t_idx * 3]);
            const float s1 = finiteOrZero(src[t_idx * 3 + 1]);
            const float s2 = finiteOrZero(src[t_idx * 3 + 2]);
            float d0;
            float d1;
            float d2;
            if (mo != nullptr) {
                const float g = mg != nullptr ? mg[t_idx] : 1.0f;
                d0 = s0 + (decodeLut(mo[t_idx], lut) - s0) * g;
                d1 = s1 + (decodeLut(mo[n_area + t_idx], lut) - s1) * g;
                d2 = s2 + (decodeLut(mo[2 * n_area + t_idx], lut) - s2) * g;
            } else {
                d0 = s0;
                d1 = s1;
                d2 = s2;
            }
            if (!std::isfinite(d0) || !std::isfinite(d1) || !std::isfinite(d2)) {
                status = -1;
                break;
            }
            float *dst = band_row + static_cast<size_t>(i) * 3;
            dst[0] += d0 * weight;
            dst[1] += d1 * weight;
            dst[2] += d2 * weight;
        }
    }
    env->ReleasePrimitiveArrayCritical(band_array, band_data, status == 0 ? 0 : JNI_ABORT);
    return status;
}

/**
 * PurePhoto-SPAN tile prep: sRGB-encode the linear RGB tile into planar NCHW
 * laid out directly in the direct FloatBuffer handed to the model.
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_FastKernels_nativeSpanPrep(
    JNIEnv *env, jobject, jfloatArray tile_rgb_array, jobject in_buf,
    jfloatArray linear_to_srgb_array, jint area) {
    if (tile_rgb_array == nullptr || in_buf == nullptr || linear_to_srgb_array == nullptr) {
        return JNI_FALSE;
    }
    if (area <= 0) return JNI_FALSE;
    if (env->GetArrayLength(tile_rgb_array) < static_cast<int64_t>(area) * 3) return JNI_FALSE;
    if (env->GetArrayLength(linear_to_srgb_array) < kLutSize) return JNI_FALSE;
    if (env->GetDirectBufferCapacity(in_buf) < static_cast<int64_t>(area) * 3) return JNI_FALSE;
    float *dst = static_cast<float *>(env->GetDirectBufferAddress(in_buf));
    if (dst == nullptr) return JNI_FALSE;

    FloatElements rgb(env, tile_rgb_array);
    FloatElements lut(env, linear_to_srgb_array);
    if (!rgb.ok() || !lut.ok()) return JNI_FALSE;
    const float *s = rgb.data();
    const float *t = lut.data();
    const int n = static_cast<int>(area);
    for (int p = 0; p < n; ++p) {
        const int base = p * 3;
        dst[p] = t[quantizeCode(s[base])];
        dst[n + p] = t[quantizeCode(s[base + 1])];
        dst[2 * n + p] = t[quantizeCode(s[base + 2])];
    }
    return JNI_TRUE;
}

/**
 * L16 perceptual luminance of the padded 4x SPAN tile (lumaTileCache in Kotlin).
 * Input samples come straight from the direct model output FloatBuffer.
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_FastKernels_nativeSpanLumaTile(
    JNIEnv *env, jobject, jobject out_buf, jshortArray luma_array,
    jint out_area, jint luma_stride, jint origin_local_x, jint origin_local_y,
    jint luma_w, jint luma_h, jint out_tile,
    jfloatArray srgb_to_linear_array, jfloatArray linear_to_srgb_array) {
    if (out_buf == nullptr || luma_array == nullptr || srgb_to_linear_array == nullptr ||
        linear_to_srgb_array == nullptr) {
        return JNI_FALSE;
    }
    if (out_area <= 0 || out_tile <= 0 || luma_w <= 0 || luma_h <= 0 || luma_stride < luma_w) {
        return JNI_FALSE;
    }
    if (origin_local_x < 0 || origin_local_y < 0 ||
        static_cast<int64_t>(origin_local_x) + luma_w > out_tile ||
        static_cast<int64_t>(origin_local_y) + luma_h > out_tile) {
        return JNI_FALSE;
    }
    if (static_cast<int64_t>(out_tile) * out_tile != out_area) return JNI_FALSE;
    if (env->GetDirectBufferCapacity(out_buf) < static_cast<int64_t>(out_area) * 3) return JNI_FALSE;
    if (env->GetArrayLength(luma_array) < static_cast<int64_t>(luma_stride) * luma_h) return JNI_FALSE;
    if (env->GetArrayLength(srgb_to_linear_array) < kLutSize) return JNI_FALSE;
    if (env->GetArrayLength(linear_to_srgb_array) < kLutSize) return JNI_FALSE;
    const float *out = static_cast<const float *>(env->GetDirectBufferAddress(out_buf));
    if (out == nullptr) return JNI_FALSE;

    FloatElements dec_lut(env, srgb_to_linear_array);
    FloatElements enc_lut(env, linear_to_srgb_array);
    if (!dec_lut.ok() || !enc_lut.ok()) return JNI_FALSE;

    jshort *luma_data = static_cast<jshort *>(env->GetPrimitiveArrayCritical(luma_array, nullptr));
    if (luma_data == nullptr) return JNI_FALSE;
    const float *srgb_to_linear = dec_lut.data();
    const float *linear_to_srgb = enc_lut.data();
    const size_t area = static_cast<size_t>(out_area);
    const int stride = static_cast<int>(luma_stride);
    const int width = static_cast<int>(out_tile);
    jshort *dst = luma_data;

    for (int ly = 0; ly < luma_h; ++ly) {
        const size_t row = static_cast<size_t>(origin_local_y + ly) * static_cast<size_t>(width) +
                           static_cast<size_t>(origin_local_x);
        const int dst_row = ly * stride;
        for (int lx = 0; lx < luma_w; ++lx) {
            const size_t p = row + static_cast<size_t>(lx);
            const float r = srgb_to_linear[quantizeCode(out[p])];
            const float g = srgb_to_linear[quantizeCode(out[area + p])];
            const float b = srgb_to_linear[quantizeCode(out[2 * area + p])];
            const float lin_y = 0.2126f * r + 0.7152f * g + 0.0722f * b;
            const float enc_y = linear_to_srgb[quantizeCode(lin_y)];
            int code = std::isfinite(enc_y) ? static_cast<int>(enc_y * 65535.0f + 0.5f) : 0;
            if (code < 0) code = 0;
            else if (code > 65535) code = 65535;
            dst[dst_row + lx] = static_cast<jshort>(code);
        }
    }
    env->ReleasePrimitiveArrayCritical(luma_array, luma_data, 0);
    return JNI_TRUE;
}

/**
 * Copies / bilinearly resamples the tile's L16 luminance into the target-sized
 * luminance buffer (direct ShortBuffer), matching the Kotlin directScale and
 * target-driven bilinear branches.
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_FastKernels_nativeSpanLumaBlit(
    JNIEnv *env, jobject, jshortArray luma_array, jint luma_stride, jobject luma_buf,
    jint luma_buf_w, jint core_out_w, jint core_out_h, jint gx0, jint gy0,
    jdouble scale_x, jdouble scale_y,
    jint tx_start, jint tx_end, jint ty_start, jint ty_end, jboolean direct_scale) {
    if (luma_array == nullptr || luma_buf == nullptr) return JNI_FALSE;
    if (luma_buf_w <= 0 || core_out_w <= 0 || core_out_h <= 0) return JNI_FALSE;
    if (luma_stride < core_out_w + 2) return JNI_FALSE;
    if (env->GetArrayLength(luma_array) <
        static_cast<int64_t>(luma_stride) * (core_out_h + 2)) {
        return JNI_FALSE;
    }
    const jlong buf_cap = env->GetDirectBufferCapacity(luma_buf);
    if (buf_cap <= 0) return JNI_FALSE;
    jshort *dst = static_cast<jshort *>(env->GetDirectBufferAddress(luma_buf));
    if (dst == nullptr) return JNI_FALSE;

    ShortElements luma(env, luma_array);
    if (!luma.ok()) return JNI_FALSE;
    const jshort *src = luma.data();
    const int stride = static_cast<int>(luma_stride);

    if (direct_scale != JNI_FALSE) {
        if (gx0 < 0 || gy0 < 0 ||
            static_cast<int64_t>(gx0) + core_out_w > luma_buf_w ||
            static_cast<int64_t>(gy0) + core_out_h > buf_cap / luma_buf_w) {
            return JNI_FALSE;
        }
        for (int yy = gy0; yy < gy0 + core_out_h; ++yy) {
            const size_t src_row = static_cast<size_t>(yy - gy0 + 1) * static_cast<size_t>(stride);
            jshort *out_row = dst + static_cast<size_t>(yy) * static_cast<size_t>(luma_buf_w) +
                              static_cast<size_t>(gx0);
            for (int xx = 0; xx < core_out_w; ++xx) {
                out_row[xx] = src[src_row + static_cast<size_t>(xx) + 1];
            }
        }
        return JNI_TRUE;
    }

    if (!(scale_x > 0.0) || !(scale_y > 0.0)) return JNI_FALSE;
    if (tx_start < 0 || tx_end < tx_start || tx_end > luma_buf_w ||
        ty_start < 0 || ty_end < ty_start ||
        static_cast<int64_t>(ty_end) * luma_buf_w > buf_cap) {
        return JNI_FALSE;
    }

    const float max_y = static_cast<float>(core_out_h + 1);
    const float max_x = static_cast<float>(core_out_w + 1);
    for (int yy = ty_start; yy < ty_end; ++yy) {
        float sy = static_cast<float>(
            (static_cast<double>(yy) + 0.5) / scale_y - 0.5 - static_cast<double>(gy0) + 1.0);
        if (sy < 0.0f) sy = 0.0f;
        else if (sy > max_y) sy = max_y;
        int y0 = static_cast<int>(std::floor(static_cast<double>(sy)));
        if (y0 < 0) y0 = 0;
        else if (y0 > core_out_h + 1) y0 = core_out_h + 1;
        int y1 = y0 + 1;
        if (y1 > core_out_h + 1) y1 = core_out_h + 1;
        const float fy = sy - static_cast<float>(y0);
        const size_t ly0 = static_cast<size_t>(y0) * static_cast<size_t>(stride);
        const size_t ly1 = static_cast<size_t>(y1) * static_cast<size_t>(stride);
        jshort *out_row = dst + static_cast<size_t>(yy) * static_cast<size_t>(luma_buf_w);
        for (int xx = tx_start; xx < tx_end; ++xx) {
            float sx = static_cast<float>(
                (static_cast<double>(xx) + 0.5) / scale_x - 0.5 - static_cast<double>(gx0) + 1.0);
            if (sx < 0.0f) sx = 0.0f;
            else if (sx > max_x) sx = max_x;
            int x0 = static_cast<int>(std::floor(static_cast<double>(sx)));
            if (x0 < 0) x0 = 0;
            else if (x0 > core_out_w + 1) x0 = core_out_w + 1;
            int x1 = x0 + 1;
            if (x1 > core_out_w + 1) x1 = core_out_w + 1;
            const float fx = sx - static_cast<float>(x0);
            const int v00 = src[ly0 + x0] & 0xFFFF;
            const int v10 = src[ly0 + x1] & 0xFFFF;
            const int v01 = src[ly1 + x0] & 0xFFFF;
            const int v11 = src[ly1 + x1] & 0xFFFF;
            const float top = static_cast<float>(v00) + static_cast<float>(v10 - v00) * fx;
            const float bot = static_cast<float>(v01) + static_cast<float>(v11 - v01) * fx;
            const float vf = top + (bot - top) * fy + 0.5f;
            int v = static_cast<int>(vf);
            if (v < 0) v = 0;
            else if (v > 65535) v = 65535;
            out_row[xx] = static_cast<jshort>(v);
        }
    }
    return JNI_TRUE;
}
