# RAW 机型适配与标定指南

以 Google Pixel（`24122RKC7C`）为范例，记录一次完整适配的全过程。目标是：拿到一张新的 RAW/DNG，能按本文判断它属于哪一类、缺什么、改哪里，而不需要重新推导整条管线。

文中的行号对应 2026-12-09 的代码状态，改动后请以符号名搜索为准。

## 0. 速查：五步 SOP

```
1) 探测     tools/build-google-dng.sh <file.dng> --dry-run
2) 定性     Bayer 还是 Linear？make 是什么？有没有内嵌 profile？
3) 标定     tools/generate-google-calibration.py <file.dng> --install
4) 打包     app/build.gradle.kts 的 assets 白名单（脚本会自动插入）
5) 验收     assembleDebug，然后核验 APK 内的 json 与 cxowb
```

只要第 2 步定性正确，后面都是机械操作；定性错了会在第 5 步以"颜色明显偏"或"仍提示不支持"的形式暴露。

## 1. 为什么新机型一开始不支持

RAW 能被打开需要同时满足四个条件，任何一条不满足都会失败，而失败提示并不总是指向真正的原因。

### 1.1 C 层入口只接受 Bayer CFA

`app/src/main/cpp/raw_bridge.cpp` 的两个 vendored LibRaw 解码函数各自检查：

```cpp
if (!raw.imgdata.idata.filters)
    throw std::runtime_error("Linear or monochrome DNG is outside the Bayer decoder's support");
if (uint64_t(sizes.width)*sizes.height>cxo_raw::kMaxFramePixels)
    throw std::runtime_error(frameRangeError());
```

- `idata.filters == 0` 表示解出来的是三通道数据，即 **Linear DNG**（多数 Pixel HDR+、Apple ProRAW）。这条路径在这里就被拒绝。
- 像素上限取自 `raw_limits.h` 的 `kMaxFramePixels`：64 位构建 200MP，32 位构建 64MP，超出报 `RAW exceeds supported Bayer/<上限>MP range`。上限的存在是为了解码缓冲（`dcraw_process` 每像素 8 字节），不是解码器能力。
- FlashRaw 兼容库那条路径仍按 64MP 预筛（`kCompatMaxPixels`），更大的画面不进兼容库，直接交给 vendored LibRaw。

解码完成后另有一层输出约束：必须有 3 通道、16 bit，像素数不超过同一上限。Kotlin 侧的 RGB16 缓存预算（`RawSrgb16Photo.kt` 的 `MAX_RGB_BYTES`）必须覆盖同一像素数，每像素 6 字节。

### 1.2 Linear DNG 有独立入口，但只认 Apple

`app/src/main/cpp/apple_proraw_bridge.cpp:136`：

```cpp
if (!id.dng_version || std::string(id.make) != "Apple" || id.filters || id.colors != 3)
    return nullptr;
```

这个 bridge 是给 ProRAW 写的，硬编码了 `make == "Apple"`。所以同样是 Linear DNG，Pixel 的会被它跳过，又因为 `filters == 0` 被 `raw_bridge` 拒绝，两边都不接。

好消息：**本次的 Pixel 样张是 Bayer CFA**（`filters != 0`、4096x3072、DNG 1.6、lossless-JPEG），走的是正常的 `raw_bridge` 路径，不需要动 C 层。绝大多数 Pixel 的 `.dng` 也是这个形态。

### 1.3 没有机身标定就直接拒绝

`app/src/main/java/dev/cxo/filmpack/app/RawRenderPipeline.kt:68`：

```kotlin
val camera = cameraProfiles.forModel(source.model, source.make) ?: return false
```

`:74` 抛出的就是用户看到的提示：

```kotlin
throw java.io.IOException("暂不支持这台相机的 RAW：${source.make} ${source.model}（缺少机身标定）")
```

注意提示里出现的是 `source.make`，所以 Pixel 的报错显示为"暂不支持这台相机的 RAW：Google"——看起来像厂商级不支持，实际是**型号没有条目**。

### 1.4 标定资产必须真的打进 APK

`app/build.gradle.kts:43-60` 是**显式白名单**，不是整目录拷贝：

```kotlin
from(project(":core").layout.projectDirectory.dir("local-data/raw-profile")) {
    include("cameras.json")
    include("sony-a7iv-fidelity.json")
    include("google-24122rkc7c-fidelity.json")   // 新增机型必须加这一行
    ...
    into("raw")
}
```

文件已经生成在 `core/local-data/` 里，但没进白名单，APK 里就没有；运行时 `assets.open("raw/...")` 抛异常，表现和"没有标定"完全一样。这是最容易漏的一步，生成脚本已经会自动插入。

## 2. 定性：先判断这张 DNG 属于哪一类

先用探针跑一遍，不要急着改代码：

```bash
cd CXO-FilmPack-main
bash tools/build-google-dng.sh --dry-run --no-build "/path/to/sample.dng"
```

脚本内置 Python TIFF/DNG IFD 解析，会输出 Make / Model / DNGVersion / 尺寸 / filters / 压缩方式，并把结论落到 `build/google-dng/` 的报告里。

判据：

| 特征 | 含义 | 走哪条路 |
| --- | --- | --- |
| `filters != 0`，`colors == 1` | Bayer CFA，普通 RAW | 本文第 3 节，只需标定 |
| `filters == 0`，`colors == 3`，`make == Apple` | ProRAW | 已支持，加机身标定即可 |
| `filters == 0`，`colors == 3`，其他 make | 第三方 Linear DNG | 需要改 C 层，见第 7 节 |
| `compression == 7` | lossless JPEG 压缩 | LibRaw 0.22.3 原生支持，无需处理 |
| `DNGVersion >= 1.6` | 可能带 `ProfileGainTableMap` | 见第 6 节，CXO 不消费它 |

SubIFD 里常常缺 `Make` / `Model` / `DNGVersion`，这几个标签只在 IFD0。探针会从 IFD0 继承——早期版本没做继承，导致真实 Pixel 文件被读成空机型，这个坑已经修过，自己写解析时注意。

## 3. 生成标定资产

```bash
python tools/generate-google-calibration.py "/path/to/sample.dng" --install
```

先看 `--dry-run` 的输出再 `--install`。它做五件事：

1. 读 DNG 的 `Make/Model/ColorMatrix1/2/AsShotNeutral/BaselineExposure`；
2. 写 `core/local-data/raw-profile/<id>-fidelity.json`；
3. 写 `core/local-data/raw-wb/<id>-grid.cxowb`（`CXOWBG01` 二进制 WB 网格）；
4. 往 `core/local-data/raw-profile/cameras.json` 追加条目；
5. 往 `app/build.gradle.kts` 插入两条 `include(...)`，并做跨 catalog 的唯一性校验。

可选参数：`--id`（默认 `google-<model-slug>`）、`--body-id`（默认 `max+1`）、`--project`。

### 3.1 目录条目长什么样

`core/local-data/raw-profile/cameras.json`：

```json
{
  "id": "google-24122rkc7c",
  "bodyId": 23002,
  "models": ["24122RKC7C", "Google 24122RKC7C"],
  "fidelity": "google-24122rkc7c-fidelity.json",
  "whiteBalance": "google-24122rkc7c-grid.cxowb"
}
```

- `models` 全部转小写做别名匹配。LibRaw 会重写 Nikon 的 make/model 分离、Fuji 的 FinePix 前缀、Leica 的 `DIGITAL CAMERA` 后缀，所以正式机型名和 `"Make Model"` 拼接形式都要登记。
- `id` 只允许 `[A-Za-z0-9_.-]`，`fidelity`/`whiteBalance` 的路径每一段都要通过同样校验（`RawCameraProfiles.isSafeAssetPath`）。
- `bodyId` 在 **cameras.json + batch-generated/cameras.json 两个 catalog 之间**必须全局唯一。这里踩过一次：`bodyId=5071` 撞了 batch 里的松下 `DC-S1M2`，结果 `require(ids.add(...) && bodyIds.add(...))` 在初始化阶段抛错，**所有机型**一起失效，看起来像"整个 RAW 功能坏了"。生成器现在会跨两个 catalog 取 `max+1`，并在写入后重新校验。

### 3.2 fidelity JSON 字段

| 字段 | 消费点 | 说明 |
| --- | --- | --- |
| `camera` / `sourceDngModel` | 仅元信息 | 便于排查，不参与计算 |
| `bodyId` | 目录一致性 | 必须与 `cameras.json` 一致 |
| `fidelityTungsten` / `fidelityDaylight` | `RawFidelityProfile.sensorToWorking` | 3x3 camera-RGB → working 矩阵的两个端点 |
| `tempLow` / `tempHigh` | `sensorToWorking(temperature)` | 两端点对应的色温，中间线性混合 |
| `exposureBiasEv` | `RawSensorToWorking(exposureEv=...)`、`bake()`、`colorIntent` | 进入 working 前的曝光倍率 |
| `originalCurve` / `filmCurve` | 同下两条，但走 `RawLumaCurve.applyQ15` | 可选；`{"points": [[x,y], …]}`，x、y 均在 0..1，首点 0、末点 1，x 严格递增、y 不递减，最多 33 点。存在时**优先于**对应的 `*LiftGamma` |
| `originalLiftGamma` / `originalLiftBlack` | 无滤镜路径，`RawOriginalLift.applyQ15` | 可选；缺省为恒等 |
| `filmLiftGamma` / `filmLiftBlack` | 所有胶片路径输出后 | 可选；缺省继承 `original` 那一级 |

`RawFidelityProfile.sensorToWorking()` 的实际运算是 `forceRows(F5 * blend(low, high))`，`F5` 是 `RawRenderingParameters.feature5Matrix(false)`。也就是说 JSON 里存的是 **stored 矩阵**，不是最终作用在像素上的矩阵；直接拿 DNG 的 ColorMatrix 填进去是错的，见第 5 节。

### 3.3 厂商级兜底：不必为每个 Pixel SKU 建条目

Pixel 的机型代号很多（`24122RKC7C`、`GC3VE`、`GJQ31`…），但它们的 DNG 容器约定一致，而 fidelity 用的又是通用矩阵形态，所以逐机型建条目是纯开销。现在的做法是保留一条通用条目：

```json
{
  "id": "google-generic",
  "bodyId": 23003,
  "models": ["Google Pixel"],
  "fidelity": "google-generic-fidelity.json",
  "whiteBalance": "google-generic-grid.cxowb"
}
```

`RawCameraProfiles.forModel()` 的解析顺序是：

```
精确 model 别名 → "make model" 拼接 → Fuji/Leica 历史重写 → 厂商兜底 → 放弃
```

厂商兜底的判定只有一条（`vendorFallback()`）：

```kotlin
if (make.trim().equals("google", ignoreCase = true)) catalog.byId[GENERIC_GOOGLE_ID] else null
```

效果与边界：

- 已登记的机型仍然命中自己的条目，不会被兜底覆盖。
- 任何未登记的 Google Bayer DNG 直接可用，不再出现"暂不支持这台相机的 RAW：Google"。
- 兜底用的仍是 24122RKC7C 那一套参数（通用矩阵 + as-shot 锚定网格 + lift），所以**颜色是启发式的**；换机型若偏色，按第 6.3 节用样张重拟合，然后把结果写进 `google-generic-fidelity.json` 即可，不必改代码。
- `filters == 0` 的 Linear DNG **仍然被拒**。那是 C 层入口问题，标定兜底解决不了，见第 7 节。
- 想支持更多厂商，照抄这个模式：加 `n-厂商` 通用条目 + 在 `vendorFallback()` 里加一个 make 分支。前提是该厂商的 DNG 能被现有 Bayer 入口解出来。

配套的资产就是两份文件（`google-generic-fidelity.json` / `google-generic-grid.cxowb`），需要和专用条目一起写进 `app/build.gradle.kts` 的 include 白名单。

### 3.4 胶片层：`CXORNP01` 目录与"换胶片"

RAW 胶片不是一张 49³ LUT，而是 `matrixB`（3x3 颜色矩阵）+ `preTransform`（3x3 前置）+ 32769 点 Q15 曲线，运行时由 `RawHsvGridBaker` 烘成 `S17,H91,V12,3` 的 HSV 网格再交给 `RawHsvFilmRenderer`。`portra400-49.fplut` 只服务于 `:core:verifyCore` 的数值对拍，不进 APK。

成片侧的胶片定义在三个 provider 目录里，二进制格式 `CXORNP01`：

| 目录 | 片数 | 用途 |
| --- | ---: | --- |
| `raw-negative-providers` | 68 | 彩色负片/电影风格 |
| `raw-static-providers` | 75 | 固定分支（含黑白） |
| `raw-special-providers` | 8 | 需要额外色彩阶段的分支 |

每条 film 记录：`id`、目标 profile、`offset`、`typeBw`/`runtimeBw`/`requiresColorStage`、三通道 scales、1 或 3 条曲线名、`m1`/`m2` 两个矩阵。想换胶片或加一条，用工具而不是改字节：

```bash
# 目录 → JSON
python tools/raw-provider-catalog.py dump local-data/raw-static-providers/catalog.cxornp -o /tmp/films.json
# 改完 JSON 再写回
python tools/raw-provider-catalog.py build /tmp/films.json -o local-data/raw-static-providers/catalog.cxornp
# 回归：dump → build 必须逐字节一致
python tools/raw-provider-catalog.py verify local-data/raw-*-providers/catalog.cxornp
```

`verify` 对现有三个目录全部通过（14246 / 14675 / 1630 字节逐字节一致），所以 `build` 产出的文件与产品读取器 `RawNegativeProviderCatalog` 的期望布局是同构的。

换胶片的标准动作：

1. 在 JSON 里复制一条最接近的 film，改 `id` 与矩阵/曲线文件名。
2. 曲线是 32768 个 little-endian int16 + 一个尾部点（`readQ15Curve`），单位 Q15。
3. `build` 写回，`verify` 自检。
4. 构建后确认曲线真的进包：`unzip -p "$APK" assets/raw-films/curves/<name>` 不为空。
5. **不再需要为新胶片手调 `filmLiftGamma`**：胶片的明暗由它自己的曲线和 HSV 的 V 倍率决定，`*Curve` / `*Lift` 只作为机身层兜底。

## 4. 构建与验收

```bash
JAVA_HOME='C:\Program Files\Android\Android Studio\jbr' ./gradlew :app:assembleDebug --console=plain
```

产物：`app/build/outputs/apk/debug/app-debug.apk`。

验收三条，缺一不可：

```bash
APK="app/build/outputs/apk/debug/app-debug.apk"
# 1) 标定资产真的进包了
unzip -p "$APK" assets/raw/google-24122rkc7c-fidelity.json | tail -8
# 2) WB 网格魔数正确
unzip -p "$APK" assets/raw/google-24122rkc7c-grid.cxowb | head -c 8   # 期望 CXOWBG01
# 3) ABI 目录
unzip -l "$APK" | awk '/lib\//{print $4}' | cut -d/ -f2 | sort -u
```

`BuildConfig` 相关提示：debug flavor 的版本号就是 `0.7.3-preview`（`app/build.gradle.kts` 里 `versionCode 30`），`1.1.0` 只在 stable buildType 通过 `androidComponents.onVariants` 覆盖。看到 preview 不是构建错误。

`BuildConfig` 相关提示：debug flavor 的版本号就是 `0.7.3-preview`（`app/build.gradle.kts` 里 `versionCode 30`），`1.1.0` 只在 stable buildType 通过 `androidComponents.onVariants` 覆盖。看到 preview 不是构建错误。

## 5. 颜色：绝对不要用 DNG ColorMatrix 反推 fidelity

这是本次花时间最多的地方，结论要写死。

**错误做法**：把 DNG 的 `ColorMatrix1/2` 经 XYZ → ProPhoto → working 变换再取 `inv(F5)`，当作 `fidelityTungsten/Daylight`。

**为什么错**：`raw_bridge.cpp` 里 `output_color = 0`、`use_camera_wb = 1`，即 LibRaw 输出的是**已经乘过白平衡的 camera RGB**，没有做任何色彩空间转换。项目里的 fidelity 矩阵不是从 DNG 标定推出来的，而是从 DxO 机身资源里提取的**近通用 camera-RGB → working 变换**。三台参考机身（Sony A7IV / S1RII / S9）的 stored 矩阵形态几乎一致，对角约 `[0.9, 1.4, 1.3]`，这本身就说明它跟具体 DNG 的 ColorMatrix 无关。

实锤：按错误做法算出来的 Google 矩阵 R 行约 `[3.73, -1.99, -0.73]`，绿通道被压到负数，暖色晚霞直接渲染成洋红/粉色。用户第一轮反馈的"偏粉"就是这个原因。

**正确做法**：直接用三台参考机身 stored 矩阵的均值（`DXO_FIDELITY_TUNGSTEN` / `DXO_FIDELITY_DAYLIGHT` 常量，见 `tools/generate-google-calibration.py:59-76`），`tempLow/tempHigh` 固定 3425/4600（DxO profile 的原生混合区间），`exposureBiasEv` 从 `BaselineExposure` 取但 clamp 到 `0.55..0.95`。

WB 网格同理：不要用 ColorMatrix + Planckian 现场推，会得到**温度方向反了**的结果（R/G 随 K 升高反而下降），导致场景色温估错、fidelity 端点选错。正确做法是拿 `core/local-data/raw-wb/sony-a7iv-grid.cxowb` 当色度模板，用 DNG 的 `AsShotNeutral` 在 4000K 锚点上分别缩放 R 和 B，见 `build_wb_grid()`。

验证手段：as-shot 的 camMul 必须精确落在 4000K 锚点上，且 daylight 对角值落在参考机身的 `[0.9, 1.4, 1.3]` 附近。

## 6. 亮度：容器缺了一层 vendor tone map

Google HDR+ 的 DNG 是"平"的线性容器，原生渲染靠内嵌色调映射把暗部抬起来。这张样张内部确实带了两样东西：

- `ProfileToneCurve`（tag 50940）：`x=0.02 → y≈0.06`、`x=0.1 → y≈0.19`，是明显的暗部提升曲线；
- `ProfileGainTableMap`（tag 52525）：V/H/N 网格 + 每级增益，头部 64 字节后是 `float32` 增益表。

CXO 的共享 RAW 尾部两样都不消费（LibRaw 也不应用），所以原图直接继承了容器的低对比：阴影压死、中间调远低于原生 JPEG。

实测（同一张 DNG，两张导出 JPG 对比）：

| 指标 | CXO 修正前 | Snapseed | 说明 |
| --- | --- | --- | --- |
| 中位亮度 | 0.118 | 0.384 | 差 3 倍以上 |
| 均值 | 0.165 | 0.343 | |
| 前景/沙滩 | 0.004 | 0.065 | CXO 几乎纯黑 |

### 6.1 替代方案：编码域保色相提升

不修改管线结构，只在编码输出后乘一个**按亮度查表**的增益：

```
out' = black + (1 - black) * out^gamma        // gamma < 1 变亮
gain(luma) = out'(luma) / luma                // RGB 同比缩放，色相/饱和度不变
```

实现：`core/src/main/kotlin/dev/cxo/filmpack/core/RawOriginalLift.kt`，16384 项增益 LUT，`gamma == 1 && black == 0` 时退化为恒等，不分配表。

用 RGB 同比缩放而不是直接对三通道各做幂运算，是为了不把晚霞洗成灰粉色——这一点必须保持。

### 6.2 必须两条路径都挂

`RawRenderPipeline.transform()` 有三个出口，早期版本只在 `else`（无 renderer）分支挂 lift：

```kotlin
when {
    rgbRenderer != null -> { rgbRenderer.renderQ15(...); camera.filmLift.applyQ15(encoded) }
    renderer != null    -> { renderer.renderQ15(...);    camera.filmLift.applyQ15(encoded) }
    else                -> { RawOriginalTone.renderQ15(...); camera.originalLift.applyQ15(encoded) }
}
```

胶片 renderer 自带色调曲线，输出会绕过原图分支，所以"无滤镜已经正常、滤镜强度 100 仍然很暗"这种现象，根因就是这里。现在 `Camera` 持有 `originalLift` 和 `filmLift` 两个实例，胶片参数略强一点（Google：原图 `0.475`，胶片 `0.42`），使强度 100 的输出略高于强度 0，符合相机参考的规律。

### 6.3 参数怎么拟合

不要凭肉眼调。导两张 JPG（CXO 无滤镜 / 相机或 Snapseed 同图原值），做分区域统计 + 分位数拟合：

```python
from PIL import Image, ImageOps
import numpy as np

def load(p, size=None):
    im = ImageOps.exif_transpose(Image.open(p)).convert('RGB')
    if size is not None:
        im = im.resize(size, Image.LANCZOS)   # 缩放到与 a 同尺寸
    return np.asarray(im, dtype=np.float32) / 255

a = load('cxo.jpg')
b = load('ref.jpg', size=(a.shape[1], a.shape[0]))
lum = lambda x: 0.2126*x[...,0] + 0.7152*x[...,1] + 0.0722*x[...,2]
la, lb = lum(a), lum(b)

# 1) 先看差多少：均值/中位/分位数
print(la.mean(), np.median(la), lb.mean(), np.median(lb))
print(np.percentile(la, [5, 25, 50, 75, 95]))

# 2) 分带看：天空 / 地平线 / 前景，判断是整体偏暗还是暗部塌陷
h = la.shape[0]
for y0, y1, name in [(0, .15, 'top'), (.3, .45, 'sky'), (.65, .85, 'fg')]:
    s = slice(int(h*y0), int(h*y1))
    print(name, la[s].mean(), lb[s].mean())

# 3) 分位数配对后网格搜索 gamma / black
qs = np.linspace(0.02, 0.98, 200)
x, y = np.quantile(la, qs), np.quantile(lb, qs)
best = None
for g in np.arange(0.30, 0.70, 0.005):
    for bl in np.arange(0.0, 0.05, 0.002):
        pred = bl + (1-bl) * np.power(x, g)
        e = np.mean((pred - y)**2)
        if best is None or e < best[0]:
            best = (e, g, bl)
print(best)
```

要点：

- **分位数配对**比逐像素比较稳，因为两张图可能分辨率、锐化、降噪都不同。
- 先看分带统计再拟合，否则容易用一个 gamma 硬拉整体，把暗部抹平。
- 拟合出的 gamma 落在 `0.35~0.5` 通常说明确实是容器 tone map 缺失；如果接近 `1.0` 而亮度仍差，问题在曝光或矩阵，不在 lift。
- 生成的图要肉眼复核一次，确认暖色和饱和没被破坏。

### 6.4 从 gamma 升级到曲线（`originalCurve` / `filmCurve`）

一个 gamma 只能整条抬起来，压不住趾部、也做不出肩部。当一台机身的响应明显不是幂律（暗部塌、高光顶、中间平），就该换成点表曲线：同一个管线位置、同样的开销（一次查表 + 三次乘），但能表达完整的色调形状。

判定标准很简单：**先按 6.3 拟合 gamma，把残差按亮度分带看**。如果 0.1 以下和 0.8 以上的误差明显大于中段，说明形状对不上，不是参数没调好。

拟合工具（分位数传输，`y(x) = Q_target(CDF_source(x))`，对裁剪、缩放不敏感）：

```bash
python tools/fit-luma-curve.py --source cxo.jpg --target ref.jpg            # 只打印
python tools/fit-luma-curve.py --source cxo.jpg --target ref.jpg --self-test # 自检数学
python tools/fit-luma-curve.py --source cxo.jpg --target ref.jpg \
  --field filmCurve --apply core/local-data/raw-profile/google-24122rkc7c-fidelity.json
```

输出直接就是能塞进 fidelity JSON 的字段：

```json
"filmCurve": { "points": [[0,0],[0.03,0.0018],[0.16,0.0369],[0.45,0.2376],[0.78,0.6463],[1,1]] }
```

三条硬约束（`RawLumaCurve.fromPoints` 会拒绝违反的输入）：

1. 首点 x=0、末点 x=1 —— 否则暗部或高光会有一段没有定义。
2. x 严格递增、y 不递减 —— 曲线一旦回头就会反转局部对比，出现负片感。
3. 最多 33 点。低于 0.05 的区段建议放密一些，别指望靠 5 个点撑住暗部。

一个已知边界：**点表曲线在纯黑附近无法复现幂律**（幂函数在 0 处斜率无穷，三次样条带不动）。所以：

- 机型响应本质是 gamma 的（例如 Google 容器缺 tone map），继续用 `originalLiftGamma`，不要为了统一而硬转曲线。
- 只有实测形状确有趾部/肩部的，才写 `*Curve`。
- 两者同时存在时 `*Curve` 优先，方便做 A/B 而不删旧字段。

改完必须复跑 `./gradlew :core:verifyRawTone`。它覆盖恒等、过点、单调、无过冲、保色相、端点码和非法输入拒绝。

### 6.5 案例记录：Sony A6000 的第一条实测曲线

对子取自 `PIC/DSC06147.ARW`（ILCE-6000，ISO 100，F5.6，1/90s）。两侧都是**无滤镜**导出：CXO 一张、DxO FilmPack 8 一张，同为 as-shot 白平衡、曝光补偿 0、同裁剪。这是第一条真正落地到产品资产的曲线。

| 分位 | CXO 原始 | DxO 参考 | 曲线后 |
|---|---|---|---|
| p5 | 0.0407 | 0.0802 | 0.0789 |
| p25 | 0.1317 | 0.1675 | 0.1648 |
| p50 | 0.2399 | 0.2616 | 0.2616 |
| p75 | 0.5820 | 0.5979 | 0.5982 |
| p95 | 0.9486 | 0.9603 | 0.9587 |

最大分位漂移 0.0027，整图均值 0.3606 → 0.3842（DxO 为 0.3845）。结果写进 `raw-profile/batch-generated/profiles/body-4048-fidelity.json` 的 `originalCurve`（15 点）；`batch-generated/cameras.json` 里该条的 `profileSha256` 同步改为 `4a50a8e4…`。哈希目前没有代码校验，但留旧值会误导后来的人。

四条经验，比参数更重要：

1. **这是"像 DxO"，不是"像相机"。** DxO 的机身模块只负责矩阵和白平衡，那条走势来自它的默认预设。要"像相机"得拿相机 JPEG 直出当靶子，是另一个对子。
2. **趾部必然会很陡。** DxO 的黑不是黑（p1 = 0.052），CXO 的黑是真黑（p1 = 0.019）；把 0.01 抬到 0.04，首段斜率就是 4。夜景暗部会被放大约 4 倍噪声——这不是拟合误差，是目标本身如此。
3. **曲线补不回高光裁切。** CXO 有 0.41% 像素顶到 1.0，DxO 只有 0.21%。量化传输在 y(1)=1 处收口，已经丢掉的细节找不回来，要解决得往前挪，动 `exposureBiasEv` 或肩部。
4. **单图拟合会过拟合这张图的直方图。** 这张是白天湖景，趾部位置由它决定。换逆光、夜景、高调雪景可能过抬。稳妥做法：同一机身给 3–5 张不同光照，逐张拟合再逐节点取中位数。

另外修正一个认知：DxO 安装目录里那 77 个 `.dxoCB` 是**新机型模块**，不是支持机型总数。A6000 不在其中，FilmPack 8 一样能处理它——老机身走解码器自带的基础 fidelity。所以"机身模块名单"不能拿来判断 DxO 能不能读某台机器。

`filmCurve` 暂时没有对应 A6000 值：胶片路径要另给一对"两侧都开同一滤镜"的图，而且那份差分里混着两套胶片引擎的差，不能当机身账算。

## 7. 如果遇到 Linear DNG（`filters == 0`）

当前只有 Apple 路径。要支持其他厂商，改动点集中在 `apple_proraw_bridge.cpp:136` 的那一条判定，需要：

1. 放宽 `make` 限制，改为"有内嵌 profile 即可"；
2. 确认该 DNG 的 `ColorMatrix` 与 `AsShotNeutral` 语义可用（Linear DNG 的 profile 与 Bayer 的含义不同）；
3. 补 verify：`colorDomain` 必须是 `prophoto_linear_q15`，`RawRenderPipeline.prepareDngRows()` 走到的是另一条完全不同的链路，不经过 `RawSensorToWorking`，`originalLift` 在那里也不生效——亮度修正需要单独处理。

`tools/build-google-dng.sh --experimental-linear` 会打这个补丁，但脚本自己标了 unvalidated，不要直接当成品发。

## 8. 故障速查

| 症状 | 根因 | 修法 |
| --- | --- | --- |
| `暂不支持这台相机的 RAW：Google` | 型号没条目，或资产没进白名单 | 跑生成脚本 `--install`，核对 `build.gradle.kts` 的 `include` |
| 刚加一个机型，**所有**机型都不支持了 | `bodyId` / `id` / 别名跨两个 catalog 重复，`require` 抛错 | `grep bodyId` 两个 catalog，重新分配唯一值 |
| 导入报 `RAW exceeds supported Bayer/<N>MP range` | Linear DNG，或像素数超过本构建的上限（64 位 200MP，32 位 64MP） | 见第 7 节 |
| 颜色偏洋红/粉 | fidelity 由 DNG ColorMatrix 反推 | 换回 DxO 通用矩阵均值 |
| 色温判断明显反了（暖光当成冷光） | WB 网格温度轴方向错 | 用参考网格模板 + as-shot 锚定 |
| 无滤镜正常，加滤镜变暗 | lift 只挂在原图分支 | 给胶片分支加 `filmLift` |
| `Invalid file path`（Gradle） | `local.properties` 用了反斜杠，被 Properties 当转义 | `sdk.dir=C:/Users/.../Android/Sdk`，正斜杠 |
| 版本显示 `0.7.3-preview` | debug flavor 正常值 | 需要正式号就出 stable buildType |
| 装不上 / 模拟器崩溃 | 只有 arm64 的包或反之 | 检查 `ndk.abiFilters` |

## 9. 验收清单

- [ ] 探针结论与实际形态一致（Bayer / Linear、Make、压缩方式）
- [ ] `cameras.json` 条目 id / bodyId / 别名在两个 catalog 内唯一
- [ ] `fidelityDaylight` 对角落在 `[0.9, 1.4, 1.3]` 附近，无负对角线
- [ ] WB 网格魔数为 `CXOWBG01`，as-shot 落在预期色温
- [ ] `build.gradle.kts` 有对应的两条 `include`
- [ ] APK 内能 `unzip -p` 到 json 与 cxowb
- [ ] 真机：无滤镜亮度接近参考、色相正确
- [ ] 真机：滤镜强度 100 亮度略高于无滤镜，颜色未变灰
- [ ] 其他已支持机型回归一次（尤其 bodyId 冲突类问题）

## 10. 已知局限

- 本次 Google 机身的 fidelity 是**启发式**（DxO 形态均值 + as-shot 锚定），不是 Pixel 的实验室实测。日光/晚霞场景已对齐；遇到大面积纯色（浓绿、荧光灯、肤色特写）可能出现轻微偏色，那时需要按第 6.3 节的方法补一组实测样张重新拟合。
- `exposureBiasEv` 目前用 `BaselineExposure` clamp，与亮度修正存在重叠，改其中一个要重看另一个。
- `ProfileToneCurve` 和 `ProfileGainTableMap` 仍未被消费。前者可以做成逐像素的精确替代，比 gamma 拟合更接近原生；后者带空间维度，需要额外解析网格，成本更高。当前选择 lift 是因为它只依赖导出对比，不需要重写 C 层。
