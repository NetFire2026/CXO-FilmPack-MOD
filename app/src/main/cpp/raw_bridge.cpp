#include <jni.h>
#include <libraw/libraw.h>
#include <sys/mman.h>
#include <fcntl.h>
#include <unistd.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <csignal>
#include <stdexcept>
#include <string>
#include <vector>
#include <cerrno>

#include "dng_shape.h"

#if defined(__ANDROID__)
#include <sys/system_properties.h>
#endif

#include "raw_fallback.h"
#include "raw_limits.h"
#include "raw_banded_cache.h"
#include "json_utf8.h"
#include "row_parallel.h"

#if defined(_OPENMP)
#include <omp.h>
#endif

namespace {
struct Cancelled : std::exception {};
// A file refused by the shared LibRaw admission gate is a final decoder
// refusal, not a reason to retry the other decoder (which would repeat the
// same open and fail the same check).
struct AdmissionRejected : std::runtime_error {
    using std::runtime_error::runtime_error;
};
struct Probe {
    JNIEnv *env;
    jobject object;
    jmethodID method;
    bool cancelled() {
        if (env->ExceptionCheck()) return true;
        const bool value = env->CallBooleanMethod(object,method);
        return value || env->ExceptionCheck();
    }
    void check() { if (cancelled()) throw Cancelled(); }
};
int progress(void *data, enum LibRaw_progress, int, int) {
    return static_cast<Probe *>(data)->cancelled() ? 1 : 0;
}
int fallbackProgress(void *data) {
    return static_cast<Probe *>(data)->cancelled() ? 1 : 0;
}
void check(int result, const char *stage) {
    if (result == LIBRAW_CANCELLED_BY_CALLBACK) throw Cancelled();
    if (result) throw std::runtime_error(std::string(stage)+": "+LibRaw::strerror(result));
}
std::string utf8(JNIEnv *env, jstring value) {
    if (!value) throw std::runtime_error("RAW path is null");
    const char *p = env->GetStringUTFChars(value,nullptr);
    if (!p) throw std::runtime_error("RAW path allocation failed");
    std::string result(p); env->ReleaseStringUTFChars(value,p); return result;
}
struct Mapping {
    int fd = -1; void *data = MAP_FAILED; size_t bytes;
    Mapping(const char *path, size_t size) : bytes(size) {
        fd = ::open(path,O_RDWR|O_CREAT|O_TRUNC,0600);
        if (fd < 0) throw std::runtime_error("Cannot create RAW cache");
        if (ftruncate(fd,static_cast<off_t>(size))) { close(fd); fd=-1; throw std::runtime_error("Not enough RAW cache space"); }
        data = mmap(nullptr,size,PROT_READ|PROT_WRITE,MAP_SHARED,fd,0);
        if (data == MAP_FAILED) { close(fd); fd=-1; throw std::runtime_error("Cannot map RAW cache"); }
    }
    ~Mapping() { if (data != MAP_FAILED) munmap(data,bytes); if (fd >= 0) close(fd); }
};
// Reopens an existing cache file (written by the fallback decoder) for in-place
// post-processing.
struct Reopened {
    int fd = -1; void *data = MAP_FAILED; size_t bytes;
    Reopened(const char *path, size_t size) : bytes(size) {
        fd = ::open(path,O_RDWR);
        if (fd < 0) throw std::runtime_error("Cannot reopen RAW cache");
        data = mmap(nullptr,size,PROT_READ|PROT_WRITE,MAP_SHARED,fd,0);
        if (data == MAP_FAILED) { close(fd); fd=-1; throw std::runtime_error("Cannot map RAW cache"); }
    }
    ~Reopened() { if (data != MAP_FAILED) munmap(data,bytes); if (fd >= 0) close(fd); }
};
// Q15 normalization (RawCameraNormalization) assumes the reported white level
// spans the raw bit depth: scale = maximum * 2^(15 - rawBps). Container-bit-depth
// files (e.g. a 12-bit-range DNG stored as 16-bit samples: raw_bps=16 while the
// white level stays at 3839) would be scaled down by 2^(container - effective)
// and render nearly black. Derive the bit depth from the white level itself.
// Black must NOT participate: Sony 14-bit files carry black=512 with
// white=16383, so black+white spans 15 bits and would halve the scale of every
// healthy native file. Verified 2026-12-10 against vendor-embedded previews:
// white 15343 -> 14 (Google DNG, matches preview), 3839 -> 12 (EOS 350D DNG),
// 16383 -> 14 (A6000 baseline, byte-identical to the stock app behaviour).
unsigned effectiveWhiteBps(unsigned maximum, unsigned rawBps) {
    if (maximum < 2) return rawBps;
    unsigned bits = 0;
    for (unsigned v = maximum - 1; v; v >>= 1) ++bits;
    return bits;
}
const std::array<uint16_t,65536> &srgbTable() {
    static const auto table = [] {
        std::array<uint16_t,65536> result{};
        for (size_t i=0;i<result.size();++i) {
            const double linear = double(i)/65535.0;
            const double encoded = linear <= 0.0031308 ? 12.92*linear : 1.055*std::pow(linear,1.0/2.4)-0.055;
            result[i]=static_cast<uint16_t>(std::lround(encoded*65535.0));
        }
        return result;
    }();
    return table;
}
std::string jsonSafe(const char *input) {
    // Shared escaping + UTF-8 sanitising (A-1); see json_utf8.h.
    return cxo_json::escape(input);
}
// An as-shot white balance is usable only when all three channel multipliers
// are positive and finite. Degenerate reports (e.g. Canon EOS R8 Mark II sends
// 0/1/0/0) leave WB unspecified: LibRaw's gray-world auto WB neutralises warm
// scenes, and its multipliers (~1.15/1/2.34) map to 2899K, selecting the
// tungsten fidelity matrix on an already-neutralised image -- a double cooling
// that turns indoor warm-light frames blue. Use a fixed warm daylight WB for
// these bodies instead; calibrated against the camera JPEG on the R8 Mark II.
bool asShotWhiteBalanceValid(const float (&mul)[4]) {
    return std::isfinite(mul[0]) && mul[0] > 0.0f &&
           std::isfinite(mul[1]) && mul[1] > 0.0f &&
           std::isfinite(mul[2]) && mul[2] > 0.0f;
}
// C-19: shared with flashraw_fallback.cpp via raw_limits.h.
using cxo_raw::kNoAsShotWbMul;
void applyNoAsShotWb(libraw_output_params_t &p) {
    p.use_camera_wb = 0; p.use_auto_wb = 0;
    for (int i = 0; i < 4; ++i) p.user_mul[i] = kNoAsShotWbMul[i];
}

// P7: LibRaw OpenMP team budget. The vendored LibRaw team defaults to one
// thread per core, which oversubscribes against the export workers, the
// lookahead decode and up to three concurrent RawSandboxService decodes.
// `debug.cxo.omp=<n>` caps the team (clamped to 1..16); `0` or `off` forces
// a single-thread team (serial fallback); an unset/other property leaves
// OpenMP at its own default (core count). The cap is applied around each
// LibRaw decode so the rest of the process is unaffected.
int librawOmpThreads() {
#if defined(__ANDROID__)
    char value[32] = {0};
    if (__system_property_get("debug.cxo.omp", value) > 0) {
        if (std::strcmp(value, "off") == 0) return 1;
        char *end = nullptr;
        const long parsed = std::strtol(value, &end, 10);
        if (end != value && *end == '\0') {
            if (parsed <= 1) return 1;
            return int(parsed > 16 ? 16 : parsed);
        }
    }
#else
    if (const char *env = std::getenv("CXO_OMP")) {
        if (std::strcmp(env, "off") == 0) return 1;
        char *end = nullptr;
        const long parsed = std::strtol(env, &end, 10);
        if (end != env && *end == '\0') {
            if (parsed <= 1) return 1;
            return int(parsed > 16 ? 16 : parsed);
        }
    }
#endif
    return 0;
}

#if defined(_OPENMP)
struct OmpTeamScope {
    int previous = -1;
    explicit OmpTeamScope(int threads) {
        if (threads > 0) {
            previous = omp_get_max_threads();
            omp_set_num_threads(threads);
        }
    }
    ~OmpTeamScope() {
        if (previous > 0) omp_set_num_threads(previous);
    }
    OmpTeamScope(const OmpTeamScope &) = delete;
    OmpTeamScope &operator=(const OmpTeamScope &) = delete;
};
#else
struct OmpTeamScope {
    explicit OmpTeamScope(int) {}
};
#endif
}
// Message PhotoProcessor.isUnusableRaw matches on; it also carries the ceiling
// of this build, which differs between 32-bit and LP64.
std::string frameRangeError() {
    return "RAW exceeds supported Bayer/"+std::to_string(cxo_raw::kMaxFramePixels/1'000'000)+"MP range";
}

// The established LibRaw sRGB bridge. Throws Cancelled / std::exception.
std::string decodeLibRawSrgb(const std::string &in,const std::string &out,Probe &probe) {
    probe.check();
    const OmpTeamScope ompTeam(librawOmpThreads());
    LibRaw raw;
    raw.set_progress_handler(progress,&probe);
    raw.imgdata.rawparams.max_raw_memory_mb=cxo_raw::kLibRawMaxMemoryMb;
    auto &p=raw.imgdata.params;
    p.use_camera_wb=1; p.use_auto_wb=0;
    p.output_color=1; p.output_bps=16;
    // Request linear sRGB primaries, then apply exact sRGB OETF below.
    // This is a defined RGB bridge, not the recovered DxO RAW branch.
    p.gamm[0]=1; p.gamm[1]=1;
    p.no_auto_bright=1; p.bright=1; p.highlight=0;
    p.user_qual=3; p.half_size=0; p.user_flip=0;
    // M2: pin the same threshold as the FlashRaw fallback (flashraw_fallback.cpp)
    // and COMPARISON.md. LibRaw's default 0.75 lowers maximum to data_maximum
    // whenever data_maximum > 0.75*maximum, shifting the sRGB bridge domain
    // (which scales by maximum) by ~1.3%; 0 keeps the file white as maximum on
    // both decoders so the primary and fallback paths agree.
    p.adjust_maximum_thr=0.0f;
    check(raw.open_file(in.c_str()),"RAW metadata"); probe.check();
    // Monochrome DNG (Leica Monochrom etc.) reports colors==1 and filters==0.
    // LibRaw develops it as a single channel; expand it to neutral RGB below.
    const bool monochrome = raw.imgdata.idata.colors == 1;
    if (monochrome) {
        p.use_camera_wb = 0; p.use_auto_wb = 0;
        for (int i = 0; i < 4; ++i) p.user_mul[i] = 1.0f;
    } else if (!asShotWhiteBalanceValid(raw.imgdata.color.cam_mul)) {
        applyNoAsShotWb(p);  // keep preview WB identical to camera-domain decode
    }
    const auto sizes=raw.imgdata.sizes;
    if (!raw.imgdata.idata.filters && !monochrome)
        throw std::runtime_error("Linear or monochrome DNG is outside the Bayer decoder's support");
    if (sizes.width <= 0 || sizes.height <= 0 ||
        uint64_t(sizes.width)*sizes.height>cxo_raw::kMaxFramePixels)
        throw std::runtime_error(frameRangeError());
    const int flip=sizes.flip;
    const int orientation=cxo_raw::orientationFromFlip(flip);
    const unsigned bits=raw.imgdata.color.raw_bps;
    const auto model=jsonSafe(raw.imgdata.idata.model);
    // Panasonic's inset is the intended camera crop, not masked-border data.
    const auto crop=sizes.raw_inset_crops[0];
    if(crop.cwidth>0 && crop.cheight>0 && crop.cleft>=sizes.left_margin && crop.ctop>=sizes.top_margin &&
       unsigned(crop.cleft-sizes.left_margin)+crop.cwidth<=sizes.width &&
       unsigned(crop.ctop-sizes.top_margin)+crop.cheight<=sizes.height) {
        p.cropbox[0]=crop.cleft-sizes.left_margin; p.cropbox[1]=crop.ctop-sizes.top_margin;
        p.cropbox[2]=crop.cwidth; p.cropbox[3]=crop.cheight;
    }
    check(raw.unpack(),"RAW unpack"); probe.check();
    check(raw.dcraw_process(),"RAW develop"); probe.check();
    int w,h,colors,bps; raw.get_mem_image_format(&w,&h,&colors,&bps);
    if(w<=0 || h<=0 || (colors!=3 && colors!=1) || bps!=16 || uint64_t(w)*h>cxo_raw::kMaxFramePixels)
        throw std::runtime_error("Unsupported developed RAW format");
    {
        // The cache format is always RGB16LE. A monochrome frame comes back as
        // one packed channel; expand it in place (back to front, so the write
        // cursor never overtakes the read cursor) into neutral R=G=B triples.
        Mapping cache(out.c_str(),size_t(w)*h*6);
        check(raw.copy_mem_image(cache.data, w*(colors==1?2:6), 0),"RAW RGB conversion");
        const auto &table=srgbTable(); auto *pixels=static_cast<uint16_t *>(cache.data);
        if(colors==1) {
            for(int y=h-1;y>=0;--y) {
                if((y&31)==0) probe.check();
                for(int x=w-1;x>=0;--x) {
                    const size_t i=size_t(y)*w+x;
                    const uint16_t gray=table[pixels[i]];
                    uint16_t *dst=pixels+i*3;
                    dst[0]=gray; dst[1]=gray; dst[2]=gray;
                }
            }
        } else {
            for(int y=0;y<h;++y) {
                if((y&31)==0) probe.check();
                auto *row=pixels+size_t(y)*w*3;
                for(int x=0;x<w*3;++x) row[x]=table[row[x]];
            }
        }
        probe.check();
    }
    char fields[512];
    // How the file is *shaped*, not how it decoded. The editor needs this to
    // say "lossy 8-bit DNG" instead of "unsupported", and it must stay readable
    // even for classes LibRaw refuses to open — hence a direct TIFF probe.
    const auto shape=cxofilm::dngshape::probe(in.c_str());
    std::snprintf(fields,sizeof(fields),"{\"width\":%d,\"height\":%d,\"orientation\":%d,\"rawBps\":%u,\"warnings\":%u,\"libraw\":\"0.22.3\",\"dngCompression\":%u,\"dngPhotometric\":%u,\"dngBitsPerSample\":%u,\"dngSamplesPerPixel\":%u,\"dngLossyCodec\":\"%s\",\"monochrome\":%s,\"colorDomain\":\"srgb_encoded\",\"model\":\"",w,h,orientation,bits,raw.imgdata.process_warnings,shape.compression,shape.photometric,shape.bitsPerSample,shape.samplesPerPixel,shape.lossyCodec(),monochrome?"true":"false");
    return std::string(fields)+model+"\"}";
}

// The established LibRaw camera-linear bridge (wb_max_v2). Throws likewise.
std::string decodeLibRawCamera(const std::string &in,const std::string &out,Probe &probe) {
    probe.check();
    const OmpTeamScope ompTeam(librawOmpThreads());
    BandedLibRaw raw;
    raw.set_progress_handler(progress,&probe);
    raw.imgdata.rawparams.max_raw_memory_mb=cxo_raw::kLibRawMaxMemoryMb;
    auto &p=raw.imgdata.params;
    p.use_camera_wb=1; p.use_auto_wb=0;
    p.output_color=0; p.output_bps=16;
    p.gamm[0]=1; p.gamm[1]=1;
    p.no_auto_bright=1; p.bright=1; p.highlight=1;
    // Normalize WB by its maximum, retaining highlights in the RGB16 carrier.
    // The metadata scale restores the established camera units at render time,
    // after user exposure has been applied and before any Q15 clipping.
    p.user_qual=3; p.half_size=0; p.user_flip=0;
    // M2: same pin as the sRGB bridge and the FlashRaw fallback so the
    // camera-linear domain does not depend on which decoder admitted the file.
    p.adjust_maximum_thr=0.0f;
    check(raw.open_file(in.c_str()),"RAW metadata"); probe.check();
    const bool fixedWb = !asShotWhiteBalanceValid(raw.imgdata.color.cam_mul);
    if (fixedWb) applyNoAsShotWb(p);
    const auto sizes=raw.imgdata.sizes;
    if (!raw.imgdata.idata.filters)
        throw std::runtime_error("Linear or monochrome DNG is outside the Bayer decoder's support");
    if (sizes.width <= 0 || sizes.height <= 0 ||
        uint64_t(sizes.width)*sizes.height>cxo_raw::kMaxFramePixels)
        throw std::runtime_error(frameRangeError());
    const int flip=sizes.flip;
    const int orientation=cxo_raw::orientationFromFlip(flip);
    const unsigned bits=raw.imgdata.color.raw_bps;
    const auto model=jsonSafe(raw.imgdata.idata.model);
    const auto make=jsonSafe(raw.imgdata.idata.make);
    const auto crop=sizes.raw_inset_crops[0];
    if(crop.cwidth>0 && crop.cheight>0 && crop.cleft>=sizes.left_margin && crop.ctop>=sizes.top_margin &&
       unsigned(crop.cleft-sizes.left_margin)+crop.cwidth<=sizes.width &&
       unsigned(crop.ctop-sizes.top_margin)+crop.cheight<=sizes.height) {
        p.cropbox[0]=crop.cleft-sizes.left_margin; p.cropbox[1]=crop.ctop-sizes.top_margin;
        p.cropbox[2]=crop.cwidth; p.cropbox[3]=crop.cheight;
    }
    check(raw.unpack(),"RAW unpack"); probe.check();
    check(raw.dcraw_process(),"RAW develop"); probe.check();
    int w,h,colors,bps; raw.get_mem_image_format(&w,&h,&colors,&bps);
    if(w<=0 || h<=0 || colors!=3 || bps!=16 || uint64_t(w)*h>cxo_raw::kMaxFramePixels)
        throw std::runtime_error("Unsupported developed RAW format");
    if (bandedCacheWrite()) {
        CacheFile cache(out.c_str(),size_t(w)*h*6);
        raw.writeCameraCacheBanded(cache.fd,w,h,[&]{ probe.check(); });
    } else {
        Mapping cache(out.c_str(),size_t(w)*h*6);
        check(raw.copy_mem_image(cache.data,w*6,0),"RAW camera RGB conversion");
        probe.check();
    }
    const auto &c=raw.imgdata.color;
    // Three-colour CFA sensors leave pre_mul[3] at zero. Only the channels the
    // sensor actually has participate in the white-balance sanity check.
    const int sensorColors = raw.imgdata.idata.colors;
    double minimumPreMul = 1.0;
    for (int channel = 0; channel < 4; ++channel) {
        if (channel >= sensorColors) continue;
        if (!(std::isfinite(c.pre_mul[channel]) && c.pre_mul[channel] > 0.0f))
            throw std::runtime_error("Invalid camera white-balance scale");
        minimumPreMul = std::fmin(minimumPreMul, double(c.pre_mul[channel]));
    }
    const double cameraLinearScale = 1.0 / minimumPreMul;
    // Report the multipliers actually applied. With the fixed warm WB the
    // developed pixels come from kNoAsShotWbMul, so report it directly: the
    // raw degenerate cam_mul (0/1/0/0) would break the downstream white-balance
    // estimation, and gray-world pre_mul would select the tungsten matrix on
    // already-neutralised pixels (double cooling).
    double camMul[4] = {double(c.cam_mul[0]),double(c.cam_mul[1]),double(c.cam_mul[2]),double(c.cam_mul[3])};
    if (fixedWb) {
        camMul[0]=kNoAsShotWbMul[0]; camMul[1]=1.0;
        camMul[2]=kNoAsShotWbMul[2]/kNoAsShotWbMul[1]; camMul[3]=1.0;
    } else if (!(camMul[0] > 0 && camMul[1] > 0 && camMul[2] > 0)) {
        for (int i = 0; i < 4; ++i) camMul[i] = double(c.pre_mul[i]);
        if (!(std::isfinite(camMul[1]) && camMul[1] > 0)) camMul[1] = 1;
        if (!(std::isfinite(camMul[0]) && camMul[0] > 0)) camMul[0] = 1;
        if (!(std::isfinite(camMul[2]) && camMul[2] > 0)) camMul[2] = 1;
        for (int i = 0; i < 4; ++i) camMul[i] /= camMul[1];
        camMul[3] = 1;  // G2 follows G1, as LibRaw normalises it
    }
    char fields[1400];
    const auto shape=cxofilm::dngshape::probe(in.c_str());
    std::snprintf(fields,sizeof(fields),
        "{\"width\":%d,\"height\":%d,\"orientation\":%d,\"rawBps\":%u,"
        "\"warnings\":%u,\"libraw\":\"0.22.3\",\"dngCompression\":%u,\"dngPhotometric\":%u,"
        "\"dngBitsPerSample\":%u,\"dngSamplesPerPixel\":%u,\"dngLossyCodec\":\"%s\","
        "\"colorDomain\":\"camera_linear_rgb16\","
        "\"cameraLinearEncoding\":\"wb_max_v2\",\"cameraLinearScale\":%.17g,\"black\":%u,\"maximumAfterProcess\":%u,\"dataMaximumAfterProcess\":%u,"
        "\"camMul\":[%.9g,%.9g,%.9g,%.9g],\"preMul\":[%.9g,%.9g,%.9g,%.9g],\"model\":\"",
        w,h,orientation,effectiveWhiteBps(c.maximum,bits),raw.imgdata.process_warnings,
        shape.compression,shape.photometric,shape.bitsPerSample,shape.samplesPerPixel,shape.lossyCodec(),
        cameraLinearScale,c.black,c.maximum,c.data_maximum,
        camMul[0],camMul[1],camMul[2],camMul[3],c.pre_mul[0],c.pre_mul[1],c.pre_mul[2],c.pre_mul[3]);
    return std::string(fields)+model+"\",\"make\":\""+make+"\"}";
}

// Shared LibRaw admission pass before the FlashRaw compat decoder is tried.
// FlashRaw's close() is unsafe on a handle whose open was refused (its
// destructor frees a datastream the failed open already released), so the
// vendored LibRaw metadata pass rejects linear/monochrome DNGs and frames over
// the compat ceiling before FlashRaw sees them. A file the vendored LibRaw
// cannot open at all is still handed to FlashRaw (outside LibRaw 0.22.3's
// camera list is why it exists). The rejection itself is not terminal: it
// fires before FlashRaw opens anything, so the caller falls through to
// decodeLibRaw*, whose ceilings are wider (kMaxFramePixels on LP64 admits
// Hasselblad X2D II 105 MP; the sRGB bridge develops monochrome DNGs).
void requireFallbackEligible(const std::string &in,Probe &probe) {
    LibRaw metadata;
    metadata.set_progress_handler(progress,&probe);
    metadata.imgdata.rawparams.max_raw_memory_mb=cxo_raw::kLibRawMaxMemoryMb;
    const int status=metadata.open_file(in.c_str());
    probe.check();
    if (status != LIBRAW_SUCCESS) return;
    probe.check();
    const auto sizes = metadata.imgdata.sizes;
    if (!metadata.imgdata.idata.filters)
        throw AdmissionRejected("Linear (non-Bayer) DNG is outside the Bayer decoder's support");
    if (sizes.width <= 0 || sizes.height <= 0 ||
        uint64_t(sizes.width) * sizes.height > cxo_raw::kCompatMaxPixels)
        throw AdmissionRejected("RAW exceeds supported Bayer/64MP range");
}

// FlashRaw libraw-compat fallback for files the vendored LibRaw cannot decode.
// Returns the metadata JSON, or rethrows the original LibRaw diagnostic.
std::string decodeFallbackSrgb(const std::string &in,const std::string &out,Probe &probe,const std::string &librawError) {
    requireFallbackEligible(in,probe);
    cxo_fallback::Metadata meta;
    const auto outcome=cxo_fallback::decodeSrgb(in.c_str(),out.c_str(),fallbackProgress,&probe,meta);
    if (outcome==cxo_fallback::Outcome::Cancelled) throw Cancelled();
    if (outcome!=cxo_fallback::Outcome::Decoded) throw std::runtime_error(librawError);
    {
        Reopened cache(out.c_str(),size_t(meta.width)*meta.height*6);
        const auto &table=srgbTable(); auto *pixels=static_cast<uint16_t *>(cache.data);
        // B-3: element-wise table lookup, so row bands run in parallel and are
        // bit-identical to the serial loop. The cancellation probe is only
        // touched on this (the caller's) thread before and after the bands.
        probe.check();
        cxo_parallel::forRows(meta.height, [&](int begin, int end) {
            for(int y=begin;y<end;++y) {
                auto *row=pixels+size_t(y)*meta.width*3;
                for(int x=0;x<meta.width*3;++x) row[x]=table[row[x]];
            }
        });
        probe.check();
    }
    char fields[256];
    std::snprintf(fields,sizeof(fields),"{\"width\":%d,\"height\":%d,\"orientation\":%d,\"rawBps\":%u,\"warnings\":%u,\"decoder\":\"%s\",\"colorDomain\":\"srgb_encoded\",\"model\":\"",
                  meta.width,meta.height,meta.orientation,meta.bps,meta.warnings,cxo_fallback::decoderTag());
    return std::string(fields)+jsonSafe(meta.model.c_str())+"\"}";
}

std::string decodeFallbackCamera(const std::string &in,const std::string &out,Probe &probe,const std::string &librawError) {
    requireFallbackEligible(in,probe);
    cxo_fallback::Metadata meta;
    const auto outcome=cxo_fallback::decodeCamera(in.c_str(),out.c_str(),fallbackProgress,&probe,meta);
    if (outcome==cxo_fallback::Outcome::Cancelled) throw Cancelled();
    if (outcome!=cxo_fallback::Outcome::Decoded) throw std::runtime_error(librawError);
    // wb_max_v2: the compat camera develop normalises the WB multipliers by their
    // largest value (highlight == 1, as LibRaw's scale_colors does), so the carrier
    // keeps the headroom of the other channels. The scale restores the pre-clip
    // camera units exactly like decodeLibRawCamera: 1 / min(1, preMul). black is
    // reported post-subtraction, as the LibRaw path does.
    double minimumPreMul = 1.0;
    for (int channel = 0; channel < 4; ++channel) {
        const double v = meta.preMul[channel];
        if (std::isfinite(v) && v > 0.0) minimumPreMul = std::fmin(minimumPreMul, v);
    }
    const double cameraLinearScale = 1.0 / minimumPreMul;
    char fields[1200];
    std::snprintf(fields,sizeof(fields),
        "{\"width\":%d,\"height\":%d,\"orientation\":%d,\"rawBps\":%u,"
        "\"warnings\":%u,\"decoder\":\"%s\",\"colorDomain\":\"camera_linear_rgb16\","
        "\"cameraLinearEncoding\":\"wb_max_v2\",\"cameraLinearScale\":%.17g,\"black\":0,\"maximumAfterProcess\":%u,\"dataMaximumAfterProcess\":%u,"
        "\"camMul\":[%.9g,%.9g,%.9g,%.9g],\"preMul\":[%.9g,%.9g,%.9g,%.9g],\"model\":\"",
        meta.width,meta.height,meta.orientation,effectiveWhiteBps(meta.maximum,meta.bps),meta.warnings,cxo_fallback::decoderTag(),
        cameraLinearScale,meta.maximum,meta.dataMaximum,
        meta.camMul[0]*1024.0,meta.camMul[1]*1024.0,meta.camMul[2]*1024.0,meta.camMul[3]*1024.0,
        meta.preMul[0],meta.preMul[1],meta.preMul[2],meta.preMul[3]);
    return std::string(fields)+jsonSafe(meta.model.c_str())+"\",\"make\":\""+jsonSafe(meta.make.c_str())+"\"}";
}

// Decoder priority switch for A/B testing. FlashRaw is preferred by default;
// set the system property `debug.cxo.decoder=libraw` (adb shell setprop) to
// restore the vendored-LibRaw-first path. Both orders keep the other decoder as
// a safety net, so an unsupported format never hard-fails.
bool flashRawPreferred() {
#if defined(__ANDROID__)
    char value[32] = {0};
    if (__system_property_get("debug.cxo.decoder", value) > 0) {
        return std::strcmp(value, "libraw") != 0;
    }
#else
    if (const char *env = std::getenv("CXO_DECODER")) {
        return std::strcmp(env, "libraw") != 0;
    }
#endif
    return true;
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_cxo_filmpack_app_NativeRawBridge_decode(JNIEnv *env,jobject,jstring input,jstring output,jobject cancellation) {
    std::string out;
    try {
        const auto in=utf8(env,input); out=utf8(env,output);
        if (in == out) throw std::runtime_error("RAW cache must not overwrite source");
        const auto method=env->GetMethodID(env->GetObjectClass(cancellation),"isCancelled","()Z");
        if (!method) return nullptr;
        Probe probe{env,cancellation,method};
        std::string decoderError;
        std::string metadata;
        if (flashRawPreferred()) {
            try {
                metadata=decodeFallbackSrgb(in,out,probe,"FlashRaw decode failed");
            } catch(const Cancelled &) {
                throw;
            } catch(const AdmissionRejected &) {
                // Refused by the compat admission before FlashRaw opened
                // anything (clean handle). Its ceiling is narrower than the
                // vendored LibRaw's, which is the next decoder in this order:
                // monochrome DNG and LP64 frames between kCompatMaxPixels and
                // kMaxFramePixels decode here (X2D II 105 MP, Leica Q3 43 MONO).
                metadata=decodeLibRawSrgb(in,out,probe);
            } catch(const std::exception &e) {
                decoderError=e.what();
                metadata=decodeLibRawSrgb(in,out,probe);
            }
        } else {
            try {
                metadata=decodeLibRawSrgb(in,out,probe);
            } catch(const Cancelled &) {
                throw;
            } catch(const AdmissionRejected &) {
                throw;
            } catch(const std::exception &e) {
                decoderError=e.what();
                metadata=decodeFallbackSrgb(in,out,probe,decoderError);
            }
        }
        return env->NewStringUTF(metadata.c_str());
    } catch(const Cancelled &) {
        if(!out.empty()) unlink(out.c_str());
        if(!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/util/concurrent/CancellationException"),"RAW processing cancelled");
    } catch(const std::exception &e) {
        if(!out.empty()) unlink(out.c_str());
        if(!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"),e.what());
    } catch(...) {
        if(!out.empty()) unlink(out.c_str());
        if(!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"),"RAW processing failed");
    }
    return nullptr;
}

// Camera-domain companion for the established sRGB bridge. The file payload remains
// headerless RGB16LE, but the returned metadata explicitly declares its numeric domain.
extern "C" JNIEXPORT jstring JNICALL
Java_dev_cxo_filmpack_app_NativeRawBridge_decodeCamera(JNIEnv *env,jobject,jstring input,jstring output,jobject cancellation) {
    std::string out;
    try {
        const auto in=utf8(env,input); out=utf8(env,output);
        if (in == out) throw std::runtime_error("RAW cache must not overwrite source");
        const auto method=env->GetMethodID(env->GetObjectClass(cancellation),"isCancelled","()Z");
        if (!method) return nullptr;
        Probe probe{env,cancellation,method};
        std::string decoderError;
        std::string metadata;
        if (flashRawPreferred()) {
            try {
                metadata=decodeFallbackCamera(in,out,probe,"FlashRaw decode failed");
            } catch(const Cancelled &) {
                throw;
            } catch(const AdmissionRejected &) {
                // Same fall-through as decode(): a frame over the compat 64 MP
                // ceiling still lands within the vendored LibRaw's LP64 limit.
                // Monochrome DNGs come back through the sRGB bridge instead —
                // decodeLibRawCamera rethrows its own diagnostic for them.
                metadata=decodeLibRawCamera(in,out,probe);
            } catch(const std::exception &e) {
                decoderError=e.what();
                metadata=decodeLibRawCamera(in,out,probe);
            }
        } else {
            try {
                metadata=decodeLibRawCamera(in,out,probe);
            } catch(const Cancelled &) {
                throw;
            } catch(const AdmissionRejected &) {
                throw;
            } catch(const std::exception &e) {
                decoderError=e.what();
                metadata=decodeFallbackCamera(in,out,probe,decoderError);
            }
        }
        return env->NewStringUTF(metadata.c_str());
    } catch(const Cancelled &) {
        if(!out.empty()) unlink(out.c_str());
        if(!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/util/concurrent/CancellationException"),"RAW processing cancelled");
    } catch(const std::exception &e) {
        if(!out.empty()) unlink(out.c_str());
        if(!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"),e.what());
    } catch(...) {
        if(!out.empty()) unlink(out.c_str());
        if(!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"),"RAW processing failed");
    }
    return nullptr;
}

// A successful LibRaw or FlashRaw-compat open identifies a RAW independently of
// document naming. Metadata-only: no unpack, demosaic, thumbnail extraction or
// RGB output.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_cxo_filmpack_app_NativeRawBridge_probeRaw(JNIEnv *env,jobject,jstring input,jobject cancellation) {
    try {
        const auto in=utf8(env,input);
        const auto method=env->GetMethodID(env->GetObjectClass(cancellation),"isCancelled","()Z");
        if (!method) return JNI_FALSE;
        Probe probe{env,cancellation,method}; probe.check();
        LibRaw raw;
        raw.imgdata.rawparams.max_raw_memory_mb=cxo_raw::kLibRawMaxMemoryMb;
        raw.set_progress_handler(progress,&probe);
        const int result=raw.open_file(in.c_str());
        probe.check();
        if (result == LIBRAW_SUCCESS) return JNI_TRUE;
        if (cxo_fallback::probe(in.c_str(),fallbackProgress,&probe)) return JNI_TRUE;
        if (result == LIBRAW_FILE_UNSUPPORTED) return JNI_FALSE;
        check(result, "RAW metadata probe");
        return JNI_TRUE;
    } catch(const Cancelled &) {
        if(!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/util/concurrent/CancellationException"),"RAW probe cancelled");
    } catch(const std::exception &e) {
        if(!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"),e.what());
    }
    return JNI_FALSE;
}

// Metadata-only pixel count used to size memory pressure before a decode.
// Returns max(image area, sensor area) from LibRaw's open_file() sizes, or 0
// when the file is not openable / dimensions are not known yet. Never unpacks,
// so it stays cheap even for 100 MP frames; the Kotlin caller treats 0 as
// "unknown" and skips the pre-decode cache trim.
extern "C" JNIEXPORT jlong JNICALL
Java_dev_cxo_filmpack_app_NativeRawBridge_probeRawDimensions(JNIEnv *env,jobject,jstring input,jobject cancellation) {
    try {
        const auto in=utf8(env,input);
        const auto method=env->GetMethodID(env->GetObjectClass(cancellation),"isCancelled","()Z");
        if (!method) return 0;
        Probe probe{env,cancellation,method}; probe.check();
        LibRaw raw;
        raw.imgdata.rawparams.max_raw_memory_mb=cxo_raw::kLibRawMaxMemoryMb;
        raw.set_progress_handler(progress,&probe);
        if (raw.open_file(in.c_str()) != LIBRAW_SUCCESS) return 0;
        probe.check();
        const auto &s = raw.imgdata.sizes;
        const uint64_t image = uint64_t(std::max(0, int(s.width))) * uint64_t(std::max(0, int(s.height)));
        const uint64_t sensor = uint64_t(std::max(0, int(s.raw_width))) * uint64_t(std::max(0, int(s.raw_height)));
        return static_cast<jlong>(std::max(image, sensor));
    } catch (const Cancelled &) {
        return 0;
    } catch (...) {
        return 0;
    }
}

// Largest embedded JPEG preview of a RAW the calibrated pipeline cannot render
// (missing body profile, monochrome/linear DNG, over-budget pixels, JPEG XL
// ProRAW). The film pipeline then runs on those pixels like on any imported
// JPEG. Layout: [4-byte LE flip][jpeg bytes]; flip is LibRaw's orientation so
// Kotlin can apply the same EXIF transform the RAW path would have.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_cxo_filmpack_app_NativeRawBridge_decodeEmbeddedJpeg(JNIEnv *env,jobject,jstring input,jobject cancellation) {
    try {
        const auto in=utf8(env,input);
        const auto method=env->GetMethodID(env->GetObjectClass(cancellation),"isCancelled","()Z");
        if (!method) return nullptr;
        Probe probe{env,cancellation,method}; probe.check();
        LibRaw raw;
        raw.imgdata.rawparams.max_raw_memory_mb=cxo_raw::kLibRawMaxMemoryMb;
        raw.set_progress_handler(progress,&probe);
        check(raw.open_file(in.c_str()), "RAW metadata");
        probe.check();
        check(raw.unpack_thumb(), "RAW embedded preview");
        probe.check();
        const auto &thumb=raw.imgdata.thumbnail;
        if (thumb.tformat != LIBRAW_THUMBNAIL_JPEG || thumb.tlength <= 0 || !thumb.thumb)
            throw std::runtime_error("RAW has no embedded JPEG preview");
        if (static_cast<std::uint64_t>(thumb.tlength) > cxo_raw::kMaxEmbeddedJpegBytes)
            throw std::runtime_error("RAW embedded JPEG preview is too large");
        const unsigned flip=raw.imgdata.sizes.flip;
        const jsize length=static_cast<jsize>(thumb.tlength);
        jbyteArray out=env->NewByteArray(static_cast<jsize>(4+length));
        // A failed allocation leaves an OutOfMemoryError pending; return so it
        // is thrown, rather than continue with a null array.
        if (!out) return nullptr;
        const jbyte head[4]={static_cast<jbyte>(flip&255),static_cast<jbyte>((flip>>8)&255),
                             static_cast<jbyte>((flip>>16)&255),static_cast<jbyte>((flip>>24)&255)};
        env->SetByteArrayRegion(out,0,4,head);
        env->SetByteArrayRegion(out,4,length,reinterpret_cast<const jbyte*>(thumb.thumb));
        return out;
    } catch(const Cancelled &) {
        if(!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/util/concurrent/CancellationException"),"RAW processing cancelled");
    } catch(const std::exception &e) {
        if(!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"),e.what());
    } catch(...) {
        if(!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/io/IOException"),"RAW processing failed");
    }
    return nullptr;
}

// Test-only fault injection for the isolated-process isolation test. Raising
// SIGSEGV from native mirrors a LibRaw/FlashRaw crash; only the sandbox process
// should die, never the main application. Not reachable from the product UI.
//
// C-17: only debug/test native builds (CMAKE_BUILD_TYPE=Debug, NDEBUG not
// defined) export the symbol; release/stable/perf builds compile it out, so a
// shipped APK carries no deliberate-crash entry point. The Kotlin declaration
// and AIDL hook stay for the test build (the service is not exported).
#ifndef NDEBUG
extern "C" JNIEXPORT void JNICALL
Java_dev_cxo_filmpack_app_NativeRawBridge_nativeCrashForTest(JNIEnv *, jobject) {
    std::raise(SIGSEGV);
}
#endif

// L18: diagnostic counter for FlashRaw fallback handles abandoned instead of
// closed (bounded leak; see abandon() in flashraw_fallback.cpp).
extern "C" JNIEXPORT jlong JNICALL
Java_dev_cxo_filmpack_app_NativeRawBridge_nativeAbandonedHandleCount(JNIEnv *, jobject) {
    return static_cast<jlong>(cxo_fallback::abandonedHandleCount());
}
