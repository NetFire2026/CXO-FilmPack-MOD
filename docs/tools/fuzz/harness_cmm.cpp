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

    // Grid resolution per axis: 2..64 (the production caller — NativeOutputCmm
    // and cmm.cpp's create — rejects grids outside 2..255), kept small so the
    // derived table length stays bounded. The table always has exactly
    // grid[0]*grid[1]*grid[2]*3 entries, as create requires.
    uint32_t g0 = (data[0] % 63) + 2;
    uint32_t g1 = (data[1] % 63) + 2;
    uint32_t g2 = (data[2] % 63) + 2;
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

    // Three pixels of raw float bit patterns, clamped into the closed range
    // [0, 1] that the JNI render entry enforces with allNormalizedScalar/Neon
    // before it calls the kernel (NaN, infinities and out-of-range values are
    // rejected there). Denormals survive the clamp and stay adversarial.
    float pixels[9];
    for (size_t i = 0; i < 9; ++i) {
        uint32_t bits = 0;
        bits |= static_cast<uint32_t>(data[(i * 4 + 3) % size]);
        bits = (bits << 8) | data[(i * 4 + 4) % size];
        bits = (bits << 8) | data[(i * 4 + 5) % size];
        bits = (bits << 8) | data[(i * 4 + 6) % size];
        float value;
        std::memcpy(&value, &bits, sizeof(float));
        if (!(value >= 0.0f)) value = 0.0f;       // NaN and negatives
        else if (value > 1.0f) value = 1.0f;      // > 1 and +inf
        pixels[i] = value;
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
