// libFuzzer harness for the film HSV/LUT kernel (app/src/main/cpp/film_kernel.h).
// The kernel is header-only and JNI-free, so the harness links only against
// the production header. Table storage mirrors the packed layout that
// film.cpp receives from Kotlin: grid (kGridFloats) + inverse/post/forward
// curves (+ optional per-channel post curves), with adversarial float bit
// patterns driving every lookup.

#include "../../../app/src/main/cpp/film_kernel.h"

#include <cstring>
#include <vector>

extern "C" int LLVMFuzzerTestOneInput(const uint8_t* data, size_t size) {
    if (size < 32) return 0;
    auto pick = [&data, size](size_t index, uint32_t modulus) -> uint32_t {
        return (static_cast<uint32_t>(data[index % size]) |
                (static_cast<uint32_t>(data[(index + 1) % size]) << 8) |
                (static_cast<uint32_t>(data[(index + 2) % size]) << 16) |
                (static_cast<uint32_t>(data[(index + 3) % size]) << 24)) % modulus;
    };

    // Packed tables exactly as film.cpp lays them out. With channel post
    // curves enabled the buffer needs grid + 6 curve blocks; without, 4.
    const bool channelPost = (data[0] & 1u) != 0;
    const size_t blocks = channelPost ? 3 + 3 : 3 + 1;
    std::vector<float> tables(static_cast<size_t>(cxofilm::kGridFloats) +
        blocks * cxofilm::kCurveSamples, 0.0f);
    for (size_t i = 0; i < tables.size(); ++i) {
        const uint32_t bits = pick(i * 4 + 5, 0xffffffffu);
        std::memcpy(&tables[i], &bits, sizeof(float));
    }

    const float* grid = tables.data();
    const float* inverse = grid + cxofilm::kGridFloats;
    const float* post = inverse + cxofilm::kCurveSamples;
    const float* forward = post + cxofilm::kCurveSamples;
    const float* channelPostR = channelPost ? forward + cxofilm::kCurveSamples : nullptr;
    const float* channelPostG = channelPost ? channelPostR + cxofilm::kCurveSamples : nullptr;
    const float* channelPostB = channelPost ? channelPostG + cxofilm::kCurveSamples : nullptr;
    cxofilm::Tables t{
        grid, inverse, post, forward,
        channelPostR, channelPostG, channelPostB,
        static_cast<int>(data[1] & 1u),
        (data[2] & 1u) != 0,
    };

    // Pixels: raw float bit patterns, including NaN/inf/denormals — the
    // production JNI path validates finiteness before render, and the kernel
    // quantize step is expected to clamp the rest. Any OOB curve/grid access
    // shows up as an ASan report.
    const size_t pixels = 4;
    std::vector<float> source(pixels * 3);
    std::vector<float> destination(pixels * 3, 0.0f);
    for (size_t i = 0; i < source.size(); ++i) {
        const uint32_t bits = pick(static_cast<size_t>(100 + i * 4), 0xffffffffu);
        std::memcpy(&source[i], &bits, sizeof(float));
    }
    const float strength = static_cast<float>(pick(7, 2001u)) / 1000.0f;  // 0.0..2.0
    cxofilm::render(t, source.data(), destination.data(), pixels, strength);
    return 0;
}
