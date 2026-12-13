// Host byte-equivalence verifier for the banded RAW cache writer.
//
// Uses a single BandedLibRaw instance per file, developed once with the exact
// parameters from decodeLibRawCamera(), then converts the SAME developed image
// twice: once through LibRaw::copy_mem_image() (legacy full-buffer path, same
// math as the Android mmap path) and once through the production
// BandedLibRaw::writeCameraCacheBanded() included from raw_banded_cache.h.
// Byte-compares the two buffers in memory.
//
// Build via build.sh; run: verify.exe <raw> [raw ...]

#define _USE_MATH_DEFINES
#include <libraw/libraw.h>
#include "raw_banded_cache.h"

#include <fcntl.h>
#include <unistd.h>

#include <cstdio>
#include <cstdlib>
#include <cstdint>
#include <vector>

namespace {

void check(int result, const char *stage) {
    if (result != LIBRAW_SUCCESS) {
        std::fprintf(stderr, "  %s: %s\n", stage, LibRaw::strerror(result));
        std::exit(2);
    }
}

bool develop(const char *path, LibRaw &raw, int &w, int &h, int &bps) {
    if (raw.open_file(path) != LIBRAW_SUCCESS) return false;
    auto &p = raw.imgdata.params;
    p.use_camera_wb = 1; p.use_auto_wb = 0;
    p.output_color = 0; p.output_bps = 16;
    p.gamm[0] = 1; p.gamm[1] = 1;
    p.no_auto_bright = 1; p.bright = 1; p.highlight = 1;
    p.user_qual = 3; p.half_size = 0; p.user_flip = 0;
    if (!raw.imgdata.idata.filters) { raw.recycle(); return false; }
    const auto sizes = raw.imgdata.sizes;
    const auto crop = sizes.raw_inset_crops[0];
    if (crop.cwidth > 0 && crop.cheight > 0 &&
        crop.cleft >= sizes.left_margin && crop.ctop >= sizes.top_margin &&
        unsigned(crop.cleft - sizes.left_margin) + crop.cwidth <= sizes.width &&
        unsigned(crop.ctop - sizes.top_margin) + crop.cheight <= sizes.height) {
        p.cropbox[0] = crop.cleft - sizes.left_margin;
        p.cropbox[1] = crop.ctop - sizes.top_margin;
        p.cropbox[2] = crop.cwidth;
        p.cropbox[3] = crop.cheight;
    }
    check(raw.unpack(), "unpack");
    check(raw.dcraw_process(), "dcraw_process");
    int colors = 0;
    raw.get_mem_image_format(&w, &h, &colors, &bps);
    return true;
}


}  // namespace

int main(int argc, char **argv) {
    if (argc < 2) {
        std::fprintf(stderr, "usage: verify <raw> [raw ...]\n");
        return 1;
    }
    int failures = 0;
    for (int a = 1; a < argc; ++a) {
        const char *path = argv[a];
        std::printf("[%s]\n", path);
        std::fflush(stdout);

        BandedLibRaw raw;
        int w = 0, h = 0, bps = 0;
        if (!develop(path, raw, w, h, bps)) {
            std::printf("  SKIP (unsupported Bayer RAW)\n");
            std::fflush(stdout);
            continue;
        }

        // --- legacy: copy_mem_image into a full buffer ---
        std::vector<uint16_t> full(size_t(w) * h * 3);
        check(raw.copy_mem_image(full.data(), w * 6, 0), "copy_mem_image");
        const uint8_t *fb = reinterpret_cast<const uint8_t *>(full.data());
        std::vector<uint8_t> legacy(fb, fb + size_t(w) * h * 6);

        // --- new: production banded conversion on the SAME image, in memory ---
        raw.prepare(w);
        const int rows = raw.bandRows(w);
        std::vector<uint16_t> band(size_t(w) * std::min(rows, h) * 3);
        std::vector<uint8_t> banded(size_t(w) * h * 6, 0);
        for (int top = 0; top < h; top += rows) {
            const int count = std::min(rows, h - top);
            raw.convertBand(band, top, count, w, [] {});
            std::memcpy(banded.data() + size_t(top) * w * 6, band.data(), size_t(w) * count * 6);
        }

        const size_t expected = size_t(w) * h * 6;
        bool ok = (legacy.size() == expected && banded.size() == expected && legacy == banded);
        size_t diff = 0;
        if (!ok && legacy.size() == banded.size())
            for (size_t i = 0; i < legacy.size(); ++i)
                if (legacy[i] != banded[i]) { diff = i; break; }
        std::printf("  %dx%d bps=%d expected=%zu legacy=%zu banded=%zu  %s",
                    w, h, bps, expected, legacy.size(), banded.size(),
                    ok ? "IDENTICAL" : "MISMATCH");
        if (!ok) {
            std::printf(" firstDiff=%zu", diff);
            int shown = 0;
            for (size_t i = (diff / 2) * 2; i + 1 < legacy.size() && shown < 6; i += 2) {
                uint16_t lv = uint16_t(legacy[i]) | uint16_t(legacy[i+1]) << 8;
                uint16_t bv = uint16_t(banded[i]) | uint16_t(banded[i+1]) << 8;
                if (lv != bv) {
                    std::printf("\n    word=%zu pixel=%zu chan=%zu legacy=%u banded=%u",
                                i/2, (i/2)/3, (i/2)%3, lv, bv);
                    ++shown;
                }
            }
        }
        std::printf("\n");
        std::fflush(stdout);
        if (!ok) ++failures;
    }
    std::printf("\n%s (%d failure(s))\n", failures ? "FAILED" : "PASSED", failures);
    return failures ? 1 : 0;
}
