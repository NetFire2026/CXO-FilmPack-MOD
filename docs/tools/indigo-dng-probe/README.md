# Indigo DNG SDK host 解析探针

用项目内 vendored Adobe DNG SDK 在 Windows host 上解析真机 Indigo DNG，验证 `docs/indigo-dng-cpu-plan.md` 的假设。**不触碰应用代码**。

## 组成

- `probe.cpp`：镜像 `apple_proraw_bridge.cpp` 的 host 初始化，命中 CFA 主 RAW，显式调用 `ReadSemanticMasks()`，打印所有高级配置字段，最后跑完整 demosaic（Stage1/2/3）。
- `dng_jxl_stub.cpp`：替换 `dng_jxl.cpp`，只提供链接所需符号（`ParseJXL` 返回 false、decoder 抛异常）。真机样本用无损 JPEG 蒙版 + 未压缩表，不走 JXL 路径，因此无需 libjxl。
- `build.sh`：NDK clang++ 以 MinGW host 目标编译全部 SDK 源文件（除 `dng_jxl.cpp`/`dng_xmp.cpp`），平台宏全 0（走 plain malloc，MinGW 无 posix_memalign），链接 zlib + ws2_32 + winpthread。
- `*.dll`：MinGW 运行时，必须与 `probe.exe` 同目录才能运行（来自 `C:/msys64/mingw64/bin/`）。

## 构建 / 运行

```bash
bash build.sh                                   # 产出 probe.exe
./probe.exe "C:/WorkBuddy/Project Indigo_20250710.dng"
```

预期末行 `RESULT: OK`，并打印 `main.photometric=32803(piCFA)`、`gainMap.VxHxN=96x128x16`、`renderData.maskedCount=1`、`mask[0].name=sky`、`Stage3.size/planes=4032x3024/3`。

## 环境假设

- NDK 30.0.16248370 + MSYS2 MinGW 16.2.0（路径写死在 `build.sh`，换环境需改 `CLANG` / `MINGW_INC` / `LIBS`）。
- `.cxx/Debug/6634k6k3/arm64-v8a/jxl-build/lib/include` 提供 JXL 头（仅编译期需要；stub 不链接 JXL）。
