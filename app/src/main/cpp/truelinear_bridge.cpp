// SPDX-License-Identifier: MIT
// JNI bridge for the TrueLinearDNG reconstruction core (truelinear/).
//
// Decoding stays in CXO's existing profiled-DNG paths (apple_proraw_bridge /
// indigo_dng_bridge) and produces the headerless RGB16LE cache; this bridge
// converts that cache to the core's linear Display P3 half-float workspace,
// runs the 12-tap scene-linear reconstruction (+ optional optics / Day-7
// highlight shoulder / 3D LUT) and streams the result back into the same
// RGB16LE cache domain at 24 MP or 48 MP. All geometry stays in sensor order;
// the caller carries the orientation tag unchanged.
#include "pipeline.hpp"
#include "vk_backend.hpp"

#include <dng_color_space.h>
#include <dng_matrix.h>

#include <jni.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

namespace {

std::string jString(JNIEnv *env, jstring value) {
    if (!value) return {};
    const char *utf = env->GetStringUTFChars(value, nullptr);
    if (!utf) return {};
    std::string out(utf);
    env->ReleaseStringUTFChars(value, utf);
    return out;
}

void throwJava(JNIEnv *env, const char *cls, const std::string &message) {
    if (env->ExceptionCheck()) return;
    jclass clazz = env->FindClass(cls);
    if (clazz) env->ThrowNew(clazz, message.c_str());
}

struct Mat3 {
    double m[3][3];
};

Mat3 multiply(const dng_matrix &a, const dng_matrix &b) {
    Mat3 out{};
    for (uint32_t r = 0; r < 3; ++r) {
        for (uint32_t c = 0; c < 3; ++c) {
            double sum = 0;
            for (uint32_t k = 0; k < 3; ++k) sum += a[r][k] * b[k][c];
            out.m[r][c] = sum;
        }
    }
    return out;
}

Mat3 toP3Matrix(bool proPhoto) {
    const dng_color_space &p3 = dng_space_LinearP3::Get();
    const dng_color_space &src = proPhoto ? dng_space_ProPhoto_Linear::Get()
                                          : dng_space_sRGB_Linear::Get();
    return multiply(p3.MatrixFromPCS(), src.MatrixToPCS());
}

Mat3 fromP3Matrix(bool proPhoto) {
    const dng_color_space &p3 = dng_space_LinearP3::Get();
    const dng_color_space &dst = proPhoto ? dng_space_ProPhoto_Linear::Get()
                                          : dng_space_sRGB_Linear::Get();
    return multiply(dst.MatrixFromPCS(), p3.MatrixToPCS());
}

p3::RGB transform(const Mat3 &m, p3::RGB v) {
    return {
        static_cast<float>(m.m[0][0] * v.r + m.m[0][1] * v.g + m.m[0][2] * v.b),
        static_cast<float>(m.m[1][0] * v.r + m.m[1][1] * v.g + m.m[1][2] * v.b),
        static_cast<float>(m.m[2][0] * v.r + m.m[2][1] * v.g + m.m[2][2] * v.b),
    };
}

// Matches encodeIndigoLinearU16() in RawSrgb16Photo.kt.
float srgbEncode(float linear) {
    const float x = std::clamp(linear, 0.f, 1.f);
    return x <= 0.0031308f
        ? 12.92f * x
        : 1.055f * std::pow(x, 1.f / 2.4f) - 0.055f;
}

// Inverse of the transfer curve inside encodeIndigoLinearU16().
float srgbDecode(float encoded) {
    const float x = std::clamp(encoded, 0.f, 1.f);
    return x <= 0.04045f ? x / 12.92f : std::pow((x + 0.055f) / 1.055f, 2.4f);
}

constexpr int kStageGraded = 1;
constexpr int kBackendVulkan = 1;
constexpr int kBackendCpu = 2;

struct FileCloser {
    FILE *f = nullptr;
    ~FileCloser() {
        if (f) std::fclose(f);
    }
};

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NativeRawBridge_trueLinearVulkanAvailable(JNIEnv *, jobject) {
    return tl::vulkanAvailable() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_cxo_filmpack_app_NativeRawBridge_trueLinearVulkanDevice(JNIEnv *env, jobject) {
    const std::string name = tl::vulkanDeviceName();
    return env->NewStringUTF(name.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_cxo_filmpack_app_NativeRawBridge_trueLinearRender(
        JNIEnv *env, jobject,
        jstring inputPath, jint width, jint height, jstring domain,
        jstring outputPath, jint mp, jint stageCode,
        jfloat diffusion, jfloat glow, jfloat halation, jboolean mild,
        jstring cubePath, jboolean encodedSrgbLut, jint backendCode,
        jobject probe) {
    std::string outPath;
    bool wroteOutput = false;
    try {
        const std::string inPath = jString(env, inputPath);
        outPath = jString(env, outputPath);
        const std::string dom = jString(env, domain);
        if (inPath.empty() || outPath.empty() || inPath == outPath) {
            throw std::runtime_error("Invalid TrueLinear cache paths");
        }
        if (dom != "prophoto_linear_q15" && dom != "indigo_linear_srgb") {
            throw std::runtime_error("Unsupported TrueLinear input domain");
        }
        if (width <= 0 || height <= 0 || width > 16000 || height > 16000) {
            throw std::runtime_error("Unsupported TrueLinear input dimensions");
        }
        const bool proPhoto = dom == "prophoto_linear_q15";
        const uint64_t expected = uint64_t(width) * uint64_t(height) * 6u;
        FILE *in = std::fopen(inPath.c_str(), "rb");
        if (!in) throw std::runtime_error("Cannot open decoded RGB16 cache");
        FileCloser inCloser{in};
        if (std::fseek(in, 0, SEEK_END) != 0) throw std::runtime_error("Cannot seek decoded cache");
        const long length = std::ftell(in);
        if (length < 0 || uint64_t(length) != expected) {
            throw std::runtime_error("Decoded RGB16 cache size mismatch");
        }
        std::rewind(in);

        jmethodID cancelledMethod = nullptr;
        if (probe) {
            const jclass probeClass = env->GetObjectClass(probe);
            if (probeClass) cancelledMethod = env->GetMethodID(probeClass, "isCancelled", "()Z");
            if (env->ExceptionCheck()) return nullptr;
        }
        const auto cancelled = [env, probe, cancelledMethod]() -> bool {
            if (!probe || !cancelledMethod) return false;
            const jboolean value = env->CallBooleanMethod(probe, cancelledMethod);
            if (env->ExceptionCheck()) return true;
            return value == JNI_TRUE;
        };

        const Mat3 toP3 = toP3Matrix(proPhoto);
        tl::Image image({width, height});
        std::vector<uint16_t> row(size_t(width) * 3);
        for (int y = 0; y < height; ++y) {
            if (std::fread(row.data(), 2, row.size(), in) != row.size()) {
                throw std::runtime_error("Truncated decoded RGB16 cache");
            }
            for (int x = 0; x < width; ++x) {
                p3::RGB src;
                if (proPhoto) {
                    src = {row[size_t(x) * 3] / 32767.f,
                           row[size_t(x) * 3 + 1] / 32767.f,
                           row[size_t(x) * 3 + 2] / 32767.f};
                } else {
                    src = {srgbDecode(row[size_t(x) * 3] / 65535.f),
                           srgbDecode(row[size_t(x) * 3 + 1] / 65535.f),
                           srgbDecode(row[size_t(x) * 3 + 2] / 65535.f)};
                }
                image.pixel(x, y) = tl::pack(transform(toP3, src));
            }
        }
        inCloser.f = nullptr;
        std::fclose(in);

        tl::Source source;
        source.image = std::move(image);
        source.orientation = 1;  // Sensor-order cache; orientation preserved by the caller.

        tl::Settings settings;
        settings.mp = mp;
        settings.mild = mild == JNI_TRUE;
        settings.diffusion = diffusion;
        settings.glow = glow;
        settings.halation = halation;
        settings.workers = 4;
        settings.backend = backendCode == kBackendVulkan ? tl::Backend::Vulkan
                         : backendCode == kBackendCpu ? tl::Backend::Cpu
                                                      : tl::Backend::Auto;
        settings.validate();

        tl::Look look;
        const std::string cube = jString(env, cubePath);
        if (!cube.empty()) look = tl::Look(cube, encodedSrgbLut == JNI_TRUE);

        tl::Progress progress;
        if (probe) {
            progress = [&cancelled](int) { return !cancelled(); };
        }
        const tl::Stage stage = stageCode == kStageGraded ? tl::Stage::Graded : tl::Stage::Scene;

        const auto started = std::chrono::steady_clock::now();
        tl::Pipeline pipe(source, look, settings, progress);
        const tl::Size outSize = pipe.sensorSize();

        FILE *out = std::fopen(outPath.c_str(), "wb");
        if (!out) throw std::runtime_error("Cannot create TrueLinear output cache");
        bool closed = false;
        try {
            wroteOutput = true;
            const Mat3 fromP3 = fromP3Matrix(proPhoto);
            std::vector<uint16_t> orow(size_t(outSize.w) * 3);
            pipe.bands(stage, false, [&](int, const tl::Half4 *rows, int count) {
                for (int r = 0; r < count; ++r) {
                    const tl::Half4 *line = rows + size_t(r) * outSize.w;
                    for (int x = 0; x < outSize.w; ++x) {
                        const p3::RGB v = transform(fromP3, tl::unpack(line[x]));
                        if (proPhoto) {
                            const float c[3] = {v.r, v.g, v.b};
                            for (int k = 0; k < 3; ++k) {
                                const float q = std::nearbyint(
                                    std::clamp(c[k], 0.f, 1.f) * 32767.f);
                                orow[size_t(x) * 3 + k] =
                                    static_cast<uint16_t>(std::clamp(q, 0.f, 32767.f));
                            }
                        } else {
                            const float c[3] = {v.r, v.g, v.b};
                            for (int k = 0; k < 3; ++k) {
                                const double e = std::round(
                                    double(srgbEncode(c[k])) * 65535.0);
                                orow[size_t(x) * 3 + k] =
                                    static_cast<uint16_t>(std::clamp(e, 0.0, 65535.0));
                            }
                        }
                    }
                    if (std::fwrite(orow.data(), 2, orow.size(), out) != orow.size()) {
                        throw std::runtime_error("TrueLinear output write failed");
                    }
                }
            }, progress);
            if (std::fclose(out) != 0) throw std::runtime_error("TrueLinear output close failed");
            closed = true;
        } catch (...) {
            if (!closed) std::fclose(out);
            throw;
        }
        const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - started).count();
        const char *backend = pipe.activeBackend() == tl::Backend::Vulkan ? "vulkan" : "cpu";
        char json[160];
        std::snprintf(json, sizeof(json),
                      "{\"width\":%d,\"height\":%d,\"backend\":\"%s\",\"ms\":%lld}",
                      outSize.w, outSize.h, backend, static_cast<long long>(elapsed));
        wroteOutput = false;
        return env->NewStringUTF(json);
    } catch (const tl::Cancelled &) {
        if (wroteOutput && !outPath.empty()) std::remove(outPath.c_str());
        throwJava(env, "java/lang/IllegalStateException", "TrueLinear render cancelled");
        return nullptr;
    } catch (const std::bad_alloc &) {
        if (wroteOutput && !outPath.empty()) std::remove(outPath.c_str());
        throwJava(env, "java/lang/OutOfMemoryError", "TrueLinear render out of memory");
        return nullptr;
    } catch (const std::exception &e) {
        if (wroteOutput && !outPath.empty()) std::remove(outPath.c_str());
        throwJava(env, "java/lang/RuntimeException", e.what());
        return nullptr;
    }
}
