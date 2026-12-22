// FlashRaw libraw-compat fallback decoder. See raw_fallback.h for the contract
// and flashraw-poc/COMPARISON.md for the measured domain semantics.
//
// This TU compiles against the flashraw-libraw-compat headers (vendored at
// vendor/flashraw/include) and must never include the vendored LibRaw: both
// declare `class LibRaw` / `libraw_data_t`. The CMake target pins the include
// order so <libraw/libraw.h> resolves to the compat headers here only.
#include <libraw/libraw.h>

#include "raw_fallback.h"
#include "raw_limits.h"
#include "row_parallel.h"

#include <fcntl.h>
#include <sys/mman.h>
#include <unistd.h>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <stdexcept>
#include <string>
#include <vector>

namespace cxo_fallback {
namespace {

struct Cancelled {};

struct Cb {
    int (*fn)(void *);
    void *ctx;
};

int trampoline(void *data, enum LibRaw_progress, int, int) {
    const auto *cb = static_cast<const Cb *>(data);
    return cb->fn(cb->ctx) ? 1 : 0;
}

void check(int result, const char *stage) {
    if (result == LIBRAW_CANCELLED_BY_CALLBACK) throw Cancelled();
    if (result) throw std::runtime_error(std::string(stage) + ": " + LibRaw::strerror(result));
}

// Same cache mapping as raw_bridge.cpp: headerless RGB16LE, one file per decode.
struct Mapping {
    int fd = -1;
    void *data = MAP_FAILED;
    size_t bytes;
    Mapping(const char *path, size_t size) : bytes(size) {
        fd = ::open(path, O_RDWR | O_CREAT | O_TRUNC, 0600);
        if (fd < 0) throw std::runtime_error("Cannot create RAW cache");
        if (ftruncate(fd, static_cast<off_t>(size))) {
            close(fd); fd = -1;
            throw std::runtime_error("Not enough RAW cache space");
        }
        data = mmap(nullptr, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        if (data == MAP_FAILED) {
            close(fd); fd = -1;
            throw std::runtime_error("Cannot map RAW cache");
        }
    }
    ~Mapping() {
        if (data != MAP_FAILED) munmap(data, bytes);
        if (fd >= 0) close(fd);
    }
};

// A-1: escaping/UTF-8 sanitising now lives in json_utf8.h (cxo_json::escape),
// applied by raw_bridge.cpp when it serialises Metadata into the JSON payload.
// Keeping the raw strings in Metadata avoids escaping them twice.


// FlashRaw's close() is not safe on a handle that never finished a decode: its
// recycle_datastream() frees a datastream the rejected open already released,
// and the double free surfaces as SIGSEGV (SEGV_ACCERR, read) inside ~LibRaw.
// A rejected file (e.g. a three-channel linear DNG) reaches that path with
// probability 1, so a handle whose open was refused is abandoned instead of
// closed. The leak is one handle per rejected file per process, which is
// bounded and far cheaper than a crash in the zoom path.
static std::atomic<uint64_t> gAbandonedHandles{0};
void abandon(LibRaw *raw) { (void)raw; gAbandonedHandles.fetch_add(1, std::memory_order_relaxed); }

// Past a successful unpack the handle owns the decoded sensor data, and
// abandoning it would leak that on every retry: a develop error, a cache that
// cannot be created, an unusable white balance. From there on it is closed like
// a successful one. open_file was accepted, so there is no released datastream
// to free twice, and libraw_close drops the handle's own buffers exactly once.
// A null pointer is a handle openAndUnpack() abandoned before returning.
void discard(LibRaw *raw) { if (raw) delete raw; }

struct Gate {
    int width = 0;
    int height = 0;
    int orientation = 1;
    unsigned bits = 0;
    int cropLeft = 0, cropTop = 0, cropWidth = 0, cropHeight = 0;  // inset crop, frame coords
    bool cameraWb = true;  // false when the body ships no as-shot WB
};

// The single source of truth for the frame dimensions exposed by this decode.
// Used both by fillMeta() and by the developed-size check below, so a change
// to the crop contract cannot make the cache bounds disagree with the metadata.
struct ExpectedSize {
    int width;
    int height;
};
ExpectedSize expectedSize(const Gate &gate) {
    return {gate.cropWidth > 0 ? gate.cropWidth : gate.width,
            gate.cropHeight > 0 ? gate.cropHeight : gate.height};
}

// Bodies without an as-shot WB (e.g. Canon EOS R8 Mark II: cam_mul 0/1/0/0)
// develop through a fixed warm multiplier, shared with raw_bridge.cpp via
// raw_limits.h (C-19) so a switch between decoders never changes the WB.
using cxo_raw::kNoAsShotWbMul;

// Shared open + unpack stage. Throws Cancelled / std::runtime_error.
LibRaw *openAndUnpack(const char *in, const Cb &cb, Gate &gate) {
    auto raw = new LibRaw;
    bool opened = false;
    try {
        raw->imgdata.rawparams.max_raw_memory_mb = cxo_raw::kLibRawMaxMemoryMb;
        raw->set_progress_handler(trampoline, const_cast<Cb *>(&cb));
        check(raw->open_file(in), "RAW metadata");
        opened = true;
        const auto sizes = raw->imgdata.sizes;
        if (!raw->imgdata.idata.filters)
            throw std::runtime_error("Linear or monochrome DNG is outside the Bayer decoder's support");
        // Mirrors raw_bridge.cpp's single LibRaw admission gate as a second
        // line of defence, so a frame above the compat limit can never be
        // unpacked/developed here even if the vendored LibRaw cannot open it.
        // Deliberately not the LP64 frame ceiling: what that library does with
        // a larger frame is unverified, and a rejection inside it is the path
        // abandon() exists for.
        if (uint64_t(sizes.width) * sizes.height > cxo_raw::kCompatMaxPixels)
            throw std::runtime_error("RAW exceeds supported Bayer/64MP range");
        gate.width = sizes.width;
        gate.height = sizes.height;
        gate.orientation = cxo_raw::orientationFromFlip(sizes.flip);
        gate.bits = raw->imgdata.color.raw_bps;
        // The compat develop ignores params.cropbox; apply the same Panasonic
        // inset crop raw_bridge.cpp requests from LibRaw, in the frame domain.
        const auto crop = sizes.raw_inset_crops[0];
        if (crop.cwidth > 0 && crop.cheight > 0 && crop.cleft >= sizes.left_margin && crop.ctop >= sizes.top_margin &&
            unsigned(crop.cleft - sizes.left_margin) + crop.cwidth <= sizes.width &&
            unsigned(crop.ctop - sizes.top_margin) + crop.cheight <= sizes.height) {
            gate.cropLeft = crop.cleft - sizes.left_margin;
            gate.cropTop = crop.ctop - sizes.top_margin;
            gate.cropWidth = crop.cwidth;
            gate.cropHeight = crop.cheight;
        }
        check(raw->unpack(), "RAW unpack");
        // Bodies without an as-shot WB (cam_mul 0/1/0/0, e.g. EOS R8 Mark II)
        // must develop through the daylight pre_mul, mirroring raw_bridge.cpp.
        const auto &cm = raw->imgdata.color.cam_mul;
        gate.cameraWb = cm[0] > 0 && cm[1] > 0 && cm[2] > 0;
        return raw;
    } catch (...) {
        // Only an open_file that was refused leaves a released datastream that
        // libraw_close would free twice; once open succeeded, the handle owns
        // its buffers (including anything unpack already allocated), so it is
        // closed to avoid leaking the decoded frame on every retry.
        if (opened) discard(raw); else abandon(raw);
        throw;
    }
}

void fillMeta(const LibRaw &raw, const Gate &gate, Metadata &meta) {
    const auto size = expectedSize(gate);
    meta.width = size.width;
    meta.height = size.height;
    meta.orientation = gate.orientation;
    meta.bps = gate.bits;
    meta.warnings = raw.imgdata.process_warnings;
    const auto &c = raw.imgdata.color;
    meta.maximum = c.maximum;
    meta.dataMaximum = c.data_maximum;
    for (int i = 0; i < 4; ++i) {
        const double v = c.cam_mul[i];
        meta.camMul[i] = std::isfinite(v) ? v : 0.0;
    }
    // No as-shot WB: the develop stage applied kNoAsShotWbMul. Report its
    // green-normalised ratios (matching raw_bridge.cpp) so the downstream
    // estimate selects daylight on the warm pixels rather than tungsten.
    if (!(meta.camMul[0] > 0 && meta.camMul[1] > 0 && meta.camMul[2] > 0)) {
        if (!gate.cameraWb) {
            const double green = kNoAsShotWbMul[1] > 0 ? double(kNoAsShotWbMul[1]) : 1.0;
            meta.camMul[0] = kNoAsShotWbMul[0] / green;
            meta.camMul[1] = 1.0;
            meta.camMul[2] = kNoAsShotWbMul[2] / green;
            meta.camMul[3] = 1.0;
        } else {
            for (int i = 0; i < 4; ++i)
                meta.camMul[i] = std::isfinite(c.pre_mul[i]) && c.pre_mul[i] > 0 ? double(c.pre_mul[i]) : 0.0;
            if (!(meta.camMul[1] > 0)) meta.camMul[1] = 1;
            if (!(meta.camMul[0] > 0)) meta.camMul[0] = 1;
            if (!(meta.camMul[2] > 0)) meta.camMul[2] = 1;
            for (int i = 0; i < 4; ++i) meta.camMul[i] /= meta.camMul[1];
            meta.camMul[3] = 1;
        }
    }
    // Three-colour CFAs leave cam_mul[3] at zero. LibRaw still reports a usable
    // pre_mul[3] (green for three-colour sensors); mirror that the same way the
    // compat multipliers() does so the metadata's cameraLinearScale and the
    // Kotlin 1/min(preMul) contract stay finite and consistent.
    if (!(meta.camMul[3] > 0.0) && meta.camMul[1] > 0.0) meta.camMul[3] = meta.camMul[1];
    double wbMax = 0.0;
    for (int i = 0; i < 4; ++i) {
        if (meta.camMul[i] > wbMax) wbMax = meta.camMul[i];
    }
    if (!(wbMax > 0.0) || !std::isfinite(wbMax))
        throw std::runtime_error("Invalid camera white-balance scale");
    meta.wbMax = wbMax;
    for (int i = 0; i < 4; ++i) meta.preMul[i] = meta.camMul[i] / wbMax;
    // Raw strings: raw_bridge.cpp escapes them once when it builds the JSON
    // payload (escaping here too double-escaped quotes and backslashes, and
    // escaping twice is not the identity for names such as `A\"B`).
    // Both are fixed-size char arrays inside LibRaw (always non-null and
    // NUL-terminated), so assign directly; a pointer test would warn.
    meta.model = raw.imgdata.idata.model;
    meta.make = raw.imgdata.idata.make;
}

// Copy the developed frame into `dst` (rows of dstWidth*3 samples), applying the
// inset crop. `frame` holds full-width rows of 3-channel RGB16.
void copyFrame(uint16_t *dst, const std::vector<uint16_t> &frame, int frameWidth, const Gate &gate) {
    const auto size = expectedSize(gate);
    const int w = size.width;
    const int h = size.height;
    const int srcX = gate.cropWidth > 0 ? gate.cropLeft : 0;
    const int srcY = gate.cropHeight > 0 ? gate.cropTop : 0;
    // Make the implicit source-layout contract explicit: a short frame must
    // fail here rather than read past the end of the develop buffer.
    if (frameWidth <= 0 || w <= 0 || h <= 0 || srcX < 0 || srcY < 0 ||
        (size_t(srcY + h) * frameWidth + srcX) * 3 > frame.size())
        throw std::runtime_error("RAW developed frame smaller than the admission gate");
    for (int y = 0; y < h; ++y) {
        const auto *src = frame.data() + (size_t(srcY + y) * frameWidth + srcX) * 3;
        std::memcpy(dst + size_t(y) * w * 3, src, size_t(w) * 6);
    }
}

// Common develop stage: params mirror raw_bridge.cpp's LibRaw configuration.
void configure(LibRaw &raw, const Gate &gate) {
    auto &p = raw.imgdata.params;
    p.use_camera_wb = gate.cameraWb ? 1 : 0;
    p.use_auto_wb = 0;
    if (!gate.cameraWb) {
        // Fixed warm WB mirrors raw_bridge.cpp's applyNoAsShotWb(): gray-world
        // auto WB neutralises the scene and the DxO grid then selects tungsten
        // on neutralised pixels (double cooling). Report the same multipliers.
        p.use_camera_wb = 0;
        for (int i = 0; i < 4; ++i) p.user_mul[i] = kNoAsShotWbMul[i];
    }
    p.output_bps = 16;
    p.gamm[0] = 1;
    p.gamm[1] = 1;
    p.no_auto_bright = 1;
    p.bright = 1;
    p.user_qual = 3;  // AHD, same request as the LibRaw path
    p.half_size = 0;
    p.user_flip = 0;
    // Pinned by COMPARISON.md: the compat default 0.75 inflates maximum to
    // data_maximum and shifts the decoded domain by ~1.3%.
    p.adjust_maximum_thr = 0.0f;
}

}  // namespace

// L18: external-linkage diagnostic kept out of the anonymous namespace so the
// declaration in raw_fallback.h resolves to this definition.
uint64_t abandonedHandleCount() { return gAbandonedHandles.load(std::memory_order_relaxed); }

Outcome decodeSrgb(const char *in, const char *out, int (*progress)(void *), void *progressData, Metadata &meta) {
    Cb cb{progress, progressData};
    Gate gate;
    LibRaw *raw = nullptr;
    try {
        raw = openAndUnpack(in, cb, gate);
        configure(*raw, gate);
        raw->imgdata.params.output_color = 1;
        check(raw->dcraw_process(), "RAW develop");
        int w = 0, h = 0, colors = 0, bps = 0;
        raw->get_mem_image_format(&w, &h, &colors, &bps);
        if (w <= 0 || h <= 0 || colors != 3 || bps != 16 || uint64_t(w) * h > cxo_raw::kCompatMaxPixels)
            throw std::runtime_error("Unsupported developed RAW format");
        // copyFrame indexes the develop result with the gate's crop coordinates
        // in the *frame* domain (gate.width x gate.height); the inset crop is
        // applied afterwards by copyFrame. A decoder that returns a different
        // frame grid must be rejected here instead of reading out of bounds.
        if (w != gate.width || h != gate.height)
            throw std::runtime_error("Developed RAW frame disagrees with admission gate");
        fillMeta(*raw, gate, meta);
        const size_t dstW = size_t(meta.width), dstH = size_t(meta.height);
        Mapping cache(out, dstW * dstH * 6);
        auto *pixels = static_cast<uint16_t *>(cache.data);
        if (gate.cropWidth == 0 && size_t(w) == dstW && size_t(h) == dstH) {
            // B-3: without an inset crop the developed frame IS the cache
            // layout, so copy_mem_image writes the mapping directly and the
            // whole-frame heap vector (384 MB at 64 MP) is never allocated.
            check(raw->copy_mem_image(pixels, w * 6, 0), "RAW RGB conversion");
        } else {
            std::vector<uint16_t> frame(size_t(w) * h * 3);
            check(raw->copy_mem_image(frame.data(), w * 6, 0), "RAW RGB conversion");
            copyFrame(pixels, frame, w, gate);
        }
        // Normalize the green-based WB scale to the LibRaw sRGB bridge brightness:
        // compat = LibRaw * max(cam_mul) uniformly (COMPARISON.md).
        const double inv = 1.0 / meta.wbMax;
        // L15: wbMax < 1 makes inv > 1, so the scaled value can exceed 65535.
        // Clamp to the uint16 carrier instead of letting the conversion wrap.
        // Each sample is an independent element-wise function of its input, so
        // row-band parallelism is bit-identical to the serial loop.
        cxo_parallel::forRows(static_cast<int>(dstH), [&](int begin, int end) {
            for (int y = begin; y < end; ++y) {
                auto *row = pixels + size_t(y) * dstW * 3;
                for (size_t x = 0; x < dstW * 3; ++x) {
                    const long value = std::lround(row[x] * inv);
                    row[x] = static_cast<uint16_t>(value < 0 ? 0 : (value > 65535 ? 65535 : value));
                }
            }
        });
        delete raw;
        return Outcome::Decoded;
    } catch (const Cancelled &) {
        discard(raw);
        ::unlink(out);
        return Outcome::Cancelled;
    } catch (const std::exception &) {
        // Any failure (unsupported format, gate, develop error) means the
        // fallback cannot produce output; raw_bridge.cpp rethrows the original
        // LibRaw diagnostic. Cancellation stays distinct.
        discard(raw);
        ::unlink(out);
        return Outcome::Unsupported;
    } catch (...) {
        discard(raw);
        ::unlink(out);
        return Outcome::Failed;
    }
}

Outcome decodeCamera(const char *in, const char *out, int (*progress)(void *), void *progressData, Metadata &meta) {
    Cb cb{progress, progressData};
    Gate gate;
    LibRaw *raw = nullptr;
    try {
        raw = openAndUnpack(in, cb, gate);
        configure(*raw, gate);
        raw->imgdata.params.output_color = 0;
        raw->imgdata.params.highlight = 1;
        check(raw->dcraw_process(), "RAW develop");
        int w = 0, h = 0, colors = 0, bps = 0;
        raw->get_mem_image_format(&w, &h, &colors, &bps);
        if (w <= 0 || h <= 0 || colors != 3 || bps != 16 || uint64_t(w) * h > cxo_raw::kCompatMaxPixels)
            throw std::runtime_error("Unsupported developed RAW format");
        // copyFrame indexes the develop result with the gate's crop coordinates
        // in the *frame* domain (gate.width x gate.height); the inset crop is
        // applied afterwards by copyFrame. A decoder that returns a different
        // frame grid must be rejected here instead of reading out of bounds.
        if (w != gate.width || h != gate.height)
            throw std::runtime_error("Developed RAW frame disagrees with admission gate");
        fillMeta(*raw, gate, meta);
        const size_t dstW = size_t(meta.width), dstH = size_t(meta.height);
        Mapping cache(out, dstW * dstH * 6);
        auto *pixels = static_cast<uint16_t *>(cache.data);
        if (gate.cropWidth == 0 && size_t(w) == dstW && size_t(h) == dstH) {
            // B-3: no inset crop, write the developed frame straight into the
            // mapping instead of staging it in a full-frame heap vector.
            check(raw->copy_mem_image(pixels, w * 6, 0), "RAW camera RGB conversion");
        } else {
            std::vector<uint16_t> frame(size_t(w) * h * 3);
            check(raw->copy_mem_image(frame.data(), w * 6, 0), "RAW camera RGB conversion");
            copyFrame(pixels, frame, w, gate);
        }
        delete raw;
        return Outcome::Decoded;
    } catch (const Cancelled &) {
        discard(raw);
        ::unlink(out);
        return Outcome::Cancelled;
    } catch (const std::exception &) {
        // Any failure (unsupported format, gate, develop error) means the
        // fallback cannot produce output; raw_bridge.cpp rethrows the original
        // LibRaw diagnostic. Cancellation stays distinct.
        discard(raw);
        ::unlink(out);
        return Outcome::Unsupported;
    } catch (...) {
        discard(raw);
        ::unlink(out);
        return Outcome::Failed;
    }
}

bool probe(const char *in, int (*progress)(void *), void *progressData) {
    Cb cb{progress, progressData};
    // Heap-allocated for the same reason as openAndUnpack(): a rejected open
    // must not run ~LibRaw. Nothing is decoded here, so an abandoned handle is
    // small, and an accepted one is closed like any other opened handle.
    auto raw = new LibRaw;
    raw->imgdata.rawparams.max_raw_memory_mb = cxo_raw::kLibRawMaxMemoryMb;
    raw->set_progress_handler(trampoline, &cb);
    if (raw->open_file(in) != LIBRAW_SUCCESS) {
        abandon(raw);
        return false;
    }
    discard(raw);
    return true;
}

}  // namespace cxo_fallback
