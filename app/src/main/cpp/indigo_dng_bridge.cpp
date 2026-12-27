#include <jni.h>
#include <libraw/libraw.h>
#include "dng_abort_sniffer.h"
#include "dng_auto_ptr.h"
#include "dng_camera_profile.h"
#include "dng_color_spec.h"
#include "dng_exceptions.h"
#include "dng_file_stream.h"
#include "dng_host.h"
#include "dng_ifd.h"
#include "dng_image.h"
#include "dng_info.h"
#include "dng_negative.h"
#include "dng_pixel_buffer.h"
#include "dng_shared.h"
#include "dng_tag_types.h"
#include "dng_tag_values.h"
#include <algorithm>
#include <cctype>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <iomanip>
#include <memory>
#include <sstream>
#include <stdexcept>
#include <string>
#include <vector>
#include <unistd.h>

namespace {
std::string jniPath(JNIEnv *env, jstring value) {
    if (!value) throw std::runtime_error("Indigo DNG path is null");
    const char *p = env->GetStringUTFChars(value, nullptr);
    if (!p) throw std::runtime_error("Cannot read Indigo DNG path");
    std::string result(p);
    env->ReleaseStringUTFChars(value, p);
    return result;
}

std::string jsonEscape(const char *value) {
    if (!value) return "";
    std::string result;
    while (*value) {
        const unsigned char c = static_cast<unsigned char>(*value++);
        if (c == '"' || c == '\\') result += '\\';
        if (c >= 32) result += static_cast<char>(c);
    }
    return result;
}

bool containsIgnoreCase(const std::string &haystack, const char *needle) {
    if (!needle || !*needle) return false;
    std::string hLower;
    hLower.reserve(haystack.size());
    for (unsigned char c : haystack) {
        hLower.push_back(static_cast<char>(std::tolower(c)));
    }
    std::string nLower;
    for (const char *p = needle; *p; ++p) {
        nLower.push_back(static_cast<char>(std::tolower(static_cast<unsigned char>(*p))));
    }
    return hLower.find(nLower) != std::string::npos;
}

class IndigoCancellation final : public dng_abort_sniffer {
    JNIEnv *env;
    jobject probe;
    jmethodID method;
public:
    IndigoCancellation(JNIEnv *e, jobject p) : env(e), probe(p) {
        method = env->GetMethodID(env->GetObjectClass(probe), "isCancelled", "()Z");
        if (!method) throw std::runtime_error("RAW cancellation callback unavailable");
    }
    bool cancelled() {
        return env->ExceptionCheck() || env->CallBooleanMethod(probe, method) || env->ExceptionCheck();
    }
    void Sniff() override {
        if (cancelled()) ThrowUserCanceled();
    }
};

int librawProgress(void *context, enum LibRaw_progress, int, int) {
    return static_cast<IndigoCancellation *>(context)->cancelled() ? 1 : 0;
}

void checkDimensions(uint32_t width, uint32_t height) {
    if (!width || !height || uint64_t(width) * height > 60'000'000ULL) {
        throw std::runtime_error("Indigo Linear DNG exceeds the 60MP limit");
    }
}

uint16_t readU16(const uint8_t *p, bool little) {
    return little
        ? static_cast<uint16_t>(p[0] | (uint16_t(p[1]) << 8))
        : static_cast<uint16_t>((uint16_t(p[0]) << 8) | p[1]);
}

uint32_t readU32(const uint8_t *p, bool little) {
    return little
        ? (uint32_t(p[0]) | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24))
        : ((uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | uint32_t(p[3]));
}

bool hasAdobeOrIndigoDngTags(const std::string &filePath) {
    std::unique_ptr<FILE, int (*)(FILE *)> fp(std::fopen(filePath.c_str(), "rb"), std::fclose);
    if (!fp) return false;
    uint8_t hdr[8];
    if (std::fread(hdr, 1, 8, fp.get()) != 8) return false;
    bool little = false;
    if (hdr[0] == 'I' && hdr[1] == 'I') little = true;
    else if (hdr[0] == 'M' && hdr[1] == 'M') little = false;
    else return false;
    if (readU16(hdr + 2, little) != 42) return false;
    const uint32_t ifd0Offset = readU32(hdr + 4, little);

    auto scanIfd = [&](uint32_t offset, std::vector<uint32_t> *subIfds) -> bool {
        if (offset < 8) return false;
        if (std::fseek(fp.get(), static_cast<long>(offset), SEEK_SET) != 0) return false;
        uint8_t countBuf[2];
        if (std::fread(countBuf, 1, 2, fp.get()) != 2) return false;
        const uint16_t count = readU16(countBuf, little);
        if (count == 0 || count > 1000) return false;
        std::vector<uint8_t> entries(size_t(count) * 12);
        if (std::fread(entries.data(), 1, entries.size(), fp.get()) != entries.size()) return false;
        for (uint16_t i = 0; i < count; ++i) {
            const uint8_t *e = entries.data() + size_t(i) * 12;
            const uint16_t tag = readU16(e, little);
            if (tag == 52543 || tag == 52544 || tag == 52525) {
                return true;
            }
            if (tag == 330 && subIfds) {
                const uint16_t type = readU16(e + 2, little);
                const uint32_t cnt = readU32(e + 4, little);
                if ((type == 4 || type == 13) && cnt > 0 && cnt <= 32) {
                    if (cnt == 1) {
                        subIfds->push_back(readU32(e + 8, little));
                    } else {
                        const uint32_t listOff = readU32(e + 8, little);
                        if (std::fseek(fp.get(), static_cast<long>(listOff), SEEK_SET) == 0) {
                            std::vector<uint8_t> subBuf(size_t(cnt) * 4);
                            if (std::fread(subBuf.data(), 1, subBuf.size(), fp.get()) == subBuf.size()) {
                                for (uint32_t k = 0; k < cnt; ++k) {
                                    subIfds->push_back(readU32(subBuf.data() + size_t(k) * 4, little));
                                }
                            }
                        }
                    }
                }
            }
        }
        return false;
    };

    std::vector<uint32_t> subIfds;
    if (scanIfd(ifd0Offset, &subIfds)) return true;
    for (uint32_t sub : subIfds) {
        if (scanIfd(sub, nullptr)) return true;
    }
    return false;
}
}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_dev_cxo_filmpack_app_NativeRawBridge_decodeIndigoLinearDng(
        JNIEnv *env, jobject, jstring input, jstring output, jobject probe) {
    std::string out;
    bool ownsOutput = false;
    try {
        const auto in = jniPath(env, input);
        out = jniPath(env, output);
        if (in == out) throw std::runtime_error("RAW cache must not overwrite source");

        IndigoCancellation cancellation(env, probe);
        cancellation.Sniff();

        // Metadata-only admission: reject Bayer RAW, Apple ProRAW, and non-DNG streams early.
        std::string make;
        std::string model;
        std::string software;
        {
            LibRaw metadata;
            metadata.set_progress_handler(librawProgress, &cancellation);
            const int status = metadata.open_file(in.c_str());
            cancellation.Sniff();
            if (status != LIBRAW_SUCCESS) return nullptr;
            const auto &id = metadata.imgdata.idata;
            if (!id.dng_version || id.filters != 0 || id.colors != 3) {
                return nullptr;
            }
            make = id.make;
            model = id.model;
            software = id.software;
            if (make == "Apple") return nullptr;
        }

        dng_host host(nullptr, &cancellation);
        dng_file_stream stream(in.c_str());
        stream.SetSniffer(&cancellation);
        dng_info info;
        info.Parse(host, stream);
        info.PostParse(host);
        if (!info.IsValidDNG() || info.fMainIndex < 0) return nullptr;

        const auto &ifd = *info.fIFD.at(static_cast<size_t>(info.fMainIndex));
        if (ifd.fPhotometricInterpretation != piLinearRaw || ifd.fSamplesPerPixel != 3) {
            return nullptr;
        }

        const std::string exifMake = info.fExif.Get() ? std::string(info.fExif->fMake.Get()) : make;
        if (exifMake == "Apple") return nullptr;

        const std::string exifSoftware = info.fExif.Get() ? std::string(info.fExif->fSoftware.Get()) : software;
        const std::string uniqueModel = info.fShared.Get() ? std::string(info.fShared->fUniqueCameraModel.Get()) : "";
        const std::string profileName = info.fShared.Get() ? std::string(info.fShared->fCameraProfile.fProfileName.Get()) : "";

        const bool nameMatchesIndigo =
            containsIgnoreCase(exifSoftware, "indigo") ||
            containsIgnoreCase(uniqueModel, "indigo") ||
            containsIgnoreCase(profileName, "bonsai") ||
            containsIgnoreCase(profileName, "indigo");
        if (!nameMatchesIndigo && !hasAdobeOrIndigoDngTags(in)) {
            return nullptr;
        }

        checkDimensions(ifd.fImageWidth, ifd.fImageLength);
        if (ifd.fCompression == ccJXL) {
            throw std::runtime_error("JPEG XL Linear DNG is not supported yet");
        }

        AutoPtr<dng_negative> negative(host.Make_dng_negative());
        negative->Parse(host, stream, info);
        negative->PostParse(host, stream, info);
        cancellation.Sniff();
        negative->ReadStage1Image(host, stream, info);
        negative->BuildStage2Image(host);
        negative->BuildStage3Image(host);
        cancellation.Sniff();

        dng_camera_profile_id profileId;
        dng_camera_profile profile;
        const bool hasProfile = negative->GetProfileByID(profileId, profile);

        AutoPtr<dng_color_spec> spec(negative->MakeColorSpec(profileId));
        if (negative->HasCameraNeutral()) {
            spec->SetWhiteXY(spec->NeutralToXY(negative->CameraNeutral()));
        } else if (negative->HasCameraWhiteXY()) {
            spec->SetWhiteXY(negative->CameraWhiteXY());
        } else {
            spec->SetWhiteXY(D50_xy_coord());
        }

        const dng_matrix_3by3 proPhotoToPCS(
            0.7976749, 0.1351917, 0.0313534,
            0.2880402, 0.7118741, 0.0000857,
            0.0,       0.0,       0.82521);
        const dng_matrix_3by3 proPhotoToSRGB(
            2.034369, -0.727635, -0.306734,
           -0.228827,  1.231753, -0.002927,
           -0.008565, -0.153273,  1.161838);
        const auto cameraToSRGB = proPhotoToSRGB * Invert(proPhotoToPCS) * spec->CameraToPCS();

        double profileExposureOffset = hasProfile ? profile.BaselineExposureOffset().As_real64() : 0.0;
        const auto preserveProfileOffset = [&](const dng_camera_profile_info &parsed) {
            if (hasProfile &&
                std::string(parsed.fProfileName.Get()) == profile.Name().Get() &&
                parsed.fBaselineExposureOffset.IsValid()) {
                profileExposureOffset = parsed.fBaselineExposureOffset.As_real64();
            }
        };
        if (info.fShared.Get()) {
            preserveProfileOffset(info.fShared->fCameraProfile);
            for (const auto &parsed : info.fShared->fExtraCameraProfiles) {
                preserveProfileOffset(parsed);
            }
        }
        const double baselineExposure = (info.fShared.Get() && info.fShared->fBaselineExposure.IsValid()
            ? info.fShared->fBaselineExposure.As_real64() : negative->BaselineExposure())
            + profileExposureOffset;
        const float baselineScale = static_cast<float>(std::exp2(baselineExposure));

        const dng_image *image = negative->Stage3Image();
        if (!image || image->Planes() != 3) {
            throw std::runtime_error("Indigo Linear DNG stage 3 image unavailable");
        }
        const auto bounds = image->Bounds();
        const int width = bounds.W();
        const int height = bounds.H();
        checkDimensions(static_cast<uint32_t>(width), static_cast<uint32_t>(height));
        cancellation.Sniff();

        ownsOutput = true;
        using FilePtr = std::unique_ptr<FILE, int (*)(FILE *)>;
        FilePtr file(std::fopen(out.c_str(), "wb"), std::fclose);
        if (!file) throw std::runtime_error("Cannot create Indigo Linear DNG RGB16 cache");

        constexpr float kLinearOne = 16384.0f;
        std::vector<uint16_t> row(size_t(width) * 3);
        std::vector<float> linearRow(row.size());
        float matrix[3][3];
        for (int r = 0; r < 3; ++r) {
            for (int c = 0; c < 3; ++c) {
                matrix[r][c] = static_cast<float>(cameraToSRGB[r][c]);
            }
        }

        for (int y = 0; y < height; ++y) {
            cancellation.Sniff();
            dng_pixel_buffer buffer;
            buffer.fArea = dng_rect(bounds.t + y, bounds.l, bounds.t + y + 1, bounds.r);
            buffer.fPlane = 0;
            buffer.fPlanes = 3;
            buffer.fRowStep = width * 3;
            buffer.fColStep = 3;
            buffer.fPlaneStep = 1;
            buffer.fPixelType = ttFloat;
            buffer.fPixelSize = 4;
            buffer.fData = linearRow.data();
            image->Get(buffer);

            for (int x = 0; x < width; ++x) {
                const float rIn = linearRow[size_t(x) * 3];
                const float gIn = linearRow[size_t(x) * 3 + 1];
                const float bIn = linearRow[size_t(x) * 3 + 2];
                for (int c = 0; c < 3; ++c) {
                    const float srgbVal =
                        (matrix[c][0] * rIn + matrix[c][1] * gIn + matrix[c][2] * bIn) * baselineScale;
                    const float scaled = std::clamp(srgbVal * kLinearOne, 0.0f, 65535.0f);
                    row[size_t(x) * 3 + c] = static_cast<uint16_t>(std::nearbyint(scaled));
                }
            }

            if (std::fwrite(row.data(), sizeof(uint16_t), row.size(), file.get()) != row.size()) {
                throw std::runtime_error("Cannot write Indigo Linear DNG RGB16 cache");
            }
        }

        if (std::fflush(file.get()) || std::ferror(file.get())) {
            throw std::runtime_error("Cannot flush Indigo Linear DNG RGB16 cache");
        }
        FILE *finished = file.release();
        if (std::fclose(finished)) {
            throw std::runtime_error("Cannot close Indigo Linear DNG RGB16 cache");
        }
        cancellation.Sniff();

        std::ostringstream meta;
        meta << std::setprecision(17)
             << "{\"width\":" << width
             << ",\"height\":" << height
             << ",\"orientation\":" << negative->Orientation().GetTIFF()
             << ",\"rawBps\":16"
             << ",\"colorDomain\":\"indigo_linear_srgb\""
             << ",\"linearOne\":" << kLinearOne
             << ",\"make\":\"" << jsonEscape(exifMake.c_str()) << "\""
             << ",\"model\":\"" << jsonEscape(model.c_str()) << "\""
             << ",\"software\":\"" << jsonEscape(exifSoftware.c_str()) << "\""
             << ",\"renderer\":\"Adobe DNG SDK 1.7.1\""
             << ",\"isIndigo\":true"
             << ",\"dngBaselineExposure\":" << baselineExposure
             << ",\"dngBaselineScale\":" << baselineScale
             << ",\"dngProfileName\":\"" << jsonEscape(hasProfile ? profile.Name().Get() : profileName.c_str()) << "\""
             << "}";

        jstring result = env->NewStringUTF(meta.str().c_str());
        if (!result) throw std::runtime_error("Cannot create Indigo Linear DNG metadata");
        return result;
    } catch (const dng_exception &error) {
        if (ownsOutput) ::unlink(out.c_str());
        if (!env->ExceptionCheck()) {
            const bool cancelled = error.ErrorCode() == dng_error_user_canceled;
            env->ThrowNew(
                env->FindClass(cancelled ? "java/util/concurrent/CancellationException" : "java/io/IOException"),
                cancelled ? "Indigo Linear DNG processing cancelled"
                          : ("Indigo Linear DNG decoding failed (DNG error " + std::to_string(error.ErrorCode()) + ")").c_str());
        }
    } catch (const std::exception &error) {
        if (ownsOutput) ::unlink(out.c_str());
        if (!env->ExceptionCheck()) {
            env->ThrowNew(env->FindClass("java/io/IOException"), error.what());
        }
    } catch (...) {
        if (ownsOutput) ::unlink(out.c_str());
        if (!env->ExceptionCheck()) {
            env->ThrowNew(env->FindClass("java/io/IOException"), "Indigo Linear DNG processing failed");
        }
    }
    return nullptr;
}
