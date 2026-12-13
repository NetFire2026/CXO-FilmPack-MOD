// Host-side verification probe for the Indigo/DNG CPU plan.
// Uses the vendored Adobe DNG SDK to parse the golden Indigo DNG and prints the
// advanced-config facts the design doc asserts. No application code is touched.
#include "dng_host.h"
#include "dng_file_stream.h"
#include "dng_info.h"
#include "dng_negative.h"
#include "dng_camera_profile.h"
#include "dng_gain_map.h"
#include "dng_big_table.h"
#include "dng_semantic_mask.h"
#include "dng_image.h"
#include "dng_tag_values.h"
#include "dng_color_spec.h"
#include "dng_abort_sniffer.h"

#include <cstdio>
#include <string>
#include <vector>

static void line(const std::string &k, const std::string &v) { std::printf("%-28s %s\n", k.c_str(), v.c_str()); }
static std::string s2(double v) { char b[64]; std::snprintf(b, sizeof b, "%.6f", v); return b; }
static std::string i2(long long v) { char b[64]; std::snprintf(b, sizeof b, "%lld", v); return b; }

int main(int argc, char **argv) {
    if (argc < 2) { std::printf("usage: indigo_probe <file.dng>\n"); return 2; }
    const char *path = argv[1];
    try {
        dng_host host;
        dng_file_stream stream(path);
        dng_info info;
        info.Parse(host, stream);
        info.PostParse(host);

        line("IsValidDNG", info.IsValidDNG() ? "yes" : "no");
        line("fMainIndex", i2(info.fMainIndex));

        AutoPtr<dng_negative> negative(host.Make_dng_negative());
        negative->Parse(host, stream, info);
        negative->PostParse(host, stream, info);
        // Semantic masks are a host-driven hook in this DNG SDK: nothing calls
        // ReadSemanticMasks internally. Call it explicitly (as the CPU plan requires).
        negative->ReadSemanticMasks(host, stream, info);

        // ---- main RAW IFD ----
        const dng_ifd *ifd = info.fMainIndex >= 0 ? info.fIFD.at(size_t(info.fMainIndex)) : nullptr;
        if (ifd) {
            line("main.photometric", i2(ifd->fPhotometricInterpretation) +
                 " (CFA=" + i2((long long)piCFA) + ", LinearRaw=" + i2((long long)piLinearRaw) + ")");
            line("main.samplesPerPixel", i2(ifd->fSamplesPerPixel));
            line("main.newSubfileType", i2(ifd->fNewSubFileType));
            line("main.size", i2(ifd->fImageWidth) + "x" + i2(ifd->fImageLength));
            line("main.bitsPerSample", i2((long long)ifd->fBitsPerSample[0]));
            line("main.compression", i2(ifd->fCompression));
            line("main.CFArepeat", i2((long long)ifd->fCFARepeatPatternRows) + "x" + i2((long long)ifd->fCFARepeatPatternCols));
        }

        line("orientation", i2(negative->Orientation().GetTIFF()));
        line("baselineExposure", s2(negative->BaselineExposure()));

        // ---- advanced profile resolution (same as SDK renderer) ----
        dng_camera_profile_id profileId;
        dng_camera_profile profile;
        bool gotProfile = negative->GetProfileByID(profileId, profile);
        line("GetProfileByID", gotProfile ? "yes" : "no");
        line("profile.name", gotProfile ? profile.Name().Get() : "");
        line("HasHueSatDeltas", profile.HasHueSatDeltas() ? "yes" : "no");
        line("HasLookTable", profile.HasLookTable() ? "yes" : "no");

        // ---- gain map (profile first, then negative) ----
        const dng_gain_table_map *gm = nullptr;
        if (profile.HasProfileGainTableMap()) gm = profile.ShareProfileGainTableMap().get();
        else if (negative->HasProfileGainTableMap()) gm = negative->ShareProfileGainTableMap().get();
        line("gainMap.present", gm ? "yes" : "no");
        if (gm) {
            const dng_point &pts = gm->Points();
            const dng_point_real64 &sp = gm->Spacing();
            const dng_point_real64 &og = gm->Origin();
            line("gainMap.VxHxN", i2(pts.v) + "x" + i2(pts.h) + "x" + i2(gm->NumTablePoints()));
            line("gainMap.spacing(v,h)", s2(sp.v) + ", " + s2(sp.h));
            line("gainMap.origin(v,h)", s2(og.v) + ", " + s2(og.h));
            line("gainMap.numSamples/bytes", i2(gm->NumSamples()) + " / " + i2(gm->SampleBytes()));
            const real32 *w = gm->MapInputWeights();
            if (w) {
                std::string ws;
                for (int i = 0; i < 5; ++i) ws += (i ? "," : "") + s2(w[i]);
                line("gainMap.weights", ws);
            }
            // SDK has already decoded uint16 + gamma into fp32 Entry(): verify range.
            double gmin = 1e9, gmax = -1e9, gsum = 0; long long cnt = 0;
            for (int r = 0; r < pts.v; ++r)
                for (int c = 0; c < pts.h; ++c)
                    for (uint32 t = 0; t < gm->NumTablePoints(); ++t) {
                        double v = gm->Entry(r, c, t);
                        if (v < gmin) gmin = v;
                        if (v > gmax) gmax = v;
                        gsum += v; ++cnt;
                    }
            line("gainMap.entry.min/max/mean", s2(gmin) + " / " + s2(gmax) + " / " + s2(gsum / (cnt ? cnt : 1)));
        }

        // ---- tone curve ----
        const dng_tone_curve &tc = profile.ToneCurve();
        line("toneCurve.valid", tc.IsValid() ? "yes" : "no");
        line("toneCurve.count", i2(tc.fCoord.size()));
        if (tc.fCoord.size() > 0 && tc.fCoord.size() <= 8) {
            std::string t;
            for (size_t i = 0; i < tc.fCoord.size(); ++i) {
                dng_point_real64 p = tc.fCoord[i];
                t += (i ? " " : "") + std::string("(") + s2(p.h) + "," + s2(p.v) + ")";
            }
            line("toneCurve.points(h,v)", t);
        }

        // ---- RGBTables + semantic masks ----
        line("HasMaskedRGBTables", profile.HasMaskedRGBTables() ? "yes" : "no");
        if (profile.HasMaskedRGBTables()) {
            line("RGBTables.IsNOP", profile.MaskedRGBTables().IsNOP() ? "yes" : "no");
            line("RGBTables.useSequential", profile.MaskedRGBTables().UseSequentialMethod() ? "yes" : "no");
            dng_masked_rgb_table_render_data rd;
            rd.Initialize(*negative.Get(), profile);
            line("renderData.IsNOP", rd.IsNOP() ? "yes" : "no");
            line("renderData.background", (rd.fBackgroundTableData.Get() != nullptr) ? "present" : "none");
            line("renderData.maskedCount", i2(rd.fMaskedTables.size()));
            rd.PrepareRGBtoRGBTableData(host);
            line("renderData.Prepare", "ok");
        }

        // ---- semantic masks ----
        line("semanticMask.count", i2(negative->NumSemanticMasks()));
        for (uint32 i = 0; i < negative->NumSemanticMasks(); ++i) {
            const dng_semantic_mask &m = negative->SemanticMask(i);
                        line("mask[" + i2(i) + "].name", m.fName.Get());
            line("mask[" + i2(i) + "].size",
                 i2(m.fMask ? m.fMask->Bounds().W() : 0) + "x" + i2(m.fMask ? m.fMask->Bounds().H() : 0));
            line("mask[" + i2(i) + "].subArea",
                 i2(m.fMaskSubArea[1]) + "," + i2(m.fMaskSubArea[0]) + "," +
                 i2(m.fMaskSubArea[3]) + "," + i2(m.fMaskSubArea[2]));
        }

        // ---- Stage1/2/3 demosaic chain (the CFA path the plan requires) ----
        negative->ReadStage1Image(host, stream, info);
        line("Stage1Image", negative->Stage1Image() ? "present" : "none");
        negative->BuildStage2Image(host);
        negative->BuildStage3Image(host);
        const dng_image *stage3 = negative->Stage3Image();
        line("Stage3Image", stage3 ? "present" : "none");
        if (stage3) {
            dng_rect b = stage3->Bounds();
            line("Stage3.size/planes", i2(b.W()) + "x" + i2(b.H()) + " / " + i2(stage3->Planes()));
            dng_pixel_buffer buf;
            buf.fPixelType = ttFloat;
            buf.fPlanes = stage3->Planes();
            dng_rect area(b.W()/2, b.H()/2, b.W()/2 + 1, b.H()/2 + 1);
            buf.fArea = area;
            buf.fRowStep = buf.fPlanes;
            buf.fColStep = buf.fPlanes;
            buf.fPlaneStep = 1;
            float pixel[4] = {0,0,0,0};
            buf.fData = pixel;
            stage3->Get(buf);
            line("Stage3.centerRGB", s2(pixel[0]) + ", " + s2(pixel[1]) + ", " + s2(pixel[2]));
        }

        std::printf("RESULT: OK\n");
        return 0;
    } catch (const dng_exception &e) {
        std::printf("RESULT: dng_exception code=%d\n", e.ErrorCode());
        return 1;
    } catch (const std::exception &e) {
        std::printf("RESULT: std::exception %s\n", e.what());
        return 1;
    }
}
