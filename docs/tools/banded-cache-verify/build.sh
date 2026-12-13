#!/usr/bin/env bash
# Host build for the banded-cache byte-equivalence verifier.
# Uses NDK clang++ (host/x86_64) linked against MSYS2 MinGW-w64 runtime libs.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
APP="$HERE/../../../app/src/main/cpp"
LIBRAW="$APP/vendor/libraw"
CLANG="/c/Users/Administrator/AppData/Local/Android/Sdk/ndk/30.0.16248370/toolchains/llvm/prebuilt/windows-x86_64/bin/clang++.exe"
MINGW_INC="-isystem /c/msys64/mingw64/include/c++/16.2.0/x86_64-w64-mingw32 -isystem /c/msys64/mingw64/include/c++/16.2.0 -isystem /c/msys64/mingw64/include"
LIBS="-L/c/msys64/mingw64/lib -L/c/msys64/mingw64/lib/gcc/x86_64-w64-mingw32/16.2.0"

echo "== compiling vendored LibRaw 0.22.3 + verifier =="
mapfile -t SRCS < <(find "$LIBRAW/src" -name '*.cpp' \
  ! -name 'libraw_c_api.cpp' ! -name '*_ph.cpp' | sort)

"$CLANG" -std=c++17 -O1 -w $MINGW_INC \
  -I"$LIBRAW" -I"$APP" \
  -D_USE_MATH_DEFINES -DLIBRAW_NODLL -DLIBRAW_USE_AUTOPTR -DUSE_ZLIB \
  "${SRCS[@]}" "$HERE/verify.cpp" \
  -lz -lws2_32 $LIBS \
  -o "$HERE/verify.exe"

echo "== built $HERE/verify.exe =="
