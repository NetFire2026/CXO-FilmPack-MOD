// Internal bridge to the FlashRaw libraw-compat fallback decoder.
//
// Implemented in flashraw_fallback.cpp, a separate translation unit: the compat
// header declares its own `class LibRaw` and `libraw_data_t` with the same names
// as the vendored LibRaw, so the two headers must never meet. raw_bridge.cpp
// calls this only after the vendored LibRaw path failed with a format-class
// error, preserving bit-identical behaviour for every file LibRaw supports.
//
// Domain semantics are pinned by flashraw-poc/COMPARISON.md (measured on
// DSC06147.ARW, ILCE-6000):
//   * params.adjust_maximum_thr MUST be 0: the compat default (0.75) inflates
//     `color.maximum` to data_maximum and shifts the whole domain by ~1.3%.
//   * compat develops with as-shot white balance normalised to green=1 and
//     scales by `color.maximum` (the file white with thr=0), so
//     code = (raw - black) / maximum * cam_mul_green_norm[c] * 65535.
//   * The wb_max_v2 camera domain therefore needs cameraLinearScale = 1.0, and
//     the sRGB bridge needs a uniform 1 / max(cam_mul) factor before the sRGB
//     OETF (applied by raw_bridge.cpp on the linear cache).
#pragma once

#include <atomic>
#include <cstdint>
#include <string>

namespace cxo_fallback {

enum class Outcome { Decoded, Unsupported, Cancelled, Failed };

struct Metadata {
    int width = 0;
    int height = 0;
    int orientation = 1;
    unsigned bps = 0;
    unsigned warnings = 0;
    unsigned maximum = 0;
    unsigned dataMaximum = 0;
    double wbMax = 1.0;                      // max(cam_mul), green-normalised
    double camMul[4] = {};                   // as recorded, green-normalised
    double preMul[4] = {};                   // cam_mul / wbMax
    std::string model;
    std::string make;
};

// Progress: return nonzero to abort; maps onto the LibRaw progress contract.
Outcome decodeSrgb(const char *in, const char *out, int (*progress)(void *), void *progressData, Metadata &meta);
Outcome decodeCamera(const char *in, const char *out, int (*progress)(void *), void *progressData, Metadata &meta);
bool probe(const char *in, int (*progress)(void *), void *progressData);

inline const char *decoderTag() { return "flashraw-0.7.0"; }

// L18: number of handles deliberately abandoned instead of closed (see
// abandon() in flashraw_fallback.cpp). Bounded (one per rejected file per
// process), exposed only as a diagnostic counter.
uint64_t abandonedHandleCount();

}  // namespace cxo_fallback
