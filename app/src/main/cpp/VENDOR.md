libjpeg-turbo 3.2.1 attribution and source pin

This software is based in part on the work of the Independent JPEG Group.
CXO FilmPack statically links the ARM64 libjpeg API with NEON SIMD support.
The pinned upstream source is unmodified; project JNI glue and CMake integration
are outside the upstream vendor directory.

Source: https://github.com/libjpeg-turbo/libjpeg-turbo
Version: 3.2.1
Commit: 7b4993786d856cbccabfc0ed2f923ba000e326cc
Archive SHA256: c27ad72a68da151177929aa969ae773a2da5ac2af9ce946079314fdac8cece7f

The complete upstream LICENSE.md and README.ijg follow.

Builds use only the local source. The Android integration selects jpeg-static,
8-bit baseline JPEG, 4:4:4, quality 98, integer slow DCT, standard Huffman tables.
Only ARM64 enables this optional backend; other ABIs keep the Kotlin encoder.
License texts are staged into APK assets/licenses/libjpeg-turbo.txt.

flashraw 0.7.2 (libraw-compat layer) attribution

Dual-licensed under MIT OR Apache-2.0. Statically linked as a fallback RAW
decoder through upstream's `flashraw-libraw-compat` crate, which implements a
documented subset of the LibRaw C API (libraw_init/open_file/unpack/
dcraw_process/mem-image) on top of FlashRaw. Per-ABI archives are vendored at
vendor/flashraw/<abi>/libraw.a (stripped of debug info) with the unmodified
upstream headers at vendor/flashraw/include/libraw/. The fallback lives in
flashraw_fallback.cpp, a translation unit isolated from the vendored LibRaw
because the compat headers redeclare `class LibRaw`.

The build is reproducible from source: the minimal upstream workspace (root
Cargo.toml/Cargo.lock, crates/, both licenses, docs/libraw-compat.md) is
vendored at vendor/flashraw-src/. Run
`vendor/flashraw/build-from-source.sh [abi|all]` with an Android NDK and the
four Rust Android targets installed; it builds flashraw-libraw-compat for
aarch64-linux-android, armv7-linux-androideabi, i686-linux-android and
x86_64-linux-android, strips debug info, drops `libraw_strerror` and
`default_data_callback` (both collide with the vendored LibRaw in `cxo_raw`),
and checks the exported `libraw_*` symbols against
vendor/flashraw/symbols-baseline.txt before
replacing each archive. Headers in vendor/flashraw/include/libraw/ are byte-identical to
crates/flashraw-libraw-compat/include/libraw/ in the pinned source.

Pinned upstream:

Source: https://github.com/ybouane/flashraw
Version: 0.7.2
Commit: 9ddcf126742388078ddd3871a26b3148c78d7115
Crate: flashraw-libraw-compat, built with Android NDK 30 clang wrappers (API 26)

Local source patch: `crates/flashraw-libraw-compat/src/develop.rs` (`multipliers`)
normalises the camera-linear carrier (`output_color == 0 && highlight == 1`) by
the largest multiplier instead of the smallest, matching LibRaw's `scale_colors()`
and the `wb_max_v2` contract in raw_bridge.cpp. Upstream does not touch this
function between 0.7.0 and 0.7.2, so the patch is carried forward unchanged.

0.7.2 carries the upstream DNG fixes since 0.7.0: CameraCalibration matrices are
only applied when CameraCalibrationSignature matches ProfileCalibrationSignature;
daylight white balance honours CameraCalibration/AnalogBalance; white balance is
applied to linear (three-colour, non-CFA) files; JPEG XL samples scale to the
deeper of BitsPerSample and the codestream bit depth; plus 0.7.1's Nikon
D810/D810A crop fixes and refusal of finished TIFF/BigTIFF inputs.

Domain semantics and the metadata mapping contract are pinned by
flashraw-poc/COMPARISON.md in the project workspace: params.adjust_maximum_thr
must be 0, the compat camera domain equals the LibRaw wb_max_v2 domain up to a
uniform max(cam_mul) gain, and the sRGB bridge applies 1/max(cam_mul) before the
sRGB OETF.

Upgrade policy: locked to 0.7.2; any bump requires re-running the
flashraw-poc comparison harness (raw buffer hash, camera/sRGB domain fits,
metadata contract) before shipping.


## ncnn (Vulkan GPU inference for depthLab AI models)

Prebuilt static libraries + headers from the official release
`ncnn-20261020-android-vulkan.zip`
(https://github.com/Tencent/ncnn/releases/download/20261020/ncnn-20261020-android-vulkan.zip)
live under `vendor/ncnn/<abi>/{include,lib}`. Only `arm64-v8a` is linked; other
ABIs get the `unsupported.cpp` stub and the engines stay on ONNX Runtime CPU.
The `.a` archives are git-ignored (same policy as the LibRaw compat archives);
the headers are tracked. `libncnn.a` needs the static OpenMP runtime, so
`cxo_ncnn` links with `-fopenmp -static-openmp` (same as `cxo_raw`).

Pinned upstream:
Source: https://github.com/Tencent/ncnn
Version: 20261020 (BSD-3-Clause)
Android archive sha256: 6e0c5f9b397faf32b923de2ef6210af9bf375851869dceff06a8005331981086
(must be filled from the downloaded archive)

Model conversion (developer machine): `pnnx` 20261020 from PyPI
(`pip download pnnx --platform win_amd64 --only-binary=:all:`) converts the
ONNX models to ncnn param/bin; fp16=1 stores fp16 weights:
- `purephoto_span_x4.onnx`  inputshape=[1,3,512,512] -> purephoto_span_x4.ncnn.{param,bin}
- `drunet_rgb_512.onnx`     inputshape=[1,4,512,512] -> drunet_rgb_512.ncnn.{param,bin}
The `.ncnn.param/.bin` files are staged into `assets/` alongside the ONNX
models when present in the models directory (`~/.gradle/cxo-depth`).
