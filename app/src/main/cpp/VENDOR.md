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

flashraw 0.7.0 (libraw-compat layer) attribution

Dual-licensed under MIT OR Apache-2.0. Statically linked as a fallback RAW
decoder through upstream's `flashraw-libraw-compat` crate, which implements a
documented subset of the LibRaw C API (libraw_init/open_file/unpack/
dcraw_process/mem-image) on top of FlashRaw. Per-ABI archives are vendored at
vendor/flashraw/<abi>/libraw.a (stripped of debug info) with the unmodified
upstream headers at vendor/flashraw/include/libraw/. The fallback lives in
flashraw_fallback.cpp, a translation unit isolated from the vendored LibRaw
because the compat headers redeclare `class LibRaw`.

Pinned upstream:

Source: https://github.com/ybouane/flashraw
Version: 0.7.0
Crate: flashraw-libraw-compat, built with the Android NDK (gnu host toolchain)

Domain semantics and the metadata mapping contract are pinned by
flashraw-poc/COMPARISON.md in the project workspace: params.adjust_maximum_thr
must be 0, the compat camera domain equals the LibRaw wb_max_v2 domain up to a
uniform max(cam_mul) gain, and the sRGB bridge applies 1/max(cam_mul) before the
sRGB OETF.

Upgrade policy: locked to 0.7.0; any bump requires re-running the
flashraw-poc comparison harness (raw buffer hash, camera/sRGB domain fits,
metadata contract) before shipping.
