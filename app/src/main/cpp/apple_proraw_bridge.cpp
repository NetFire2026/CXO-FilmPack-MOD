#include <jni.h>
#include <libraw/libraw.h>
#include "dng_abort_sniffer.h"
#include "dng_area_task.h"
#include "dng_auto_ptr.h"
#include "dng_exceptions.h"
#include "dng_file_stream.h"
#include "dng_host.h"
#include "dng_ifd.h"
#include "dng_image.h"
#include "dng_info.h"
#include "dng_negative.h"
#include "dng_pixel_buffer.h"
#include "dng_big_table.h"
#include "dng_bottlenecks.h"
#include "dng_camera_profile.h"
#include "dng_color_space.h"
#include "dng_color_spec.h"
#include "dng_gain_map.h"
#include "dng_reference.h"
#include "dng_render.h"
#include "dng_temperature.h"
#include "dng_tone_curve.h"
#include "dng_shared.h"
#include "dng_tag_types.h"
#include "dng_tag_values.h"
#include "indigo_render.h"
#include "raw_limits.h"
#include "json_utf8.h"
#include "row_parallel.h"
#if defined(__aarch64__)
#include <arm_neon.h>
#endif
#include <cstdio>
#include <cctype>
#include <algorithm>
#include <cmath>
#include <sstream>
#include <iomanip>
#include <cstdint>
#include <chrono>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>
#include <thread>
#include <mutex>
#include <exception>
#include <unistd.h>
#if defined(__ANDROID__)
#include <sys/system_properties.h>
#endif

namespace {
std::string path(JNIEnv *env, jstring value) {
    if (!value) throw std::runtime_error("RAW path is null");
    const char *p = env->GetStringUTFChars(value, nullptr);
    if (!p) throw std::runtime_error("Cannot read RAW path");
    std::string result(p); env->ReleaseStringUTFChars(value, p); return result;
}
std::string json(const char *value) {
    // Shared escaping + UTF-8 sanitising (A-1); see json_utf8.h.
    return cxo_json::escape(value);
}
// Depth of nested threaded-host worker scopes on this thread. Declared before
// Cancellation because Sniff consults it; defined beside the threaded host so
// the JNI-visibility rule lives beside its only consumer.
thread_local int tlsSdkWorkerDepth = 0;

class Cancellation final : public dng_abort_sniffer {
    JNIEnv *env;
    jobject probe;
    jmethodID method;
public:
    Cancellation(JNIEnv *e, jobject p) : env(e), probe(p) {
        method = env->GetMethodID(env->GetObjectClass(probe), "isCancelled", "()Z");
        if (!method) throw std::runtime_error("RAW cancellation callback unavailable");
    }
    bool cancelled() {
        return env->ExceptionCheck() || env->CallBooleanMethod(probe, method) || env->ExceptionCheck();
    }
    void Sniff() override {
        // JNI is per-thread: the threaded host's std::thread workers run SDK
        // area code that sniffs from non-JNI threads, where env would be
        // undefined. Workers skip the check; the next stage-boundary Sniff on
        // the JNI thread still observes cancellation.
        if (tlsSdkWorkerDepth > 0) return;
        if (cancelled()) ThrowUserCanceled();
    }
};

// The default dng_host runs every area task inline on the calling (JNI)
// thread, which caps libjxl and all Stage2/3 area work at one core — the
// dominant cost of a 60MP JXL DNG decode. This host partitions each area task
// across std::threads. Partitions are always whole tiles anchored at the area
// origin (rows preferred, columns when the task is tile-thin), which keeps
// RepeatingTile alignment for filter tasks and gives the range-parallel task
// (dng_jxl's runner) exactly one 16px column per thread — its Process derives
// the work range from tile.l, so arbitrary strips would repeat work N times.
// M13: differential verification switch. `debug.cxo.prorawthreads=0` runs the
// ProRAW decode with a plain single-thread dng_host instead of this class, so
// the same file can be decoded both ways and the RGB16 caches compared
// byte-for-byte. Unset or any other value keeps the production threaded host.
// The property is read once at host construction (not per task).
bool prorawThreadedHostEnabled() {
#if defined(__ANDROID__)
    char value[32] = {0};
    if (__system_property_get("debug.cxo.prorawthreads", value) > 0)
        return std::strcmp(value, "0") != 0 && std::strcmp(value, "off") != 0;
#endif
    return true;
}

// P10-3: differential verification switch for the parallel RGB16 cache
// writer. `debug.cxo.prorawwrite=0` (or "off") runs the ProRAW and Indigo
// writers with the original serial per-row loop, so the same file can be
// decoded both ways and the caches compared byte-for-byte. Unset or any
// other value keeps the parallel writer.
bool prorawParallelWriteEnabled() {
#if defined(__ANDROID__)
    char value[32] = {0};
    if (__system_property_get("debug.cxo.prorawwrite", value) > 0)
        return std::strcmp(value, "0") != 0 && std::strcmp(value, "off") != 0;
#endif
    return true;
}

class CxoThreadedHost final : public dng_host {
    const uint32 fThreads;
    const bool fParallel = prorawThreadedHostEnabled();
public:
    explicit CxoThreadedHost(dng_abort_sniffer *sniffer)
        : dng_host(nullptr, sniffer)
        , fThreads([] {
              const uint32 cores = std::thread::hardware_concurrency();
              return cores ? std::min<uint32>(cores, 8u) : 4u;
          } ()) {}

    uint32 PerformAreaTaskThreads () override {
        return fParallel ? fThreads : 1u;
    }

    void PerformAreaTask (dng_area_task &task,
                          const dng_rect &area,
                          dng_area_task_progress *progress) override {

        // M13 reference: the plain dng_host runs the task inline on the
        // calling thread; any bypass must never spawn workers.
        if (!fParallel) {
            dng_area_task::Perform (task, area, &Allocator (), Sniffer (), progress);
            return;
        }
        const uint32 threads = std::min<uint32> (task.MaxThreads (), fThreads);

        if (threads <= 1) {
            dng_area_task::Perform (task, area, &Allocator (), Sniffer (), progress);
            return;
        }

        const dng_point tileSize (task.FindTileSize (area));
        const int32 tileW = std::max<int32> (tileSize.h, 1);
        const int32 tileH = std::max<int32> (tileSize.v, 1);
        const int32 cols = (area.r - area.l + tileW - 1) / tileW;
        const int32 rows = (area.b - area.t + tileH - 1) / tileH;
        const bool byRows = (uint32) rows >= threads;

        const uint32 used = std::min<uint32> (threads, (uint32) (byRows ? rows : cols));

        task.Start (used, area, tileSize, &Allocator (), Sniffer ());

        try {
            std::vector<std::thread> workers;
            std::mutex failureMutex;
            std::exception_ptr failure;

            const int32 span = (int32) ((byRows ? rows : cols) + used - 1) / (int32) used;

            for (uint32 i = 0; i < used; ++i) {
                const int32 first = (int32) i * span;
                if (first >= (byRows ? rows : cols)) break;
                const int32 last = (i + 1 == used)
                    ? (byRows ? rows : cols)
                    : std::min (first + span, byRows ? rows : cols);
                const dng_rect part = byRows
                    ? dng_rect (area.t + first * tileH, area.l,
                                area.t + last * tileH, area.r)
                    : dng_rect (area.t, area.l + first * tileW,
                                area.b, area.l + last * tileW);
                workers.emplace_back ([this, &task, part, &tileSize, i,
                                       &failure, &failureMutex] {
                    struct Scope { int &d; Scope (int &d) : d (d) { ++d; }
                                   ~Scope () { --d; } } scope (tlsSdkWorkerDepth);
                    try {
                        task.ProcessOnThread (i, part, tileSize, Sniffer (), nullptr);
                    } catch (...) {
                        std::lock_guard<std::mutex> lock (failureMutex);
                        if (!failure) failure = std::current_exception ();
                    }
                });
            }

            for (auto &w : workers) w.join ();

            if (failure) std::rethrow_exception (failure);

        } catch (...) {
            task.Finish (used);
            throw;
        }

        task.Finish (used);
    }
};
int progress(void *context, enum LibRaw_progress, int, int) {
    return static_cast<Cancellation *>(context)->cancelled() ? 1 : 0;
}
// Message PhotoProcessor.isUnusableRaw matches on; it also carries the ceiling
// of this build, which differs between 32-bit and LP64.
void dimensions(uint32_t width, uint32_t height) {
    if (!width || !height || uint64_t(width) * height > cxo_raw::kMaxFramePixels)
        throw std::runtime_error("Apple ProRAW exceeds the " + std::to_string(cxo_raw::kMaxFramePixels / 1'000'000) + "MP limit");
}
dng_temperature filmTemperature(const dng_negative &negative,
        const dng_camera_profile &profile, const dng_camera_profile_info &raw,
        const dng_xy_coord &adobeWhite) {
    if (!negative.HasCameraNeutral()) return dng_temperature(adobeWhite);
    if (raw.fColorMatrix1.Rows() != 3 || raw.fColorMatrix1.Cols() != 3)
        throw std::runtime_error("Apple ProRAW original color matrix unavailable");
    if (raw.fColorMatrix3.NotEmpty())
        throw std::runtime_error("Triple-illuminant Apple ProRAW profiles are not supported yet");
    dng_matrix analog(3, 3), calibration1, calibration2;
    calibration1.SetIdentity(3); calibration2.SetIdentity(3);
    for (int c = 0; c < 3; ++c) analog[c][c] = negative.AnalogBalance(c);
    if (negative.CameraCalibrationSignature() == profile.ProfileCalibrationSignature()) {
        if (negative.CameraCalibration1().Rows() == 3 && negative.CameraCalibration1().Cols() == 3)
            calibration1 = negative.CameraCalibration1();
        if (negative.CameraCalibration2().Rows() == 3 && negative.CameraCalibration2().Cols() == 3)
            calibration2 = negative.CameraCalibration2();
    }
    dng_matrix matrix1 = analog * calibration1 * raw.fColorMatrix1;
    dng_matrix matrix2 = matrix1;
    double temperature1 = profile.CalibrationTemperature1();
    double temperature2 = profile.CalibrationTemperature2();
    const bool dual = raw.fColorMatrix2.Rows() == 3 && raw.fColorMatrix2.Cols() == 3 &&
        temperature1 > 0.0 && temperature2 > 0.0 && temperature1 != temperature2;
    if (dual) {
        matrix2 = analog * calibration2 * raw.fColorMatrix2;
        if (temperature1 > temperature2) {
            std::swap(temperature1, temperature2);
            std::swap(matrix1, matrix2);
        }
    }
    // Film calibration uses the original EXIF matrices, while AdobeColorPart1
    // uses the SDK-normalized camera profile. Keep their white points separate.
    dng_xy_coord last = D50_xy_coord();
    for (int pass = 0; pass < 30; ++pass) {
        const double t = dng_temperature(last).Temperature();
        const double g = !dual || t <= temperature1 ? 1.0 : t >= temperature2 ? 0.0 :
            (1.0 / t - 1.0 / temperature2) / (1.0 / temperature1 - 1.0 / temperature2);
        const auto matrix = g * matrix1 + (1.0 - g) * matrix2;
        auto next = XYZtoXY(Invert(matrix) * negative.CameraNeutral());
        if (std::abs(next.x - last.x) + std::abs(next.y - last.y) < 1e-7) {
            last = next; break;
        }
        if (pass == 29) { next.x = (next.x + last.x) * 0.5; next.y = (next.y + last.y) * 0.5; }
        last = next;
    }
    return dng_temperature(last);
}

// P10-3: Q15 quantization shared by the scalar and NEON row kernels. The
// scalar chain is three std::fma calls in k order, then
// nearbyint(clamp(value * baselineScale * 32767)). The NEON kernel must
// reproduce that chain and rounding bit for bit; see prorawTransformRow.
inline uint16_t q15Quantize(float value) {
    return static_cast<uint16_t>(std::nearbyint(std::clamp(value, 0.0f, 32767.0f)));
}

// One row of interleaved RGB floats -> interleaved RGB16 Q15. Scalar fallback
// and the arm64 NEON fast path agree bit for bit (NEON vfmaq_f32 is a fused
// multiply-add, the same operation as std::fma; vcvtnq_s32_f32 is FCVTNS,
// ties-to-even, matching nearbyint in the default FP rounding mode, and the
// clamp is applied before the conversion). Only arm64 takes the vector path;
// armeabi-v7a, x86 and x86_64 keep the scalar chain.
void prorawTransformRow(const float *src, uint16_t *dst, int width,
                        const float matrix[3][3], float baselineScale) {
#if defined(__aarch64__)
    const float32x4_t low = vdupq_n_f32(0.0f);
    const float32x4_t high = vdupq_n_f32(32767.0f);
    const float32x4_t bs = vdupq_n_f32(baselineScale);
    const float32x4_t q = vdupq_n_f32(32767.0f);
    const float32x4_t m00 = vdupq_n_f32(matrix[0][0]);
    const float32x4_t m01 = vdupq_n_f32(matrix[0][1]);
    const float32x4_t m02 = vdupq_n_f32(matrix[0][2]);
    const float32x4_t m10 = vdupq_n_f32(matrix[1][0]);
    const float32x4_t m11 = vdupq_n_f32(matrix[1][1]);
    const float32x4_t m12 = vdupq_n_f32(matrix[1][2]);
    const float32x4_t m20 = vdupq_n_f32(matrix[2][0]);
    const float32x4_t m21 = vdupq_n_f32(matrix[2][1]);
    const float32x4_t m22 = vdupq_n_f32(matrix[2][2]);
    int x = 0;
    for (; x + 4 <= width; x += 4) {
        const float32x4x3_t rgb = vld3q_f32(src + size_t(x) * 3);
        // Same operation order as the scalar chain: the first product is a
        // plain rounded multiply (fma(v0,m0,0) == v0*m0), then each remaining
        // k is folded in with one fused multiply-add.
        const float32x4_t r = vfmaq_f32(vfmaq_f32(vmulq_f32(rgb.val[0], m00), rgb.val[1], m01),
                                        rgb.val[2], m02);
        const float32x4_t g = vfmaq_f32(vfmaq_f32(vmulq_f32(rgb.val[0], m10), rgb.val[1], m11),
                                        rgb.val[2], m12);
        const float32x4_t b = vfmaq_f32(vfmaq_f32(vmulq_f32(rgb.val[0], m20), rgb.val[1], m21),
                                        rgb.val[2], m22);
        // The scalar chain multiplies by baselineScale first and then by
        // 32767; folding the two scales changes rounding, so keep two steps.
        const float32x4_t scaled0 = vminq_f32(vmaxq_f32(vmulq_f32(vmulq_f32(r, bs), q), low), high);
        const float32x4_t scaled1 = vminq_f32(vmaxq_f32(vmulq_f32(vmulq_f32(g, bs), q), low), high);
        const float32x4_t scaled2 = vminq_f32(vmaxq_f32(vmulq_f32(vmulq_f32(b, bs), q), low), high);
        const uint16x4_t u0 = vqmovun_s32(vcvtnq_s32_f32(scaled0));
        const uint16x4_t u1 = vqmovun_s32(vcvtnq_s32_f32(scaled1));
        const uint16x4_t u2 = vqmovun_s32(vcvtnq_s32_f32(scaled2));
        const uint16x4x3_t packed = {{ u0, u1, u2 }};
        // 4 lanes per channel = 12 uint16 values: store each channel's four
        // samples at stride 3 (r0 g0 b0 r1 g1 b1 ...), which is exactly the
        // interleaved layout the scalar loop writes.
        vst3_lane_u16(dst + size_t(x) * 3, packed, 0);
        vst3_lane_u16(dst + size_t(x) * 3 + 3, packed, 1);
        vst3_lane_u16(dst + size_t(x) * 3 + 6, packed, 2);
        vst3_lane_u16(dst + size_t(x) * 3 + 9, packed, 3);
    }
    for (; x < width; ++x) {
        for (int c = 0; c < 3; ++c) {
            float value = 0.0f;
            for (int k = 0; k < 3; ++k)
                value = std::fma(src[size_t(x) * 3 + k], matrix[c][k], value);
            dst[size_t(x) * 3 + c] = q15Quantize(value * baselineScale * 32767.0f);
        }
    }
#else
    for (int x = 0; x < width; ++x) {
        for (int c = 0; c < 3; ++c) {
            float value = 0.0f;
            for (int k = 0; k < 3; ++k)
                value = std::fma(src[size_t(x) * 3 + k], matrix[c][k], value);
            dst[size_t(x) * 3 + c] = q15Quantize(value * baselineScale * 32767.0f);
        }
    }
#endif
}
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_cxo_filmpack_app_NativeRawBridge_decodeAppleProRaw(
        JNIEnv *env, jobject, jstring input, jstring output, jobject probe) {
    std::string out;
    bool ownsOutput = false;
    try {
        const auto in = path(env, input); out = path(env, output);
        if (in == out) throw std::runtime_error("RAW cache must not overwrite source");
        const auto perfStart = std::chrono::steady_clock::now();
        Cancellation cancellation(env, probe); cancellation.Sniff();
        // Metadata-only admission: never decode non-Apple/Bayer inputs here.
        // LibRaw identifies TIFF/DNG safely regardless of filename or byte order.
        std::string model;
        {
            LibRaw metadata;
            metadata.set_progress_handler(progress, &cancellation);
            const int status = metadata.open_file(in.c_str());
            cancellation.Sniff();
            if (status != LIBRAW_SUCCESS) return nullptr;
            const auto &id = metadata.imgdata.idata;
            if (!id.dng_version || std::string(id.make) != "Apple" || id.filters || id.colors != 3)
                return nullptr;
            model = id.model;
        }
        CxoThreadedHost host(&cancellation);
        dng_file_stream stream(in.c_str()); stream.SetSniffer(&cancellation);
        dng_info info; info.Parse(host, stream); info.PostParse(host);
        if (!info.IsValidDNG() || info.fMainIndex < 0) return nullptr;
        const auto &ifd = *info.fIFD.at(static_cast<size_t>(info.fMainIndex));
        if (ifd.fPhotometricInterpretation != piLinearRaw || ifd.fSamplesPerPixel != 3) return nullptr;
        dimensions(ifd.fImageWidth, ifd.fImageLength);
        // JPEG XL ProRAW is decoded by the vendored libjxl through dng_jxl.cpp.
        AutoPtr<dng_negative> negative(host.Make_dng_negative());
        negative->Parse(host, stream, info); negative->PostParse(host, stream, info);
        cancellation.Sniff();
        negative->ReadStage1Image(host, stream, info);
        negative->BuildStage2Image(host); negative->BuildStage3Image(host);
        cancellation.Sniff();
        const auto perfStage = std::chrono::steady_clock::now();
        // Preserve the decoded linear image. The DxO ProRAW color stage, film
        // rendering and output CMM operate after this point; dng_render would
        // bake an additional profile tone curve and sRGB output transform.
        dng_camera_profile_id profileId;
        dng_camera_profile profile;
        if (!negative->GetProfileByID(profileId, profile))
            throw std::runtime_error("Apple ProRAW embedded color profile unavailable");
        if (profile.HasHueSatDeltas() || profile.HasLookTable())
            throw std::runtime_error("Apple ProRAW profile HueSat/Look tables are not supported yet");
        AutoPtr<dng_color_spec> spec(negative->MakeColorSpec(profileId));
        if (negative->HasCameraNeutral())
            spec->SetWhiteXY(spec->NeutralToXY(negative->CameraNeutral()));
        else if (negative->HasCameraWhiteXY())
            spec->SetWhiteXY(negative->CameraWhiteXY());
        else
            throw std::runtime_error("Apple ProRAW white point unavailable");
        const dng_temperature temperature(spec->WhiteXY());
        const dng_camera_profile_info *rawProfile = &info.fShared->fCameraProfile;
        for (const auto &parsed : info.fShared->fExtraCameraProfiles)
            if (std::string(parsed.fProfileName.Get()) == profile.Name().Get()) rawProfile = &parsed;
        const auto filmWhite = filmTemperature(*negative, profile, *rawProfile, spec->WhiteXY());
        // DxO's ProPhoto primaries retain seven decimal places. The SDK's
        // rounded/normalized color-space constants shift saturated colors.
        const dng_matrix_3by3 proPhotoToPCS(
            0.7976749, 0.1351917, 0.0313534,
            0.2880402, 0.7118741, 0.0000857,
            0.0,       0.0,       0.82521);
        const auto cameraToProPhoto = Invert(proPhotoToPCS) * spec->CameraToPCS();
        // dng_negative setters round exposure tags to hundredths. Preserve
        // their original rational precision, as the DxO frontend does.
        double profileExposureOffset = profile.BaselineExposureOffset().As_real64();
        const auto preserveProfileOffset = [&](const dng_camera_profile_info &parsed) {
            if (std::string(parsed.fProfileName.Get()) == profile.Name().Get() &&
                parsed.fBaselineExposureOffset.IsValid())
                profileExposureOffset = parsed.fBaselineExposureOffset.As_real64();
        };
        preserveProfileOffset(info.fShared->fCameraProfile);
        for (const auto &parsed : info.fShared->fExtraCameraProfiles)
            preserveProfileOffset(parsed);
        const double baselineExposure = (info.fShared->fBaselineExposure.IsValid()
            ? info.fShared->fBaselineExposure.As_real64() : negative->BaselineExposure())
            + profileExposureOffset;
        const float baselineScale = static_cast<float>(std::exp2(baselineExposure));
        const dng_image *image = negative->Stage3Image();
        if (!image || image->Planes() != 3)
            throw std::runtime_error("Apple ProRAW linear stage unavailable");
        const auto bounds = image->Bounds();
        const int width = bounds.W(), height = bounds.H();
        dimensions(width, height);
        cancellation.Sniff();
        ownsOutput = true;
        using File = std::unique_ptr<FILE, int(*)(FILE *)>;
        File file(std::fopen(out.c_str(), "wb"), std::fclose);
        if (!file) throw std::runtime_error("Cannot create Apple ProRAW RGB16 cache");
        // P10-3: the per-row matrix + Q15 conversion is independent per row and
        // reads the immutable Stage3 image (dng_image::Get is a const tile
        // copy). Rows are processed in bounded chunks: workers fill the chunk
        // buffer with the same std::fma chain and std::nearbyint rounding as
        // the serial loop, and this thread writes each chunk in order, so the
        // RGB16 cache is byte-identical to the serial loop.
        // forRows parallelizes only when a call covers >= 64 rows, so chunks
        // are sized to that floor; each chunk spawns its workers, fills the
        // chunk buffer, and is then written in order by this thread.
        float matrix[3][3];
        for (int r = 0; r < 3; ++r) for (int c = 0; c < 3; ++c)
            matrix[r][c] = static_cast<float>(cameraToProPhoto[r][c]);
        const int chunkRows = 64;
        const bool parallelWrite = prorawParallelWriteEnabled();
        std::vector<float> linearChunk(size_t(chunkRows) * width * 3);
        std::vector<uint16_t> rowChunk(size_t(chunkRows) * width * 3);
        for (int top = 0; top < height; top += chunkRows) {
            cancellation.Sniff();
            const int rows = std::min(chunkRows, height - top);
            const auto processBand = [&](int begin, int end) {
                for (int i = begin; i < end; ++i) {
                    const int y = top + i;
                    dng_pixel_buffer buffer;
                    buffer.fArea = dng_rect(bounds.t + y, bounds.l, bounds.t + y + 1, bounds.r);
                    buffer.fPlane = 0; buffer.fPlanes = 3; buffer.fRowStep = width * 3;
                    buffer.fColStep = 3; buffer.fPlaneStep = 1; buffer.fPixelType = ttFloat;
                    buffer.fPixelSize = 4;
                    buffer.fData = linearChunk.data() + size_t(i) * width * 3;
                    image->Get(buffer);
                    const float *src = linearChunk.data() + size_t(i) * width * 3;
                    uint16_t *dst = rowChunk.data() + size_t(i) * width * 3;
                    // Quantize only after the working-space matrix and baseline
                    // exposure; an early Q15 clamp destroys negative-EV headroom.
                    prorawTransformRow(src, dst, width, matrix, baselineScale);
                }
            };
            if (parallelWrite) cxo_parallel::forRows(rows, processBand);
            else processBand(0, rows);
            // All Android ABIs supported by this project are little endian.
            const size_t count = size_t(rows) * width * 3;
            if (std::fwrite(rowChunk.data(), sizeof(uint16_t), count, file.get()) != count)
                throw std::runtime_error("Cannot write Apple ProRAW RGB16 cache");
        }
        if (std::fflush(file.get()) || std::ferror(file.get()))
            throw std::runtime_error("Cannot flush Apple ProRAW RGB16 cache");
        FILE *finished = file.release();
        if (std::fclose(finished)) throw std::runtime_error("Cannot close Apple ProRAW RGB16 cache");
        const auto perfWritten = std::chrono::steady_clock::now();
        cancellation.Sniff();
        std::ostringstream dngMetadata;
        dngMetadata << std::setprecision(17)
            << ",\"dngTemperature\":" << filmWhite.Temperature()
            << ",\"dngTint\":" << filmWhite.Tint()
            << ",\"dngAdobeTemperature\":" << temperature.Temperature()
            << ",\"dngAdobeTint\":" << temperature.Tint()
            << ",\"dngBaselineExposure\":" << baselineExposure
            << ",\"dngBaselineScale\":" << baselineScale
            << ",\"dngCameraToProPhoto\":[";
        for (int r = 0; r < 3; ++r) for (int c = 0; c < 3; ++c) {
            if (r || c) dngMetadata << ',';
            dngMetadata << matrix[r][c];
        }
        dngMetadata << "],\"dngProfileToneCurve\":[";
        bool firstPoint = true;
        for (const auto &point : profile.ToneCurve().fCoord) {
            if (!firstPoint) dngMetadata << ',';
            firstPoint = false;
            dngMetadata << point.h << ',' << point.v;
        }
        dngMetadata << "],\"dngProfileName\":\"" << json(profile.Name().Get()) << "\"";
        // perf breakdown: stage = LibRaw probe + DNG info/Stage1/2/3 full-frame build;
        // write = per-pixel matrix + Q15 + fwrite of the RGB16 cache. A layered
        // decoder can only remove `write`; `stage` is unavoidable for LinearRaw.
        const auto ms = [](std::chrono::steady_clock::time_point a,
                           std::chrono::steady_clock::time_point b) {
            return std::chrono::duration<double, std::milli>(b - a).count();
        };
        char perf[220];
        std::snprintf(perf, sizeof(perf),
            ",\"perfStageMs\":%.1f,\"perfWriteMs\":%.1f,\"perfTotalMs\":%.1f,\"perfHostThreads\":%u",
            ms(perfStart, perfStage), ms(perfStage, perfWritten), ms(perfStart, perfWritten),
            static_cast<unsigned>(host.PerformAreaTaskThreads()));
        const std::string metadata = "{\"width\":" + std::to_string(width) +
            ",\"height\":" + std::to_string(height) + ",\"orientation\":" +
            std::to_string(negative->Orientation().GetTIFF()) +
            ",\"rawBps\":16,\"colorDomain\":\"prophoto_linear_q15\",\"make\":\"Apple\",\"model\":\"" +
            json(model.c_str()) + "\",\"renderer\":\"Adobe DNG SDK 1.7.1\",\"embeddedProfile\":true" +
            perf + dngMetadata.str() + "}";
        jstring result = env->NewStringUTF(metadata.c_str());
        if (!result) throw std::runtime_error("Cannot create Apple ProRAW metadata");
        return result;
    } catch (const dng_exception &error) {
        if (ownsOutput) ::unlink(out.c_str());
        if (!env->ExceptionCheck()) {
            const bool cancelled = error.ErrorCode() == dng_error_user_canceled;
            env->ThrowNew(env->FindClass(cancelled ? "java/util/concurrent/CancellationException" : "java/io/IOException"),
                cancelled ? "Apple ProRAW processing cancelled" :
                ("Apple ProRAW embedded-profile rendering failed (DNG error " + std::to_string(error.ErrorCode()) + ")").c_str());
        }
    } catch (const std::exception &error) {
        if (ownsOutput) ::unlink(out.c_str());
        if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"), error.what());
    } catch (...) {
        if (ownsOutput) ::unlink(out.c_str());
        if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"), "Apple ProRAW processing failed");
    }
    return nullptr;
}

// ---------------------------------------------------------------------------
// Indigo / DNG 1.6/1.7 advanced-config route (RGBTables, ProfileGainTableMap2,
// semantic masks, ProfileToneCurve), per docs/indigo-dng-cpu-plan.md.
//
// Admits CFA Bayer (piCFA) and LinearRaw DNGs whose embedded profile carries
// masked RGBTables, a Bonsai profile name, or an EXIF Software (tag 305)
// naming Indigo. Everything else
// returns null so the caller falls back to the calibrated camera route.
// The row pipeline lives in indigo_render.h so the host verifier exercises
// the same code. Apple-specific DxO semantics (precise cameraToProPhoto
// matrix, filmWhite EXIF calibration) are deliberately not reused here.
// ---------------------------------------------------------------------------

// Deterministic fingerprint for cache invalidation (plan §5): FNV-1a over the
// profile features that define the rendered output.
namespace {
std::string indigoDigest(const std::string &material) {
    uint64_t hash = 1469598103934665603ull;
    for (const unsigned char c : material) {
        hash ^= c;
        hash *= 1099511628211ull;
    }
    char text[17];
    std::snprintf(text, sizeof(text), "%016llx", static_cast<unsigned long long>(hash));
    return text;
}

// Case-folded copy for the Software-tag admission check, matching the iOS
// reader's localizedCaseInsensitiveContains("Indigo") semantics.
std::string asciiLower(const char *text) {
    std::string out;
    if (!text) return out;
    out.reserve(std::strlen(text));
    for (const char c : std::string(text))
        out.push_back(static_cast<char>(std::tolower(static_cast<unsigned char>(c))));
    return out;
}
} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_dev_cxo_filmpack_app_NativeRawBridge_decodeIndigoDng(
        JNIEnv *env, jobject, jstring input, jstring output, jobject probe) {
    std::string out;
    bool ownsOutput = false;
    try {
        const auto in = path(env, input); out = path(env, output);
        if (in == out) throw std::runtime_error("RAW cache must not overwrite source");
        Cancellation cancellation(env, probe); cancellation.Sniff();
        // Metadata-only admission. Unlike decodeAppleProRaw this route is not
        // make-gated: Indigo files are identified by their advanced tags below.
        std::string make, model;
        bool librawOpened = false;
        bool librawDng = false;
        {
            // LibRaw is advisory here. It supplies the camera identity, but it
            // refuses whole classes of DNG that the DNG SDK reads without
            // complaint — lossy JPEG (Compression=34892) and JPEG XL are
            // exactly the files this route exists for, and LibRaw rejects them
            // at open_file(). Admission is decided by the SDK parse below.
            LibRaw metadata;
            metadata.set_progress_handler(progress, &cancellation);
            librawOpened = metadata.open_file(in.c_str()) == LIBRAW_SUCCESS;
            if (librawOpened) {
                librawDng = metadata.imgdata.idata.dng_version != 0;
                make = metadata.imgdata.idata.make;
                model = metadata.imgdata.idata.model;
            }
            cancellation.Sniff();
        }
        {
            // A TIFF/DNG header, so an ordinary JPEG or PNG never pays for an
            // SDK parse that can only fail.
            unsigned char magic[4] = {0, 0, 0, 0};
            FILE *file = std::fopen(in.c_str(), "rb");
            if (!file) return nullptr;
            const size_t got = std::fread(magic, 1, 4, file);
            std::fclose(file);
            const bool classicLE = magic[0] == 'I' && magic[1] == 'I' && magic[2] == 42 && magic[3] == 0;
            const bool classicBE = magic[0] == 'M' && magic[1] == 'M' && magic[2] == 0 && magic[3] == 42;
            const bool bigLE = magic[0] == 'I' && magic[1] == 'I' && magic[2] == 43 && magic[3] == 0;
            const bool bigBE = magic[0] == 'M' && magic[1] == 'M' && magic[2] == 0 && magic[3] == 43;
            if (got != 4 || !(classicLE || classicBE || bigLE || bigBE)) return nullptr;
        }
        // Single-threaded host on this route. CxoThreadedHost corrupts the
        // Indigo render of lossy-JPEG CFA files (on-device: uniform
        // overexposure; the host verifier renders correct output with the
        // plain host but crashes with the threaded one). The threaded host
        // stays only on the ProRAW route, whose 60MP JXL decode is what it
        // was built for.
        dng_host host(nullptr, &cancellation);
        dng_file_stream stream(in.c_str()); stream.SetSniffer(&cancellation);
        AutoPtr<dng_negative> negative(host.Make_dng_negative());
        dng_info info;
        dng_camera_profile_id profileId;
        dng_camera_profile profile;
        bool hasTables = false;
        std::string profileName;
        uint32_t sourceBits = 0;
        std::string lossyCodec;
        // Admission: any DNG SDK parse failure means "not an Indigo file" —
        // return null so the caller falls back to the calibrated camera route
        // (mirrors decodeAppleProRaw's null for non-Apple files). Ordinary
        // camera DNGs can throw anywhere in here; only cancellation stays
        // visible. Errors after admission become user-visible.
        try {
            info.Parse(host, stream); info.PostParse(host);
            if (!info.IsValidDNG() || info.fMainIndex < 0) return nullptr;
            // LibRaw refused the file (the usual case for lossy DNG): the DNG's
            // own UniqueCameraModel still names the camera.
            if (model.empty() && info.fShared.Get())
                model = info.fShared->fUniqueCameraModel.Get();
            const auto &ifd = *info.fIFD.at(static_cast<size_t>(info.fMainIndex));
            // Three admission shapes (plan §2): the real Indigo sample is CFA
            // Bayer; LinearRaw SDR files are accepted when the profile is
            // Indigo's; and — third shape — any three-channel LinearRaw whose
            // pixel stream LibRaw cannot develop (lossy JPEG, JPEG XL,
            // deflate). The DNG SDK reads all three, and the row pipeline now
            // applies the profile's HueSatMap/LookTable, so these files render
            // from their real pixels instead of an embedded preview.
            const bool cfa = ifd.fPhotometricInterpretation == piCFA &&
                ifd.fSamplesPerPixel == 1 && ifd.fNewSubFileType == 0;
            const bool linear = ifd.fPhotometricInterpretation == piLinearRaw &&
                ifd.fSamplesPerPixel == 3;
            const bool undecodableLinear = linear && ifd.fNewSubFileType == 0 &&
                (ifd.fCompression == ccLossyJPEG || ifd.fCompression == ccJXL ||
                 ifd.fCompression == ccDeflate);
            if (!cfa && !linear) return nullptr;
            // CFA Bayer mirrors the previous release: a file LibRaw opens goes
            // through the Indigo SDK render, one it refuses (e.g. lossy-JPEG
            // CFA) goes back to the generic/FlashRaw route — which renders
            // this class correctly, unlike the threaded-host Indigo path.
            // LinearRaw keeps the wider admission: lossy-JPEG/JXL/deflate
            // LinearRaw is exactly what LibRaw refuses and this route exists
            // for (plan §2, ACR batch).
            if (cfa && (!librawOpened || !librawDng))
                return nullptr;
            // EXIF Software (tag 305): must be read before negative->Parse,
            // which takes ownership of info.fExif and leaves it null.
            bool softwareIndigo = false;
            if (info.fExif.Get() && info.fExif->fSoftware.NotEmpty())
                softwareIndigo = asciiLower(info.fExif->fSoftware.Get())
                                     .find("indigo") != std::string::npos;
            negative->Parse(host, stream, info); negative->PostParse(host, stream, info);
            cancellation.Sniff();
            if (!negative->GetProfileByID(profileId, profile)) return nullptr;
            // Primary admission (host probe §6.1.1): masked RGBTables, any
            // Bonsai profile name (SDR and HDR variants alike), or an EXIF
            // Software (tag 305) naming Indigo — the same three signals the
            // iOS reader accepts. A bare ProfileGainTableMap is NOT
            // sufficient — ordinary camera DNGs carry one too.
            hasTables = profile.HasMaskedRGBTables() && !profile.MaskedRGBTables().IsNOP();
            profileName = profile.Name().Get();
            const bool indigoName = profileName.find("Bonsai") != std::string::npos;
            if (!hasTables && !indigoName && !softwareIndigo && !undecodableLinear)
                return nullptr;
            if (undecodableLinear) {
                sourceBits = ifd.fBitsPerSample[0];
                // Only a genuinely lossy stream earns the lossy badge; deflate
                // is bit-exact and reports nothing.
                if (ifd.fCompression == ccJXL) lossyCodec = "jxl";
                else if (ifd.fCompression == ccLossyJPEG) lossyCodec = "jpeg";
            }
        } catch (const dng_exception &error) {
            if (error.ErrorCode() == dng_error_user_canceled) throw;
            return nullptr;
        } catch (const std::exception &) {
            return nullptr;
        }
        {
            const auto &ifd = *info.fIFD.at(static_cast<size_t>(info.fMainIndex));
            if (!ifd.fImageWidth || !ifd.fImageLength ||
                uint64_t(ifd.fImageWidth) * ifd.fImageLength > cxo_raw::kMaxFramePixels)
                throw std::runtime_error("Indigo DNG exceeds the " +
                    std::to_string(cxo_raw::kMaxFramePixels / 1'000'000) + "MP limit");
        }
        // Semantic masks are a host-driven hook in this SDK (dng_negative.cpp
        // defines ReadSemanticMasks but nothing calls it): without this call
        // NumSemanticMasks() stays 0 and every masked table is dropped.
        negative->ReadSemanticMasks(host, stream, info);
        cancellation.Sniff();
        negative->ReadStage1Image(host, stream, info);
        negative->BuildStage2Image(host); negative->BuildStage3Image(host);
        cancellation.Sniff();
        negative->ResizeSemanticMasksToMatchStage3(host);
        // Advanced-config render data (background + masked tables + masks).
        dng_masked_rgb_table_render_data tablesData;
        if (hasTables) {
            tablesData.Initialize(*negative, profile);
            if (!tablesData.IsNOP()) tablesData.PrepareRGBtoRGBTableData(host);
        }
        // Gain map: profile tag first, then the negative-side v2/legacy tag.
        std::shared_ptr<const dng_gain_table_map> pgtm;
        if (profile.HasProfileGainTableMap()) pgtm = profile.ShareProfileGainTableMap();
        else if (negative->HasProfileGainTableMap()) pgtm = negative->ShareProfileGainTableMap();
        // Baseline exposure with its original rational precision (plan §4.1),
        // same source tags as the Apple route.
        double profileExposureOffset = profile.BaselineExposureOffset().As_real64();
        const auto preserveProfileOffset = [&](const dng_camera_profile_info &parsed) {
            if (std::string(parsed.fProfileName.Get()) == profileName &&
                parsed.fBaselineExposureOffset.IsValid())
                profileExposureOffset = parsed.fBaselineExposureOffset.As_real64();
        };
        preserveProfileOffset(info.fShared->fCameraProfile);
        for (const auto &parsed : info.fShared->fExtraCameraProfiles)
            preserveProfileOffset(parsed);
        const double baselineExposure = (info.fShared->fBaselineExposure.IsValid()
            ? info.fShared->fBaselineExposure.As_real64() : negative->BaselineExposure())
            + profileExposureOffset;
        const float baselineScale = static_cast<float>(std::exp2(baselineExposure));
        const float exposureWeightGain = static_cast<float>(std::exp2(baselineExposure));
        const bool overrange = profile.IsHDR();
        // Camera-native -> linear ProPhoto, exactly as dng_render builds it.
        AutoPtr<dng_color_spec> spec(negative->MakeColorSpec(profileId));
        if (negative->HasCameraNeutral())
            spec->SetWhiteXY(spec->NeutralToXY(negative->CameraNeutral()));
        else if (negative->HasCameraWhiteXY())
            spec->SetWhiteXY(negative->CameraWhiteXY());
        else
            spec->SetWhiteXY(D55_xy_coord()); // dng_render's fallback, not an error here.
        const dng_temperature whiteTemperature(spec->WhiteXY());
        // Profile colour tables. HueSatMapForWhite interpolates the profile's
        // per-illuminant tables to this shot's white point; the look table is
        // illuminant-independent. Both are the SDK's own render steps and stay
        // null when the profile has none, which is the whole Indigo case.
        AutoPtr<dng_hue_sat_map> hueSatMap(profile.HueSatMapForWhite(spec->WhiteXY()));
        AutoPtr<dng_1d_table> hueSatEncode, hueSatDecode;
        if (profile.HueSatMapEncoding() != encoding_Linear)
            BuildHueSatMapEncodingTable(host.Allocator(), profile.HueSatMapEncoding(),
                                        hueSatEncode, hueSatDecode, false);
        AutoPtr<dng_hue_sat_map> lookTable;
        AutoPtr<dng_1d_table> lookEncode, lookDecode;
        if (profile.HasLookTable()) {
            lookTable.Reset(new dng_hue_sat_map(profile.LookTable()));
            if (profile.LookTableEncoding() != encoding_Linear)
                BuildHueSatMapEncodingTable(host.Allocator(), profile.LookTableEncoding(),
                                            lookEncode, lookDecode, false);
        }
        const dng_matrix cameraToRGB = dng_space_ProPhoto::Get().MatrixFromPCS() *
                                       spec->CameraToPCS();
        const dng_vector cameraWhite = spec->CameraWhite();
        const dng_image *image = negative->Stage3Image();
        if (!image || image->Planes() != 3)
            throw std::runtime_error("Indigo DNG linear stage unavailable");
        const auto bounds = image->Bounds();
        const int width = bounds.W(), height = bounds.H();
        if (!width || !height || uint64_t(width) * height > cxo_raw::kMaxFramePixels)
            throw std::runtime_error("Indigo DNG exceeds the " +
                std::to_string(cxo_raw::kMaxFramePixels / 1'000'000) + "MP limit");
        cancellation.Sniff();
        const dng_function_zero_offset zeroOffset(negative->Stage3BlackLevelNormalized());
        cxo_indigo::RowContext ctx;
        ctx.image = image;
        ctx.bounds = bounds;
        for (int c = 0; c < 3; ++c) ctx.clip[c] = static_cast<float>(cameraWhite[c]);
        for (int r = 0; r < 3; ++r) for (int c = 0; c < 3; ++c)
            ctx.matrix[r][c] = static_cast<float>(cameraToRGB[r][c]);
        ctx.pgtm = pgtm.get();
        ctx.exposureWeightGain = exposureWeightGain;
        ctx.baselineScale = baselineScale;
        ctx.hasToneCurve = profile.ToneCurve().IsValid();
        ctx.toneLut = cxo_indigo::ToneCurveLut(profile.ToneCurve());
        ctx.hasBlack = negative->Stage3BlackLevel() != 0;
        ctx.zeroOffset = zeroOffset.fZeroOffset;
        ctx.zeroScale = zeroOffset.fScale;
        ctx.tablesData = &tablesData;
        ctx.overrange = overrange;
        ctx.hueSatMap = hueSatMap.Get();
        ctx.hueSatEncode = hueSatEncode.Get();
        ctx.hueSatDecode = hueSatDecode.Get();
        ctx.lookTable = lookTable.Get();
        ctx.lookEncode = lookEncode.Get();
        ctx.lookDecode = lookDecode.Get();
        ownsOutput = true;
        using File = std::unique_ptr<FILE, int(*)(FILE *)>;
        File file(std::fopen(out.c_str(), "wb"), std::fclose);
        if (!file) throw std::runtime_error("Cannot create Indigo DNG RGB16 cache");
        // P10-3: the row pipeline is independent per row (RenderRow reads the
        // immutable Stage3 image and owns its scratch), and only the Q15
        // conversion + fwrite order must stay serial. Rows are rendered in
        // bounded chunks on cxo_parallel workers and the owner thread writes
        // each chunk in order with the same std::nearbyint rounding as the
        // serial loop, so the RGB16 cache is byte-identical. Cancellation is
        // sniffed per chunk on the JNI thread (workers must not touch JNI);
        // rows >= 64 make forRows spawn its workers, so the chunk floor is
        // the same 64 rows.
        const cxo_indigo::RowTables tables = cxo_indigo::PrepareRowTables(ctx);
        auto q15 = [](float value) -> uint16_t {
            return static_cast<uint16_t>(std::nearbyint(std::clamp(value, 0.0f, 32767.0f)));
        };
        const int chunkRows = 64;
        const bool parallelWrite = prorawParallelWriteEnabled();
        std::vector<std::vector<uint16_t>> chunkOut(size_t(chunkRows),
                                                    std::vector<uint16_t>(size_t(width) * 3));
        if (parallelWrite) {
            // Rows of a chunk are rendered in parallel; each worker band owns
            // one scratch (RowScratch) and writes only its own disjoint rows of
            // chunkOut, so no worker shares mutable state with another.
            for (int top = 0; top < height; top += chunkRows) {
                cancellation.Sniff();
                const int rows = std::min(chunkRows, height - top);
                cxo_parallel::forRows(rows, [&](int begin, int end) {
                    cxo_indigo::RowScratch s;
                    cxo_indigo::PrepareRowScratch(ctx, tables, s);
                    for (int i = begin; i < end; ++i) {
                        cxo_indigo::RenderRow(ctx, top + i, tables, s);
                        const float *planar = s.row.data();
                        uint16_t *dst = chunkOut[size_t(i)].data();
                        for (int x = 0; x < width; ++x)
                            for (int c = 0; c < 3; ++c)
                                dst[size_t(x) * 3 + c] =
                                    q15(planar[size_t(c) * width + x] * 32767.0f);
                    }
                });
                // All Android ABIs supported by this project are little endian.
                for (int i = 0; i < rows; ++i) {
                    const std::vector<uint16_t> &row = chunkOut[size_t(i)];
                    if (std::fwrite(row.data(), sizeof(uint16_t), row.size(), file.get()) != row.size())
                        throw std::runtime_error("Cannot write Indigo DNG RGB16 cache");
                }
            }
        } else {
            // Differential switch (debug.cxo.prorawwrite=0): the original
            // serial RenderRows loop, byte-identical to the parallel writer.
            std::vector<uint16_t> out(size_t(width) * 3);
            cxo_indigo::RenderRows(ctx,
                [&cancellation] { cancellation.Sniff(); },
                [&](const float *planar) {
                    for (int x = 0; x < width; ++x)
                        for (int c = 0; c < 3; ++c)
                            out[size_t(x) * 3 + c] = q15(planar[size_t(c) * width + x] * 32767.0f);
                    if (std::fwrite(out.data(), sizeof(uint16_t), out.size(), file.get()) != out.size())
                        throw std::runtime_error("Cannot write Indigo DNG RGB16 cache");
                });
        }
        if (std::fflush(file.get()) || std::ferror(file.get()))
            throw std::runtime_error("Cannot flush Indigo DNG RGB16 cache");
        FILE *finished = file.release();
        if (std::fclose(finished)) throw std::runtime_error("Cannot close Indigo DNG RGB16 cache");
        cancellation.Sniff();
        // Features + fingerprint for cache invalidation (plan §5).
        std::ostringstream features;
        features << "[";
        bool firstFeature = true;
        const auto addFeature = [&](const char *name) {
            if (!firstFeature) features << ',';
            firstFeature = false;
            features << '"' << name << '"';
        };
        if (pgtm) addFeature("gainMap");
        if (!tablesData.IsNOP()) addFeature("rgbTables");
        if (ctx.hasToneCurve) addFeature("toneCurve");
        if (negative->NumSemanticMasks() > 0) addFeature("semanticMasks");
        if (hueSatMap.Get()) addFeature("hueSatMap");
        if (lookTable.Get()) addFeature("lookTable");
        features << "]";
        std::ostringstream digestMaterial;
        digestMaterial << profileName << '|'
            << (hasTables ? "tables" : "noTables") << '|'
            << (tablesData.IsNOP() ? 0 : (tablesData.fUseSequentialMethod ? 1 : 0)) << '|'
            << (tablesData.IsNOP() ? size_t(0) : tablesData.fMaskedTableData.size()) << '|';
        if (pgtm) {
            digestMaterial << pgtm->Points().v << 'x' << pgtm->Points().h << 'x'
                << pgtm->NumTablePoints() << '|'
                << pgtm->Spacing().v << ',' << pgtm->Spacing().h << '|'
                << pgtm->Origin().v << ',' << pgtm->Origin().h << '|';
        }
        for (const auto &point : profile.ToneCurve().fCoord)
            digestMaterial << point.h << ',' << point.v << ';';
        // The tables' own dimensions join the digest: two profiles can share a
        // name and tone curve and still differ in their colour LUTs.
        uint32_t hueDivs = 0, satDivs = 0, valDivs = 0;
        if (hueSatMap.Get()) {
            hueSatMap->GetDivisions(hueDivs, satDivs, valDivs);
            digestMaterial << "hs" << hueDivs << ',' << satDivs << ',' << valDivs << '|'
                << profile.HueSatMapEncoding() << '|';
        }
        if (lookTable.Get()) {
            lookTable->GetDivisions(hueDivs, satDivs, valDivs);
            digestMaterial << "lt" << hueDivs << ',' << satDivs << ',' << valDivs << '|'
                << profile.LookTableEncoding() << '|';
        }
        std::ostringstream metadata;
        metadata << std::setprecision(17)
            << "{\"width\":" << width << ",\"height\":" << height
            << ",\"orientation\":" << negative->Orientation().GetTIFF()
            << ",\"rawBps\":16,\"colorDomain\":\"prophoto_linear_q15\",\"make\":\"" << json(make.c_str())
            << "\",\"model\":\"" << json(model.c_str())
            << "\",\"renderer\":\"Adobe DNG SDK + Indigo CPU\",\"embeddedProfile\":true"
            << ",\"indigoProfileFeatures\":" << features.str()
            << ",\"indigoProfileDigest\":\"" << indigoDigest(digestMaterial.str()) << "\"";
        // Provenance for the badge: only a lossy pixel stream sets these, so an
        // ordinary Indigo file keeps reporting the plain calibrated path.
        if (!lossyCodec.empty()) {
            metadata << ",\"dngBitsPerSample\":" << sourceBits
                     << ",\"dngLossyCodec\":\"" << lossyCodec << "\"";
        }
        metadata
            << ",\"dngTemperature\":" << whiteTemperature.Temperature()
            << ",\"dngTint\":" << whiteTemperature.Tint()
            << ",\"dngBaselineExposure\":" << baselineExposure
            << ",\"dngBaselineScale\":" << baselineScale
            << ",\"dngProfileToneCurve\":[";
        bool firstPoint = true;
        for (const auto &point : profile.ToneCurve().fCoord) {
            if (!firstPoint) metadata << ',';
            firstPoint = false;
            metadata << point.h << ',' << point.v;
        }
        metadata << "],\"dngProfileName\":\"" << json(profileName.c_str()) << "\"}";
        jstring result = env->NewStringUTF(metadata.str().c_str());
        if (!result) throw std::runtime_error("Cannot create Indigo DNG metadata");
        return result;
    } catch (const dng_exception &error) {
        if (ownsOutput) ::unlink(out.c_str());
        if (!env->ExceptionCheck()) {
            const bool cancelled = error.ErrorCode() == dng_error_user_canceled;
            env->ThrowNew(env->FindClass(cancelled ? "java/util/concurrent/CancellationException" : "java/io/IOException"),
                cancelled ? "Indigo DNG processing cancelled" :
                ("Indigo DNG rendering failed (DNG error " + std::to_string(error.ErrorCode()) + ")").c_str());
        }
    } catch (const std::exception &error) {
        if (ownsOutput) ::unlink(out.c_str());
        if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"), error.what());
    } catch (...) {
        if (ownsOutput) ::unlink(out.c_str());
        if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"), "Indigo DNG processing failed");
    }
    return nullptr;
}
