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
#include <cstdio>
#include <cctype>
#include <algorithm>
#include <cmath>
#include <sstream>
#include <iomanip>
#include <cstdint>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>
#include <thread>
#include <mutex>
#include <exception>
#include <unistd.h>

namespace {
std::string path(JNIEnv *env, jstring value) {
    if (!value) throw std::runtime_error("RAW path is null");
    const char *p = env->GetStringUTFChars(value, nullptr);
    if (!p) throw std::runtime_error("Cannot read RAW path");
    std::string result(p); env->ReleaseStringUTFChars(value, p); return result;
}
std::string json(const char *value) {
    std::string result;
    while (*value) {
        const unsigned char c = *value++;
        if (c == '"' || c == '\\') result += '\\';
        if (c >= 32) result += static_cast<char>(c);
    }
    return result;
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
class CxoThreadedHost final : public dng_host {
    const uint32 fThreads;
public:
    explicit CxoThreadedHost(dng_abort_sniffer *sniffer)
        : dng_host(nullptr, sniffer)
        , fThreads([] {
              const uint32 cores = std::thread::hardware_concurrency();
              return cores ? std::min<uint32>(cores, 8u) : 4u;
          } ()) {}

    uint32 PerformAreaTaskThreads () override {
        return fThreads;
    }

    void PerformAreaTask (dng_area_task &task,
                          const dng_rect &area,
                          dng_area_task_progress *progress) override {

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
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_cxo_filmpack_app_NativeRawBridge_decodeAppleProRaw(
        JNIEnv *env, jobject, jstring input, jstring output, jobject probe) {
    std::string out;
    bool ownsOutput = false;
    try {
        const auto in = path(env, input); out = path(env, output);
        if (in == out) throw std::runtime_error("RAW cache must not overwrite source");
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
        std::vector<uint16_t> row(size_t(width) * 3);
        std::vector<float> linearRow(row.size());
        auto q15 = [](float value) -> uint16_t {
            return static_cast<uint16_t>(std::nearbyint(std::clamp(value, 0.0f, 32767.0f)));
        };
        float matrix[3][3];
        for (int r = 0; r < 3; ++r) for (int c = 0; c < 3; ++c)
            matrix[r][c] = static_cast<float>(cameraToProPhoto[r][c]);
        for (int y = 0; y < height; ++y) {
            cancellation.Sniff();
            dng_pixel_buffer buffer;
            buffer.fArea = dng_rect(bounds.t + y, bounds.l, bounds.t + y + 1, bounds.r);
            buffer.fPlane = 0; buffer.fPlanes = 3; buffer.fRowStep = width * 3;
            buffer.fColStep = 3; buffer.fPlaneStep = 1; buffer.fPixelType = ttFloat;
            buffer.fPixelSize = 4; buffer.fData = linearRow.data(); image->Get(buffer);
            for (int x = 0; x < width; ++x) {
                for (int c = 0; c < 3; ++c) {
                    float value = 0.0f;
                    for (int k = 0; k < 3; ++k)
                        value = std::fma(linearRow[size_t(x) * 3 + k], matrix[c][k], value);
                    // Quantize only after the working-space matrix and baseline
                    // exposure; an early Q15 clamp destroys negative-EV headroom.
                    // q15() expects the Q15 scale (0..32767), so rescale here.
                    row[size_t(x) * 3 + c] = q15(value * baselineScale * 32767.0f);
                }
            }
            // All Android ABIs supported by this project are little endian.
            if (std::fwrite(row.data(), sizeof(uint16_t), row.size(), file.get()) != row.size())
                throw std::runtime_error("Cannot write Apple ProRAW RGB16 cache");
        }
        if (std::fflush(file.get()) || std::ferror(file.get()))
            throw std::runtime_error("Cannot flush Apple ProRAW RGB16 cache");
        FILE *finished = file.release();
        if (std::fclose(finished)) throw std::runtime_error("Cannot close Apple ProRAW RGB16 cache");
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
        const std::string metadata = "{\"width\":" + std::to_string(width) +
            ",\"height\":" + std::to_string(height) + ",\"orientation\":" +
            std::to_string(negative->Orientation().GetTIFF()) +
            ",\"rawBps\":16,\"colorDomain\":\"prophoto_linear_q15\",\"make\":\"Apple\",\"model\":\"" +
            json(model.c_str()) + "\",\"renderer\":\"Adobe DNG SDK 1.7.1\",\"embeddedProfile\":true" + dngMetadata.str() + "}";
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
        std::vector<uint16_t> out(size_t(width) * 3);         // interleaved RGB16LE
        auto q15 = [](float value) -> uint16_t {
            return static_cast<uint16_t>(std::nearbyint(std::clamp(value, 0.0f, 32767.0f)));
        };
        cxo_indigo::RenderRows(ctx,
            [&cancellation] { cancellation.Sniff(); },
            [&](const float *planar) {
                for (int x = 0; x < width; ++x)
                    for (int c = 0; c < 3; ++c)
                        out[size_t(x) * 3 + c] = q15(planar[size_t(c) * width + x] * 32767.0f);
                // All Android ABIs supported by this project are little endian.
                if (std::fwrite(out.data(), sizeof(uint16_t), out.size(), file.get()) != out.size())
                    throw std::runtime_error("Cannot write Indigo DNG RGB16 cache");
            });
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
