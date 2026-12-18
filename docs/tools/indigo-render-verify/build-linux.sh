#!/usr/bin/env bash
# Linux host build of the Indigo row-pipeline verifier (verify.cpp + vendored
# DNG SDK), same defines as the MinGW build.sh. Used by CI as a compile smoke
# test; the hash assertions themselves run on a developer machine because the
# sample DNGs carry real shooting metadata and stay out of the repository.
#
# Requires: a C++17 compiler, zlib (headers) and pthreads.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
APP="$HERE/../../../app/src/main/cpp"
SDK="$APP/vendor/dng-sdk/source"
JXL="$APP/vendor/libjxl/lib/include"
JXLGEN="${JXL_GENERATED:-$APP/../../../app/.cxx/Debug/6634k6k3/arm64-v8a/jxl-build/lib/include}"
CXX="${CXX:-g++}"

# The generated JXL include dir only exists after a local Android build; CI
# compiles the SDK without it (the stub keeps the symbols closed).
EXTRA_INC=""
[ -d "$JXLGEN" ] && EXTRA_INC="-I$JXLGEN"

DEFS="-D_USE_MATH_DEFINES -DqAndroid=0 -DqWinOS=0 -DqLinux=0 -DqMacOS=0 \
 -DqDNGUseXMP=0 -DqDNGXMPFiles=0 -DqDNGXMPDocOps=0 -DqDNGUseLibJPEG=0 -DqDNGSupportVC5=0 \
 -DqDNGThreadSafe=1 -DqDNGValidate=0 -DqDNGValidateTarget=0 -DqDNGUseStdInt=1 -DJXL_STATIC_DEFINE"

echo "== compiling vendored DNG SDK (jxl stubbed) + render verifier =="
mapfile -t SRCS < <(find "$SDK" -maxdepth 1 -name '*.cpp' ! -name 'dng_jxl.cpp' ! -name 'dng_xmp.cpp' | sort)

"$CXX" -std=c++17 -O1 -w \
  -I"$SDK" -I"$APP/vendor/dng-sdk/include" -I"$JXL" $EXTRA_INC \
  -I"$APP" \
  $DEFS \
  "${SRCS[@]}" "$HERE/dng_jxl_stub.cpp" "$HERE/verify.cpp" \
  -lz -lpthread \
  -o "$HERE/verify-linux"

echo "== built $HERE/verify-linux =="
