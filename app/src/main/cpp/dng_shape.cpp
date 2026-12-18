#include "dng_shape.h"

#include <cstdio>
#include <cstring>
#include <vector>

namespace cxofilm {
namespace dngshape {
namespace {

// Every sample that motivated this probe keeps its raw IFD inside the first
// 320 KB (ACR full-size at 155–203 KB, Adobe 5D3 at 197 KB). 1 MiB leaves room
// for deeper SubIFD chains without ever touching the pixel data, which is the
// point: a 73 MB ARW must not be read to answer a metadata question.
constexpr size_t kWindowBytes = 1u << 20;

// TIFF field types this probe reads.
constexpr uint16_t kTypeByte = 1;
constexpr uint16_t kTypeShort = 3;
constexpr uint16_t kTypeLong = 4;

struct Reader {
    const uint8_t *data = nullptr;
    size_t size = 0;
    bool bigEndian = false;

    bool valid(size_t offset, size_t length) const {
        return offset <= size && length <= size - offset;
    }

    uint16_t u16(size_t offset) const {
        if (!valid(offset, 2)) return 0;
        const uint8_t *p = data + offset;
        return bigEndian ? uint16_t((p[0] << 8) | p[1]) : uint16_t(p[0] | (p[1] << 8));
    }

    uint32_t u32(size_t offset) const {
        if (!valid(offset, 4)) return 0;
        const uint8_t *p = data + offset;
        if (bigEndian)
            return (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | p[3];
        return (uint32_t(p[3]) << 24) | (uint32_t(p[2]) << 16) | (uint32_t(p[1]) << 8) | p[0];
    }

    static uint32_t typeSize(uint16_t type) {
        switch (type) {
            case kTypeByte: return 1;
            case kTypeShort: return 2;
            case kTypeLong: return 4;
            default: return 0;
        }
    }
};

struct IfdEntry {
    uint16_t tag = 0;
    uint16_t type = 0;
    uint32_t count = 0;
    uint32_t valueOffset = 0;  // already resolved: inline or pointed-to
    bool inlineValue = false;
};

// Reads the first entry with `tag`; ignores duplicates (TIFF requires unique
// tags, and a malformed file must not make us pick arbitrarily).
bool find(const Reader &reader, size_t ifdOffset, uint16_t tag, IfdEntry *out) {
    if (!reader.valid(ifdOffset, 2)) return false;
    const uint32_t count = reader.u16(ifdOffset);
    if (count > 4096) return false;  // same sanity bound LibRaw uses
    const size_t entries = ifdOffset + 2;
    if (!reader.valid(entries, size_t(count) * 12)) return false;
    for (uint32_t i = 0; i < count; ++i) {
        const size_t base = entries + size_t(i) * 12;
        if (reader.u16(base) != tag) continue;
        out->tag = tag;
        out->type = reader.u16(base + 2);
        out->count = reader.u32(base + 4);
        const uint32_t size = Reader::typeSize(out->type);
        if (!size || out->count == 0) return false;
        const uint64_t bytes = uint64_t(size) * out->count;
        out->inlineValue = bytes <= 4;
        out->valueOffset = out->inlineValue ? base + 8 : reader.u32(base + 8);
        return reader.valid(out->valueOffset, out->inlineValue ? size_t(bytes) : size_t(bytes));
    }
    return false;
}

uint32_t scalar(const Reader &reader, size_t ifdOffset, uint16_t tag, uint32_t fallback = 0) {
    IfdEntry entry;
    if (!find(reader, ifdOffset, tag, &entry)) return fallback;
    if (entry.type == kTypeShort) return reader.u16(entry.valueOffset);
    if (entry.type == kTypeLong) return reader.u32(entry.valueOffset);
    if (entry.type == kTypeByte) return reader.valid(entry.valueOffset, 1) ? reader.data[entry.valueOffset] : fallback;
    return fallback;
}

void readVersion(const Reader &reader, size_t ifdOffset, uint32_t (&version)[4]) {
    IfdEntry entry;
    if (!find(reader, ifdOffset, 50706, &entry)) return;
    if (entry.type != kTypeByte || entry.count < 4) return;
    for (int i = 0; i < 4; ++i) {
        const size_t offset = entry.valueOffset + size_t(i);
        if (!reader.valid(offset, 1)) return;
        version[i] = reader.data[offset];
    }
}

// A DNG stores the real pixels in a SubIFD while IFD0 is a small preview. Pick
// the largest NewSubfileType==0 image; previews carry 1 and lose even when they
// are full-size (Adobe writes a full-resolution JPEG preview in some files).
struct Candidate {
    size_t offset = 0;
    uint32_t width = 0;
    uint32_t height = 0;
    bool found = false;
};

void consider(const Reader &reader, size_t ifdOffset, Candidate *best, bool *anyEncoded) {
    IfdEntry compression;
    if (!find(reader, ifdOffset, 259, &compression)) return;
    *anyEncoded = true;
    const uint32_t subfile = scalar(reader, ifdOffset, 254, 0);
    if (subfile != 0) return;
    const uint32_t width = scalar(reader, ifdOffset, 256);
    const uint32_t height = scalar(reader, ifdOffset, 257);
    if (!width || !height) return;
    const uint64_t area = uint64_t(width) * height;
    const uint64_t bestArea = uint64_t(best->width) * best->height;
    if (best->found && area < bestArea) return;
    best->offset = ifdOffset;
    best->width = width;
    best->height = height;
    best->found = true;
}

}  // namespace

std::string Shape::describe() const {
    if (!isDng) return "dng=none";
    char text[160];
    std::snprintf(text, sizeof(text),
                  "dng=%u.%u.%u.%u comp=%u photometric=%u bps=%u spp=%u %ux%u",
                  version[0], version[1], version[2], version[3], compression, photometric,
                  bitsPerSample, samplesPerPixel, width, height);
    return text;
}

Shape probe(const char *path) {
    Shape shape;
    if (!path || !*path) return shape;
    FILE *file = std::fopen(path, "rb");
    if (!file) return shape;
    std::vector<uint8_t> window(kWindowBytes);
    const size_t got = std::fread(window.data(), 1, window.size(), file);
    std::fclose(file);
    if (got < 16) return shape;

    Reader reader;
    reader.data = window.data();
    reader.size = got;
    if (window[0] == 'I' && window[1] == 'I') {
        reader.bigEndian = false;
    } else if (window[0] == 'M' && window[1] == 'M') {
        reader.bigEndian = true;
    } else {
        return shape;  // not TIFF: CR3/NEF/ARW containers are not DNG anyway
    }
    if (reader.u16(2) != 42) return shape;

    const size_t ifd0 = reader.u32(4);
    if (!reader.valid(ifd0, 2)) return shape;

    Candidate best;
    bool anyEncoded = false;
    consider(reader, ifd0, &best, &anyEncoded);

    IfdEntry subIfds;
    if (find(reader, ifd0, 330, &subIfds)) {
        const uint32_t stride = Reader::typeSize(subIfds.type);
        if (stride == 4) {
            // Guard against a corrupt count claiming more entries than the
            // window can hold; still scan the part that is valid.
            uint32_t count = subIfds.count;
            if (count > 8) count = 8;
            for (uint32_t i = 0; i < count; ++i) {
                const size_t slot = subIfds.valueOffset + size_t(i) * 4;
                if (!reader.valid(slot, 4)) break;
                consider(reader, reader.u32(slot), &best, &anyEncoded);
            }
        }
    }

    if (!anyEncoded) return shape;  // TIFF, but no image IFD in the window
    const size_t raw = best.found ? best.offset : ifd0;
    shape.isDng = true;
    shape.compression = scalar(reader, raw, 259);
    shape.photometric = scalar(reader, raw, 262);
    shape.bitsPerSample = scalar(reader, raw, 258);
    shape.samplesPerPixel = scalar(reader, raw, 277);
    shape.width = scalar(reader, raw, 256);
    shape.height = scalar(reader, raw, 257);
    readVersion(reader, raw, shape.version);
    if (!shape.version[0]) readVersion(reader, ifd0, shape.version);
    return shape;
}

}  // namespace dngshape
}  // namespace cxofilm
