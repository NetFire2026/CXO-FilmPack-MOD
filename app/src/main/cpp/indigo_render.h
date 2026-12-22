#ifndef CXO_INDIGO_RENDER_H
#define CXO_INDIGO_RENDER_H

// Indigo / DNG 1.7 advanced-config row pipeline, shared by the JNI bridge
// (apple_proraw_bridge.cpp) and the host verifier (docs/tools/indigo-render-verify).
//
// Renders Stage3 rows exactly in dng_render's order — zero offset, camera to
// linear ProPhoto (with dng_render's white clip), ProfileGainTableMap,
// baseline exposure, ProfileToneCurve, RGBTables — but stops at linear
// ProPhoto so the prophoto_linear_q15 cache contract and the film pipeline
// downstream stay unchanged. The composition logic mirrors dng_render's
// ProcessRGBTables using only public SDK APIs (Process_32,
// RefMaskedRGBTables32, dng_image::Get).

#include "dng_1d_table.h"
#include "dng_big_table.h"
#include "dng_bottlenecks.h"
#include "dng_gain_map.h"
#include "dng_hue_sat_map.h"
#include "dng_image.h"
#include "dng_pixel_buffer.h"
#include "dng_reference.h"
#include "dng_render.h"
#include "dng_spline.h"
#include "dng_tone_curve.h"

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <vector>

namespace cxo_indigo {

// SDK-equivalent view of dng_tone_curve on [0,1]: dng_render solves the
// profile points with a dng_spline_solver, dng_1d_table samples that function
// at j/4096 and linearly interpolates between samples. For HDR profiles
// (profile.IsHDR()) dng_render also keeps a slope-extension line evaluated at
// 1.0 with the derivative over the last 0.001, used by
// DoBaselineRGBToneOverrange. Inputs below 0 pin to the first sample.
class ToneCurveLut {
    std::vector<float> lut;   // 4097 samples + sentinel, like dng_1d_table
    float slopeY = 0.0f;
    float slope = 0.0f;
public:
    explicit ToneCurveLut(const dng_tone_curve &curve) : lut(4098u, 0.0f) {
        if (curve.IsValid()) {
            dng_spline_solver spline;
            curve.Solve(spline);
            for (uint32_t i = 0; i <= 4096u; ++i) {
                const double x = double(i) * (1.0 / 4096.0);
                lut[i] = static_cast<float>(spline.Evaluate(x));
            }
            const double y1 = spline.Evaluate(1.0);
            const double dy = y1 - spline.Evaluate(1.0 - 0.001);
            slopeY = static_cast<float>(y1);
            slope = static_cast<float>(dy / 0.001);
        } else {
            for (uint32_t i = 0; i <= 4096u; ++i) lut[i] = float(i) / 4096.0f;
            slopeY = 1.0f;
            slope = 1.0f;
        }
        lut[4097] = lut[4096];
    }
    // dng_1d_table::Interpolate restricted to [0,1].
    float interpolate(float x) const {
        const float y = x * 4096.0f;
        const int index = static_cast<int>(y);
        if (index >= 4096) return lut[4096];
        const float z = static_cast<float>(index);
        const float fract = y - z;
        return lut[index] * (1.0f - fract) + lut[index + 1] * fract;
    }
    // Non-HDR BaselineRGBTone: pin the input to [0,1], then table lookup.
    float operator()(float x) const {
        return interpolate(std::clamp(x, 0.0f, 1.0f));
    }
    // ApplyCurveOverrange from dng_render.cpp.
    float applyOverrange(float x) const {
        if (!(x > 1.0f)) return interpolate(x > 0.0f ? x : 0.0f);
        return slopeY + slope * (x - 1.0f);
    }
};

// EncodeOverrange / DecodeOverrange from dng_utils.h (HDR tone encode domain).
inline float encodeOverrange(float x) {
    if (!(x > 0.0f)) x = 0.0f;
    return x * (256.0f + x) / (256.0f * (1.0f + x));
}

inline float decodeOverrange(float x) {
    if (!(x > 0.0f)) x = 0.0f;
    return 16.0f * ((8.0f * x) - 8.0f + std::sqrt(64.0f * x * x - 127.0f * x + 64.0f));
}

// Mirrors DoBaselineRGBToneOverrange: encode RGB, apply the curve in sorted
// channel order with a hue-preserving middle channel, decode back.
inline void applyRgbToneOverrange(const ToneCurveLut &tone, float &r, float &g, float &b) {
    r = encodeOverrange(r);
    g = encodeOverrange(g);
    b = encodeOverrange(b);
    float rr, gg, bb;
    const auto rgbTone = [&](float hi, float mid, float lo,
                             float &hiOut, float &midOut, float &loOut) {
        hiOut = tone.applyOverrange(hi);
        loOut = tone.applyOverrange(lo);
        midOut = loOut + ((hiOut - loOut) * (mid - lo) / (hi - lo));
    };
    if (r >= g) {
        if (g > b) {
            rgbTone(r, g, b, rr, gg, bb);           // Case 1: r >= g > b
        } else if (b > r) {
            rgbTone(b, r, g, bb, rr, gg);           // Case 2: b > r >= g
        } else if (b > g) {
            rgbTone(r, b, g, rr, bb, gg);           // Case 3: r >= b > g
        } else {
            rr = tone.applyOverrange(r);            // Case 4: r >= g == b
            gg = tone.applyOverrange(g);
            bb = gg;
        }
    } else {
        if (r >= b) {
            rgbTone(g, r, b, gg, rr, bb);           // Case 5: g > r >= b
        } else if (b > g) {
            rgbTone(b, g, r, bb, gg, rr);           // Case 6: b > g > r
        } else {
            rgbTone(g, b, r, gg, bb, rr);           // Case 7: g >= b > r
        }
    }
    r = decodeOverrange(rr);
    g = decodeOverrange(gg);
    b = decodeOverrange(bb);
}

// Everything the row loop needs. Built once by the caller after demosaic.
struct RowContext {
    const dng_image *image = nullptr;   // Stage3, 3 planes
    dng_rect bounds;
    float clip[3] = {0, 0, 0};          // dng_render's cameraWhite clip
    float matrix[3][3] = {};            // camera -> linear ProPhoto
    const dng_gain_table_map *pgtm = nullptr;
    float exposureWeightGain = 1.0f;
    float baselineScale = 1.0f;
    bool hasToneCurve = false;
    ToneCurveLut toneLut{dng_tone_curve()};
    bool hasBlack = false;
    double zeroOffset = 0.0;            // dng_function_zero_offset fields
    double zeroScale = 1.0;
    const dng_masked_rgb_table_render_data *tablesData = nullptr;
    bool overrange = false;
    // ProfileHueSatMapData1 (interpolated to the shot's white point) and
    // ProfileLookTableData. Both are dng_render's own steps, applied at the
    // same two points of the row: the hue/sat map right after camera->ProPhoto
    // (dng_render.cpp:1911), the look table right after baseline exposure and
    // before the tone curve (dng_render.cpp:1990). The encode/decode tables are
    // the sRGB pair for encoding_sRGB profiles and null for encoding_Linear, as
    // BuildHueSatMapEncodingTable builds them.
    const dng_hue_sat_map *hueSatMap = nullptr;
    const dng_1d_table *hueSatEncode = nullptr;
    const dng_1d_table *hueSatDecode = nullptr;
    const dng_hue_sat_map *lookTable = nullptr;
    const dng_1d_table *lookEncode = nullptr;
    const dng_1d_table *lookDecode = nullptr;

    int width() const { return bounds.W(); }
    int height() const { return bounds.H(); }
};

// Per-thread row buffers. One scratch is reused for every row a thread
// renders; the parallel writer (apple_proraw_bridge.cpp, P10-3) gives each
// worker its own scratch so rows are independent of each other.
struct RowScratch {
    std::vector<float> row;    // width*3 planar R|G|B
    std::vector<float> temp;   // tempPlanes*width
};

// Table-driven row state, derived once per call from ctx.
struct RowTables {
    size_t maskedCount = 0;
    bool useSequential = false;
    size_t tempPlanes = 0;
};

inline RowTables PrepareRowTables(const RowContext &ctx) {
    RowTables tables;
    tables.maskedCount = (!ctx.tablesData || ctx.tablesData->IsNOP())
        ? 0 : ctx.tablesData->fMaskedTableData.size();
    tables.useSequential = tables.maskedCount > 0 && ctx.tablesData->fUseSequentialMethod;
    tables.tempPlanes = tables.useSequential ? tables.maskedCount : tables.maskedCount * 4;
    return tables;
}

inline void PrepareRowScratch(const RowContext &ctx, const RowTables &tables,
                              RowScratch &scratch) {
    scratch.row.assign(size_t(ctx.width()) * 3, 0.0f);
    scratch.temp.assign(tables.tempPlanes * size_t(ctx.width()), 0.0f);
}

// Renders row y (offset from ctx.bounds.t) in place: reads the Stage3 row,
// applies zero offset, camera->ProPhoto, hue/sat map, gain map, baseline
// exposure, look table, tone curve and RGBTables, leaving linear ProPhoto in
// scratch.row (planar R|G|B). Depends only on (ctx, y) and scratch, so
// different rows can run concurrently on separate scratches.
inline void RenderRow(const RowContext &ctx, int y, const RowTables &tables,
                      RowScratch &scratch) {
    const int width = ctx.width();
    const size_t maskedCount = tables.maskedCount;
    const bool useSequential = tables.useSequential;
    const size_t tempPlanes = tables.tempPlanes;
    std::vector<float> &row = scratch.row;
    std::vector<float> &temp = scratch.temp;
    float *const out[3] = {row.data(), row.data() + width,
                           row.data() + 2 * width};
    {
        const dng_rect rowArea(ctx.bounds.t + y, ctx.bounds.l,
                               ctx.bounds.t + y + 1, ctx.bounds.r);
        dng_pixel_buffer src;
        src.fArea = rowArea;
        src.fPlane = 0; src.fPlanes = 3;
        src.fColStep = 1; src.fPlaneStep = width; src.fRowStep = width * 3;
        src.fPixelType = ttFloat; src.fPixelSize = 4;
        src.fData = row.data();
        ctx.image->Get(src);
        for (int x = 0; x < width; ++x) {
            float v[3];
            for (int c = 0; c < 3; ++c) {
                v[c] = out[c][x];
                if (ctx.hasBlack)
                    v[c] = static_cast<float>(
                        std::clamp((v[c] - ctx.zeroOffset) * ctx.zeroScale, 0.0, 1.0));
            }
            // Camera-native to linear ProPhoto with dng_render's white clip.
            const float a = std::min(v[0], ctx.clip[0]);
            const float b = std::min(v[1], ctx.clip[1]);
            const float w = std::min(v[2], ctx.clip[2]);
            for (int c = 0; c < 3; ++c)
                out[c][x] = ctx.matrix[c][0] * a + ctx.matrix[c][1] * b +
                            ctx.matrix[c][2] * w;
        }
        // ProfileHueSatMap, in the same place dng_render applies it: after the
        // camera-to-working-space matrix and before the gain map.
        if (ctx.hueSatMap) {
            DoBaselineHueSatMap(out[0], out[1], out[2], out[0], out[1], out[2],
                                uint32_t(width), *ctx.hueSatMap,
                                ctx.hueSatEncode, ctx.hueSatDecode, ctx.overrange);
        }
        // ProfileGainTableMap before exposure, per dng_render's order.
        if (ctx.pgtm) {
            DoBaselineProfileGainTableMap(out[0], out[1], out[2],
                                          out[0], out[1], out[2],
                                          uint32_t(width), ctx.bounds.t + y, ctx.bounds.l,
                                          ctx.bounds, ctx.exposureWeightGain,
                                          *ctx.pgtm, ctx.overrange);
        }
        for (int x = 0; x < width; ++x)
            for (int c = 0; c < 3; ++c) out[c][x] *= ctx.baselineScale;
        // ProfileLookTable, between the exposure step and the tone curve.
        if (ctx.lookTable) {
            DoBaselineHueSatMap(out[0], out[1], out[2], out[0], out[1], out[2],
                                uint32_t(width), *ctx.lookTable,
                                ctx.lookEncode, ctx.lookDecode, ctx.overrange);
        }
        if (ctx.hasToneCurve) {
            if (ctx.overrange) {
                for (int x = 0; x < width; ++x)
                    applyRgbToneOverrange(ctx.toneLut, out[0][x], out[1][x], out[2][x]);
            } else {
                for (int x = 0; x < width; ++x)
                    for (int c = 0; c < 3; ++c) out[c][x] = ctx.toneLut(out[c][x]);
            }
        }
        // RGBTables: public-API equivalent of dng_render's ProcessRGBTables.
        if (maskedCount > 0 || (ctx.tablesData && ctx.tablesData->fBackgroundTableData.Get())) {
            dng_pixel_buffer buffer;
            buffer.fArea = rowArea;
            buffer.fPlane = 0; buffer.fPlanes = 3;
            buffer.fColStep = 1; buffer.fPlaneStep = width; buffer.fRowStep = width * 3;
            buffer.fPixelType = ttFloat; buffer.fPixelSize = 4;
            buffer.fData = row.data();
            if (useSequential) {
                // Sequential method: one plane per transform holds the semantic
                // mask (or the dynamically-computed background mask); tables
                // apply in-place in order.
                dng_pixel_buffer tempBuffer;
                tempBuffer.fArea = rowArea;
                tempBuffer.fPlane = 0; tempBuffer.fPlanes = uint32_t(maskedCount);
                tempBuffer.fColStep = 1; tempBuffer.fPlaneStep = width;
                tempBuffer.fRowStep = int32_t(maskedCount * size_t(width));
                tempBuffer.fPixelType = ttFloat; tempBuffer.fPixelSize = 4;
                tempBuffer.fData = temp.data();
                int32_t backgroundIndex = -1;
                for (size_t i = 0; i < maskedCount; ++i) {
                    dng_pixel_buffer maskBuffer = tempBuffer;
                    maskBuffer.fData = maskBuffer.DirtyPixel(rowArea.t, rowArea.l,
                                                             uint32_t(i));
                    maskBuffer.fPlanes = 1;
                    if (ctx.tablesData->fMaskedTables[i].second.fMask)
                        ctx.tablesData->fMaskedTables[i].second.fMask->Get(maskBuffer,
                            dng_image::edge_repeat);
                    else
                        backgroundIndex = int32_t(i); // background: no mask image
                }
                if (backgroundIndex >= 0) {
                    for (int x = 0; x < width; ++x) {
                        float sum = 0.0f;
                        for (size_t t = 0; t < maskedCount; ++t)
                            if (int32_t(t) != backgroundIndex)
                                sum += temp[t * size_t(width) + size_t(x)];
                        temp[size_t(backgroundIndex) * size_t(width) + size_t(x)] =
                            1.0f - std::min(1.0f, sum);
                    }
                }
                for (size_t i = 0; i < maskedCount; ++i)
                    ctx.tablesData->fMaskedTableData[i]->Process_32(buffer, &tempBuffer,
                        uint32_t(i), rowArea, 0, ctx.overrange);
            } else if (maskedCount > 0) {
                // Weighted Sum Method: 4 planes per transform (RGB + mask).
                dng_pixel_buffer tempBuffer;
                tempBuffer.fArea = rowArea;
                tempBuffer.fPlane = 0; tempBuffer.fPlanes = uint32_t(tempPlanes);
                tempBuffer.fColStep = 1; tempBuffer.fPlaneStep = width;
                tempBuffer.fRowStep = int32_t(tempPlanes * size_t(width));
                tempBuffer.fPixelType = ttFloat; tempBuffer.fPixelSize = 4;
                tempBuffer.fData = temp.data();
                for (size_t i = 0; i < maskedCount; ++i) {
                    const uint32_t dstPlane = uint32_t(4 * i);
                    tempBuffer.CopyArea(buffer, rowArea, 0, dstPlane, 3);
                    ctx.tablesData->fMaskedTableData[i]->Process_32(tempBuffer, nullptr, 0,
                                                                    rowArea, dstPlane,
                                                                    ctx.overrange);
                }
                if (ctx.tablesData->fBackgroundTableData.Get())
                    ctx.tablesData->fBackgroundTableData->Process_32(buffer, nullptr, 0,
                                                                     rowArea, 0,
                                                                     ctx.overrange);
                for (size_t i = 0; i < maskedCount; ++i) {
                    dng_pixel_buffer maskBuffer = tempBuffer;
                    maskBuffer.fData = maskBuffer.DirtyPixel(rowArea.t, rowArea.l,
                                                             uint32_t(4 * i + 3));
                    maskBuffer.fPlanes = 1;
                    if (ctx.tablesData->fMaskedTables[i].second.fMask)
                        ctx.tablesData->fMaskedTables[i].second.fMask->Get(maskBuffer,
                            dng_image::edge_repeat);
                }
                RefMaskedRGBTables32(out[0], out[1], out[2],
                                     &temp[0], &temp[size_t(width)],
                                     &temp[2 * size_t(width)],
                                     &temp[3 * size_t(width)],
                                     uint32_t(maskedCount),
                                     width * 3,
                                     int32_t(tempPlanes * size_t(width)),
                                     width,
                                     1, uint32_t(width));
            } else {
                // Background table only.
                ctx.tablesData->fBackgroundTableData->Process_32(buffer, nullptr, 0,
                                                                 rowArea, 0, ctx.overrange);
            }
        }
    }
}

// Renders every row, invoking check() before each row and sink(planarRow)
// after each processed row. planarRow is width*3 floats: R | G | B planes.
// Throws dng_exception (user cancellation included) on failure.
template <class Check, class Sink>
void RenderRows(const RowContext &ctx, Check check, Sink sink) {
    const RowTables tables = PrepareRowTables(ctx);
    RowScratch scratch;
    PrepareRowScratch(ctx, tables, scratch);
    const int height = ctx.height();
    for (int y = 0; y < height; ++y) {
        check();
        RenderRow(ctx, y, tables, scratch);
        sink(scratch.row.data());
    }
}

} // namespace cxo_indigo

#endif // CXO_INDIGO_RENDER_H
