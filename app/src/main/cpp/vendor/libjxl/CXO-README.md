# Vendored libjxl 0.11.2

Source: Adobe DNG SDK 1.7.1 (2768) bundled libjxl subset
(`dng_sdk_1_7_1/libjxl/libjxl`), the release DNG SDK 1.7.1 pairs with.
Contains upstream `lib/` and `third_party/` (highway, brotli, skcms) as
distributed by Adobe; no modifications applied.

Used by `vendor/dng-sdk/source/dng_jxl.cpp` to decode JPEG XL-compressed
Apple ProRAW DNGs. Built in-tree via `add_subdirectory` from
`app/src/main/cpp/CMakeLists.txt` with every optional feature disabled
(tools, jpegli, benchmark, examples, JNI, sjpeg, OpenEXR, viewers,
tcmalloc, fuzzers, plugins, doxygen, manpages); static libs
(`libjxl.a`, `libjxl_threads.a`) link into `cxo_raw`.

Licenses: BSD (libjxl, see LICENSE), Apache-2.0 (highway), MIT (brotli) —
all retained in this tree; a copy of the libjxl BSD text is also in
`THIRD_PARTY_NOTICES/libjxl.txt`.
