# Indigo / DNG 1.6/1.7 高级配置 CPU 版方案

状态：**已实现**（JNI `decodeIndigoDng` + 共享渲染头 `indigo_render.h` + Kotlin 路由，2026-12-13），host 渲染验证通过（§8）；真机端到端与 iOS 对照未做。目标已达成：不引入 Metal/Vulkan、不改胶片核心，Android 能解析并应用 Indigo DNG 的 `RGBTables`、`ProfileGainTableMap2`、语义蒙版和 `ProfileToneCurve`。

> 2026-12-13 更新①：拿到真机样本 `C:/WorkBuddy/Project Indigo_20250710.dng`，按 iOS `DNGProfile.swift` 的解析逻辑逐 tag 验证。第 2 节命中条件据此做了**重要修正**（Indigo 是 CFA Bayer，不是 LinearRaw），第 6.1 节替换为该样本的完整指纹。
>
> 2026-12-13 更新②：用项目内 vendored DNG SDK 在 Windows host 编译解析探针（`docs/tools/indigo-dng-probe/`），对真机样本实跑完整解析 + demosaic 链路，`RESULT: OK`。实测值与手工解析逐项吻合，并暴露两处方案错误：① `ReadSemanticMasks()` 必须宿主主动调用（§3.2）；② gain map 不能单独做路由主判据（§2）。详见 §6.1.1。

## 1. 差距与约束

iOS 实现位于：

- `iOS/CXOFilmPack/Core/DNGProfile.swift`：自定义 TIFF 读取，解析 tag `52543` RGBTables、`52544` ProfileGainTableMap2、`52525` 旧版 gain map、`52526` 语义蒙版名、`50940` tone curve，并内置无损 JPEG(SOF3) 解码器用于蒙版。
- `iOS/CXOFilmPack/Core/IndigoRender.swift`：线性解码后按“BaselineExposure → 增益图 → 影调曲线 → RGBTables”处理，Metal compute 优先，CPU 回退。

Android 现状：

- `app/src/main/cpp/apple_proraw_bridge.cpp` 只接受 `id.make == "Apple"` 的三通道 LinearRaw DNG。
- 同文件约 164–165 行明确拒绝 `profile.HasHueSatDeltas() || profile.HasLookTable()`。
- 当前会导出 `dngToneCurve` / `dngCameraToProPhoto` / `dngProfileToneCurve` 等 metadata，但 `RawRenderPipeline.kt` 没有消费 `dngProfileToneCurve`，也就是 DNG profile 影调曲线目前未应用。
- 输出 cache 的 `colorDomain` 是 `prophoto_linear_q15`，这条契约保持不变，胶片核心不需要改。

设计约束：

1. **CPU only**，先不做 GPU。
2. **默认零回归**：普通 Apple ProRAW 必须继续走旧路径，输出字节不变。
3. **优先用已 vendor 的 Adobe DNG SDK 解析高级 tag**，不要先照搬 Swift 的 TIFF/SOF3 解析器。DNG SDK 已提供所需 API，风险和代码量都更低。
4. 只在明确命中高级配置时启用新阶段；未命中的文件完全跳过。

## 2. 命中条件

新增独立 JNI 入口 `decodeIndigoDng`（或在现有 bridge 内做二级路由，但不要先放宽 Apple 专属 gate）。

> **重要修正（真机样本证实）**：Indigo DNG 的主 RAW IFD 是 **CFA Bayer**（`PhotometricInterpretation = 32803 = piCFA`、`SamplesPerPixel = 1`、`NewSubfileType = 0`），不是 LinearRaw。原方案写的「`filters == 0` + `piLinearRaw && samplesPerPixel == 3`」会把真机样本整个漏掉，必须改成下面的双路命中。iOS `DNGProfile.swift:74` 同样是 `(photometric == 32803) || (photometric == 34892 && isIndigoSDR)`。

命中条件全部满足才进入：

- LibRaw metadata：`dng_version >= 0x0106`、`imgdata.idata.colors == 3`，且 `filters` 为 0 **或** 非 0（两路都接受，见下）。
- DNG SDK 主 RAW IFD（`info.fMainIndex`）满足二选一：
  - **CFA 路（真机样本）**：`fPhotometricInterpretation == piCFA(32803)`、`fSamplesPerPixel == 1`、`fNewSubfileType == 0`；
  - **Linear 路**：`fPhotometricInterpretation == piLinearRaw(34892)`、`fSamplesPerPixel == 3`，且 profile 名为 `Bonsai Embedded Color Profile SDR`（避免误吞 Apple ProRAW）。
- 尺寸通过 `cxo_raw::kMaxFramePixels`。
- 主判据（host 探针证实必须，见 §6.1.1）：**满足其一**
  - `profile.HasMaskedRGBTables()` 且 `!profile.MaskedRGBTables().IsNOP()`；**或**
  - profile 名包含 `Bonsai Embedded Color Profile SDR`。
- gain map（`profile.HasProfileGainTableMap()` 或 `negative.HasProfileGainTableMap()`）**只作为附加特征，不能单独做主判据**：对照样本 `20261208.dng` / `IMG_1800.DNG` 也有 gain map 但不是 Indigo 出片，单独用它误吞。
- 不做 `make == "Apple"` 限制；真机样本的 `Make = Apple` 但属于 Indigo 路径，不能用 make 做路由，必须靠上面的高级 tag 判定。

**CFA 路的额外要求**：需要 DNG SDK 完成 demosaic（`ReadStage1Image → BuildStage2Image → BuildStage3Image`）得到三通道线性 Stage3，再套增益图与 RGBTables。不能复用 `apple_proraw_bridge.cpp` 里 LinearRaw 直接取 `Stage3Image()` 的假设；也不要走 LibRaw 的 `decodeCamera`（会丢掉 Indigo 的 DNG 配置与蒙版）。iOS 侧对这张图也是先用系统解码器得到线性画面，再由 `IndigoRender` 套 DNG 1.7 配置（`Pixels.swift:134-157`）。

第一版仍拒绝 `HasHueSatDeltas()` / `HasLookTable()`，除非测试样本证明 Indigo 必须依赖它们。真机样本的 profile 未命中这两项（见第 6.1 节），因此第一版可安全保持拒绝。HueSat/Look 可作为第二阶段，用 DNG SDK 的 `DoBaselineHueSatMap` 实现。

## 3. 用 DNG SDK 解析高级配置

vendor 路径：`app/src/main/cpp/vendor/dng-sdk/source/`。

### 3.1 Gain map

按 SDK 自带渲染器的优先级取值（`dng_render.cpp:1788-1809`）：

```cpp
dng_camera_profile profile;
if (!negative->GetProfileByID(profileId, profile))
    throw ...;

auto pgtm = profile.HasProfileGainTableMap()
    ? profile.ShareProfileGainTableMap()
    : (negative->HasProfileGainTableMap()
        ? negative->ShareProfileGainTableMap()
        : nullptr);
```

需要的元数据直接从对象读：

- `pgtm->Points()` → V/H 采样点数；
- `pgtm->Spacing()` / `pgtm->Origin()`；
- `pgtm->NumTablePoints()` / `pgtm->MapInputWeights()`；
- `pgtm->Gamma()` / `GainMin()` / `GainMax()` / `DataType()`；
- `pgtm->Entry(row, col, tableIndex)` 或 `RawTablePtr()`、`RowStep()`、`ColStep()`。

### 3.2 RGBTables + 语义蒙版

真机样本确认 SDK 已完整原生支持这条链路：`dng_tag_codes.h:354-372` 定义了 `tcProfileGainTableMap(52525)` / `tcSemanticName(52526)` / `tcMaskSubArea(52536)` / `tcRGBTables(52543)` / `tcProfileGainTableMap2(52544)`；`dng_negative.cpp:4093-4115` 解析 gain map（IFD0 的 v2 优先于 raw IFD），`:8555-8690` `ReadSemanticMasks` 解析蒙版（含压缩蒙版回退）；`piPhotometricMask=52527` 定义在 `dng_tag_values.h:93`。

> **实测关键修正（2026-12-13，host 探针证实）**：这个 DNG SDK 里 `ReadSemanticMasks()` **只有定义（`dng_negative.cpp:8555`）、全库零调用**——它是留给宿主显式调用的钩子。若不在宿主侧主动调用，`negative->NumSemanticMasks()` 恒为 0，`Initialize()` 必然得到空的 render data（探针初测：`maskedCount=0`、`renderData.IsNOP=yes`），sky 蒙版表会被静默丢弃。这一调用是 CPU 版能否生效的**硬前提**，方案原先漏了。正确时序：`Parse → PostParse → ReadSemanticMasks → ReadStage1 → BuildStage2 → BuildStage3 → ResizeSemanticMasksToMatchStage3 → Initialize/Prepare`。

不要自己解析 `52543/52526`，用 SDK 的 render data，但**必须先显式读取蒙版**：

```cpp
negative->Parse(host, stream, info);
negative->PostParse(host, stream, info);
negative->ReadSemanticMasks(host, stream, info);   // 必须：SDK 不会自己调用
// ... demosaic: ReadStage1Image -> BuildStage2Image -> BuildStage3Image
negative->ResizeSemanticMasksToMatchStage3(host);  // 蒙版缩放到 Stage3 尺寸

dng_masked_rgb_table_render_data tablesData;
if (profile.HasMaskedRGBTables() && !profile.MaskedRGBTables().IsNOP()) {
    tablesData.Initialize(*negative, profile);   // 内部按 SemanticName 匹配 negative.SemanticMask(i)
    if (!tablesData.IsNOP()) {
        tablesData.PrepareRGBtoRGBTableData(host);
    }
}
```

`Initialize()` 已处理：

- 空 SemanticName → 背景表；
- 非空名字 → 与 `negative.SemanticMask(i).fName` 配对；
- `UseSequentialMethod()` / `UseWeightedSumMethod()` 合成方式；
- 蒙版来源 `dng_semantic_mask::fMask`，包括 MaskSubArea 与压缩蒙版。

### 3.3 Tone curve

`profile.ToneCurve().fCoord` 已经是 `dng_point_real64` 序列（h,v）。iOS 用分段线性插值；CPU 版可：

- 先按 iOS 语义做分段线性查表（4096 项 LUT 加速）；
- 或调用 DNG SDK 的 `DoBaselineRGBTone` 系列函数，若确认其输入域与我们的 ProPhoto 行缓冲一致。

第一版建议自写分段线性 LUT，便于和 iOS golden 对齐；SDK 函数作为对照实验。

## 4. CPU 渲染管线

新增独立入口 `decodeIndigoDng`，**不要扩展 `decodeAppleProRaw` 的 row loop**：真机样本是 CFA Bayer，需要先 `ReadStage1Image → BuildStage2Image → BuildStage3Image` 做 demosaic；Apple 桥里的 DxO `cameraToProPhoto` 精确矩阵、filmWhite 温度、sidecar orientation 等 Apple 专属逻辑不要复用。位置仍是 Stage3Image → RGB16 cache 之间，缓存契约（`prophoto_linear_q15`）不变。

### 4.1 每行的处理顺序

1. `image->Get(buffer)` 得到 Stage3 三通道线性 float 行。
2. 转到 ProPhoto 线性 working space：CFA 路用 `spec->CameraToPCS()` 配合 DNG SDK 的 ProPhoto PCS（真机 RGBTables `primaries=4` 就是 ProPhoto，与缓存域一致）；Linear 路可沿用现有 `cameraToProPhoto`。真机 gain map 的三通道权重是 Rec.709 亮度系数，SDK 内部会处理，不要在外层再套 sRGB 矩阵。
3. 若有 gain map：调用 `DoBaselineProfileGainTableMap(...)`，参数：
   - src/dst 为三个分立的 float 平面指针（每行临时分配或复用）；
   - `activeArea = image->Bounds()`；
   - `exposureWeightGain = pow(2.0, baselineExposure)`；
   - 与 SDK 一致，在 exposure ramp 之前应用。
4. 乘 `baselineScale = exp2(baselineExposure)`，复用现有精确 baseline exposure 读取逻辑。
5. 若 `profile.ToneCurve()` 有效且命中 Indigo 路径：对 R/G/B 分别应用分段线性曲线。
6. 若 `tablesData` 有效：构造单行 `dng_pixel_buffer`（3 planes、`ttFloat`、rowBytes 为行宽×4），按 SDK `ProcessRGBTables` 的顺序调用：
   - 仅背景表：`fBackgroundTableData->Process_32(buffer, nullptr, 0, area, 0, overrange)`；
   - sequential：逐个 masked table 用 tempBuffer 的单 plane 作为 mask，`buffer` 原地更新；
   - weighted sum：每个 masked table 写 tempBuffer 的 4 个 plane（RGB + mask），背景表原地写 `buffer`，最后按 SDK 的合成规则写回 `buffer`。
   - 这里只复用公开 API（`Process_32`、`RefMaskedRGBTables32`），不要把 SDK 私有静态函数整段拷进项目。
7. `q15()` 量化到 RGB16LE，按现有 `fwrite(row.data(), sizeof(uint16_t), row.size(), file)` 落盘。

顺序与 SDK 完全一致：gain map → exposure → look/huesat（第一版跳过）→ tone curve → RGBTables。iOS 的“BaselineExposure 后再 gain map”与 SDK 的“gain map 用 `exposureWeightGain` 修正”是等价设计，优先按 SDK 实现。

### 4.2 临时缓冲与性能

- 每行复用三个 `std::vector<float>` 平面，避免逐像素 `pow`。
- tone curve 的 gamma 编码/解码第一版用 4096 项 `PowLUT`（与 iOS `PowLUT` 一致），在 context 初始化时构建一次。
- RGBTables weighted sum 的 tempBuffer 按行分配 `4 * nTables * width` 个 float；nTables ≤ 20，行数 1，内存可控。
- 取消检查：每行开头 `cancellation.Sniff()`，与现有循环一致。
- CPU 版先不并行；DNG SDK host 仍使用同一 JNI 线程，避免引入线程安全问题。

## 5. Metadata 与缓存失效

新增字段（只在新路径写）：

```json
"renderer": "Adobe DNG SDK + Indigo CPU",
"indigoProfileFeatures": ["gainMap", "rgbTables", "toneCurve", "semanticMasks"],
"indigoProfileDigest": "<fingerprint>",
"dngProfileName": "..."
```

保留现有字段和 `prophoto_linear_q15` 不变。`dngProfileToneCurve` 继续写入，供调试；真正的曲线已在 native 应用，下游不要重复应用。

缓存 key 由 Kotlin 侧文件 identity 生成；为安全起见，在 `RawSrgb16Photo` 的 DNG metadata 校验里增加 `renderer` / `indigoProfileDigest` 参与有效性判断，避免旧 cache 被新算法误用。

## 6. 验证方案

### 6.1 真机黄金样本（已到位）

`C:/WorkBuddy/Project Indigo_20250710.dng` — 18,610,606 bytes，SHA256 `c90f138e48d7d7c76f7f82b767d629b75f199feb57b6bdfb5a8d66b17c9be8f7`。已用与 iOS `DNGProfile.swift` 等价的 TIFF 解析逐 tag 验证，结果如下。

| 项 | 真机值 | 对方案的影响 |
|---|---|---|
| Make / Model | Apple / iPhone 15 Pro（`iPhone16,1 back camera`） | 不能用 make 排除 Apple；靠 tag 路由 |
| DNGVersion / Backward | 1.7.0.0 / 1.3.0.0 | 命中 `dng_version >= 0x0106` |
| 主 RAW IFD | `piCFA(32803)`, 4032×3024, 16 bit, `SamplesPerPixel=1`, `Compression=7` | **推翻原 LinearRaw 假设**，必须走 demosaic |
| Orientation | 6 | 沿用现有 sidecar orientation 契约，不在此阶段旋转 |
| BaselineExposure | −1.49 EV（`0xC62A`, SRATIONAL） | `baselineScale = exp2(-1.49)` 走现有精确 rational 读取 |
| ProfileToneCurve | `[0,0,1,1]`（恒等，`0xC6FC`） | 这张图曲线是 no-op；单测要另构造非恒等曲线样本 |
| Profile name | `Bonsai Embedded Color Profile SDR`（`0xC6F8`） | Indigo SDR 判据成立 |
| DNGPrivateData | `__ADOBE_BONSAI_BURST_INFO__`，内含 `com.adobelabs.bonsai` / `Indigo 0.51.1` / `1.0.2 stable` | 佐证为真 Indigo 出片，不参与渲染 |
| RGBTables `0xCD3F / 52543` | 2 张表：`""`（背景）+ `"sky"`；`divisions=32`, `ptype=1`(uint16), `gamma=3`, `primaries=4`(ProPhoto), `extendsGamut=1`；各 98,304 值 | `compositeSequential=0` → weighted-sum 合成；需背景表 + sky 蒙版表 |
| GainMap2 `0xCD40 / 52544` | `V=96 H=128 N=16`；`spacing=(0.010526, 0.007874)`；`weights=[0.2126,0.7152,0.0722,0,0]`；`dtype=1`(uint16), `gamma=0.4545`, `gain∈[0.6191, 2.7402]`；header 80 B + 196,608 gains | 需按 gamma 解码 + uint16 反量化；三通道权重走 Rec.709 亮度 |
| 语义蒙版 SubIFD | `NewSubfileType=65540`, `Photometric=piPhotometricMask(52527)`, 512×384, 8 bit, `Compression=7`；name=`"sky"`(`0xCD2E`), `MaskSubArea=[0,0,512,384]`(`0xCD38`)；2 tile × 256×384，各 12,340 B，`FFD8 FFC3` = SOF3 无损 JPEG | SDK `ReadSemanticMasks` 已支持压缩蒙版；无需自研 SOF3 解码器 |

另：`TESTRAW/` 与 `EXPORT_CHECK/` 的现有 `.dng` 仍未发现高级 tag，不要拿它们做 Indigo 端到端验证。

**这张样本单独覆盖不了的分支**：非恒等 `ProfileToneCurve`、`compositeSequential=1`（sequential 合成）、Linear DNG 路、无蒙版只有 gain map 的文件。这几项仍需构造最小 DNG 单测。

### 6.1.1 DNG SDK host 解析探针实测（2026-12-13）

工具：`docs/tools/indigo-dng-probe/`（`probe.cpp` + `dng_jxl_stub.cpp` + `build.sh`）。用 NDK clang 在 Windows host 编译项目内 vendored DNG SDK（`qDNGUseLibJPEG=0`，`dng_jxl.cpp` 用 stub 替换，蒙版走内置 SOF3 JPEG 解码器），对本样本实跑 `Parse → PostParse → ReadSemanticMasks → ReadStage1 → BuildStage2 → BuildStage3 → Initialize/Prepare`，全程 `RESULT: OK`。实测值与 6.1 的 Python 手工解析**逐项吻合**：

| 探针输出 | 实测值 | 结论 |
|---|---|---|
| `main.photometric` | 32803 = `piCFA`，`samplesPerPixel=1`，`4032x3024`，16 bit，`compression=7`，CFA 2×2 | CFA 假设成立，必须 demosaic |
| `orientation / baselineExposure` | 6 / −1.49 | 与手工解析一致 |
| `profile.name` | `Bonsai Embedded Color Profile SDR` | `GetProfileByID` 用默认空 ID 即可取到正确 profile |
| `HasHueSatDeltas / HasLookTable` | no / no | 第一版可安全继续拒绝 |
| `gainMap.present / VxHxN` | yes / `96x128x16` | SDK 自动从 IFD0 的 `ProfileGainTableMap2` 取（v2 优先），**profile 与 negative 两处都能拿到** |
| `gainMap.spacing/origin/weights` | `(0.010526, 0.007874)` / `(0,0)` / `[0.2126,0.7152,0.0722,0,0]` | 与手工解析一致 |
| `gainMap.numSamples/bytes` | 196608 / 786432 | = 96×128×16 个 fp32 样本 |
| `gainMap.entry.min/max/mean` | 0.619141 / 2.740234 / 1.027456 | **SDK 内部已完成 uint16 反量化 + gamma 解码**，无需自己套公式 |
| `toneCurve.valid / points` | yes / `(0,0) (1,1)` | 恒等曲线，确认 no-op |
| `HasMaskedRGBTables / useSequential` | yes / no（weighted-sum） | 与手工解析一致 |
| `NumSemanticMasks / mask[0]` | 显式调用后 1 / `sky`，512×384，`subArea=(0,0,512,384)` | **`ReadSemanticMasks()` 必须主动调用**，见 §3.2 |
| `renderData.maskedCount / Prepare` | 1 / `ok` | `Initialize()`+`PrepareRGBtoRGBTableData()` 链路跑通 |
| `Stage3Image.size/planes` | `4032x3024 / 3` | demosaic 输出正确，中心像素有有效值 |

**探针暴露的两处方案修正**：

1. **`ReadSemanticMasks()` 是宿主钩子**（§3.2 已改）：不主动调用则蒙版数为 0、sky 表被静默丢弃。调用时机在 `PostParse` 之后、`Initialize` 之前；因蒙版要保证与 Stage3 对齐，demosaic 后还需 `ResizeSemanticMasksToMatchStage3()`。
2. **路由判据要小心 gain map**：对照样本 `TESTRAW/20261208.dng`（CFA）与 `IMG_1800.DNG`（LinearRaw）**也都有 gain map**（`gainMap.present=yes`），但都无 `HasMaskedRGBTables`。所以「仅 gain map」命中条件会把普通 DNG 误吞进 Indigo 路径。建议把 `HasMaskedRGBTables()` 或 profile 名 `Bonsai Embedded Color Profile SDR` 作为**主判据**，gain map 仅作为附加特征。

探针同样验证了 CFA demosaic 链路可在真机样本上完整走通（Stage3 三通道有效），消除了 §7 里「demosaic 能否成功」的疑虑；iOS/Android 的 demosaic 数值差异仍需端到端对照评估。

### 6.2 必做测试

1. **零回归**：现有 Apple ProRAW 样本走旧路径，cache SHA256 与改动前完全一致。
2. **tag 解析单测**：构造含 `RGBTables` / `ProfileGainTableMap2` / `SemanticMasks` / `ProfileToneCurve` 的小尺寸 DNG，断言解析出的 table 数、divisions、mask 名、gain map 维度、曲线点数。
3. **阶段单测**：对已知 3×3 像素和简单表，验证 gain map 插值、mask 双线性采样、weighted sum / sequential 合成、gamma 编解码与 iOS 公式一致。
4. **端到端对照**：用真机黄金样本 `Project Indigo_20250710.dng`（哈希见 6.1），在 iOS 与 Android 各导出一张 JPEG；由于 iOS 从 linear sRGB 起步、Android 从 ProPhoto Q15 起步，不能直接比 cache 字节，比较最终 sRGB 导出的 PSNR/SSIM 与肉眼观感。重点看天空区域：该样本有 `sky` 语义蒙版 + 专用 RGBTable，是验证蒙版合成是否生效的最佳观察点。
5. **取消测试**：解析、表准备、逐行处理三个阶段分别触发取消，确认无 JNI 异常残留、临时文件被清理。

## 7. 风险

- **CFA demosaic 差异**：真机是 CFA Bayer，iOS 用系统解码器、Android 用 DNG SDK demosaic；两者线性输入本身就有差异，端到端对照的 PSNR 下限要按「demosaic 差异 + 配置渲染差异」综合评估，不要把全部差异归因于增益图/RGBTables。
- **输入域不匹配**：`dng_rgb_to_rgb_table_data::Process_32` 期望的 working space 可能与当前 ProPhoto Q15 前的 float 行不完全一致。真机表的 `primaries=4`(ProPhoto) 与缓存域一致，是有利因素，但仍要先做小样本对照，不要直接全量启用。
- **tone curve 双重应用**：Android 目前只写 metadata、未应用曲线；新路径在 native 应用后，Kotlin 侧不能再用 `dngProfileToneCurve`。
- **HueSat/Look 仍拒绝**：某些 profile 可能同时带 HueSat/Look，第一版会继续报旧错误。需要样本确认是否放宽。
- **蒙版分辨率差异**：SDK 的 semantic mask 可能按 Stage3 尺寸 resize；iOS 按 MaskSubArea 自己采样。对照测试要覆盖有天空/人像语义蒙版的样本。
- **profile digest 缺位会导致旧 cache 复用**：必须把新字段纳入 metadata 有效性判断。

## 8. 落地顺序

1. ~~加 `decodeIndigoDng` 命中判定骨架，验证能识别 piCFA + RGBTables + GainMap2 + sky 蒙版~~ **已完成**（2026-12-13 host 探针实跑，§6.1.1）。
2. ~~打通 CFA demosaic → Stage3 三通道线性行 → ProPhoto Q15 cache~~ **已完成**。
3. ~~接入 gain map~~ **已完成**（真机样本 gamma=0.4545 / uint16 dtype / Rec.709 权重，host 验证 delta 生效）。
4. ~~接入 RGBTables~~ **已完成**（weighted-sum 含 sky 蒙版表，host 验证 delta 生效；sequential 分支已按渲染器语义实现，待构造样本验证）。
5. ~~接入 tone curve~~ **已完成**（4097 项分段线性 LUT，SDK 域外 pin 语义；真机样本是恒等曲线，非恒等样本待构造验证）。
6. **实现落点（2026-12-13）**：
   - `app/src/main/cpp/indigo_render.h` — 行渲染管线共享头（JNI 与 host 验证工具同源）；
   - `app/src/main/cpp/apple_proraw_bridge.cpp` — JNI 入口 `decodeIndigoDng`（admission 内解析异常→null 回退，仅 user_canceled 上抛）；
   - `app/src/main/java/.../RawSrgb16Photo.kt` — `NativeRawBridge.decodeIndigoDng` 声明 + `openAppleProRaw` 内二级路由（Apple ProRAW 优先，Indigo 次之，仍 null 才回退 camera 路）；
   - `docs/tools/indigo-render-verify/` — host 渲染验证（真机样本 RESULT: OK：确定性、RGBTables delta 0.323 / gain map delta 0.167 生效、普通 DNG 不误入）。
7. **待做测试**：真机端到端（Q15→film 管线→导出）、与 iOS 的 PSNR/SSIM 对照、取消注入、零回归字节对照、Kotlin 改动编译、非恒等 tone curve / sequential / Linear 路的最小构造样本单测。
8. 性能与内存评估后，再决定是否上 NEON / GPU。
