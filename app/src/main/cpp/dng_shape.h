#pragma once

// Independent DNG/TIFF shape probe.
//
// Why not read this from LibRaw: the classes that need it are exactly the ones
// LibRaw refuses to open (lossy DNG with NO_JPEG, JPEG XL Linear DNG without
// USE_DNGSDK). A diagnostic that only works when decoding already succeeded is
// useless; the editor still has to tell the user *what* the file is. So this
// parses the TIFF header directly and never touches a decoder.
//
// Scope is deliberately narrow: only what the UI sentence needs — compression,
// photometric, bit depth, and the raw IFD geometry. Anything unexpected (IFD
// beyond the read window, truncated file, non-TIFF) yields isDng=false and the
// caller keeps its existing behaviour.

#include <cstdint>
#include <string>

namespace cxofilm {
namespace dngshape {

// DNG/ TIFF tag values this probe reports. Only the ones a user-facing
// sentence can distinguish are named.
constexpr uint32_t kCompressionJPEGOldStyle = 7;      // lossless/lossy JPEG, CFA (e.g. BMD)
constexpr uint32_t kCompressionLossyJPEG = 34892;     // Adobe lossy DNG (8-bit linear, DCT)
constexpr uint32_t kCompressionJPEGXL = 52546;        // DNG 1.7 lossy JXL (16-bit linear)
constexpr uint32_t kPhotometricLinearRaw = 34892;     // three-channel linear, not CFA

struct Shape {
    bool isDng = false;          // false: not a DNG, unreadable, or IFD outside the window
    uint32_t compression = 0;    // tag 259 of the raw IFD
    uint32_t photometric = 0;    // tag 262
    uint32_t bitsPerSample = 0;  // tag 258, first channel
    uint32_t samplesPerPixel = 0;// tag 277
    uint32_t width = 0;          // tag 256
    uint32_t height = 0;         // tag 257
    uint32_t version[4] = {0, 0, 0, 0}; // tag 50706, dotted

    // Three-channel linear data: the Bayer path cannot hold it, and LibRaw sets
    // filters=0 for it. Both lossy classes share this.
    bool linearRaw() const { return photometric == kPhotometricLinearRaw; }
    // Lossy in the sense the user picked "lossy compression" in a converter.
    bool lossy() const {
        return compression == kCompressionLossyJPEG || compression == kCompressionJPEGXL;
    }
    // Short codec name for logs and the UI suffix. Empty when not lossy.
    const char *lossyCodec() const {
        if (compression == kCompressionJPEGXL) return "jxl";
        if (compression == kCompressionLossyJPEG) return "jpeg";
        return "";
    }
    // One line for DiagTrace; never used for user-facing text.
    std::string describe() const;
};

// Reads at most kWindowBytes from the head of the file. Thread-safe, no state.
Shape probe(const char *path);

}  // namespace dngshape
}  // namespace cxofilm
