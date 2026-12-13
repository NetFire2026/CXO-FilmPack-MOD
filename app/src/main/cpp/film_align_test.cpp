// Host-side bit-exactness check: reads FilmGolden.java output and compares the
// native scalar kernel against the Kotlin HsvFilmLut gold output, float bit by bit.
#include <cfenv>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <vector>

#include "film_kernel.h"

static float fromBits(uint32_t b) { float f; std::memcpy(&f, &b, 4); return f; }
static uint32_t toBits(float f) { uint32_t b; std::memcpy(&b, &f, 4); return b; }

int main(int argc, char** argv) {
    if (argc < 2) { std::fprintf(stderr, "usage: film_align_test <golden.bin>\n"); return 2; }
    std::ifstream in(argv[1], std::ios::binary);
    if (!in) { std::fprintf(stderr, "cannot open golden\n"); return 2; }
    auto readI32 = [&]() -> int {
        unsigned char b[4]; in.read(reinterpret_cast<char*>(b), 4);
        return static_cast<int>((uint32_t(b[0]) << 24) | (uint32_t(b[1]) << 16) |
                                (uint32_t(b[2]) << 8) | uint32_t(b[3]));
    };
    const float strength = fromBits(static_cast<uint32_t>(readI32()));
    const int toneMode = readI32();
    char bwByte = 0; in.read(&bwByte, 1);
    const bool runtimeBw = bwByte != 0;
    const int postChannels = readI32();
    const int tableLen = readI32();
    const int gridFloats = cxofilm::kGridFloats;
    if (tableLen != gridFloats + 3 * cxofilm::kCurveSamples + (postChannels == 3 ? 3 * cxofilm::kCurveSamples : 0)) {
        std::fprintf(stderr, "bad table len %d (post=%d)\n", tableLen, postChannels);
        return 2;
    }
    std::vector<float> tables(tableLen);
    for (int i = 0; i < tableLen; ++i) tables[i] = fromBits(static_cast<uint32_t>(readI32()));
    const int srcLen = readI32();
    std::vector<float> src(srcLen);
    for (int i = 0; i < srcLen; ++i) src[i] = fromBits(static_cast<uint32_t>(readI32()));
    const int dstLen = readI32();
    std::vector<float> gold(dstLen);
    for (int i = 0; i < dstLen; ++i) gold[i] = fromBits(static_cast<uint32_t>(readI32()));
    if (srcLen != dstLen || srcLen % 3 != 0) { std::fprintf(stderr, "bad src/dst\n"); return 2; }

    std::fesetround(FE_TONEAREST);
    const float* inverse = tables.data() + gridFloats;
    const float* post = inverse + cxofilm::kCurveSamples;
    const float* forward = post + cxofilm::kCurveSamples;
    const float* chan = postChannels == 3 ? forward + cxofilm::kCurveSamples : nullptr;
    cxofilm::Tables t{
        tables.data(), inverse, post, forward,
        chan, chan ? chan + cxofilm::kCurveSamples : nullptr,
        chan ? chan + 2 * cxofilm::kCurveSamples : nullptr,
        toneMode, runtimeBw,
    };
    std::vector<float> out(dstLen);
    cxofilm::render(t, src.data(), out.data(), srcLen / 3, strength);

    long long exact = 0, mismatches = 0;
    double maxAbsDiff = 0.0;
    int shown = 0;
    for (int i = 0; i < dstLen; ++i) {
        const uint32_t a = toBits(out[i]), b = toBits(gold[i]);
        if (a == b) { ++exact; continue; }
        ++mismatches;
        const double diff = std::fabs(static_cast<double>(out[i]) - static_cast<double>(gold[i]));
        if (diff > maxAbsDiff) maxAbsDiff = diff;
        if (shown++ < 12) {
            std::printf("MISMATCH[%d] native=%.9g (0x%08x) gold=%.9g (0x%08x) diff=%.3g\n",
                i, out[i], a, gold[i], b, diff);
        }
    }
    std::printf("RESULT exact=%lld/%d mismatches=%lld maxAbsDiff=%.6g\n", exact, dstLen, mismatches, maxAbsDiff);
    return mismatches == 0 ? 0 : 1;
}
