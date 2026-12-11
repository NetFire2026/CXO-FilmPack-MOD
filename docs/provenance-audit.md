# CXO FilmPack 原版资源溯源审计

对照物：`C:\WorkBuddy\CXO FilmPack\FilmPack`（DxO FilmPack 8 资源存档，594 个解密文件 + 99 张颗粒图）。
对照对象：`CXO-FilmPack-main/core/local-data`（随 APK 分发的产品资产）。

本文只记录**可复现的数值证据**，不含推测。

---

## 1. 结论摘要

| 资产层 | 原版形式 | CXO 形式 | 核对结果 | 是否随包分发 |
|---|---|---|---|---|
| 机身 fidelity 矩阵 | `.dxoCB` → `colorData.fidelityDaylight/Tungsten` | `*-fidelity.json` 同名同结构 | **53/53 全等，max｜diff｜ = 4.4e-11** | 是 |
| 机身曝光偏移 | `evbias2fidelity` | `exposureBiasEv` | 全等 | 是 |
| 白平衡锚点 | `whiteBalance.tempLow/tempHigh` | 同名字段 | 全等 | 是 |
| 白平衡网格 | `whiteBalance.tempTint`（10 温度 × 5 浓度 × 3 通道） | `CXOWBG01` 容器同样布局 | **max｜diff｜ = 4.4e-7**（float32 精度） | 是 |
| 机身编号 | `CameraBodyTables.dxoJ` → `BodyTypes` | `bodyId` | 编号体系一致（1001…23001） | 是 |
| 颗粒纹理 | `dop.gpa/grain_1005.png` 等 99 张 1000×1000 | `1005.rgbz` 等 99 个 | **逐字节相同**（raw RGB + zlib 重封） | 是 |
| 机身色调曲线 | `colorData.toneCurve`（32768 点） | **未提取** | — | — |
| 噪点/几何/饱和度 | `noiseData` / `sensorGeometry` / `saturationData` | **未提取** | — | — |
| DNG 参数 | `dngParams`（colorMatrix、whiteLevel、baselineExposure） | **未提取** | — | — |
| 镜头校正 | `.dxoLC` × 318 | **未提取** | 代码零引用 | — |
| MakerNote | `.dxoMN` × 196 | **未提取** | 代码零引用 | — |
| 胶片外观 | `UtilsDlldfpv8.dll` 内嵌 139 条 `<preset>`（无数值） | 自建 `raw-films/catalog.json` | 文案为原版中译，数值无对应 | 争议 |

一句话：**CXO 只搬了「机身标定 + 白平衡 + 颗粒纹理」三类，且都是逐值/逐字节级的搬运；胶片数值、噪点、镜头校正一概没碰。**

---

## 2. 原版容器：加密 → gzip → JSON

安装目录里的原始文件解压失败、无魔数、从第 0 字节起 8bit 熵即 7.95：

```
CameraBody/CB_CanonR5MkII.dxoCB    40992 bytes  head=3b e3 53 de   gunzip: Not a gzipped file
CameraBodyTables.dxoJ              14960 bytes  head=0e 74 4c d0   gunzip: Not a gzipped file
```

存档里的 594 个文件则全部 `kind = "gzip+json"`、`json_ok = true`。所以链路是：

```
加密( gzip( JSON ) )  --解密-->  gzip 流  --解压-->  JSON
```

`DxOFramework.dll` 里的 `DxO::Crypto::Decrypt`、`AES-128-CBC`、`failed to find the serial number for decryption purposes` 说明密钥与序列号绑定，即解密要求本机有有效授权。

复现：

```bash
python - <<'EOF'
import gzip, json
b = open(r"...\CameraModules\CameraBody\CB_PanasonicS1RII.dxoCB", "rb").read()
json.loads(gzip.decompress(b))     # 原始安装目录：抛 Not a gzipped file
EOF
```

---

## 3. 机身层：53 个机身、5 个字段、全等

`raw/cameras.json`（5 条手写）+ `batch-generated/cameras.json`（581 条）合计 **586 个 bodyId**；存档 77 个显式模块与之交集 **53 个**。逐机身核对 `fidelityDaylight`、`fidelityTungsten`、`exposureBiasEv`、`tempLow`、`tempHigh`：

```
核对 53 个，不一致 0
```

以 `s1rii` 为例（`CB_PanasonicS1RII.dxoCB` → `s1rii-fidelity.json`）：

| 字段 | DxO | CXO |
|---|---|---|
| `fidelityDaylight[0]` | 1.064880088215915, 0.042034840964998814, −0.10691492918091415 | 1.0648800882, 0.042034841, −0.1069149292 |
| `fidelityTungsten[0]` | 0.8313598757588567, 0.292088501680494, −0.12344837743935076 | 0.8313598758, 0.2920885017, −0.1234483774 |
| `evbias2fidelity` | 0.6 | `exposureBiasEv` 0.6 |
| `whiteBalance` | 3425 / 4600 | `tempLow` 3425 / `tempHigh` 4600 |
| `cameraIdentifiers.bodyId` | 5070 | `bodyId` 5070 |

差异只有 float64 → float32 的截断（4.4e-11），不是重新拟合。CXO 自己的 `source` 字段也写着 `CB_PanasonicS1RII.dxoCB.crypted-throws.decoded.json`。

**白平衡网格同理**：`s1rii-grid.golden`（`CXOWBG01`，`nt=10, ni=5, ns=150`）的温度轴 2000/2500/2850/4000/5200/6000/8000/10000/20000/50000、浓度轴 −200/−100/0/100/200，以及 150 个 scale 值，与 `whiteBalance.tempTint` 逐值一致（4.4e-7）。

---

## 4. 颗粒层：99 张，逐字节相同

存档 `dop.gpa` 有 99 张 `grain_XXXX.png`（1000×1000 RGB）与一张 `_contact_sheet.png`；CXO `grain/catalog-sources` 有 99 个 `XXXX.rgbz`。**编号集合完全相同**（1005…1796），无增无缺。

`1005.rgbz` 是 zlib 裸流，解压得 3,000,000 字节 = 1000×1000×3：

```
max diff 0   mean 0.0   identical: True
```

即：原版 PNG 解码成 raw RGB、重新 zlib 封装，像素一个都没动。

---

## 5. 那 581 个机身从哪来：引擎内嵌表 + native getter

77 个显式模块只覆盖 53 个，剩下 533 个的 `source` 写的是 `embedded_factory`。存档里的 `CameraBodyTables.dxoJ.json` 提供编号体系：

```
BodyTypes: 655 条（Canon1DMkII=1001 … SonyA6000=4048 …）
CXO 覆盖:  586 条
CXO 未覆盖: 74 条
```

`batch-generated/cameras.json` 的顶层 source 写得直白：

> Embedded camera factories and external calibration resources with source-bound native getter validation

关键词是 **native getter**——这解释了 `getterValidationRecordSha256` 这个字段：数值不是从 DLL 常量区抄的（我搜过 `DxOCorrectionEngine.dll`，A6000 的 9 个 float32 连续序列在其中**找不到**），而是调用引擎内部接口取出来的，并留下了一次校验记录。

所以完整方法分两条腿：

| 腿 | 覆盖 | 手段 |
|---|---|---|
| 显式模块 | 77 个新机型 | 解密 `.dxoCB` → 解压 → 读 JSON 字段 |
| 内嵌工厂表 | 其余 ~530 个老机型 | 调引擎 getter 逐 bodyId 取值，记录校验哈希 |

### 5.1 那 74 条缺口：按 CXO 的方式能补多少

存档里的模块给的是**完整数值**（矩阵、曝光、WB 网格），所以缺口的补法取决于两件事：有没有模块、有没有能匹配的 EXIF 型号串。

型号串的正确来源是 `CameraBodyTables.dxoJ` → **`MakerModelMap`**（1707 条 maker+model → bodyId），不是 `CameraBodyReadableNames`。可读名带 UI 后缀，比如 `iPhone 16 Pro / 16 Pro Max - Main Camera`，任何相机都不会把它写进 EXIF；而 MakerModelMap 存的是 `DC-S1RM2`、`Z5_2C`、`V-LUX (Typ 114)` 这种 LibRaw 归一化后的真串。手写条目 `s1rii` 用 `DC-S1RM2` 正是这个道理。

74 条拆开是：

| 类别 | 条数 | 处置 |
|---|---|---|
| 有模块 + 有唯一 EXIF 别名 | **15** | 已生成并写入，目录 581 → 596 |
| 有模块 + 无别名（Apple 超广/长焦/前摄） | 9 | 不可补：三个子摄与主摄共用同一个 `iPhone NN Pro` 型号串，`forModel(model, make)` 没有镜头维度，加了永远匹配不到 |
| 无模块（2001–2014 老机型，如 Canon 400D、Nikon D2H、Sony F828） | 47 | 只能走 native getter；别名齐全（47/49 有），缺的是数值 |
| 已由手写 catalog 覆盖 / 被排除 | 3 | `4083` A7IV、`5064` S9、`5070` S1RII 已在 `cameras.json`；`2027` RGBCustom 无别名 |

生成器 `tools/add-dxo-body-profiles.py`，默认只读审计，`--apply` 才写：

```bash
python tools/add-dxo-body-profiles.py            # 审计：列出可补/无别名/无模块
python tools/add-dxo-body-profiles.py --apply    # 写 fidelity + WB + 更新目录
```

自检用 S1RII 做闭环，因为 CXO 已经ship 了这台：

```
self-test WB: 680 bytes [10, 5, 150] vs s1rii-grid.golden 680 bytes -> identical
self-test fidelity: max |delta| = 4.97e-08 vs s1rii-fidelity.json
```

WB 网格**逐字节复现**，矩阵差在 float32 精度内。这说明生成的不是「近似」而是同一条拍平链路。

一处坑：WB 网格维度不是固定的。多数机身 10×5×150，但 OM System 是 9×5×135；`RawCameraProfiles.load()` 只要求 `2..128` 且 `ns == nt*ni*3`，所以 `whiteBalanceShape` 必须按机身实际值写，不能写死。

### 5.2 补完之后真正能用的只有 3 台

这一步必须说清楚，否则会误以为支持机型从 586 涨到了 601。

`raw_bridge.cpp` 的路由是 LibRaw 先解码，`filters == 0`（Linear DNG）直接抛 `Unsupported developed RAW format`；机型不认识时在 LibRaw 阶段就失败，profile 匹配根本轮不到。而 vendored LibRaw 是 **0.22.3**，相机表里没有这批 2025–2026 新机：

| 新增条目 | LibRaw 0.22.3 | 结论 |
|---|---|---|
| Leica C-Lux (11030) | 有 `C-Lux` | 可出图 |
| Leica V-Lux (Typ 114) (11029) | 有 `V-LUX (Typ 114)` | 可出图 |
| Leica V-Lux 5 (11031) | 有 `V-Lux 5` | 可出图 |
| Canon EOS R8 Mark II | 无（只有 `EOS R8`） | 解不了 |
| NIKON Z5_2C | 无 | 解不了 |
| DSC-RX10M5 | 无 | 解不了 |
| LEICA SL3-P | 无（只有 `SL3`） | 解不了 |
| PEN | 待验（OM 机身命名不统一） | 存疑 |
| iPhone 16/17/18 Pro 主摄 | ProRAW 是 Linear DNG | 被 `filters==0` 拒绝 |
| DJI FC7703 / OP-041 / FC9670 / FC9589 | 无 | 解不了 |

所以这 15 条的价值是**数据先就位**：LibRaw 升到支持这些机型的版本后，profile 立即生效，不需要再跑一次提取。瓶颈从来不在 CXO 的 catalog，而在解码器的相机表。

---

## 6. CXO 没用的资产（也是本次新增可用的部分）

### 6.1 `colorData.toneCurve`：32768 点机身曲线

这是本次最值得注意的一项。每个 `.dxoCB` 都带一条 32768 点曲线（值域 0…32767），S1RII 实测：

| x | y/32767 |
|---|---|
| 0.001 | 0.0049 |
| 0.01 | 0.049 |
| 0.05 | 0.312 |
| 0.10 | 0.492 |
| 0.50 | 0.904 |
| 0.90 | 0.993 |

中段 log-log 斜率 ≈ **0.38**，即一条强烈的暗部提升曲线。这正是 `docs/raw-dng-onboarding.md` §6 所说「容器缺的那层 vendor tone map」——CXO 用 `axial gamma` 手工近似的东西，原版这里是显式的。

对 53 个已覆盖机身，可以直接取真实曲线替代手调 gamma。**但域不一样**：这条曲线的 x 是 DxO 的线性工作域，我们 `originalCurve` 的 x 是编码域 0…1，不能直接套，需要先做域转导并逐像素验收。

### 6.2 其余未提取项

| 资产 | 数量/规模 | 用途 | CXO 引用数 |
|---|---|---|---|
| `noiseData`（noiseCurve、crosstalk） | 每机身一组 | 降噪 | 0 |
| `sensorGeometry`（cfaLayout、jpegCrop） | 每机身一组 | 裁剪与 CFA 布局 | 0 |
| `saturationData`（satMeasures） | 每机身一组 | 饱和裁切点 | 0 |
| `dngParams`（colorMatrix、whiteLevel、baselineExposure） | 每机身一组 | DNG 标签回写 | 0 |
| `.dxoLC` 镜头校正 | 318 | 畸变/暗角 | 0 |
| `.dxoMN` MakerNote | 196 | 厂商私有标签 | 0 |

---

## 7. 胶片层：存档里没有

存档 594 个文件的分布是 LensCalibration 318、MakerNote 196、CameraBody 77、三张表各 1，**没有任何胶片/preset 数据**。

胶片外观仍在 `UtilsDlldfpv8.dll` 内嵌的 139 条 `<preset>` 里，且只有多语标题与 base64 HTML 描述，没有数值。所以本次存档**没有新增滤镜可提取**，也无法用它核对 CXO 的 153 条胶片数值。

已确认的只有一件事：`app/src/main/assets/film-descriptions-zh.json` 的 97 条中文介绍是那 139 条描述的中译，字段一一对应。

---

## 8. 边界

- **技术上**：机身标定、白平衡网格、颗粒纹理这三类都是「解密 + 解字段/解像素」，不是算法逆向。真正花工夫的是 CXO 自己那个能对到 1 Q15 的 renderer。
- **分发上**：矩阵与白平衡属于数值事实，边界模糊；颗粒纹理是逐字节复制的图像数据，`fixed-147-color-rendering-base-scales.json` 属整表汇编；97 条中译文案涉及翻译权。这三块是公开发布时最先要换掉的。
- **本次不做的事**：不把 `toneCurve` 直接塞进 `originalCurve`。域不同，硬套会让已调准的机器变暗。要用就先在 53 个机身里挑一台做域转导 + 逐像素验收。

---

## 9. 复现清单

```bash
# 1. 解密后的明文是 gzip
python -c "import gzip,json;json.loads(gzip.decompress(open(r'...\CB_CanonR5MkII.dxoCB','rb').read()))"

# 2. 机身 53/53 逐值核对
python - <<'PY'
import json,glob
# 见本文 §3 脚本：比对 fidelityDaylight/Tungsten/evbias2fidelity/tempLow/tempHigh
PY

# 3. 颗粒逐字节
python - <<'PY'
import zlib,numpy as np
from PIL import Image
a=np.frombuffer(zlib.decompress(open('.../1005.rgbz','rb').read()),np.uint8).reshape(1000,1000,3)
b=np.asarray(Image.open('.../grain_1005.png').convert('RGB'))
print(np.array_equal(a,b))
PY
```
