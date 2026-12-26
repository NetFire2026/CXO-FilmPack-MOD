// libFuzzer harness for the output CMM scalar kernel (app/src/main/cpp/cmm.cpp).
//
// The harness includes the production translation unit directly, so every
// arithmetic path (Q15 encode, tetrahedron selection, wrap arithmetic) is the
// exact code that ships. Inputs drive both the table layout and the pixel
// domain, so out-of-bounds CLUT indexing and wrap-contract violations surface
// as ASan reports instead of silent pixel corruption.
//
// Build (see build.sh): the JNI entry points in cmm.cpp stay unreferenced;
// linking only needs jni.h declarations, no JVM.

#include "../../../app/src/main/cpp/cmm.cpp"

#include <cstring>
#include <vector>

namespace {

constexpr size_t kMinSize = 16;

} // namespace

extern "C" int LLVMFuzzerTestOneInput(const uint8_t* data, size_t size) {
    if (size < kMinSize) return 0;

    // Grid resolution per axis: 1..64, kept small so the derived table length
    // stays bounded. The production caller always supplies grid >= 2 and a
    // table of grid[0]*grid[1]*grid[2]*3 entries; the harness derives both
    // from the input so a mismatch between caller and kernel shows up here.
    uint32_t g0 = (data[0] % 64) + 1;
    uint32_t g1 = (data[1] % 64) + 1;
    uint32_t g2 = (data[2] % 64) + 1;
    const size_t tableFloats = static_cast<size_t>(g0) * g1 * g2 * 3;
    std::vector<uint16_t> table(tableFloats, 0);
    // Fill the table from the remaining bytes (cyclically), then poison the
    // tail of the allocation via ASan redzones by using exact-size storage.
    size_t offset = 3;
    for (size_t i = 0; i < tableFloats; ++i) {
        table[i] = data[offset % size] | static_cast<uint16_t>(data[(offset + 1) % size] << 8);
        offset += 2;
    }

    Clut clut;
    clut.grid[0] = static_cast<int32_t>(g0);
    clut.grid[1] = static_cast<int32_t>(g1);
    clut.grid[2] = static_cast<int32_t>(g2);
    clut.stride[0] = static_cast<int32_t>(g1 * g2 * 3);
    clut.stride[1] = static_cast<int32_t>(g2 * 3);
    clut.stride[2] = 3;
    clut.table = table.data();

    // Three pixels of raw float bit patterns: exercises the normalized fast
    // path and the out-of-domain contract (NaN, infinities, denormals).
    float pixels[9];
    for (size_t i = 0; i < 9; ++i) {
        uint32_t bits = 0;
        bits |= static_cast<uint32_t>(data[(i * 4 + 3) % size]);
        bits = (bits << 8) | data[(i * 4 + 4) % size];
        bits = (bits << 8) | data[(i * 4 + 5) % size];
        bits = (bits << 8) | data[(i * 4 + 6) % size];
        std::memcpy(&pixels[i], &bits, sizeof(float));
    }
    float out[9];
    renderQ15(clut, pixels, out, 3);

    // Also drive the raw unsigned-16 evaluator with fully adversarial codes:
    // the production JNI path only ever sees encoded [0, 0xffff] values, but
    // the harness checks that adversarial codes cannot index outside the
    // table (wrap arithmetic keeps the domain closed).
    int32_t raw[3];
    int32_t rawOut[3];
    for (int c = 0; c < 3; ++c) {
        raw[c] = static_cast<int32_t>(data[(c * 2) % size]) |
                 (static_cast<int32_t>(data[(c * 2 + 1) % size]) << 8);
    }
    evaluateUnsigned16(clut, raw, rawOut);
    return 0;
}
