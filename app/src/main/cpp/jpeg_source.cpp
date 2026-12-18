#include <jni.h>

#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <setjmp.h>
#include <unistd.h>

extern "C" {
#include <jpeglib.h>
}

// Sequential JPEG scanline reader on top of the vendored libjpeg-turbo.
//
// RegionSrgbPhoto used BitmapRegionDecoder.decodeRegion per bounded strip,
// which restarts entropy decoding from the top of the JPEG for every strip
// (O(strips^2) work on tall images). This reader decodes one forward pass and
// keeps the most recent band of rows, mirroring the Kotlin strip decoder's
// ~2 MP retained-pixel budget. Random/backward reads restart the pass; forward
// jumps skip with jpeg_skip_scanlines. Pixels are produced as opaque ARGB
// (JCS_EXT_BGRA on little-endian ARM64) and are compared against the platform
// decoder by the instrumentation golden/differential tests (libjpeg-turbo's
// YCbCr conversion is not guaranteed bit-identical to Skia's).
namespace {

constexpr int kMaxDimension = 65535;
constexpr size_t kSourceBytes = 1u << 16;
constexpr int kBandBudgetPixels = 2'097'152; // same budget as RegionSrgbPhoto
constexpr int kMaxBandRows = 256;

// Reason codes reported through int[] info to the Kotlin bridge.
constexpr jint kOpenOk = 0;
constexpr jint kFallbackIcc = 1;
constexpr jint kFallbackColor = 2;
constexpr jint kFallbackError = 3;
constexpr jint kFallbackMemory = 4;
constexpr jint kFallbackFd = 5;
constexpr jint kFallbackDimension = 6;
constexpr jint kFallbackProgressive = 7;

struct Decoder;

struct ErrorState {
    jpeg_error_mgr base;
    jmp_buf jump;
    char message[JMSG_LENGTH_MAX];
};

struct Source {
    jpeg_source_mgr base;
    Decoder* owner;
    int fd;
    JOCTET* buffer;
    bool firstFill;
};

struct Decoder {
    jpeg_decompress_struct cinfo;
    ErrorState error;
    Source source;
    int fd;
    int width;
    int height;
    int bandRows;
    jint* band;
    int bandTop;
    int bandCount;
    int nextRow;
    bool cinfoCreated;
    bool failed;
};

void throwJava(JNIEnv* env, const char* type, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass cls = env->FindClass(type);
    if (cls != nullptr) {
        env->ThrowNew(cls, message);
        env->DeleteLocalRef(cls);
    }
}

void silentOutput(j_common_ptr) {}

void jpegFailure(j_common_ptr common) {
    auto* error = reinterpret_cast<ErrorState*>(common->err);
    (*common->err->format_message)(common, error->message);
    longjmp(error->jump, 1);
}

[[noreturn]] void nativeFailure(Decoder* state, const char* message) {
    std::snprintf(state->error.message, sizeof(state->error.message), "%s", message);
    longjmp(state->error.jump, 1);
}

void initSource(j_decompress_ptr cinfo) {
    auto* src = reinterpret_cast<Source*>(cinfo->src);
    // Every new header read (first open or restart after a backward seek) starts
    // from byte zero of the descriptor.
    if (lseek(src->fd, 0, SEEK_SET) < 0) nativeFailure(src->owner, "JPEG source seek failed");
    src->base.next_input_byte = src->buffer;
    src->base.bytes_in_buffer = 0;
    src->firstFill = true;
}

boolean fillInputBuffer(j_decompress_ptr cinfo) {
    auto* src = reinterpret_cast<Source*>(cinfo->src);
    size_t got = 0;
    while (got < kSourceBytes) {
        const ssize_t n = ::read(src->fd, src->buffer + got, kSourceBytes - got);
        if (n < 0) {
            if (errno == EINTR) continue;
            nativeFailure(src->owner, "JPEG source read failed");
        }
        if (n == 0) break;
        got += static_cast<size_t>(n);
    }
    if (got == 0) {
        if (src->firstFill) nativeFailure(src->owner, "JPEG source is empty");
        // Standard libjpeg convention: synthesize an EOI marker at premature EOF.
        src->buffer[0] = 0xFF;
        src->buffer[1] = JPEG_EOI;
        got = 2;
    }
    src->firstFill = false;
    src->base.next_input_byte = src->buffer;
    src->base.bytes_in_buffer = got;
    return TRUE;
}

void skipInputData(j_decompress_ptr cinfo, long numBytes) {
    auto* src = reinterpret_cast<Source*>(cinfo->src);
    if (numBytes <= 0) return;
    const size_t bytes = static_cast<size_t>(numBytes);
    if (bytes <= src->base.bytes_in_buffer) {
        src->base.next_input_byte += bytes;
        src->base.bytes_in_buffer -= bytes;
        return;
    }
    const off_t remaining = static_cast<off_t>(bytes - src->base.bytes_in_buffer);
    src->base.next_input_byte = src->buffer;
    src->base.bytes_in_buffer = 0;
    if (lseek(src->fd, remaining, SEEK_CUR) < 0) {
        nativeFailure(src->owner, "JPEG source skip failed");
    }
}

boolean resyncToRestart(j_decompress_ptr cinfo, int desired) {
    return jpeg_resync_to_restart(cinfo, desired);
}

void termSource(j_decompress_ptr) {}

void cleanupDecoder(Decoder* state) {
    if (state->cinfoCreated) jpeg_destroy_decompress(&state->cinfo);
    if (state->fd >= 0) ::close(state->fd);
    std::free(state->band);
    std::free(state->source.buffer);
    std::free(state);
}

// (Re)starts the decompressor at the first scanline. Called for a fresh decoder
// and when a requested band lies before the decoded prefix.
void restart(Decoder* state) {
    jpeg_abort_decompress(&state->cinfo);
    state->nextRow = 0;
    state->bandTop = -1;
    state->bandCount = 0;
    if (jpeg_read_header(&state->cinfo, TRUE) != JPEG_HEADER_OK) {
        nativeFailure(state, "JPEG header could not be read again");
    }
    state->cinfo.out_color_space = JCS_EXT_BGRA;
    state->cinfo.dct_method = JDCT_ISLOW;
    state->cinfo.do_fancy_upsampling = TRUE;
    state->cinfo.do_block_smoothing = TRUE;
    if (!jpeg_start_decompress(&state->cinfo)) nativeFailure(state, "JPEG decompression could not start");
    if (state->cinfo.output_width != static_cast<JDIMENSION>(state->width) ||
        state->cinfo.output_height != static_cast<JDIMENSION>(state->height) ||
        state->cinfo.output_components != 4) {
        nativeFailure(state, "JPEG output layout changed after restart");
    }
}

// Decodes (or skips forward to) the aligned band containing |row| into the
// single retained band buffer. |row| must satisfy 0 <= row < height.
void loadBand(Decoder* state, int row) {
    const int top = (row / state->bandRows) * state->bandRows;
    if (state->bandTop == top) return;
    if (top < state->nextRow) restart(state);
    // Forward skip: libjpeg-turbo skips color conversion for whole context rows
    // while keeping the upsampler state required at the target row.
    int skip = top - state->nextRow;
    while (skip > 0) {
        const JDIMENSION skipped = jpeg_skip_scanlines(&state->cinfo, static_cast<JDIMENSION>(skip));
        if (skipped == 0) nativeFailure(state, "JPEG scanline skip stalled");
        state->nextRow += static_cast<int>(skipped);
        skip -= static_cast<int>(skipped);
    }
    const int count = (state->height - top) < state->bandRows
        ? state->height - top : state->bandRows;
    JSAMPROW rows[kMaxBandRows];
    for (int i = 0; i < count; ++i) {
        rows[i] = reinterpret_cast<JSAMPROW>(state->band + static_cast<size_t>(i) * state->width);
    }
    int written = 0;
    while (written < count) {
        const JDIMENSION got = jpeg_read_scanlines(
            &state->cinfo, rows + written, static_cast<JDIMENSION>(count - written));
        if (got == 0) nativeFailure(state, "JPEG scanline read stalled");
        written += static_cast<int>(got);
    }
    state->nextRow += count;
    state->bandTop = top;
    state->bandCount = count;
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NativeJpegSourceBridge_isAArch64(JNIEnv*, jobject) {
#if defined(__aarch64__) && defined(__BYTE_ORDER__) && __BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_cxo_filmpack_app_NativeJpegSourceBridge_open(JNIEnv* env, jobject, jint fd, jintArray info) {
    if (info == nullptr || env->GetArrayLength(info) < 3) {
        throwJava(env, "java/lang/IllegalArgumentException", "JPEG source info array must hold 3 ints");
        return 0;
    }
    jint result[3] = {0, 0, kFallbackError};
    if (fd < 0) {
        result[2] = kFallbackFd;
        env->SetIntArrayRegion(info, 0, 3, result);
        return 0;
    }
#if !defined(__aarch64__) || !defined(__BYTE_ORDER__) || __BYTE_ORDER__ != __ORDER_LITTLE_ENDIAN__
    result[2] = kFallbackError;
    env->SetIntArrayRegion(info, 0, 3, result);
    return 0;
#else
    const int sourceFd = ::dup(fd);
    if (sourceFd < 0) {
        result[2] = kFallbackFd;
        env->SetIntArrayRegion(info, 0, 3, result);
        return 0;
    }
    if (lseek(sourceFd, 0, SEEK_CUR) < 0 || lseek(sourceFd, 0, SEEK_SET) < 0) {
        ::close(sourceFd);
        result[2] = kFallbackFd;
        env->SetIntArrayRegion(info, 0, 3, result);
        return 0;
    }
    auto* const state = static_cast<Decoder*>(std::calloc(1, sizeof(Decoder)));
    if (state == nullptr) {
        ::close(sourceFd);
        result[2] = kFallbackMemory;
        env->SetIntArrayRegion(info, 0, 3, result);
        return 0;
    }
    state->fd = sourceFd;
    state->bandTop = -1;
    state->source.buffer = static_cast<JOCTET*>(std::malloc(kSourceBytes));
    if (state->source.buffer == nullptr) {
        cleanupDecoder(state);
        result[2] = kFallbackMemory;
        env->SetIntArrayRegion(info, 0, 3, result);
        return 0;
    }
    state->cinfo.err = jpeg_std_error(&state->error.base);
    state->error.base.error_exit = jpegFailure;
    state->error.base.output_message = silentOutput;
    state->source.owner = state;
    state->source.fd = sourceFd;
    state->source.base.init_source = initSource;
    state->source.base.fill_input_buffer = fillInputBuffer;
    state->source.base.skip_input_data = skipInputData;
    state->source.base.resync_to_restart = resyncToRestart;
    state->source.base.term_source = termSource;
    state->source.base.next_input_byte = state->source.buffer;
    state->source.base.bytes_in_buffer = 0;
    if (setjmp(state->error.jump) != 0) {
        cleanupDecoder(state);
        result[2] = kFallbackError;
        env->SetIntArrayRegion(info, 0, 3, result);
        return 0;
    }
    state->cinfoCreated = true;
    jpeg_create_decompress(&state->cinfo);
    // jpeg_create_decompress clears cinfo->src, so install the source manager
    // only after creation (same order as the encoder bridge).
    state->cinfo.src = &state->source.base;
    // APP2 carries the ICC profile; this reader cannot apply colour management,
    // so profiled JPEGs stay on the platform path (adobe-photo.jpg golden).
    jpeg_save_markers(&state->cinfo, JPEG_APP0 + 2, 0xFFFF);
    if (jpeg_read_header(&state->cinfo, TRUE) != JPEG_HEADER_OK) {
        nativeFailure(state, "JPEG header could not be read");
    }
    jint reason = kOpenOk;
    for (jpeg_saved_marker_ptr marker = state->cinfo.marker_list; marker != nullptr; marker = marker->next) {
        if (marker->marker == JPEG_APP0 + 2 && marker->data_length >= 12 &&
            std::memcmp(marker->data, "ICC_PROFILE\0", 12) == 0) {
            reason = kFallbackIcc;
            break;
        }
    }
    const int width = static_cast<int>(state->cinfo.image_width);
    const int height = static_cast<int>(state->cinfo.image_height);
    if (reason == kOpenOk && state->cinfo.progressive_mode != 0) {
        // Progressive JPEGs make libjpeg buffer the whole frame's coefficients
        // (roughly width*height*components*2 bytes, e.g. ~290 MB at 48 MP).
        // That breaks the ~8 MB band budget, so progressive stays on the
        // platform decoder instead of risking a peak-memory spike.
        reason = kFallbackProgressive;
    }
    if (reason == kOpenOk &&
        (width < 1 || width > kMaxDimension || height < 1 || height > kMaxDimension)) {
        reason = kFallbackDimension;
    }
    if (reason == kOpenOk) {
        const J_COLOR_SPACE space = state->cinfo.jpeg_color_space;
        if (space != JCS_YCbCr && space != JCS_GRAYSCALE && space != JCS_RGB) {
            reason = kFallbackColor;
        }
    }
    if (reason == kOpenOk) {
        state->cinfo.out_color_space = JCS_EXT_BGRA;
        state->cinfo.dct_method = JDCT_ISLOW;
        state->cinfo.do_fancy_upsampling = TRUE;
        state->cinfo.do_block_smoothing = TRUE;
        if (!jpeg_start_decompress(&state->cinfo)) {
            reason = kFallbackError;
        } else if (state->cinfo.output_width != static_cast<JDIMENSION>(width) ||
                   state->cinfo.output_height != static_cast<JDIMENSION>(height) ||
                   state->cinfo.output_components != 4) {
            reason = kFallbackError;
        }
    }
    int bandRows = 0;
    if (reason == kOpenOk) {
        const int raw = (kBandBudgetPixels / width / 16) * 16;
        bandRows = raw < 16 ? 16 : (raw > kMaxBandRows ? kMaxBandRows : raw);
        if (bandRows > height) bandRows = height;
        const size_t pixels = static_cast<size_t>(width) * static_cast<size_t>(bandRows);
        if (pixels > SIZE_MAX / sizeof(jint)) {
            reason = kFallbackDimension;
        } else {
            state->band = static_cast<jint*>(std::malloc(pixels * sizeof(jint)));
            if (state->band == nullptr) reason = kFallbackMemory;
        }
    }
    if (reason != kOpenOk) {
        cleanupDecoder(state);
        result[2] = reason;
        env->SetIntArrayRegion(info, 0, 3, result);
        return 0;
    }
    state->width = width;
    state->height = height;
    state->bandRows = bandRows;
    result[0] = width;
    result[1] = height;
    result[2] = kOpenOk;
    env->SetIntArrayRegion(info, 0, 3, result);
    return reinterpret_cast<jlong>(state);
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NativeJpegSourceBridge_read(
    JNIEnv* env, jobject, jlong handle, jint top, jint count, jintArray argb) {
    auto* const state = reinterpret_cast<Decoder*>(handle);
    if (state == nullptr) {
        throwJava(env, "java/lang/IllegalStateException", "JPEG source is closed");
        return;
    }
    if (argb == nullptr || top < 0 || count < 1 ||
        static_cast<int64_t>(top) + count > state->height) {
        throwJava(env, "java/lang/IllegalArgumentException", "Invalid JPEG source read range");
        return;
    }
    const int64_t needed = static_cast<int64_t>(state->width) * count;
    if (env->GetArrayLength(argb) < needed) {
        throwJava(env, "java/lang/IllegalArgumentException", "JPEG source row buffer is too small");
        return;
    }
    if (state->failed) {
        throwJava(env, "java/io/IOException", "JPEG source decoder failed earlier");
        return;
    }
    if (setjmp(state->error.jump) != 0) {
        state->failed = true;
        throwJava(env, "java/io/IOException",
            state->error.message[0] != '\0' ? state->error.message : "JPEG decoding failed");
        return;
    }
    int row = top;
    const int end = top + count;
    while (row < end) {
        loadBand(state, row);
        const int bandEnd = state->bandTop + state->bandCount;
        const int takeEnd = end < bandEnd ? end : bandEnd;
        const int offsetRow = row - state->bandTop;
        const int rows = takeEnd - row;
        const jint* from = state->band + static_cast<size_t>(offsetRow) * state->width;
        env->SetIntArrayRegion(argb, (row - top) * state->width,
            static_cast<jsize>(rows) * state->width, from);
        if (env->ExceptionCheck()) return;
        row = takeEnd;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NativeJpegSourceBridge_free(JNIEnv*, jobject, jlong handle) {
    auto* const state = reinterpret_cast<Decoder*>(handle);
    if (state == nullptr) return;
    cleanupDecoder(state);
}
