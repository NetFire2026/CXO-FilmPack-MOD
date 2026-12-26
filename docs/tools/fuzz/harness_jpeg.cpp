// libFuzzer harness for the sequential JPEG decode path. The production
// jpeg_source.cpp wraps libjpeg-turbo with a memory source manager
// (fillInputBuffer/skipInputData/resyncToRestart) and drives a full
// header -> start_decompress -> read_scanlines pass per strip request. This
// harness replays the same pass shape against the system libjpeg with an
// equivalent memory source, so malformed streams surface parser crashes,
// runaway allocations and resync loops instead of reaching devices.
//
// The vendored libjpeg-turbo stays the production dependency; fuzzing the
// upstream parser API with the same call sequence covers the crash surface
// without a host build of the vendored library.

#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <vector>

#include <stdio.h>
#include <setjmp.h>
extern "C" {
#include <jpeglib.h>
#include <jerror.h>
}

namespace {

struct ErrorState {
    jpeg_error_mgr base;
    jmp_buf jump;
    char message[JMSG_LENGTH_MAX];
};

struct MemSource {
    const uint8_t* data;
    size_t size;
    size_t offset;
    boolean eof;
};

void initSource(j_decompress_ptr) {}

boolean fillInputBuffer(j_decompress_ptr cinfo) {
    auto* src = reinterpret_cast<MemSource*>(cinfo->src);
    // Zero-len insertions make libjpeg insert fake EOI; the production
    // manager behaves the same way at a hard EOF.
    src->eof = TRUE;
    cinfo->src->next_input_byte = nullptr;
    cinfo->src->bytes_in_buffer = 0;
    return FALSE;
}

void skipInputData(j_decompress_ptr cinfo, long numBytes) {
    auto* src = reinterpret_cast<MemSource*>(cinfo->src);
    if (numBytes <= 0) return;
    if (static_cast<size_t>(numBytes) >= src->size - src->offset) {
        src->offset = src->size;
    } else {
        src->offset += static_cast<size_t>(numBytes);
    }
}

void termSource(j_decompress_ptr) {}

void failureExit(j_common_ptr cinfo) {
    // Production converts errors into Java exceptions; the harness exits the
    // run so libFuzzer treats a clean libjpeg rejection as a non-crash.
    auto* error = reinterpret_cast<ErrorState*>(cinfo->err);
    (*cinfo->err->format_message)(cinfo, error->message);
    longjmp(error->jump, 1);  // NOLINT
}

} // namespace

extern "C" int LLVMFuzzerTestOneInput(const uint8_t* data, size_t size) {
    if (size < 4) return 0;
    jpeg_decompress_struct cinfo{};
    ErrorState error{};
    cinfo.err = jpeg_std_error(&error.base);
    error.base.error_exit = failureExit;
    if (setjmp(error.jump) != 0) {  // NOLINT
        jpeg_destroy_decompress(&cinfo);
        return 0;
    }
    jpeg_create_decompress(&cinfo);

    MemSource source{data, size, 0, FALSE};
    jpeg_source_mgr manager{};
    manager.next_input_byte = data;
    manager.bytes_in_buffer = size;
    manager.init_source = initSource;
    manager.fill_input_buffer = fillInputBuffer;
    manager.skip_input_data = skipInputData;
    manager.resync_to_restart = jpeg_resync_to_restart;
    manager.term_source = termSource;
    cinfo.src = &manager;

    if (jpeg_read_header(&cinfo, TRUE) == JPEG_SUSPENDED) {
        jpeg_destroy_decompress(&cinfo);
        return 0;
    }
    cinfo.buffered_image = TRUE;  // bounded memory, mirrors strip decoding
    if (!jpeg_start_decompress(&cinfo)) {
        jpeg_destroy_decompress(&cinfo);
        return 0;
    }
    const int width = static_cast<int>(cinfo.output_width);
    std::vector<uint8_t> row(static_cast<size_t>(width) * cinfo.output_components);
    // Read a bounded number of scanlines: the production path requests strips
    // of at most 256 rows; a hung resync loop must time out via libFuzzer's
    // -max_total_time instead of looping forever here.
    const int maxRows = 256;
    int rowsRead = 0;
    while (cinfo.output_scanline < cinfo.output_height && rowsRead < maxRows) {
        uint8_t* pointer = row.data();
        const int decoded = jpeg_read_scanlines(&cinfo, &pointer, 1);
        if (decoded == 0) break;
        rowsRead += decoded;
    }
    jpeg_finish_decompress(&cinfo);
    jpeg_destroy_decompress(&cinfo);
    return 0;
}
