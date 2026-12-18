#!/usr/bin/env bash
# Rebuild the four Android libraw.a archives from the vendored FlashRaw v0.7.0
# source tree (flashraw-src/). The archives are the flashraw-libraw-compat
# crate output; they are source-compatible with the headers in include/libraw/.
#
# Usage:
#   ./build-from-source.sh [arm64-v8a|armeabi-v7a|x86|x86_64|all]   (default: all)
#
# Overrides:
#   ANDROID_NDK_HOME      NDK root (auto-detected from ANDROID_HOME/local.properties)
#   FLASHRAW_SOURCE_DIR   alternate source tree (must be v0.7.0)
#   CARGO_TARGET_DIR      cargo target dir (default: ./build-target)
#   FLASHRAW_ANDROID_API  NDK API level (default: 26, matches app minSdk)
#   FLASHRAW_OFFLINE=1    force cargo offline (default: 0, fetch as needed)
#   FLASHRAW_TOOLCHAIN    rustup toolchain override (default: auto on Windows)
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SRC_DIR="${FLASHRAW_SOURCE_DIR:-$HERE/../flashraw-src}"
OUT_DIR="$HERE"
TARGET_DIR="${CARGO_TARGET_DIR:-$HERE/build-target}"
API="${FLASHRAW_ANDROID_API:-26}"
REQUEST="${1:-all}"

case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) HOST_TAG=windows-x86_64; EXE=.exe; CLANG_EXE=.cmd ;;
    Linux*)               HOST_TAG=linux-x86_64;   EXE="";   CLANG_EXE="" ;;
    Darwin*)              HOST_TAG=darwin-x86_64;  EXE="";   CLANG_EXE="" ;;
    *) echo "Unsupported host: $(uname -s)" >&2; exit 1 ;;
esac

# Resolve NDK: explicit env > ANDROID_HOME > local.properties at repo root.
NDK="${ANDROID_NDK_HOME:-}"
if [[ -z "$NDK" ]]; then
    SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
    if [[ -z "$SDK" ]]; then
        ROOT="$(cd "$HERE/../../../../../.." && pwd)"
        if [[ -f "$ROOT/local.properties" ]]; then
            SDK="$(sed -n 's/^sdk\.dir=//p' "$ROOT/local.properties" | tr -d '\r' | head -1)"
        fi
    fi
    if [[ -z "$SDK" || ! -d "$SDK/ndk" ]]; then
        echo "Cannot locate Android NDK. Set ANDROID_NDK_HOME or ANDROID_HOME." >&2
        exit 1
    fi
    NDK="$(ls -1d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -1)"
fi

TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
STRIP="$TOOLCHAIN/llvm-strip$EXE"
OBJCOPY="$TOOLCHAIN/llvm-objcopy$EXE"
NM="$TOOLCHAIN/llvm-nm$EXE"
AR="$TOOLCHAIN/llvm-ar$EXE"
for tool in "$STRIP" "$OBJCOPY" "$NM" "$AR"; do
    [[ -x "$tool" ]] || { echo "Missing NDK tool: $tool" >&2; exit 1; }
done
[[ -f "$SRC_DIR/Cargo.toml" ]] || { echo "Missing source: $SRC_DIR" >&2; exit 1; }
grep -q '^version = "0.7.0"' "$SRC_DIR/Cargo.toml" || {
    echo "FlashRaw source is not 0.7.0: $SRC_DIR" >&2; exit 1;
}

OFFLINE_FLAG=()
[[ "${FLASHRAW_OFFLINE:-0}" == "1" ]] && OFFLINE_FLAG=(--offline)

# On Windows, the MSVC host toolchain needs a full VS install for build scripts.
# Fall back to the GNU host toolchain with Rust's bundled lld when available;
# Android targets are still linked by the NDK clang wrappers below.
CARGO=(cargo)
TOOLCHAIN_SPEC="${FLASHRAW_TOOLCHAIN:-}"
if [[ -z "$TOOLCHAIN_SPEC" && -n "$CLANG_EXE" ]] && rustup toolchain list 2>/dev/null | grep -q 'windows-gnu'; then
    TOOLCHAIN_SPEC="+stable-x86_64-pc-windows-gnu"
fi
if [[ -n "$TOOLCHAIN_SPEC" ]]; then
    CARGO=(cargo "$TOOLCHAIN_SPEC")
    if [[ -n "$CLANG_EXE" ]]; then
        GNU_SYSROOT="$(rustc "$TOOLCHAIN_SPEC" --print sysroot | sed 's#\\#/#g')"
        export CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER="$GNU_SYSROOT/lib/rustlib/x86_64-pc-windows-gnu/bin/rust-lld.exe"
        [[ -x "$CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER" ]] || {
            echo "Missing GNU host linker: $CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER" >&2; exit 1;
        }
    fi
fi

abi_info() {
    case "$1" in
        arm64-v8a)    echo "aarch64-linux-android aarch64-linux-android${API}-clang" ;;
        armeabi-v7a)  echo "armv7-linux-androideabi armv7a-linux-androideabi${API}-clang" ;;
        x86)          echo "i686-linux-android i686-linux-android${API}-clang" ;;
        x86_64)       echo "x86_64-linux-android x86_64-linux-android${API}-clang" ;;
        *) return 1 ;;
    esac
}

build_abi() {
    local abi="$1" triple clang linker triple_env out tmp count
    read -r triple clang <<< "$(abi_info "$abi")"
    linker="$TOOLCHAIN/${clang}${CLANG_EXE}"
    if [[ -n "$CLANG_EXE" ]]; then
        [[ -f "$linker" ]] || { echo "Missing clang wrapper: $linker" >&2; exit 1; }
    else
        [[ -x "$linker" ]] || { echo "Missing clang wrapper: $linker" >&2; exit 1; }
    fi
    triple_env="$(printf '%s' "$triple" | tr '[:lower:]' '[:upper:]' | tr '-' '_')"
    mkdir -p "$OUT_DIR/$abi"

    echo "== $abi ($triple) =="
    env "CARGO_TARGET_DIR=$TARGET_DIR" \
        "CARGO_TARGET_${triple_env}_LINKER=$linker" \
        "AR_${triple_env}=$AR" \
        "${CARGO[@]}" build --release --target "$triple" -p flashraw-libraw-compat \
            --manifest-path "$SRC_DIR/Cargo.toml" "${OFFLINE_FLAG[@]}"

    out="$OUT_DIR/$abi/libraw.a"
    tmp="$out.tmp"
    cp "$TARGET_DIR/$triple/release/libraw.a" "$tmp"
    "$STRIP" --strip-debug "$tmp"
    # Two upstream C symbols collide with the vendored LibRaw in cxo_raw:
    # libraw_strerror and default_data_callback. The original prebuilt archives
    # omitted both; strip them so the two static libraries can coexist.
    "$OBJCOPY" --strip-symbol=libraw_strerror \
               --strip-symbol=default_data_callback "$tmp"
    "$NM" -g --defined-only "$tmp" | grep -oE ' T libraw_[A-Za-z0-9_]+' | awk '{print $2}' | sort -u > "$tmp.symbols"
    symbol_diff="$(comm -3 "$HERE/symbols-baseline.txt" "$tmp.symbols")"
    count="$(wc -l < "$tmp.symbols")"
    rm -f "$tmp.symbols"
    if [[ -n "$symbol_diff" ]]; then
        echo "Symbol mismatch in $abi: $symbol_diff" >&2
        rm -f "$tmp"
        exit 1
    fi
    mv "$tmp" "$out"
    echo "   $out: $count exported symbols, $(wc -c < "$out") bytes"
}

if [[ "$REQUEST" == "all" ]]; then
    for abi in arm64-v8a armeabi-v7a x86 x86_64; do build_abi "$abi"; done
else
    abi_info "$REQUEST" >/dev/null || { echo "Unknown ABI: $REQUEST" >&2; exit 1; }
    build_abi "$REQUEST"
fi
