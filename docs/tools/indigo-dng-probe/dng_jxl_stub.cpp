// Host-verification stub for dng_jxl.cpp.
// The Indigo golden sample uses CFA + lossless-JPEG masks + uncompressed tables;
// no JXL decode/encode path is exercised. This stub provides just enough symbols
// to link the vendored DNG SDK without pulling in libjxl, and fails loudly if a
// JXL path is ever reached during the probe.
#include "dng_jxl.h"
#include "dng_host.h"
#include "dng_stream.h"
#include "dng_info.h"
#include "dng_image.h"
#include "dng_pixel_buffer.h"
#include "dng_exceptions.h"
#include "dng_bmff.h"

bool ParseJXL(dng_host &, dng_stream &, dng_info &, bool, bool) { return false; }

dng_jxl_decoder::~dng_jxl_decoder() {}
void dng_jxl_decoder::Decode(dng_host &, dng_stream &) { ThrowBadFormat(); }
void dng_jxl_decoder::ProcessExifBox(dng_host &, const std::vector<uint8> &) {}
void dng_jxl_decoder::ProcessXMPBox(dng_host &, const std::vector<uint8> &) {}
void dng_jxl_decoder::ProcessBox(dng_host &, const dng_string &, const std::vector<uint8> &) {}

void EncodeJXL_Tile(dng_host &, dng_stream &, const dng_pixel_buffer &,
                    const dng_jxl_color_space_info &, const dng_jxl_encode_settings &) { ThrowBadFormat(); }
void EncodeJXL_Tile(dng_host &, dng_stream &, const dng_image &,
                    const dng_jxl_color_space_info &, const dng_jxl_encode_settings &) { ThrowBadFormat(); }
void EncodeJXL_Container(dng_host &, dng_stream &, const dng_image &,
                         const dng_jxl_encode_settings &, const dng_jxl_color_space_info &,
                         const dng_metadata *, const bool, const bool, const bool,
                         const dng_bmff_box_list *) { ThrowBadFormat(); }
void EncodeJXL_Container(dng_host &, dng_stream &, const dng_pixel_buffer &,
                         const dng_jxl_encode_settings &, const dng_jxl_color_space_info &,
                         const dng_metadata *, const bool, const bool, const bool,
                         const dng_bmff_box_list *) { ThrowBadFormat(); }
real32 JXLQualityToDistance(uint32) { return 0.0f; }
dng_jxl_encode_settings *JXLQualityToSettings(uint32) { return nullptr; }
void PreviewColorSpaceToJXLEncoding(const PreviewColorSpaceEnum, const uint32,
                                    dng_jxl_color_space_info &) {}
bool SupportsJXL(const dng_image &) { return false; }
