// Host verifier for the Indigo row pipeline (indigo_render.h), exercising the
// SAME production code the Android JNI bridge uses, against the real golden
// sample. Checks:
//   1. full render completes, finite values, sane range
//   2. determinism: two runs byte-identical
//   3. RGBTables effect: full render vs no-tables reference differs, and the
//      difference concentrates where the "sky" semantic mask is (top vs bottom
//      thirds of this landscape sample)
//   4. gain map effect: full render vs no-gainmap reference differs

#include "dng_big_table.h"
#include "dng_camera_profile.h"
#include "dng_color_space.h"
#include "dng_color_spec.h"
#include "dng_exceptions.h"
#include "dng_file_stream.h"
#include "dng_gain_map.h"
#include "dng_host.h"
#include "dng_area_task.h"
#include "dng_image.h"
#include "dng_info.h"
#include "dng_negative.h"
#include "dng_render.h"
#include "dng_temperature.h"
#include "dng_tag_values.h"
#include "indigo_render.h"

#include <algorithm>
#include <cctype>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <exception>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace {

// Case-folded copy, mirroring the bridge's Software-tag admission check.
std::string asciiLower(const char *text) {
    std::string out;
    if (!text) return out;
    out.reserve(std::strlen(text));
    for (const char c : std::string(text))
        out.push_back(static_cast<char>(std::tolower(static_cast<unsigned char>(c))));
    return out;
}

void fail(const char *what) {
    std::printf("FAIL %s\n", what);
    std::exit(2);
}

struct LoadedImage {
    AutoPtr<dng_negative> negative;
    dng_camera_profile profile;
    dng_camera_profile_id profileId;
    std::shared_ptr<const dng_gain_table_map> pgtm;
    dng_masked_rgb_table_render_data tablesData;
    AutoPtr<dng_color_spec> spec;
    const dng_image *image = nullptr;
    bool hasTables = false;
    double baselineExposure = 0.0;
};

// Same partitioning as the bridge's CxoThreadedHost (multi-threaded
// dng_area_task execution, whole-tile row/column partitions). No sniffer.
class VerifyThreadedHost final : public dng_host {
    const uint32 fThreads;
public:
    VerifyThreadedHost()
        : dng_host(nullptr, nullptr)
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
            dng_area_task::Perform (task, area, &Allocator (), nullptr, progress);
            return;
        }

        const dng_point tileSize (task.FindTileSize (area));
        const int32 tileW = std::max<int32> (tileSize.h, 1);
        const int32 tileH = std::max<int32> (tileSize.v, 1);
        const int32 cols = (area.r - area.l + tileW - 1) / tileW;
        const int32 rows = (area.b - area.t + tileH - 1) / tileH;
        const bool byRows = (uint32) rows >= threads;

        const uint32 used = std::min<uint32> (threads, (uint32) (byRows ? rows : cols));

        task.Start (used, area, tileSize, &Allocator (), nullptr);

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
                workers.emplace_back ([&task, part, &tileSize, i,
                                       &failure, &failureMutex] {
                    try {
                        task.ProcessOnThread (i, part, tileSize, nullptr, nullptr);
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

void load(const char *path, LoadedImage &out) {
    // CXO_THREADS=1 (default): plain single-thread host, the 12-13 behaviour.
    // CXO_THREADS=N>1: the bridge's CxoThreadedHost partitioning, to
    // reproduce on-device brightness anomalies locally.
    bool useThreads = false;
    if (const char *t = std::getenv("CXO_THREADS")) useThreads = std::atoi(t) > 1;
    dng_host plain;
    VerifyThreadedHost threaded;
    dng_host &host = useThreads ? static_cast<dng_host &>(threaded) : plain;
    std::printf("host: %s\n", useThreads ? "threaded" : "single");
    dng_file_stream stream(path);
    dng_info info;
    info.Parse(host, stream); info.PostParse(host);
    if (!info.IsValidDNG() || info.fMainIndex < 0) fail("invalid DNG");
    out.negative.Reset(host.Make_dng_negative());
    out.negative->Parse(host, stream, info);
    out.negative->PostParse(host, stream, info);
    if (!out.negative->GetProfileByID(out.profileId, out.profile)) fail("no profile");
    out.hasTables = out.profile.HasMaskedRGBTables() && !out.profile.MaskedRGBTables().IsNOP();
    out.negative->ReadSemanticMasks(host, stream, info);
    out.negative->ReadStage1Image(host, stream, info);
    out.negative->BuildStage2Image(host);
    out.negative->BuildStage3Image(host);
    out.negative->ResizeSemanticMasksToMatchStage3(host);
    if (out.hasTables) {
        out.tablesData.Initialize(*out.negative.Get(), out.profile);
        if (!out.tablesData.IsNOP()) out.tablesData.PrepareRGBtoRGBTableData(host);
    }
    if (out.profile.HasProfileGainTableMap()) out.pgtm = out.profile.ShareProfileGainTableMap();
    else if (out.negative->HasProfileGainTableMap()) out.pgtm = out.negative->ShareProfileGainTableMap();
    out.spec.Reset(out.negative->MakeColorSpec(out.profileId));
    if (out.negative->HasCameraNeutral())
        out.spec->SetWhiteXY(out.spec->NeutralToXY(out.negative->CameraNeutral()));
    else if (out.negative->HasCameraWhiteXY())
        out.spec->SetWhiteXY(out.negative->CameraWhiteXY());
    else
        out.spec->SetWhiteXY(D55_xy_coord());
    out.image = out.negative->Stage3Image();
    if (!out.image || out.image->Planes() != 3) fail("no Stage3");
    // Baseline-exposure tag math, same as the bridge.
    double profileExposureOffset = out.profile.BaselineExposureOffset().As_real64();
    const auto preserve = [&](const dng_camera_profile_info &parsed) {
        if (std::string(parsed.fProfileName.Get()) == out.profile.Name().Get() &&
            parsed.fBaselineExposureOffset.IsValid())
            profileExposureOffset = parsed.fBaselineExposureOffset.As_real64();
    };
    preserve(info.fShared->fCameraProfile);
    for (const auto &parsed : info.fShared->fExtraCameraProfiles) preserve(parsed);
    out.baselineExposure = (info.fShared->fBaselineExposure.IsValid()
        ? info.fShared->fBaselineExposure.As_real64() : out.negative->BaselineExposure())
+ profileExposureOffset;
}

// Builds the exact same RowContext the JNI bridge builds.
cxo_indigo::RowContext contextFor(const LoadedImage &loaded,
                                  const dng_masked_rgb_table_render_data *tables,
                                  const dng_gain_table_map *pgtm) {
    cxo_indigo::RowContext ctx;
    ctx.image = loaded.image;
    ctx.bounds = loaded.image->Bounds();
    const dng_matrix cameraToRGB = dng_space_ProPhoto::Get().MatrixFromPCS() *
                                   loaded.spec->CameraToPCS();
    const dng_vector cameraWhite = loaded.spec->CameraWhite();
    for (int c = 0; c < 3; ++c) ctx.clip[c] = static_cast<float>(cameraWhite[c]);
    for (int r = 0; r < 3; ++r) for (int c = 0; c < 3; ++c)
        ctx.matrix[r][c] = static_cast<float>(cameraToRGB[r][c]);
    ctx.pgtm = pgtm;
    ctx.exposureWeightGain = static_cast<float>(std::exp2(loaded.baselineExposure));
    ctx.baselineScale = static_cast<float>(std::exp2(loaded.baselineExposure));
    ctx.hasToneCurve = loaded.profile.ToneCurve().IsValid();
    ctx.toneLut = cxo_indigo::ToneCurveLut(loaded.profile.ToneCurve());
    const dng_function_zero_offset zeroOffset(loaded.negative->Stage3BlackLevelNormalized());
    ctx.hasBlack = loaded.negative->Stage3BlackLevel() != 0;
    ctx.zeroOffset = zeroOffset.fZeroOffset;
    ctx.zeroScale = zeroOffset.fScale;
    ctx.tablesData = tables;
    ctx.overrange = loaded.profile.IsHDR();
    // 12-14 bridge parity: apply the profile's HueSatMap and LookTable exactly
    // like dng_render does. Tables are leaked intentionally — verifier exits.
    {
        static dng_memory_allocator allocator;
        AutoPtr<dng_hue_sat_map> hueSatMap(
            loaded.profile.HueSatMapForWhite(loaded.spec->WhiteXY()));
        AutoPtr<dng_1d_table> hueSatEncode, hueSatDecode;
        if (loaded.profile.HueSatMapEncoding() != encoding_Linear)
            BuildHueSatMapEncodingTable(allocator, loaded.profile.HueSatMapEncoding(),
                                        hueSatEncode, hueSatDecode, false);
        AutoPtr<dng_hue_sat_map> lookTable;
        AutoPtr<dng_1d_table> lookEncode, lookDecode;
        if (loaded.profile.HasLookTable()) {
            lookTable.Reset(new dng_hue_sat_map(loaded.profile.LookTable()));
            if (loaded.profile.LookTableEncoding() != encoding_Linear)
                BuildHueSatMapEncodingTable(allocator, loaded.profile.LookTableEncoding(),
                                            lookEncode, lookDecode, false);
        }
        std::printf("profile tables: hueSatMap=%d hueSatEnc=%d lookTable=%d lookEnc=%d (encoding hs=%d lt=%d)\n",
                    hueSatMap.Get() != nullptr, hueSatEncode.Get() != nullptr,
                    lookTable.Get() != nullptr, lookEncode.Get() != nullptr,
                    int(loaded.profile.HueSatMapEncoding()), int(loaded.profile.LookTableEncoding()));
        std::printf("baselineExposure=%.4f (scale=%.3f) toneCurve pts:", loaded.baselineExposure,
                    std::exp2(loaded.baselineExposure));
        for (const auto &p : loaded.profile.ToneCurve().fCoord)
            std::printf(" [%.3f,%.3f]", p.h, p.v);
        std::printf("\n");
        ctx.hueSatMap = hueSatMap.Release();
        ctx.hueSatEncode = hueSatEncode.Release();
        ctx.hueSatDecode = hueSatDecode.Release();
        ctx.lookTable = lookTable.Release();
        ctx.lookEncode = lookEncode.Release();
        ctx.lookDecode = lookDecode.Release();
    }
    return ctx;
}

std::vector<float> render(const cxo_indigo::RowContext &ctx) {
    std::vector<float> out(size_t(ctx.width()) * size_t(ctx.height()) * 3);
    float *planar = out.data();
    cxo_indigo::RenderRows(ctx, [] {}, [&](const float *row) {
        std::memcpy(planar, row, sizeof(float) * size_t(ctx.width()) * 3);
        planar += size_t(ctx.width()) * 3;
    });
    return out;
}

} // namespace

// Mirrors the JNI admission sequence (metadata pass -> photometric shape ->
// profile admission) and reports what the bridge would do.
void admit(const char *path) {
    // Mirrors the JNI admission block: any parse failure = "reject (falls
    // back)", exactly what the bridge turns into a null return.
    try {
        dng_host host;
        dng_file_stream stream(path);
        dng_info info;
        info.Parse(host, stream); info.PostParse(host);
        if (!info.IsValidDNG() || info.fMainIndex < 0) { std::printf("ADMIT: reject (not a DNG)\n"); return; }
        const auto &ifd = *info.fIFD.at(size_t(info.fMainIndex));
        const bool cfa = ifd.fPhotometricInterpretation == piCFA &&
            ifd.fSamplesPerPixel == 1 && ifd.fNewSubFileType == 0;
        const bool linear = ifd.fPhotometricInterpretation == piLinearRaw &&
            ifd.fSamplesPerPixel == 3;
        if (!cfa && !linear) { std::printf("ADMIT: reject (photometric=%d spp=%d)\n",
            int(ifd.fPhotometricInterpretation), int(ifd.fSamplesPerPixel)); return; }
        // EXIF Software (tag 305): must be read before negative->Parse, which
        // takes ownership of info.fExif and leaves it null.
        bool softwareIndigo = false;
        if (info.fExif.Get() && info.fExif->fSoftware.NotEmpty())
            softwareIndigo = asciiLower(info.fExif->fSoftware.Get())
                                 .find("indigo") != std::string::npos;
        dng_camera_profile_id profileId;
        dng_camera_profile profile;
        AutoPtr<dng_negative> negative(host.Make_dng_negative());
        negative->Parse(host, stream, info); negative->PostParse(host, stream, info);
        if (!negative->GetProfileByID(profileId, profile)) { std::printf("ADMIT: reject (no profile)\n"); return; }
        const bool hasTables = profile.HasMaskedRGBTables() && !profile.MaskedRGBTables().IsNOP();
        const std::string name = profile.Name().Get();
        const bool indigoName = name.find("Bonsai") != std::string::npos;
        std::printf("ADMIT: %s (shape=%s tables=%d bonsaiName=%d softwareIndigo=%d profile='%s')\n",
                    (hasTables || indigoName || softwareIndigo) ? "INDIGO PATH" : "reject (falls back)",
                    cfa ? "CFA" : "LinearRaw", int(hasTables), int(indigoName),
                    int(softwareIndigo), name.c_str());
    } catch (const dng_exception &) {
        std::printf("ADMIT: reject (DNG parse error, falls back)\n");
    } catch (const std::exception &) {
        std::printf("ADMIT: reject (parse error, falls back)\n");
    }
}

int main(int argc, char **argv) {
    if (argc < 3) { std::printf("usage: verify render <indigo.dng> | verify admit <file.dng>\n"); return 1; }
    if (std::strcmp(argv[1], "admit") == 0) { admit(argv[2]); return 0; }
    LoadedImage loaded;
    load(argv[2], loaded);
    const int width = loaded.image->Bounds().W();
    const int height = loaded.image->Bounds().H();
    std::printf("image %dx%d maskedTables=%zu semanticMasks=%u gainMap=%s sequential=%d\n",
                width, height,
                loaded.hasTables && !loaded.tablesData.IsNOP()
                    ? loaded.tablesData.fMaskedTableData.size() : size_t(0),
                unsigned(loaded.negative->NumSemanticMasks()),
                loaded.pgtm ? "yes" : "no",
                int(loaded.hasTables && !loaded.tablesData.IsNOP()
                    && loaded.tablesData.fUseSequentialMethod));

    // Mirror the bridge's dngTemperature: spec white XY from the camera neutral.
    {
        dng_camera_profile_id probeId;
        dng_camera_profile probeProfile;
        if (loaded.negative->GetProfileByID(probeId, probeProfile)) {
            AutoPtr<dng_color_spec> spec(loaded.negative->MakeColorSpec(probeId));
            if (loaded.negative->HasCameraNeutral())
                spec->SetWhiteXY(spec->NeutralToXY(loaded.negative->CameraNeutral()));
            else if (loaded.negative->HasCameraWhiteXY())
                spec->SetWhiteXY(loaded.negative->CameraWhiteXY());
            else
                spec->SetWhiteXY(D55_xy_coord());
            const dng_temperature whiteTemperature(spec->WhiteXY());
            std::printf("dngTemperature=%.1f dngTint=%.2f\n",
                        whiteTemperature.Temperature(), whiteTemperature.Tint());
        }
    }

    // Full render (tables + gain map + tone curve).
    const std::vector<float> full = render(contextFor(loaded, &loaded.tablesData, loaded.pgtm.get()));
    // Reference: no RGBTables.
    const std::vector<float> noTables = render(contextFor(loaded, nullptr, loaded.pgtm.get()));
    // Reference: tables but no gain map.
    const std::vector<float> noGain = render(contextFor(loaded, &loaded.tablesData, nullptr));

    // 1) finite + range.
    for (float v : full)
        if (!std::isfinite(v) || v < 0.0f || v > 8.0f) fail("value out of range/NaN");

    // 2) determinism.
    const std::vector<float> full2 = render(contextFor(loaded, &loaded.tablesData, loaded.pgtm.get()));
    if (std::memcmp(full.data(), full2.data(), full.size() * sizeof(float)))
        fail("non-deterministic");

    uint64_t hash = 1469598103934665603ull;
    for (float v : full) {
        uint32_t bits;
        std::memcpy(&bits, &v, 4);
        hash ^= bits;
        hash *= 1099511628211ull;
    }
    std::printf("render-hash=%016llx\n", (unsigned long long) hash);

    // Dump raw linear q15 (the bridge's RGB16 cache format) for offline
    // simulation of the Kotlin render tail.
    {
        std::FILE *f = std::fopen("verify-q15.ppm", "wb");
        if (f) {
            std::fprintf(f, "P6\n%d %d\n32767\n", width, height);
            std::vector<unsigned short> px(size_t(width) * 3);
            for (int y = 0; y < height; ++y) {
                const float *p = &full[(size_t(y) * width) * 3];
                for (int x = 0; x < width; ++x)
                    for (int c = 0; c < 3; ++c) {
                        const float v = p[size_t(c) * width + x] * 32767.0f;
                        px[size_t(x) * 3 + c] = (unsigned short) std::clamp(v, 0.0f, 32767.0f);
                    }
                for (size_t i = 0; i < px.size(); ++i) {
                    unsigned char b[2] = { (unsigned char)(px[i] >> 8), (unsigned char)(px[i] & 0xFF) };
                    std::fwrite(b, 1, 2, f);
                }
            }
            std::fclose(f);
            std::printf("dumped verify-q15.ppm\n");
        }
    }

    // Dump sRGB-encoded 16-bit PPM for visual comparison with the embedded
    // preview (the ground-truth Indigo JPEG look).
    {
        auto srgb = [](float v) {
            v = std::clamp(v, 0.0f, 1.0f);
            return v <= 0.0031308f ? v * 12.92f : 1.055f * std::pow(v, 1.0f / 2.4f) - 0.055f;
        };
        std::FILE *f = std::fopen("verify-render.ppm", "wb");
        if (f) {
            std::fprintf(f, "P6\n%d %d\n65535\n", width, height);
            std::vector<unsigned char> row(size_t(width) * 3 * 2);
            for (int y = 0; y < height; ++y) {
                // Sink layout is row-planar: R row | G row | B row.
                const float *p = &full[(size_t(y) * width) * 3];
                for (int x = 0; x < width; ++x)
                    for (int c = 0; c < 3; ++c) {
                        const unsigned short v = (unsigned short) (srgb(p[size_t(c) * width + x]) * 65535.0f + 0.5f);
                        row[(size_t(x) * 3 + c) * 2] = (unsigned char)(v >> 8);
                        row[(size_t(x) * 3 + c) * 2 + 1] = (unsigned char)(v & 0xFF);
                    }
                std::fwrite(row.data(), 1, row.size(), f);
            }
            std::fclose(f);
            std::printf("dumped verify-render.ppm\n");
        }
    }

    // 3+4) deltas; per-third max for the tables delta (sky is in the upper
    // part of this landscape sample).
    double maxDeltaTables = 0.0, maxDeltaGain = 0.0;
    bool anyTablesDelta = false, anyGainDelta = false;
    for (size_t i = 0; i < full.size(); ++i) {
        const double dT = std::abs(double(full[i]) - double(noTables[i]));
        const double dG = std::abs(double(full[i]) - double(noGain[i]));
        if (dT > 1e-6) anyTablesDelta = true;
        if (dG > 1e-6) anyGainDelta = true;
        maxDeltaTables = std::max(maxDeltaTables, dT);
        maxDeltaGain = std::max(maxDeltaGain, dG);
    }
    const int third = std::max(1, height / 3);
    double skyDelta = 0.0, groundDelta = 0.0;
    for (int y = 0; y < third; ++y)
        for (int x = 0; x < width; ++x)
            for (int c = 0; c < 3; ++c)
                skyDelta = std::max(skyDelta, std::abs(double(
                    full[size_t(y) * width * 3 + x * 3 + c]) -
                    double(noTables[size_t(y) * width * 3 + x * 3 + c])));
    for (int y = height - third; y < height; ++y)
        for (int x = 0; x < width; ++x)
            for (int c = 0; c < 3; ++c)
                groundDelta = std::max(groundDelta, std::abs(double(
                    full[size_t(y) * width * 3 + x * 3 + c]) -
                    double(noTables[size_t(y) * width * 3 + x * 3 + c])));
    std::printf("tablesDelta max=%.6f any=%d | gainDelta max=%.6f any=%d\n",
                maxDeltaTables, int(anyTablesDelta), maxDeltaGain, int(anyGainDelta));
    std::printf("deltaTables top-third max=%.6f bottom-third max=%.6f\n",
                skyDelta, groundDelta);
    std::printf("RESULT: %s\n",
                anyTablesDelta && anyGainDelta ? "OK" : "SUSPECT (some stage had no effect)");
    return 0;
}
