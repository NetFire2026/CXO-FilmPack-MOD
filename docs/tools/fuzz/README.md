# libFuzzer host harnesses

Host-side fuzzing for the native kernels that parse or index adversarial
input. Runs on CI (ubuntu, system clang) and any machine with clang; the
harnesses include the production translation units directly, so an ASan
report always corresponds to shipping code.

## Targets

| Harness                | Production source           | Surface                                        |
|------------------------|-----------------------------|------------------------------------------------|
| `harness_cmm.cpp`      | `app/src/main/cpp/cmm.cpp`  | Q15 CLUT evaluation, table indexing, wrap math |
| `harness_resample.cpp` | `app/src/main/cpp/resample.cpp` | Area-resampler geometry + linear-light tables |
| `harness_film.cpp`     | `app/src/main/cpp/film_kernel.h` | Film LUT/curve application with adversarial floats |
| `harness_jpeg.cpp`     | `jpeg_source.cpp` pass shape | libjpeg parse/decode with a memory source      |

The cmm/resample harnesses need `jni.h` (unreferenced JNI entry points in the
included TUs); `build.sh` takes it from the Android NDK sysroot
(`ANDROID_NDK_HOME` or `ANDROID_HOME/ndk/*`). The JPEG harness links the
system libjpeg and is skipped when its headers are missing.

## Usage

```bash
bash build.sh                 # build all detectable targets into build/
bash build.sh --check         # syntax-check only (no fuzzer runtime)
FUZZ_TIME=45 bash run.sh      # smoke-run against seeds/, crashes -> crashes/
```

## Seeds and crashes

`seeds/<target>/` holds a committed deterministic corpus (LCG-generated) so
every CI run starts from the same inputs. When a fuzzer finds a crash, the
reproducer lands in `crashes/` (uploaded as a CI artifact); the fix lands with
the reproducer promoted to a seed — or, for a kernel contract fix, to the
golden/androidTest suite — so the same input can never regress silently.
