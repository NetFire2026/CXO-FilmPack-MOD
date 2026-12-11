# 新机型支持路线图：绕开 LibRaw 相机表

本文针对一个具体问题：`batch-generated/cameras.json` 已经有 596 个机身，但 2025–2026 的新机型仍然解不出来。瓶颈不在标定，而在**解码器**。

---

## 1. 三个瓶颈，按可达性排序

`raw_bridge.cpp` 的路由是 LibRaw 先解码：

```cpp
check(raw.open_file(in.c_str()), "RAW metadata");
if (!raw.imgdata.idata.filters || w*h > 60'000'000ULL)
    throw std::runtime_error("RAW exceeds supported Bayer/60MP range");
```

机型不在 vendored LibRaw 0.22.3 的相机表里，`open_file` 直接失败，后面所有 profile 匹配都不会发生。同时 Linear DNG（`filters == 0`）被这一行拒绝。

| 瓶颈 | 影响范围 | 难易 |
|---|---|---|
| B1 `apple_proraw_bridge.cpp:136` 的 make 白名单 | 所有非 Apple 的 DNG | **低**：改一行判定 + 补一个 CFA 分支 |
| B2 LibRaw 相机表缺机型 | CR3 / NEF / ARW / ORF | 中：补表 + 真机验证 |
| B3 Linear DNG 被 `filters==0` 拒绝 | Apple ProRAW、部分 DJI | 已在 B1 范围内 |

**关键发现：DNG 解码能力其实已经写好了，只是被锁在 Apple 一家。**

`apple_proraw_bridge.cpp` 用 DNG SDK 走完整链路（`Parse` → `BuildStage2Image` → `BuildStage3Image` → `CameraToPCS`），但入口处有一道白名单：

```cpp
if (!id.dng_version || std::string(id.make) != "Apple" || id.filters || id.colors != 3)
    return nullptr;   // 回退到 LibRaw
```

四个条件把非 Apple、非 Linear 的 DNG 全部退回 LibRaw。也就是说：Leica SL3-P、DJI 的 Bayer DNG 本来能解，是被这道门挡住的。

---

## 2. 15 台新增机型的实际格式分布

按文件格式分类，结论和直觉不同：

| 格式 | 机型 | 现状 |
|---|---|---|
| RW2（Panasonic 贴牌） | Leica C-Lux、V-Lux 5、V-LUX (Typ 114) | **已可用**，LibRaw 认识 |
| Bayer DNG | Leica SL3-P、DJI FC7703 / OP-041 / FC9670 / FC9589 | 阶段 1 解锁 |
| Linear DNG | iPhone 16/17/18 Pro 主摄（3 台） | 已在 Apple 通道 |
| CR3 | Canon EOS R8 Mark II | 阶段 2 |
| NEF | NIKON Z5_2C | 阶段 2 |
| ARW | Sony DSC-RX10M5 | 阶段 2 |
| ORF | OM System PEN | 阶段 2 |

所以：**3 台已经能用，5 台卡在 DNG 白名单，4 台卡在 LibRaw 相机表。**

---

## 3. 阶段 1：Bayer DNG 走 DNG SDK（建议先做）

### 目标

让所有 Bayer DNG 在 `apple_proraw_bridge` 里解码，输出**与 `decodeCamera` 完全相同的 camera-space linear RGB16**，下游管线一行不改，catalog 里已写好的 profile 直接生效。

不做「DNG SDK 出 sRGB 成品」那种接法——那会绕过 CXO 自己的 fidelity 矩阵链，颜色不可控。

### 改动点

1. `apple_proraw_bridge.cpp:136` 放宽白名单：保留 `dng_version` 检查，去掉 `make == "Apple"`；`filters` 与 `colors` 改为分支条件而不是拒绝条件。
2. 新增 CFA 分支：`ifd.fPhotometricInterpretation == piCFA && ifd.fSamplesPerPixel == 1` 时，走 `negative->BuildStage3Image`（SDK 自带 demosaic）后取线性 RGB，不再要求 `piLinearRaw`。
3. 白平衡对接：DNG 的 `AsShotNeutral[c]` 是「中性色在相机空间的倒数」，LibRaw 的 `pre_mul[c]` 是通道增益，两者互为倒数。要把 AsShotNeutral 转成等效 `pre_mul` 并算出 `cameraLinearScale = 1 / min(pre_mul)`，保证与现有 `decodeCamera` 的元数据语义一致。
4. 输出 `colorDomain = "camera_linear_rgb16"`（不是 Apple 路径的 `prophoto_linear_q15`），让 `RawFidelityProfile` 继续接管。
5. Kotlin 侧：`openAppleProRaw` 的返回值按 `colorDomain` 分流，Bayer DNG 的结果要交给 `RawCameraLinear16Photo` 而不是 `RawSrgb16Photo`。

### 验收

- 用 DJI 样张（`raw.pixls.us` 有 FC 系列）对比：解出来的尺寸、方向、白平衡合理，不出现洋红/绿偏。
- 同一台机器的 DNG，与 LibRaw 能解的同代机型做逐像素对比，差值应在 demosaic 差异范围内。
- 回归：Apple ProRAW 路径输出不变（同一张 ProRAW 跑前后两版，比对 `prophoto_linear_q15` 数值）。

### 风险

- 两个 demosaic 实现（LibRaw vs DNG SDK）结果不同，但这是可接受的——本来就不是同一算法。
- 部分厂商 DNG 的 `ColorMatrix2` 缺失或异常，需要兜底到 `ColorMatrix1`。

---

## 4. 阶段 2：LibRaw 相机表补丁

### 目标

覆盖非 DNG 格式（CR3 / NEF / ARW / ORF）。这批只能走 LibRaw，没有第二条路。

### 改动点

fork `app/src/main/cpp/vendor/libraw`，按机型补三处：

| 文件 | 内容 |
|---|---|
| `src/metadata/normalize_model.cpp` | CanonModelID / Nikon 型号串 → 规范名映射 |
| `src/tables/cameralist.cpp` | 加入相机名（大写规范格式） |
| `src/tables/colordata.cpp` + `colorconst.cpp` | cam_xyz 矩阵、白平衡预置、黑电平 |

数据来源优先级：DNG SDK 的 `dng_tag` 常量 > DxO 存档的 `dngParams.colorMatrix` > 公开 DNG 样本的 EXIF ColorMatrix2。

### 为什么排后

- 每加一台都要单独补数据 + 真机样张验证，边际成本高。
- CR3 / NEF 的新机型通常只差 ID 映射，不改解码器；但一旦厂商改格式（Canon 每次大版本都动），就要动解码器，成本不可控。
- 只解锁 4 台，而阶段 1 解锁 5 台且是结构性改进（未来所有 DNG 自动支持）。

---

## 5. 阶段 3：未知机型兜底

目标是不再出现「暂不支持这台相机的 RAW：XXX」这种硬失败。

| 场景 | 兜底策略 | 现有参照 |
|---|---|---|
| DNG，无 catalog 条目 | 用 DNG 自带 `ColorMatrix2` + 通用 fidelity | 已有 `google-generic` 的 `vendorFallback` 模式 |
| 非 DNG，LibRaw 能解但无条目 | 用 LibRaw `cam_xyz` 生成临时矩阵，标记 `source: decoder_matrix` | 无 |
| 完全解不了 | 明确报错，提示「该机型 RAW 尚未支持」，而不是笼统的「不支持的格式」 | `unsupported.cpp` |

第三项是体验修复，成本最低，可以随时做。

---

## 6. 前置条件：样张

所有阶段都需要真机样张，这是唯一无法绕开的依赖。

- **来源**：`raw.pixls.us` 有各机型公开样张，按 make/model 索引，可以按需下载。
- **必须有**：目标机型的 DNG / CR3 / NEF / ARW 原文件，不能是转码后的。
- **验收基准**：同机型的相机 JPEG 直出，作为颜色对照。

没有样张就只能改代码不能验证，等于没做。

---

## 7. 建议顺序

```
阶段 1（Bayer DNG 统一入口）
   ├─ 解锁 5 台，且未来 DNG 机型免维护
   ├─ 改动局部：1 个 C++ 文件 + 1 个 Kotlin 判定
   └─ 可立即用 DJI 样张验证
        ↓
阶段 3 第三项（错误提示修复）  ← 半天，体验收益
        ↓
阶段 2（LibRaw 补丁）
   ├─ 解锁 4 台
   └─ 每台单独验证，按用户实际持有设备优先级排
```

阶段 1 做完之后，`cameras.json` 里的 15 条新增 profile 才真正有意义——现在它们只是「数据已就位」。

---

## 8. 当前状态

| 项 | 状态 |
|---|---|
| catalog 补齐 15 条 | 完成，596 条，APK 已验证 |
| 3 台 Leica RW2 可用 | 完成（LibRaw 原生支持） |
| Bayer DNG 统一入口 | 未开始，本计划阶段 1 |
| LibRaw 机型补丁 | 未开始，需要样张 |
| 兜底与错误提示 | 未开始 |
