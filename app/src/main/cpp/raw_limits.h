// Admission ceilings shared by the RAW bridges.
//
// The frame ceiling is coupled to the Kotlin RGB16 cache budget in
// RawSrgb16Photo.kt, which must cover the same number of pixels at six bytes
// each; change the two together.
#pragma once

#include <cstdint>

namespace cxo_raw {

// Largest Bayer frame the vendored LibRaw and DNG SDK decoders admit. The bound
// exists for the decode buffers, not for the decoders: dcraw_process allocates
// eight bytes per pixel and the DNG SDK roughly four times that. 64 MP (a
// 512 MB image) is kept on 32-bit builds, whose address space cannot hold much
// more; LP64 devices have the room for medium-format frames and admit 200 MP
// (1.6 GB image plus 0.4 GB raw).
inline constexpr uint64_t kMaxFramePixels =
#if defined(__LP64__)
    200'000'000ULL;
#else
    64'000'000ULL;
#endif

// LibRaw's per-instance allocation ceiling (rawparams.max_raw_memory_mb).
// LP64 builds admit 200 MP frames above, whose float DNG buffers and
// dcraw_process workspace exceed the old 768 MB cap; keep LibRaw's own 2048 MB
// default there. 32-bit builds stay at 768 MB because their 64 MP ceiling
// never needs more. Mirrors iOS 1.1.2's 768 -> 1280 raise, sized for this
// tree's larger 200 MP admission.
#if defined(__LP64__)
inline constexpr unsigned kLibRawMaxMemoryMb = 2048;
#else
inline constexpr unsigned kLibRawMaxMemoryMb = 768;
#endif

// The FlashRaw compat decoder's admission limit, kept as it was: that library
// is a prebuilt archive (vendor/flashraw/<abi>/libraw.a) whose behaviour above
// this size is unverified, so raw_bridge.cpp rejects a larger frame before the
// compat decoder is entered and sends it to the vendored LibRaw instead.
inline constexpr uint64_t kCompatMaxPixels = 64'000'000ULL;

// Largest embedded JPEG preview returned whole to Java and decoded there.
// Full-size previews reach some tens of MB on high-resolution bodies; past
// this it is not a thumbnail, and admitting it would only move the failure
// from a clear refusal to an allocation.
inline constexpr uint64_t kMaxEmbeddedJpegBytes = 64ULL * 1024ULL * 1024ULL;

// C-19: one definition shared by raw_bridge.cpp (vendored LibRaw path) and
// flashraw_fallback.cpp (FlashRaw compat path). Both decoders apply this same
// warm daylight multiplier to bodies without an as-shot WB (cam_mul 0/1/0/0,
// e.g. Canon EOS R8 Mark II); a drift between two copies would silently change
// the white balance when a frame switches decoder.
inline constexpr float kNoAsShotWbMul[4] = {1.616f, 1.0f, 1.402f, 1.0f};

// LibRaw `sizes.flip` (0..7) to EXIF orientation (1..8); anything unexpected
// reports orientation 1. Shared so both decoders agree on the mapping.
inline constexpr int kOrientationFromFlip[8] = {1, 2, 4, 3, 5, 8, 6, 7};

inline constexpr int orientationFromFlip(int flip) {
    return flip >= 0 && flip < 8 ? kOrientationFromFlip[flip] : 1;
}

}  // namespace cxo_raw
