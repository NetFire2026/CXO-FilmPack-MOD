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

#include "dng_big_table.h"
#include "dng_bottlenecks.h"
#include "dng_gain_map.h"
#include "dng_image.h"
#include "dng_pixel_buffer.h"
#include "dng_reference.h"
#include "dng_render.h"
#include "dng_tone_curve.h"

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <vector>

namespace cxo_indigo {

// Piecewise-linear view of dng_tone_curve::fCoord on [0,1], SDK semantics:
// inputs outside the coordinate range pin to the endpoint values, matching
// dng_1d_table's domain pinning in DoBaselineRGBTone.
class ToneCurveLut {
    std::vector<float> lut;
public:
    explicit ToneCurveLut(const dng_tone_curve &curve) : lut(4097u, 0.0f) {
        const auto &points = curve.fCoord;
        const size_t count = points.size();
        if (count < 2) {
            for (uint32_t i = 0; i <= 4096u; ++i) lut[i] = float(i) / 4096.0f;
            return;
        }
        for (uint32_t i = 0; i <= 4096u; ++i) {
            const double x = double(i) / 4096.0;
            if (x <= points[0].h) {
                lut[i] = static_cast<float>(points[0].v);
            } else if (x >= points[count - 1].h) {
                lut[i] = static_cast<float>(points[count - 1].v);
            } else {
                size_t segment = 0;
                while (segment + 2 < count && x > points[segment + 1].h) ++segment;
                const double x0 = points[segment].h, y0 = points[segment].v;
                const double x1 = points[segment + 1].h, y1 = points[segment + 1].v;
                lut[i] = static_cast<float>(x1 > x0 ? y0 + (y1 - y0) * (x - x0) / (x1 - x0) : y0);
            }
        }
    }
    float operator()(float x) const {
        const int index = static_cast<int>(std::clamp(x, 0.0f, 1.0f) * 4096.0f + 0.5f);
        return lut[static_cast<size_t>(std::clamp(index, 0, 4096))];
    }
};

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

    int width() const { return bounds.W(); }
    int height() const { return bounds.H(); }
};

// Renders every row, invoking check() before each row and sink(planarRow)
// after each processed row. planarRow is width*3 floats: R | G | B planes.
// Throws dng_exception (user cancellation included) on failure.
template <class Check, class Sink>
void RenderRows(const RowContext &ctx, Check check, Sink sink) {
    const int width = ctx.width();
    const int height = ctx.height();
    const size_t maskedCount = (!ctx.tablesData || ctx.tablesData->IsNOP())
        ? 0 : ctx.tablesData->fMaskedTableData.size();
    const bool useSequential = maskedCount > 0 && ctx.tablesData->fUseSequentialMethod;
    const size_t tempPlanes = useSequential ? maskedCount : maskedCount * 4;

    std::vector<float> row(size_t(width) * 3);      // planar R|G|B
    std::vector<float> temp(tempPlanes * size_t(width));
    float *const out[3] = {row.data(), row.data() + width,
                           row.data() + 2 * width};

    for (int y = 0; y < height; ++y) {
        check();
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
        if (ctx.hasToneCurve)
            for (int x = 0; x < width; ++x)
                for (int c = 0; c < 3; ++c) out[c][x] = ctx.toneLut(out[c][x]);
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
        sink(row.data());
    }
}

} // namespace cxo_indigo

#endif // CXO_INDIGO_RENDER_H
