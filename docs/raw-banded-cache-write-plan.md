# RAW RGB16 缓存分带写盘移植方案

状态：**已实现并完成字节等价验证**（2026-12-13）。目标是把 iOS `native/cxo_raw.cpp` 的“按行带写 RGB16 缓存”思路移植到 Android，同时保持 Android 现有色彩语义和缓存字节不变。

> 实现落地见文末第 7 节；验证工具在 `docs/tools/banded-cache-verify/`。

## 实现落地记录（2026-12-13）

改动文件：
- **新增** `app/src/main/cpp/raw_banded_cache.h`：`bandedCacheWrite()` 开关、`CacheFile`、`writeFully()`、`BandedLibRaw`（含 `prepare()` / `convertBand()` / `writeCameraCacheBanded()`）。这是唯一的分带写实现，Android 与 host 验证程序共用。
- **修改** `app/src/main/cpp/raw_bridge.cpp`：`decodeLibRawCamera()` 里 `LibRaw raw` → `BandedLibRaw raw`；写盘块改为 `if (bandedCacheWrite()) { CacheFile + writeCameraCacheBanded } else { 原 Mapping + copy_mem_image }`；include 新头文件并删除内联重复实现。其他函数（sRGB / FlashRaw / probe / embeddedJpeg / Apple bridge）未动。
- metadata JSON 生成逻辑**一字未改**。

回退开关：`debug.cxo.rawcache=mmap`（Android system property）或 `CXO_RAWCACHE=mmap`（host env）切回旧 `mmap + copy_mem_image` 路径。

验证结果（`docs/tools/banded-cache-verify/verify.exe`，同一 LibRaw 实例 develop 一次后，分别走 `copy_mem_image` 全缓冲与生产 `prepare()+convertBand()` 内存 band，逐字节比较）：

| 样本 | 尺寸 | 字节数 | 结果 |
|---|---|---|---|
| DSC06147.ARW (Sony) | 6024×4024 | 145,443,456 | IDENTICAL |
| Sony_DSC_RX10M5_lossless.ARW | 5472×3648 | 119,771,136 | IDENTICAL |
| Sony_DSC_RX10M5_lossy.ARW | 5472×3664 | 120,296,448 | IDENTICAL |
| NIKON_Z5_2_HighEfficiency_DX.NEF | 3984×2656 | 63,489,024 | IDENTICAL |
| Canon EOS R8 Mark II.CR3 | 6000×4000 | 144,000,000 | IDENTICAL |
| 20261208.dng | 4080×3056 | 74,810,880 | IDENTICAL |
| sample1.dng | 3456×2303 | 47,755,008 | IDENTICAL |

跳过（非本路径）：`IMG_1800.DNG` Linear DNG（无 filters）、`GoPro_HERO6.GPR`（LibRaw 不支持，走 FlashRaw fallback）。

编译验证：NDK 30 clang++ `--target=aarch64-linux-android26 -std=c++17 -O2 -c -Wall -Wextra` 编译 `raw_bridge.cpp` 通过，无警告；host 端 clang++ 编译链接 vendored LibRaw 0.22.3 + 验证程序通过。

**实现中修正的方案文档错误**：原设计稿说“无条件 `gamma_curve(1,1,2,65536)`”——实际 `copy_mem_image` 只在 histogram 存在时重算 curve，且用的是 `t_white<<3/bright`。当前参数下值确为 65536，实现按真实公式调用（见 `prepare()`）。另外索引不能简单写 `row*w+x`，必须用 `flip_index(row,0)` 逐行取基址（见 `convertBand()`）；实测当前 flip=0/iwidth==w 时两者等价，但保留 `flip_index` 更稳健。

## 1. 结论

只移植 **写盘方式**，不移植 iOS 的解码参数：

- 保留 Android：`user_flip=0`、`highlight=1`、有效 WB 检测 / 固定暖 WB 回退、`cameraLinearEncoding=wb_max_v2`、`cameraLinearScale=1/min(pre_mul)`、原始 flip 转 EXIF orientation 写入 sidecar。
- 不引入 iOS：`user_flip` 默认值导致缓存内像素已转正、`highlight=0`、`output_color=0` 但无 WB scale 元数据。
- 预期收益：去掉 `mmap(w*h*6)` + `copy_mem_image()` 生成的大块脏页，峰值额外内存降到约 1 MiB 行带缓冲；对 LP64 的 200MP RAW 尤其有意义。LibRaw `dcraw_process()` 自身 8 B/px 解码缓冲不变。

## 2. 现有链路

`app/src/main/cpp/raw_bridge.cpp`：

- `decodeLibRawCamera()`（约 192–272 行）完成 open / WB 判定 / crop / unpack / dcraw_process / 写缓存 / 生成 metadata JSON。
- 当前写盘是：
  ```cpp
  Mapping cache(out.c_str(), size_t(w)*h*6);
  check(raw.copy_mem_image(cache.data, w*6, 0), "RAW camera RGB conversion");
  ```
  `Mapping` 在文件开头定义，`ftruncate` 后 `MAP_SHARED` 整张映射。
- `RawSrgb16Photo.kt`（约 412–438 行）先把解码结果写 `$key.rgb16le.tmp` / `$key.json.tmp`，成功后 rename 成正式缓存；失败时删除临时文件。因此 native 只需保证临时文件写完整、失败返回异常。
- `RawCameraLinear16Photo.readRows()` / `readRowWindow()` 以 `w*6` 字节/行随机读缓存，缓存格式仍必须是小端 RGB16、3 通道、无行填充。

LibRaw `copy_mem_image()`（`vendor/libraw/src/postprocessing/mem_image.cpp:186`）实际做的是：

```cpp
int t_white = 0x2000;  // no_auto_bright=1 时不走直方图
gamma_curve(O.gamm[0], O.gamm[1], 2, int((t_white << 3) / O.bright));
for each output pixel:
    dst[c] = imgdata.color.curve[imgdata.image[flip_index(row,col)][c]];
```

Android 设了 `user_flip=0`，LibRaw 在 `raw2image.cpp` 中把 `S.flip` 覆盖为 0，所以缓存保持传感器方向，`flip_index(row,col) == row*w+col`；原始 flip 只用于 sidecar 的 `orientation`。这是分带写盘必须保住的关键契约。

## 3. 实现设计

### 3.1 新增 C++ 类

在 `raw_bridge.cpp` 匿名命名空间内新增 `BandedLibRaw : public LibRaw`（或单独 `raw_cache_banded.h/.cpp`）。需要访问 protected 成员 `gamma_curve()`，所以必须继承。

```cpp
class BandedLibRaw : public LibRaw {
public:
    void writeCameraCacheBanded(int fd, int w, int h, Probe &probe) {
        const auto &p = imgdata.params;
        if (p.output_bps != 16 || imgdata.idata.colors != 3 ||
            !p.no_auto_bright || p.bright != 1 ||
            p.gamm[0] != 1 || p.gamm[1] != 1)
            throw std::runtime_error("Unsupported camera cache conversion parameters");

        // 与 copy_mem_image 相同的 white level；不要硬编码为 65536，
        // 以便参数未来变化时仍走同一公式。
        int t_white = 0x2000;
        gamma_curve(p.gamm[0], p.gamm[1], 2, int((t_white << 3) / p.bright));

        const int rows = std::max(1, int(1024 * 1024 / (size_t(w) * 6)));
        std::vector<uint16_t> band(size_t(w) * std::min(rows, h) * 3);

        for (int top = 0; top < h; top += rows) {
            probe.check();
            const int count = std::min(rows, h - top);
            for (int y = 0; y < count; ++y) {
                for (int x = 0; x < w; ++x) {
                    const auto &src = imgdata.image[size_t(top + y) * w + x];
                    auto *dst = band.data() + (size_t(y) * w + x) * 3;
                    dst[0] = imgdata.color.curve[src[0]];
                    dst[1] = imgdata.color.curve[src[1]];
                    dst[2] = imgdata.color.curve[src[2]];
                }
            }
            writeFully(fd, band.data(), size_t(w) * count * 6);
        }
    }
};
```

`writeFully` 处理短写与 `EINTR`；任何失败抛 `std::runtime_error`，由 Kotlin 清理 `.tmp`。

### 3.2 替换调用点

`decodeLibRawCamera()` 只改两处：

1. `LibRaw raw;` → `BandedLibRaw raw;`。
2. 写缓存块：
   ```cpp
   CacheFile cache(out.c_str());   // open O_WRONLY|O_CREAT|O_TRUNC, 0600
   raw.writeCameraCacheBanded(cache.fd, w, h, probe);
   cache.finish();
   ```
   可保留一次 `ftruncate(fd, size_t(w)*h*6)` 提前发现空间不足，但不再 `mmap`，也不要把映射地址传给写函数。

原则：**只改写盘实现，metadata JSON 一个字符都不改**。`orientation` 仍来自 `raw.imgdata.sizes.flip` 在 `open_file` 后、`dcraw_process` 前保存的副本。

### 3.3 暂不迁移的路径

第一版只迁 `decodeLibRawCamera`：

- `decodeLibRawSrgb`：还有整行 sRGB OETF 查表，单独迁移收益小，保持原样。
- FlashRaw fallback / `Reopened`：依赖原地 mmap 改写，保持原样。
- Apple ProRAW DNG：走独立 bridge，保持原样。

避免一次改动覆盖过多路径，便于做逐字节 golden 对比。

## 4. 验证方案

### 4.1 字节等价

加一个仅测试用的 native 入口（或构建期开关）同时跑旧 `copy_mem_image` 路径和新分带路径：

- 同一输入 RAW；
- 比较 `rgb16le` 文件 SHA256；
- 比较 metadata JSON（忽略 `decodeId` 等 Kotlin 侧追加字段）；
- 语料至少覆盖：`TESTRAW/` 下 `.arw`、`.nef`、`.cr3`、Panasonic（如有）、以及 14-bit / 12-bit / 容器位深不一致样本。

要求：**缓存和 metadata 完全一致**。任何差异都说明分带写偏离了 `copy_mem_image`，先修正再谈性能。

### 4.2 取消与失败

- 在 band 边界调用 `probe.check()`；band 内每 32 行再检查一次，避免高像素图上取消响应过慢。
- 手动中断写入，确认 native 抛异常、Kotlin 删除 `.tmp`、不留半截缓存。
- 确认 `inputFile.delete()` / `stagedUri = null` 的既有清理仍生效。

### 4.3 内存与耗时

- 记录解码前后 `/proc/self/status` 的 `VmHWM` / `VmRSS`，以及 `CXOPerf RAW-decode` 的 nativeMs。
- 期望：峰值下降主要来自不再映射整张 RGB16 缓存；耗时应基本持平，若明显变慢先检查写带大小与 `writeFully` 系统调用次数。
- 行带大小固定 1 MiB；6000 px 宽时约 29 行，200MP 超宽图会自动减少行数。

## 5. 风险与回退

- **风险：颜色像素不一致。** 来源是 `gamma_curve` 参数、`imgdata.image` 通道数、flip 索引。用字节等价测试兜底。
- **风险：把 iOS 的 orientation 语义带进来。** 不要改 `user_flip=0`，不要在 native 内转正缓存；否则下游 `RawCameraLinear16Photo` 的方向处理会重复。
- **风险：磁盘空间不足时机不同。** `ftruncate` 可提前发现一部分；写入中途 ENOSPC 依赖 Kotlin 清理临时文件，行为与现状一致。
- **回退：** 保留旧写盘函数和一个 native 开关；灰度阶段可一键切回 `Mapping + copy_mem_image`。

## 6. 落地顺序（进度）

1. ✅ 加 `BandedLibRaw` 与 `CacheFile`，不改 metadata 生成逻辑。
2. ✅ 加 host 验证工具（`docs/tools/banded-cache-verify/`），跑字节等价语料。
3. ✅ 替换 `decodeLibRawCamera` 写盘块，保留旧路径开关。
4. ⏳ 取消 / 失败清理测试：代码契约已审查（`check()` 在每 band 与每 32 行触发；`CacheFile`/`writeFully` 失败抛异常；Kotlin `.tmp` 清理未动），尚未做真机手动中断实测。
5. ⏳ 记录真机内存与耗时（`VmHWM` / `nativeMs`），确认无回归后再决定是否删除旧路径开关。

band 缓冲实测参数：`bandRows(w) = max(1, 1MiB / (w*6))`。6024 px 宽 → 29 行/带 → band 缓冲 1,048,176 B（≈1 MiB），对比旧路径 mmap 145,443,456 B（≈139 MiB），峰值脏页下降约两个数量级。200MP 超宽图按同公式自动减少行数。
