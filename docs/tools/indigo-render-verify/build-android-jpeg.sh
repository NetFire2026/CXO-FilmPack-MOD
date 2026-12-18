#!/usr/bin/env bash
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
APP="$HERE/../../../app/src/main/cpp"
SDK="$APP/vendor/dng-sdk/source"
JPB="$(cd "$HERE/../../.." && pwd)/app/.cxx/RelWithDebInfo/7214wv4g/arm64-v8a/jpeg-build"
CLANG="/c/Users/Administrator/AppData/Local/Android/Sdk/ndk/30.0.16248370/toolchains/llvm/prebuilt/windows-x86_64/bin/clang++.exe"
DEFS="-D_USE_MATH_DEFINES -DqAndroid=0 -DqWinOS=0 -DqLinux=0 -DqMacOS=0 \
 -DqDNGUseXMP=0 -DqDNGXMPFiles=0 -DqDNGXMPDocOps=0 -DqDNGUseLibJPEG=1 -DqDNGSupportVC5=0 \
 -DqDNGThreadSafe=1 -DqDNGValidate=0 -DqDNGValidateTarget=0 -DqDNGUseStdInt=1"
echo "== compiling aarch64 verifier (qDNGUseLibJPEG=1, libjpeg-turbo NEON) =="
mapfile -t SRCS < <(find "$SDK" -maxdepth 1 -name '*.cpp' ! -name 'dng_jxl.cpp' ! -name 'dng_xmp.cpp' | sort)
"$CLANG" --target=aarch64-linux-android30 -std=c++17 -O3 -Wno-multichar -w \
  -I"$SDK" -I"$APP/vendor/dng-sdk/include" -I"$APP" -I"$JPB" -I"$APP/vendor/libjpeg-turbo/src" \
  $DEFS \
  "${SRCS[@]}" "$HERE/dng_jxl_stub.cpp" "$HERE/verify.cpp" \
  "$JPB/libjpeg.a" -lz -static-libstdc++ \
  -o "$HERE/verify-arm64-jpeg"
echo "== built =="
