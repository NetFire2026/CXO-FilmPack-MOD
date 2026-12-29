cmake_minimum_required(VERSION 3.22.1)
project(cxo_acceleration LANGUAGES C CXX)

# Every shared library here is reached only through its JNI entry points, and
# JNIEXPORT keeps those visible. Everything else stays local, including the
# copy of libc++ and the third-party code statically linked into each library:
# under c++_static the process-wide symbol table would otherwise let one
# library's copy answer another's lookup.
function(cxo_hide_symbols target)
    target_compile_options(${target} PRIVATE -fvisibility=hidden -fvisibility-inlines-hidden)
    target_link_options(${target} PRIVATE -Wl,--exclude-libs,ALL)
endfunction()

# RAW is independent of the optional ARM64-only RGB entry accelerator.
#
# The vendored LibRaw is compiled from a *patched copy* under the build tree, not
# from vendor/libraw: local camera fixes go through cmake/patch-libraw.cmake so the
# vendored tree keeps matching upstream, and so an upstream upgrade fails at
# configure time instead of silently dropping a fix. The copy is keyed by a hash of
# the patch inputs, so editing a patch re-stages it and nothing stale is reused.
set(LIBRAW_VENDOR "${CMAKE_CURRENT_SOURCE_DIR}/vendor/libraw")
# replace_libraw() targets this directory; everything below compiles from it.
set(LIBRAW_PATCH_DIR "${CMAKE_CURRENT_BINARY_DIR}/libraw-patched")
set(RAW_SOURCE "${LIBRAW_PATCH_DIR}")
file(GLOB LIBRAW_PATCH_INPUTS CONFIGURE_DEPENDS
    "${CMAKE_CURRENT_SOURCE_DIR}/cmake/libraw_patch.cmake"
    "${CMAKE_CURRENT_SOURCE_DIR}/cmake/patch-libraw.cmake")
set(_libraw_patch_fingerprint "")
foreach(_patch_input ${LIBRAW_PATCH_INPUTS})
    file(SHA256 "${_patch_input}" _patch_hash)
    string(APPEND _libraw_patch_fingerprint "${_patch_hash}")
endforeach()
string(SHA256 LIBRAW_PATCH_HASH "${_libraw_patch_fingerprint}")
set(LIBRAW_PATCH_STAMP "${RAW_SOURCE}/.patch-${LIBRAW_PATCH_HASH}")
if(NOT EXISTS "${LIBRAW_PATCH_STAMP}")
    message(STATUS "LibRaw: staging patched copy ${LIBRAW_PATCH_HASH}")
    file(REMOVE_RECURSE "${RAW_SOURCE}")
    foreach(_libraw_dir libraw src internal)
        file(COPY "${LIBRAW_VENDOR}/${_libraw_dir}" DESTINATION "${RAW_SOURCE}")
    endforeach()
    foreach(_libraw_notice LICENSE.LGPL LICENSE.CDDL COPYRIGHT Changelog.txt)
        file(COPY "${LIBRAW_VENDOR}/${_libraw_notice}" DESTINATION "${RAW_SOURCE}")
    endforeach()
    include("${CMAKE_CURRENT_SOURCE_DIR}/cmake/patch-libraw.cmake")
    file(WRITE "${LIBRAW_PATCH_STAMP}" "${LIBRAW_PATCH_HASH}")
endif()
file(GLOB_RECURSE RAW_SOURCES CONFIGURE_DEPENDS "${RAW_SOURCE}/src/*.cpp")
# libraw_c_api.cpp defines the libraw_* C symbols that the FlashRaw compat
# archive also exports; raw_bridge.cpp only uses the C++ class, so drop it.
list(FILTER RAW_SOURCES EXCLUDE REGEX "libraw_c_api\\.cpp$")
list(FILTER RAW_SOURCES EXCLUDE REGEX "_ph\\.cpp$")
add_library(cxo_raw_vendor STATIC ${RAW_SOURCES})
set_target_properties(cxo_raw_vendor PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_include_directories(cxo_raw_vendor PUBLIC "${RAW_SOURCE}")
target_compile_definitions(cxo_raw_vendor PUBLIC LIBRAW_NODLL LIBRAW_USE_AUTOPTR USE_ZLIB)
# P7: vendored LibRaw's OpenMP pragmas (AHD/X-Trans demosaic and the unpack
# decoders). The runtime is linked statically into libcxo_raw below, so no
# libomp.so is added to the APK. raw_bridge.cpp caps the team size per decode
# from the `debug.cxo.omp` property (see librawOmpThreads()).
target_compile_options(cxo_raw_vendor PRIVATE -O3 -fopenmp)
target_link_libraries(cxo_raw_vendor PUBLIC z)
# Upstream libjpeg-turbo explicitly forbids add_subdirectory(). Build its pinned,
# local source separately; no network access is performed by this build.
include(ExternalProject)
set(JPEG_SOURCE "${CMAKE_CURRENT_SOURCE_DIR}/vendor/libjpeg-turbo")
set(JPEG_BINARY "${CMAKE_CURRENT_BINARY_DIR}/jpeg-build")
file(MAKE_DIRECTORY "${JPEG_BINARY}")
ExternalProject_Add(cxo_jpeg_vendor
    SOURCE_DIR "${JPEG_SOURCE}"
    BINARY_DIR "${JPEG_BINARY}"
    CMAKE_ARGS
        "-DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE}"
        "-DCMAKE_MAKE_PROGRAM=${CMAKE_MAKE_PROGRAM}"
        "-DCMAKE_BUILD_TYPE=Release"
        "-DCMAKE_POSITION_INDEPENDENT_CODE=ON"
        "-DANDROID_ABI=${ANDROID_ABI}"
        "-DANDROID_PLATFORM=android-26"
        "-DANDROID_STL=c++_static"
        "-DENABLE_SHARED=OFF" "-DENABLE_STATIC=ON"
        "-DWITH_TURBOJPEG=OFF" "-DWITH_TOOLS=OFF" "-DWITH_TESTS=OFF"
        "-DWITH_SIMD=ON" "-DREQUIRE_SIMD=ON"
    BUILD_COMMAND "${CMAKE_COMMAND}" --build <BINARY_DIR> --target jpeg-static --parallel 4
    INSTALL_COMMAND ""
    BUILD_BYPRODUCTS "${JPEG_BINARY}/libjpeg.a"
)
add_library(cxo_jpeg_static STATIC IMPORTED)
set_target_properties(cxo_jpeg_static PROPERTIES IMPORTED_LOCATION "${JPEG_BINARY}/libjpeg.a")

# Minimal embedded-profile Apple Linear DNG renderer. JPEG XL (Apple ProRAW
# 10-bit) is decoded through the vendored libjxl 0.11.2 below.
set(DNG_SOURCE "${CMAKE_CURRENT_SOURCE_DIR}/vendor/dng-sdk/source")
file(GLOB DNG_SOURCES CONFIGURE_DEPENDS "${DNG_SOURCE}/*.cpp")
add_library(cxo_dng_sdk STATIC ${DNG_SOURCES})
set_target_properties(cxo_dng_sdk PROPERTIES POSITION_INDEPENDENT_CODE ON)
set(JXL_SOURCE "${CMAKE_CURRENT_SOURCE_DIR}/vendor/libjxl")
target_include_directories(cxo_dng_sdk PUBLIC "${DNG_SOURCE}" "${CMAKE_CURRENT_SOURCE_DIR}/vendor/dng-sdk/include"
    "${JXL_SOURCE}/lib/include" "${CMAKE_CURRENT_BINARY_DIR}/jxl-build/lib/include")
target_compile_features(cxo_dng_sdk PUBLIC cxx_std_17)
target_compile_definitions(cxo_dng_sdk PUBLIC qAndroid=1 qMacOS=0 qWinOS=0 qLinux=0
    qDNGUseXMP=0 qDNGXMPFiles=0 qDNGXMPDocOps=0 qDNGUseLibJPEG=1 qDNGSupportVC5=0
    qDNGThreadSafe=1 qDNGValidate=0 qDNGValidateTarget=0 qDNGUseStdInt=1
    JXL_STATIC_DEFINE)
target_compile_options(cxo_dng_sdk PRIVATE -O3 -Wno-multichar -ffunction-sections -fdata-sections)
target_link_libraries(cxo_dng_sdk PUBLIC z)
# Lossy-JPEG LinearRaw tiles (DNG Compression=34892) are decoded by the SDK's
# own DecodeLossyJPEG, which only exists when qDNGUseLibJPEG is on. Same pinned
# libjpeg-turbo source as the JPEG writer bridge further down; jconfig.h lives
# in the ExternalProject build tree, hence the dependency.
target_include_directories(cxo_dng_sdk PUBLIC "${JPEG_SOURCE}/src" "${JPEG_BINARY}")
target_link_libraries(cxo_dng_sdk PUBLIC cxo_jpeg_static)
add_dependencies(cxo_dng_sdk cxo_jpeg_vendor)
# Bundled libjxl 0.11.2 (matches DNG SDK 1.7.1) with its third_party deps
# (highway, brotli, skcms). Static, decoder + encoder (dng_jxl.cpp uses both),
# everything optional disabled; no network access is performed by this build.
set(BUILD_TESTING OFF)
set(JPEGXL_ENABLE_BENCHMARK OFF CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_DEVTOOLS OFF CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_TOOLS OFF CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_JPEGLI OFF CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_JPEGLI_LIBJPEG OFF CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_DOXYGEN OFF CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_MANPAGES OFF CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_EXAMPLES OFF CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_JNI OFF CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_SJPEG OFF CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_OPENEXR OFF CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_VIEWERS OFF CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_TCMALLOC OFF CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_FUZZERS OFF CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_PLUGINS OFF CACHE BOOL "" FORCE)
set(JPEGXL_WARNINGS_AS_ERRORS OFF CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_TRANSCODE_JPEG ON CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_BOXES ON CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
add_subdirectory(${JXL_SOURCE} jxl-build EXCLUDE_FROM_ALL)
# armeabi-v7a + thumb2 + AGP's -mrelax-all hits the NDK clang bug
# "out of range pc-relative fixup value" in large SIMD/table-heavy files
# (brotli literal_cost.c, libjxl convolve_separable5.cc). Compiling the
# vendored libjxl tree in ARM mode avoids it (last -marm wins over the
# toolchain's -mthumb because target options follow global flags).
if(ANDROID_ABI STREQUAL "armeabi-v7a")
    foreach(_jxl_arm_target hwy brotlicommon brotlienc brotlidec skcms
            jxl_dec-obj jxl_enc-obj jxl_threads jxl_cms jxl jxl_dec)
        if(TARGET ${_jxl_arm_target})
            target_compile_options(${_jxl_arm_target} PRIVATE -marm)
        endif()
    endforeach()
endif()
# FlashRaw fallback decoder (libraw-compat C API) for cameras outside LibRaw
# 0.22.3's support set. Per-ABI static archives named libraw.a are built from
# the vendored v0.7.0 source (vendor/flashraw-src) via
# vendor/flashraw/build-from-source.sh; lld extracts only referenced objects,
# so the archive size does not reach the APK.
set(FLASHRAW_SOURCE "${CMAKE_CURRENT_SOURCE_DIR}/vendor/flashraw")
add_library(cxo_flashraw STATIC IMPORTED)
set_target_properties(cxo_flashraw PROPERTIES IMPORTED_LOCATION
    "${FLASHRAW_SOURCE}/${ANDROID_ABI}/libraw.a")
# Separate TU: the compat headers redeclare `class LibRaw` / `libraw_data_t`,
# so they must never be visible where the vendored LibRaw headers are included.
add_library(cxo_flashraw_fallback STATIC flashraw_fallback.cpp)
target_compile_features(cxo_flashraw_fallback PUBLIC cxx_std_17)
target_compile_options(cxo_flashraw_fallback PRIVATE -O3 -Wall -Wextra -Werror)
target_include_directories(cxo_flashraw_fallback PRIVATE "${FLASHRAW_SOURCE}/include")
target_link_libraries(cxo_flashraw_fallback PUBLIC cxo_flashraw)

# TrueLinearDNG reconstruction core (MIT, see truelinear/). Decoding stays in
# CXO's profiled-DNG paths; this core turns the decoded linear cache into a
# 12-tap scene-linear rebuilt canvas (+ optional optics / Day-7 shoulder / LUT).
if(ANDROID_ABI STREQUAL "arm64-v8a")
    add_library(cxo_truelinear_core STATIC
        truelinear/look.cpp
        truelinear/optics.cpp
        truelinear/pipeline.cpp
        truelinear/vk_backend.cpp)
    target_compile_features(cxo_truelinear_core PUBLIC cxx_std_17)
    target_include_directories(cxo_truelinear_core PUBLIC "${CMAKE_CURRENT_SOURCE_DIR}/truelinear")
    # Third-party core: keep its warning volume out of CXO's -Werror build.
    target_compile_options(cxo_truelinear_core PRIVATE -O2 -w -fvisibility=hidden
        -fvisibility-inlines-hidden -ffp-contract=off)
    target_link_libraries(cxo_truelinear_core PUBLIC dl m)
    set(TRUELINEAR_BRIDGE truelinear_bridge.cpp)
else()
    set(TRUELINEAR_BRIDGE truelinear_bridge_stub.cpp)
endif()

add_library(cxo_raw SHARED raw_bridge.cpp apple_proraw_bridge.cpp indigo_dng_bridge.cpp dng_shape.cpp ${TRUELINEAR_BRIDGE})
target_compile_features(cxo_raw PRIVATE cxx_std_17)
# -fopenmp defines _OPENMP so raw_bridge.cpp can size the LibRaw team.
target_compile_options(cxo_raw PRIVATE -O3 -Wall -Wextra -Werror -fopenmp)
cxo_hide_symbols(cxo_raw)
# P7: link the static OpenMP runtime into libcxo_raw (no libomp.so NEEDED).
target_link_options(cxo_raw PRIVATE -Wl,-z,max-page-size=16384 -fopenmp -static-openmp)
target_link_libraries(cxo_raw PRIVATE cxo_raw_vendor cxo_dng_sdk cxo_flashraw_fallback jxl jxl_threads)
if(ANDROID_ABI STREQUAL "arm64-v8a")
    target_link_libraries(cxo_raw PRIVATE cxo_truelinear_core)
endif()

# Output color table pack kernel used by OutputColorTransform (depthLab/ExperimentalPipeline).
add_library(cxo_output SHARED output_bridge.cpp)
target_compile_features(cxo_output PRIVATE cxx_std_17)
target_compile_options(cxo_output PRIVATE -O3 -Wall -Wextra -Werror -fno-fast-math -ffp-contract=off)
target_link_options(cxo_output PRIVATE -Wl,-z,max-page-size=16384)
cxo_hide_symbols(cxo_output)

if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
    # No exact native kernels on other ABIs: the Kotlin reference is used.
    add_library(cxo_film SHARED unsupported.cpp)
    add_library(cxo_entry SHARED unsupported.cpp)
    add_library(cxo_jpeg SHARED unsupported.cpp)
    add_library(cxo_pack SHARED unsupported.cpp)
    add_library(cxo_rawhsv SHARED unsupported.cpp)
    add_library(cxo_rawrgb SHARED unsupported.cpp)
    add_library(cxo_grain SHARED unsupported.cpp)
    add_library(cxo_cmm SHARED unsupported.cpp)
    add_library(cxo_post SHARED unsupported.cpp)
    add_library(cxo_resample SHARED unsupported.cpp)
    add_library(cxo_scene SHARED unsupported.cpp)
    add_library(cxo_ncnn SHARED unsupported.cpp)
    add_library(cxo_depthkernels SHARED unsupported.cpp)
    add_library(cxo_qnnbridge SHARED unsupported.cpp)
    foreach(_cxo_target cxo_pack cxo_film cxo_entry cxo_jpeg cxo_rawhsv cxo_rawrgb cxo_grain cxo_cmm cxo_post cxo_resample cxo_scene cxo_ncnn cxo_depthkernels cxo_qnnbridge)
        cxo_hide_symbols(${_cxo_target})
        target_link_options(${_cxo_target} PRIVATE -Wl,-z,max-page-size=16384)
    endforeach()
    return()
endif()

add_library(cxo_film SHARED film.cpp)
target_compile_features(cxo_film PRIVATE cxx_std_17)
# Exact RGB film kernel: every binary32 rounding point must survive, matching
# the Kotlin gold reference. The scalar port uses no FMA and FE_TONEAREST.
target_include_directories(cxo_film PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
target_compile_options(cxo_film PRIVATE -O3 -Wall -Wextra -Werror -fno-fast-math -ffp-contract=off -frounding-math -fno-math-errno)
cxo_hide_symbols(cxo_film)
target_link_options(cxo_film PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(cxo_film PRIVATE m)

add_library(cxo_pack SHARED pack.cpp)
target_compile_features(cxo_pack PRIVATE cxx_std_17)
target_compile_options(cxo_pack PRIVATE -O3 -Wall -Wextra -Werror -fno-fast-math -ffp-contract=off)
cxo_hide_symbols(cxo_pack)
target_link_options(cxo_pack PRIVATE -Wl,-z,max-page-size=16384)

# Exact RAW HSV film kernel. Same rounding discipline as cxo_film: no FMA, no
# fast-math, ties-to-even, so the ARM64 output matches the Kotlin reference.
add_library(cxo_rawhsv SHARED raw_hsv.cpp)
target_compile_features(cxo_rawhsv PRIVATE cxx_std_17)
target_include_directories(cxo_rawhsv PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
target_compile_options(cxo_rawhsv PRIVATE -O3 -Wall -Wextra -Werror -fno-fast-math -ffp-contract=off -frounding-math -fno-math-errno)
cxo_hide_symbols(cxo_rawhsv)
target_link_options(cxo_rawhsv PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(cxo_rawhsv PRIVATE m)

# Exact RAW RGB0 film kernel. Same rounding discipline as cxo_rawhsv: no FMA,
# no fast-math, ties-to-even, so the ARM64 output matches the Kotlin reference.
add_library(cxo_rawrgb SHARED raw_rgb.cpp)
target_compile_features(cxo_rawrgb PRIVATE cxx_std_17)
target_include_directories(cxo_rawrgb PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
target_compile_options(cxo_rawrgb PRIVATE -O3 -Wall -Wextra -Werror -fno-fast-math -ffp-contract=off -frounding-math -fno-math-errno)
cxo_hide_symbols(cxo_rawrgb)
target_link_options(cxo_rawrgb PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(cxo_rawrgb PRIVATE m)

# Exact grain patch kernel (NativeGrain8Patch). Integer arithmetic plus one
# float<->Q15 ties-to-even rounding step: no fast-math, no FMA.
add_library(cxo_grain SHARED grain.cpp)
target_compile_features(cxo_grain PRIVATE cxx_std_17)
target_include_directories(cxo_grain PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
target_compile_options(cxo_grain PRIVATE -O3 -Wall -Wextra -Werror -fno-fast-math -ffp-contract=off -frounding-math -fno-math-errno)
cxo_hide_symbols(cxo_grain)
target_link_options(cxo_grain PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(cxo_grain PRIVATE m)

add_library(cxo_entry SHARED entry.cpp)
target_compile_features(cxo_entry PRIVATE cxx_std_17)
# Preserve all binary32 rounding points except the explicitly recovered FMA.
target_compile_options(cxo_entry PRIVATE -O3 -Wall -Wextra -Werror -fno-fast-math -ffp-contract=off -frounding-math)
cxo_hide_symbols(cxo_entry)
target_link_options(cxo_entry PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(cxo_entry PRIVATE m)

add_library(cxo_jpeg SHARED jpeg_bridge.cpp jpeg_source.cpp)
add_dependencies(cxo_jpeg cxo_jpeg_vendor)
target_compile_features(cxo_jpeg PRIVATE cxx_std_17)
target_include_directories(cxo_jpeg PRIVATE "${JPEG_SOURCE}/src" "${JPEG_BINARY}")
target_compile_options(cxo_jpeg PRIVATE -O3 -Wall -Wextra -Werror)
cxo_hide_symbols(cxo_jpeg)
target_link_options(cxo_jpeg PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(cxo_jpeg PRIVATE cxo_jpeg_static)

# Exact output CMM tetrahedral interpolation: the LittleCMS TetrahedralInterp16
# integer evaluator behind FixedWideGamutToSrgb (see cmm.cpp). Same rounding
# discipline as cxo_film: no FMA, no fast-math, ties-to-even, so the ARM64
# output matches the Kotlin reference bit for bit.
add_library(cxo_cmm SHARED cmm.cpp)
target_compile_features(cxo_cmm PRIVATE cxx_std_17)
target_compile_options(cxo_cmm PRIVATE -O3 -Wall -Wextra -Werror -fno-fast-math -ffp-contract=off -frounding-math)
cxo_hide_symbols(cxo_cmm)
target_link_options(cxo_cmm PRIVATE -Wl,-z,max-page-size=16384)

# Exact per-pixel post transform evaluator behind PostProcessTransform
# (see post.cpp): 65^3 tetrahedral sampling and the RAW gain-table lookup.
# Same rounding discipline as cxo_film: no FMA, no fast-math, so the ARM64
# output matches the Kotlin reference bit for bit.
add_library(cxo_post SHARED post.cpp)
target_compile_features(cxo_post PRIVATE cxx_std_17)
target_compile_options(cxo_post PRIVATE -O3 -Wall -Wextra -Werror -fno-fast-math -ffp-contract=off -frounding-math)
cxo_hide_symbols(cxo_post)
target_link_options(cxo_post PRIVATE -Wl,-z,max-page-size=16384)

# Exact area downscale kernel behind ExportImageWriter.AreaRows (see
# resample.cpp). Both passes accumulate in int64 and both scalar and ARM64
# kernels evaluate the same accumulation (the sRGB table lookup per channel is
# a gather NEON cannot widen in one instruction, so the NEON entry is kept as
# an alias for the existing scalar/NEON differential tests). Output matches
# the Kotlin reference bit for bit.
add_library(cxo_resample SHARED resample.cpp)
target_compile_features(cxo_resample PRIVATE cxx_std_17)
target_compile_options(cxo_resample PRIVATE -O3 -Wall -Wextra -Werror)
cxo_hide_symbols(cxo_resample)
target_link_options(cxo_resample PRIVATE -Wl,-z,max-page-size=16384)

# Exact RAW scene statistics sampler (scene.cpp) and the ARM64 sensor matrix
# kernel (sensor.cpp): both reproduce the Kotlin references bit for bit, so
# the same rounding discipline as cxo_film applies (no FMA, no fast-math).
add_library(cxo_scene SHARED scene.cpp sensor.cpp)
target_compile_features(cxo_scene PRIVATE cxx_std_17)
target_compile_options(cxo_scene PRIVATE -O3 -Wall -Wextra -Werror -fno-fast-math -ffp-contract=off -frounding-math)
cxo_hide_symbols(cxo_scene)
target_link_options(cxo_scene PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(cxo_scene PRIVATE m)

# Vulkan GPU inference for the depthLab AI models (PurePhoto-SPAN 4x super-res,
# DRUNet/NAFNet denoise) through the prebuilt ncnn 20261020 arm64-v8a static
# archives in vendor/ncnn/arm64-v8a (see VENDOR.md). The bridge only converts
# between direct FloatBuffers and ncnn::Mat; ONNX Runtime on the CPU remains the
# fallback for every other ABI and whenever a Vulkan session cannot be created.
set(NCNN_VENDOR "${CMAKE_CURRENT_SOURCE_DIR}/vendor/ncnn/${ANDROID_ABI}")
add_library(cxo_ncnn SHARED ncnn_bridge.cpp)
target_compile_features(cxo_ncnn PRIVATE cxx_std_17)
target_include_directories(cxo_ncnn PRIVATE "${NCNN_VENDOR}/include")
target_compile_options(cxo_ncnn PRIVATE -O3 -Wall -Wextra -fno-rtti -fno-exceptions)
cxo_hide_symbols(cxo_ncnn)
target_link_options(cxo_ncnn PRIVATE -Wl,-z,max-page-size=16384 -fopenmp -static-openmp)
target_link_libraries(cxo_ncnn PRIVATE
    "${NCNN_VENDOR}/lib/libncnn.a"
    "${NCNN_VENDOR}/lib/libglslang.a"
    "${NCNN_VENDOR}/lib/libglslang-default-resource-limits.a"
    "${NCNN_VENDOR}/lib/libMachineIndependent.a"
    "${NCNN_VENDOR}/lib/libOSDependent.a"
    "${NCNN_VENDOR}/lib/libGenericCodeGen.a"
    "${NCNN_VENDOR}/lib/libSPIRV.a"
    vulkan log android m)

# depthLab pixel kernels (FastKernels): denoise tile encode + feathered band
# accumulate, PurePhoto-SPAN L16 luminance conversion/blit. Bit-exact mirrors
# of the Kotlin reference loops (same IEEE op order, no FMA, no fast-math);
# the Kotlin loops remain as reference and fallback on other ABIs.
add_library(cxo_depthkernels SHARED depth_kernels.cpp)
target_compile_features(cxo_depthkernels PRIVATE cxx_std_17)
target_compile_options(cxo_depthkernels PRIVATE -O3 -Wall -Wextra -Werror -fno-fast-math -ffp-contract=off)
cxo_hide_symbols(cxo_depthkernels)
target_link_options(cxo_depthkernels PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(cxo_depthkernels PRIVATE m)

# Qualcomm QNN HTP bridge (DRUNet FP16 pre-compiled context on SM8750 / Hexagon
# V79). Loads libQnnHtp.so / libQnnSystem.so dynamically from extracted runtime
# files at runtime so the APK does not link against vendor QNN symbols directly.
# Failures return non-zero codes and DenoiseEngine falls back to ncnn/ORT.
add_library(cxo_qnnbridge SHARED qnn_denoise_bridge.cpp)
target_compile_features(cxo_qnnbridge PRIVATE cxx_std_17)
target_include_directories(cxo_qnnbridge PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/vendor/qnn/include/QNN")
target_compile_options(cxo_qnnbridge PRIVATE -O3 -Wall -Wextra -fno-exceptions)
cxo_hide_symbols(cxo_qnnbridge)
target_link_options(cxo_qnnbridge PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(cxo_qnnbridge PRIVATE log dl m)

