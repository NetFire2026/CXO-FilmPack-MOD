// Banded RGB16 RAW cache writer shared by the Android bridge and the host
// byte-equivalence verifier (docs/tools/banded-cache-verify).
//
// Reproduces LibRaw::copy_mem_image()'s RGB16 conversion one row band at a
// time, so peak dirty page cache stays near 1 MiB instead of h*w*6 bytes.
// Pixel math, curve state and index order are copied verbatim from
// vendor/libraw/src/postprocessing/mem_image.cpp so the bytes are identical
// to the mmap + copy_mem_image() path (see docs/raw-banded-cache-write-plan.md).
#pragma once

#include <libraw/libraw.h>

#include <algorithm>
#include <cerrno>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <stdexcept>
#include <unistd.h>
#include <vector>

#if defined(__ANDROID__)
#include <sys/system_properties.h>
#endif

// Banded cache write is the default. debug.cxo.rawcache=mmap (or
// CXO_RAWCACHE=mmap on host) restores the legacy mmap + copy_mem_image path
// for A/B byte-equivalence checks and as a one-switch rollback.
inline bool bandedCacheWrite() {
#if defined(__ANDROID__)
    char value[32] = {0};
    if (__system_property_get("debug.cxo.rawcache", value) > 0)
        return std::strcmp(value, "mmap") != 0;
#else
    if (const char *env = std::getenv("CXO_RAWCACHE"))
        return std::strcmp(env, "mmap") != 0;
#endif
    return true;
}

// Write-only cache file; deliberately no mapping.
struct CacheFile {
    int fd = -1;
    explicit CacheFile(const char *path, size_t size) {
        fd = ::open(path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
        if (fd < 0) throw std::runtime_error("Cannot create RAW cache");
        if (ftruncate(fd, static_cast<off_t>(size))) {
            close(fd);
            fd = -1;
            throw std::runtime_error("Not enough RAW cache space");
        }
    }
    ~CacheFile() { if (fd >= 0) close(fd); }
    CacheFile(const CacheFile &) = delete;
    CacheFile &operator=(const CacheFile &) = delete;
};

inline void writeFully(int fd, const void *data, size_t bytes) {
    const auto *p = static_cast<const unsigned char *>(data);
    while (bytes) {
        const ssize_t written = ::write(fd, p, bytes);
        if (written > 0) {
            p += written;
            bytes -= static_cast<size_t>(written);
            continue;
        }
        if (written < 0 && errno == EINTR) continue;
        throw std::runtime_error("Cannot write RAW cache");
    }
}

// Derives from LibRaw only to reach protected gamma_curve() and flip_index().
class BandedLibRaw : public LibRaw {
public:
    // Convert one row band into `band` (w*count*3 uint16, RGB interleaved).
    // Reproduces copy_mem_image()'s inner loop exactly.
    template <class Check>
    void convertBand(std::vector<uint16_t> &band, int top, int count, int w, Check check) {
        const auto &curve = imgdata.color.curve;
        size_t out = 0;
        for (int y = 0; y < count; ++y) {
            if ((y & 31) == 0) check();
            const int base = flip_index(top + y, 0);
            for (int x = 0; x < w; ++x) {
                const auto &src = imgdata.image[base + x];
                band[out++] = curve[src[0]];
                band[out++] = curve[src[1]];
                band[out++] = curve[src[2]];
            }
        }
    }

    // One-time setup: validate params and reproduce copy_mem_image()'s curve.
    void prepare(int w) {
        const auto &p = imgdata.params;
        if (p.output_bps != 16 || imgdata.idata.colors != 3 ||
            p.no_auto_bright != 1 || p.bright != 1 ||
            p.gamm[0] != 1 || p.gamm[1] != 1)
            throw std::runtime_error("Unsupported camera cache conversion parameters");
        // dcraw_process() always allocates the histogram, so copy_mem_image()
        // recomputes the curve with t_white = 0x2000 under these parameters
        // (highlight=1, no_auto_bright=1). Reproduce that call, not the curve
        // left over from dcraw_process().
        constexpr int t_white = 0x2000;
        gamma_curve(p.gamm[0], p.gamm[1], 2, int((t_white << 3) / p.bright));
        if (imgdata.sizes.flip)
            throw std::runtime_error("Unexpected non-zero flip in camera cache");
        if (imgdata.sizes.iwidth != w)
            throw std::runtime_error("Cache width does not match image stride");
    }

    int bandRows(int w) const {
        const size_t budget = 1024u * 1024u;
        return std::max(1, int(budget / (size_t(w) * 6)));
    }

    // Production path: write bands straight to the cache fd.
    template <class Check>
    void writeCameraCacheBanded(int fd, int w, int h, Check check) {
        prepare(w);
        const int rows = bandRows(w);
        std::vector<uint16_t> band(size_t(w) * std::min(rows, h) * 3);
        for (int top = 0; top < h; top += rows) {
            check();
            const int count = std::min(rows, h - top);
            convertBand(band, top, count, w, check);
            writeFully(fd, band.data(), size_t(w) * count * 6);
        }
        check();
    }
};
