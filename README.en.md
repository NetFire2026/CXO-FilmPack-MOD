<div align="center">

# CXO FilmPack

### Start with RAW. Finish with film.

An Android photo editor for RAW development, film color, grain and finishing.

[![Release](https://img.shields.io/github/v/release/NetFire2026/CXO-FilmPack-MOD?color=b89965)](https://github.com/NetFire2026/CXO-FilmPack-MOD/releases/latest)
![Android](https://img.shields.io/badge/Android-8.0%2B-729678)
![Kotlin](https://img.shields.io/badge/Kotlin-NDK-967db4)
[![License](https://img.shields.io/badge/License-Non--commercial-a57762)](LICENSE)

**[Download MOD 1.2.3](https://github.com/NetFire2026/CXO-FilmPack-MOD/releases/latest)** · [简体中文](README.md) · [Release notes](https://github.com/NetFire2026/CXO-FilmPack-MOD/releases) · [Report an issue](https://github.com/NetFire2026/CXO-FilmPack-MOD/issues)

</div>

Develop camera RAW files or edit JPEG, PNG and HEIC on your Android device. Processing stays on your device; photos do not need to be uploaded.

This is the **MOD** build (`dev.cxo.filmpack.mod`), based on upstream CXO FilmPack v1.1.0. On top of the upstream feature set it adds multi-core parallel rendering and C++/NEON kernels across decode / preview / export, extended format support (general DNG fallback, Project Indigo, JPEG XL ProRAW, monochrome DNG, GPR), a RAW-decode sandbox running in a separate private process, and numerous quality and privacy fixes. See the [Chinese README](README.md) for the full list of MOD changes.

**1.1.0 · A library and batch workflow.** Import multiple photos, keep a separate recipe for each one, copy settings and export a selection. Exposure and color adjustments now run before film rendering, preserving available RAW highlight headroom.

[Release notes](docs/releases/1.1.0.md) · [K40 validation](docs/1.1.0-k40-validation.md) (Chinese) · [Website](https://chenji.art/works/cxo-filmpack)

## RAW examples

These are preserved **1.0.1** examples from CXO's actual RAW pipeline. Each group shows the same RAW file as **Original, Kodak Portra 400 and Kodak Elite Color 400**, in that order. Film strength is 100, with no additional grain or adjustments. The editor screenshot below shows 1.1.0.

### Panasonic RAW · P1176257.RW2

![RAW landscape: Original, Portra 400, Elite Color 400](docs/images/raw-landscape.jpg)

### Nikon RAW · DSC_3271.NEF

![Nikon RAW: Original, Portra 400, Elite Color 400](docs/images/raw-city.jpg)

### Sony RAW · DSC07319.ARW

![Sony RAW: Original, Portra 400, Elite Color 400](docs/images/raw-sony.jpg)

### The editor

<p align="center">
  <img src="docs/images/workbench-1.1.0.jpg" width="360" alt="CXO FilmPack 1.1.0 with an actual RAW photograph, grouped adjustments and preview histogram">
</p>

## Features

- **Library and batch editing:** select multiple photos from the gallery or files, keep individual recipes, copy / paste / synchronize settings and export each photo with its own edits.
- **Film colors:** 153 films and styles, with search, favorites and strength from 0–200. Zero removes film rendering while keeping independent adjustments and grain.
- **RAW development:** camera-linear data processed with camera calibration, white balance, color matrices and RAW film curves.
- **Apple ProRAW:** an independent linear development path using the embedded DNG profile, followed by the RAW film core.
- **Grain and adjustments:** 99 bundled grain types. Exposure, white balance, color and curves run before film rendering; edge effects remain at the end. The panel groups controls into light, color, curves and edges.
- **Preview and comparison:** fast interactive previews followed by a precise final frame; press-and-hold comparison, pinch zoom, double-tap reset, swipe navigation when unzoomed and an optional preview histogram.
- **Export:** JPEG at quality 1–100 or uncompressed RGB8 TIFF, at original or reduced dimensions. Save directly to the system gallery on Android 10+, or choose a file destination.

Photos are processed on the device and do not need to be uploaded to a server.

## Install

Download the latest MOD APK (`CXO-FilmPack-MOD-1.2.3-*.apk`) from [Releases](https://github.com/NetFire2026/CXO-FilmPack-MOD/releases/latest) and allow installation from your chosen source. The MOD package name (`dev.cxo.filmpack.mod`) differs from the official app (`dev.cxo.filmpack.app`), so both can be installed side by side; upgrading from an earlier MOD build keeps your app data.

The APK includes the grain resources; no separate pack is needed to use the app. The library stores source locations and editing recipes. Keep the original files at their authorized locations: the library does not copy or back them up.

High-resolution RAW files need free memory and storage. The first decode usually takes longer than subsequent film changes. Progress, timing and errors appear at the bottom of the editor.

## Format support

| Input | Support |
| --- | --- |
| JPEG / PNG | Direct photo editing |
| Camera RAW | Requires LibRaw support for the file mode and matching camera / film adaptation rules |
| Apple ProRAW | Validated with iPhone 15 Pro Max three-channel Linear DNG; JPEG XL, HueSat/Look tables and triple-illuminant profiles are currently unsupported |
| HEIC | Uses the system decoder on Android 9.0+, then converts internally to an 8-bit sRGB JPEG |

Actual import and export testing includes Panasonic S1RII / S9, Sony A7 IV and Nikon Z6 II. The calibration catalog contains 584 queryable camera profiles; compression mode, bit depth and adaptation rules still determine whether a particular file is supported. Missing adaptations produce an explicit unsupported message.

The release APK is a four-ABI package containing `arm64-v8a`, `armeabi-v7a`, `x86` and `x86_64`; Android selects the matching ABI for each device. The K40 uses `arm64-v8a`. Version 1.1.0 was tested on the K40 and an ARM64 API 33 emulator. The other ABIs have build and packaging verification, but not equivalent device-runtime coverage.

Exports are SDR sRGB. TIFF output is 8-bit RGB; 16-bit and HDR export are not available. Seven of the 153 film / style models are experimental.

## What's new in 1.1.0

- Added a persistent library, per-photo recipes, multi-photo selection and batch export, with copy / paste / synchronize settings.
- Moved exposure, color and curves before film rendering. Fixed premature highlight clipping during camera RAW white-balance amplification.
- Fixed residual film rendering at strength zero for RGB images, camera RAW and Apple ProRAW.
- Improved interactive RAW previews while retaining full computation for the precise final frame and export.
- Reworked the grouped adjustment panel, added a preview histogram and swipe navigation, and fixed hidden feedback, grain recipe paste, library recovery and gallery export cleanup.

**Validation:** The preceding build passed 77 K40 tests, 61 ARM64 emulator tests and 14 supplementary small-screen checks. After the export-sheet fixes, the final APK passed **17 targeted K40 tests**, **4 small-screen emulator checks**, and lint (0 errors, 56 warnings). Core checks passed in the preceding stage. See the [release notes](docs/releases/1.1.0.md) and [export-sheet report](docs/1.1.0-export-sheet-fix.md).

The Apple ProRAW / DxO comparison from 1.0.1 remains in the [historical technical record](docs/1.0.1-Apple-ProRAW.md). It does not establish color equivalence for every photo and setting in 1.1.0.

## Build and source layout

The project uses Kotlin, Android NDK and CMake. Android Studio's bundled JBR is recommended; Gradle files specify the SDK and NDK versions.

Before the first build, download `native-grain8-v1.cxograinpack` from the Release and place it in `releases/` at the project root. This resource pack is not stored in Git.

The RAW fallback decoder also needs `app/src/main/cpp/vendor/flashraw/<abi>/libraw.a`, one each for `arm64-v8a`, `armeabi-v7a`, `x86` and `x86_64`: static libraries cross-compiled for each Android target from the `flashraw-libraw-compat` crate of [flashraw](https://github.com/ybouane/flashraw), the same source the headers under `vendor/flashraw/include` come from. The four files total about 0.5 GB and are not stored in Git either; without them CMake fails at configure time.

```sh
# Development build; no stable signing key required
./gradlew :app:assembleDebug

# Core verification
./gradlew :core:check

# Stable build; configure your own signing key first
./gradlew :app:assembleStable
```

| Directory | Contents |
| --- | --- |
| `app` | Editor, import / export, RAW / HEIC bridges and native code |
| `core` | Film, RAW, grain, color management and adjustment algorithms |
| `android-adapter` | Android image and platform interfaces |
| `glass-catalog` | Glass interface components |
| `docs` | Technical records and demo images |

The stable APK is written to `app/build/outputs/apk/stable/app-stable.apk`. See the [release guide](release/README.md) for signing configuration. Keys and passwords are not included. `stable` is the only release line; `preview` and `publicBeta` are archived.

Some numerical checks depend on native reference evidence held on the development machine. Running the complete `:core:check` suite after cloning requires those research datasets; building the app does not require running that suite.

## License and acknowledgements

Original project code and materials are covered by the [non-commercial license](LICENSE). **Commercial use without permission is prohibited.** This is a source-available non-commercial license, not an OSI-approved open-source license. Third-party dependencies and resources retain their own terms; see [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES).

CXO FilmPack is an independent Android project based on reverse-engineering research of DxO FilmPack 8. It is not affiliated with DxO. Film names, trademarks and third-party resources belong to their respective owners.

Built with projects including LibRaw, Adobe DNG SDK, libjpeg-turbo, Little CMS and Backdrop. This software is based in part on the work of the Independent JPEG Group.
