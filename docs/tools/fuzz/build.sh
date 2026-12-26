#!/usr/bin/env bash
# Builds the libFuzzer host harnesses under build/ (linux CI or any host with
# clang). Targets cmm/resample include the production JNI translation units
# directly and therefore need jni.h, taken from the Android NDK sysroot
# (ANDROID_NDK_HOME or ANDROID_HOME/ndk/<version>). The JPEG harness links
# the system libjpeg; if its headers are missing it is skipped so the other
# three targets still build.
#
# Usage: bash build.sh            # build all detectable targets
#        bash build.sh --check    # syntax-check only (no fuzzer runtime)
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
CPP="$HERE/../../../app/src/main/cpp"
OUT="$HERE/build"
mkdir -p "$OUT"

CLANG="${CLANG:-clang++}"
FLAGS="-std=c++17 -g -O1 -fno-omit-frame-pointer"
if [ "${1:-}" != "--check" ]; then
    FLAGS="$FLAGS -fsanitize=fuzzer,address"
else
    FLAGS="$FLAGS -fsyntax-only"
fi

# jni.h from the NDK sysroot (cmm.cpp / resample.cpp include <jni.h> for the
# JNI entry points, which stay unreferenced by the harness).
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK:-}}"
if [ -z "$NDK" ] && [ -n "${ANDROID_HOME:-}" ]; then
    NDK="$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -1 || true)"
fi
JNI_INCLUDE=""
if [ -n "$NDK" ] && [ -d "$NDK/toolchains/llvm/prebuilt" ]; then
    HOST_DIR="$(ls "$NDK/toolchains/llvm/prebuilt" | grep -E 'linux|darwin|windows' | head -1)"
    JNI_H="$NDK/toolchains/llvm/prebuilt/$HOST_DIR/sysroot/usr/include/jni.h"
    if [ -f "$JNI_H" ]; then
        # jni.h alone, copied to a private include dir. Putting the NDK's whole
        # sysroot/usr/include on -I would let Bionic's features.h shadow glibc's
        # and every libstdc++ header fails with __GLIBC_PREREQ is not defined
        # (GitHub's Ubuntu runner, clang++ against GCC 15's libstdc++).
        mkdir -p "$OUT/jni_include"
        cp "$JNI_H" "$OUT/jni_include/jni.h"
        JNI_INCLUDE="-I$OUT/jni_include"
    fi
fi

echo "== building fuzz harnesses (flags: $FLAGS) =="

# shellcheck disable=SC2086
"$CLANG" $FLAGS "$JNI_INCLUDE" -I"$CPP" "$HERE/harness_cmm.cpp" -o "$OUT/fuzz_cmm" ||
    { [ "${1:-}" = "--check" ] || exit 1; }

# shellcheck disable=SC2086
"$CLANG" $FLAGS "$JNI_INCLUDE" -I"$CPP" "$HERE/harness_resample.cpp" -o "$OUT/fuzz_resample" ||
    { [ "${1:-}" = "--check" ] || exit 1; }

# shellcheck disable=SC2086
"$CLANG" $FLAGS "$HERE/harness_film.cpp" -o "$OUT/fuzz_film" ||
    { [ "${1:-}" = "--check" ] || exit 1; }

if echo 'int main(){}' | "$CLANG" -x c - -ljpeg -o "$OUT/.jpeg_probe" 2>/dev/null; then
    rm -f "$OUT/.jpeg_probe"
    # shellcheck disable=SC2086
    "$CLANG" $FLAGS "$HERE/harness_jpeg.cpp" -ljpeg -o "$OUT/fuzz_jpeg"
else
    echo "!! system libjpeg headers missing; skipping fuzz_jpeg"
fi

echo "== built: $(ls "$OUT" 2>/dev/null | grep fuzz_ | tr '\n' ' ') =="
