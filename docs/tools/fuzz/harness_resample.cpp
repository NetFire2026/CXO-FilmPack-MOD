// libFuzzer harness for the linear-light area resampler kernel
// (app/src/main/cpp/resample.cpp). Includes the production translation unit
// directly and replays the create/read geometry that the JNI bridge would
// otherwise receive, with the strip consumer replaced by in-memory rows.
//
// The linear LUT is clamped to the production range [0, 2^24] and weights are
// derived from the same geometry formulas as createState/read, so any ASan
// report corresponds to a real kernel defect rather than an input contract
// the Kotlin caller already rejects.

#include "../../../app/src/main/cpp/resample.cpp"

#include <algorithm>
#include <cstring>
#include <vector>

extern "C" int LLVMFuzzerTestOneInput(const uint8_t* data, size_t size) {
    if (size < 12) return 0;
    auto pick = [&data, size](size_t index, uint32_t modulus) -> uint32_t {
        return (data[index % size] | (data[(index + 1) % size] << 8) |
                (data[(index + 2) % size] << 16) | (data[(index + 3) % size] << 24)) % modulus;
    };

    const int32_t width = static_cast<int32_t>(pick(0, 512)) + 1;
    const int32_t height = static_cast<int32_t>(pick(4, 64)) + 1;
    const int32_t outWidth = static_cast<int32_t>(pick(8, width)) + 1;
    const int32_t outHeight = static_cast<int32_t>(pick(12, 64)) + 1;

    Resampler state;
    state.width = width;
    state.height = height;
    state.outWidth = outWidth;
    state.outHeight = outHeight;
    const int64_t area = static_cast<int64_t>(width) * height;
    state.area = area;
    state.halfArea = area / 2;
    state.invArea = 1.0 / static_cast<double>(area);

    state.fx.resize(static_cast<size_t>(outWidth));
    state.lx.resize(static_cast<size_t>(outWidth));
    state.wf.resize(static_cast<size_t>(outWidth));
    state.wl.resize(static_cast<size_t>(outWidth));
    for (int32_t x = 0; x < outWidth; ++x) {
        // Identical horizontal map to createState: source space is scaled by
        // outWidth so total weight per output column is exactly outWidth.
        const int64_t xStart = static_cast<int64_t>(x) * width;
        const int64_t xEnd = xStart + width;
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
        state.fx[static_cast<size_t>(x)] = first;
        state.lx[static_cast<size_t>(x)] = last;
        state.wf[static_cast<size_t>(x)] = firstWeight;
        state.wl[static_cast<size_t>(x)] = lastWeight;
    }

    // Production table ranges: sRGB linear codes are 0..2^24-1; the binary
    // search thresholds are arbitrary int32 in production too.
    state.linear.resize(256);
    state.thresholds.resize(255);
    for (int i = 0; i < 256; ++i) {
        state.linear[static_cast<size_t>(i)] =
            static_cast<int32_t>(pick(static_cast<size_t>(16 + i * 4), 1u << 24));
    }
    for (int i = 0; i < 255; ++i) {
        state.thresholds[static_cast<size_t>(i)] = static_cast<int32_t>(
            pick(static_cast<size_t>(1040 + i * 4), 0x7fffffffu));
    }
    state.vr.assign(static_cast<size_t>(width), 0);
    state.vg.assign(static_cast<size_t>(width), 0);
    state.vb.assign(static_cast<size_t>(width), 0);
    state.out.assign(static_cast<size_t>(outWidth) * 2, 0);

    // Source rows: the values are arbitrary pixel data (production accepts
    // any ARGB bytes), laid out exactly as the strip consumer supplies them.
    const int32_t rows = std::min(height, 16);
    std::vector<jint> strip(static_cast<size_t>(width) * rows);
    for (size_t i = 0; i < strip.size(); ++i) {
        strip[i] = static_cast<jint>(
            (static_cast<uint32_t>(data[i % size]) << 24) |
            (static_cast<uint32_t>(data[(i + 1) % size]) << 16) |
            (static_cast<uint32_t>(data[(i + 2) % size]) << 8) |
            static_cast<uint32_t>(data[(i + 3) % size]));
    }

    const int32_t outRows = std::min(outHeight, 4);
    for (int32_t row = 0; row < outRows; ++row) {
        const int64_t y = row;
        std::memset(state.vr.data(), 0, static_cast<size_t>(width) * sizeof(int64_t));
        std::memset(state.vg.data(), 0, static_cast<size_t>(width) * sizeof(int64_t));
        std::memset(state.vb.data(), 0, static_cast<size_t>(width) * sizeof(int64_t));
        const int64_t yStart = y * height;
        const int64_t yEnd = yStart + height;
        const int32_t firstY = static_cast<int32_t>(yStart / outHeight);
        const int32_t lastY = static_cast<int32_t>((yEnd - 1) / outHeight);
        for (int32_t sy = firstY; sy <= lastY && sy < rows; ++sy) {
            const int64_t low = std::max(yStart, static_cast<int64_t>(sy) * outHeight);
            const int64_t high = std::min(yEnd, static_cast<int64_t>(sy + 1) * outHeight);
            const int32_t wy = static_cast<int32_t>(high - low);
            accumulateRowLinear(state, strip.data() + static_cast<size_t>(sy) * width,
                state.vr.data(), state.vg.data(), state.vb.data(), width, wy);
        }
        horizontalRow(state, state.out.data());
    }
    return 0;
}
