#!/usr/bin/env bash
# Host build for the Indigo DNG SDK parse probe.
# Compiles the vendored Adobe DNG SDK (dng_jxl.cpp replaced by a stub) with
# NDK clang++ targeting MinGW host, links zlib. No libjxl needed: the golden
# sample uses CFA + lossless JPEG masks + uncompressed tables.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
APP="$HERE/../../../app/src/main/cpp"
SDK="$APP/vendor/dng-sdk/source"
JXL="$APP/vendor/libjxl/lib/include"
JXLGEN="C:/WorkBuddy/CXO FilmPack/CXO-FilmPack-main/app/.cxx/Debug/6634k6k3/arm64-v8a/jxl-build/lib/include"
CLANG="/c/Users/Administrator/AppData/Local/Android/Sdk/ndk/30.0.16248370/toolchains/llvm/prebuilt/windows-x86_64/bin/clang++.exe"
MINGW_INC="-isystem /c/msys64/mingw64/include/c++/16.2.0/x86_64-w64-mingw32 -isystem /c/msys64/mingw64/include/c++/16.2.0 -isystem /c/msys64/mingw64/include"
LIBS="-L/c/msys64/mingw64/lib -L/c/msys64/mingw64/lib/gcc/x86_64-w64-mingw32/16.2.0"
# All platform macros 0 -> dng_memory.cpp uses plain malloc (MinGW has neither
# posix_memalign nor memalign). x64 malloc is 16-byte aligned, sufficient here.
DEFS="-D_USE_MATH_DEFINES -DqAndroid=0 -DqWinOS=0 -DqLinux=0 -DqMacOS=0 \
 -DqDNGUseXMP=0 -DqDNGXMPFiles=0 -DqDNGXMPDocOps=0 -DqDNGUseLibJPEG=0 -DqDNGSupportVC5=0 \
 -DqDNGThreadSafe=1 -DqDNGValidate=0 -DqDNGValidateTarget=0 -DqDNGUseStdInt=1 -DJXL_STATIC_DEFINE"

echo "== compiling vendored DNG SDK (jxl stubbed) + probe =="
mapfile -t SRCS < <(find "$SDK" -maxdepth 1 -name '*.cpp' ! -name 'dng_jxl.cpp' ! -name 'dng_xmp.cpp' | sort)

"$CLANG" -std=c++17 -O0 -g0 -w $MINGW_INC \
  -I"$SDK" -I"$APP/vendor/dng-sdk/include" -I"$JXL" -I"$JXLGEN" -I/c/msys64/mingw64/include \
  $DEFS \
  "${SRCS[@]}" "$HERE/dng_jxl_stub.cpp" "$HERE/probe.cpp" \
  -lz -lws2_32 -lwinpthread $LIBS \
  -o "$HERE/probe.exe"

echo "== built $HERE/probe.exe =="
