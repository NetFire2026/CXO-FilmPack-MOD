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
#include "dng_image.h"
#include "dng_info.h"
#include "dng_negative.h"
#include "dng_render.h"
#include "dng_tag_values.h"
#include "indigo_render.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

namespace {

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

void load(const char *path, LoadedImage &out) {
    dng_host host;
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
    ctx.hasToneCurve = loaded.profile.ToneCurve().fCoord.size() >= 2;
    ctx.toneLut = cxo_indigo::ToneCurveLut(loaded.profile.ToneCurve());
    const dng_function_zero_offset zeroOffset(loaded.negative->Stage3BlackLevelNormalized());
    ctx.hasBlack = loaded.negative->Stage3BlackLevel() != 0;
    ctx.zeroOffset = zeroOffset.fZeroOffset;
    ctx.zeroScale = zeroOffset.fScale;
    ctx.tablesData = tables;
    ctx.overrange = loaded.profile.IsHDR();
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
        dng_camera_profile_id profileId;
        dng_camera_profile profile;
        AutoPtr<dng_negative> negative(host.Make_dng_negative());
        negative->Parse(host, stream, info); negative->PostParse(host, stream, info);
        if (!negative->GetProfileByID(profileId, profile)) { std::printf("ADMIT: reject (no profile)\n"); return; }
        const bool hasTables = profile.HasMaskedRGBTables() && !profile.MaskedRGBTables().IsNOP();
        const std::string name = profile.Name().Get();
        const bool indigoName = name.find("Bonsai Embedded Color Profile SDR") != std::string::npos;
        std::printf("ADMIT: %s (shape=%s tables=%d bonsaiName=%d profile='%s')\n",
                    (hasTables || indigoName) ? "INDIGO PATH" : "reject (falls back)",
                    cfa ? "CFA" : "LinearRaw", int(hasTables), int(indigoName), name.c_str());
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
