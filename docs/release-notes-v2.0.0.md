# CXO FilmPack MOD 2.0.0 Release Note（对比上游 v1.2.0）

- **上游项目**：[Macchen666816/CXO-FilmPack](https://github.com/Macchen666816/CXO-FilmPack) · 基线版本 **v1.2.0**（tag `v1.2.0`，commit `6df510c`）
- **MOD 项目**：[NetFire2026/CXO-FilmPack-MOD](https://github.com/NetFire2026/CXO-FilmPack-MOD) · 版本 **2.0.0**（`versionCode 41`）
- **包名与签名**：MOD 正式版包名 `dev.cxo.filmpack.mod`（上游为 `dev.cxo.filmpack.app`），签名 `CN=NetFire`。两者可在同一台手机**并存安装**，但包名不同、签名不同，**不能互相覆盖安装**，图库与配方数据各自独立。
- **许可**：沿用项目非商业使用许可（LICENSE）；新增 `THIRD_PARTY_NOTICES/` 汇总模型、ONNX Runtime、ncnn、QNN 等第三方许可声明。模型权重不提交进 Git 仓库。

> **说明**：上游 v1.2.0 本身已具备景深虚化、人像精修、构图/透视、AI 降噪（DRUNet / NAFNet）、AI 超分（`sr_x2_512`）、水印、接触印样、9 个内置 ONNX 模型等能力，MOD 2.0.0 完整保留并对齐这些功能。下文只列**相对上游 v1.2.0 的修改、增强与差异**，不把上游已有功能重复列为新增。

---

## 一、核心亮点（TL;DR）

1. **AI 降噪从「纯 CPU 慢跑」进入「NPU / GPU 加速」时代**（同机实测多核倍率见第三节）：
   - 上游仅支持 ONNX Runtime CPU（固定 4 线程、单会话串行瓦片），同一张 24MP `01-A6000.ARW` 实测：精细预览降噪 **1074s（17m54s）**、全尺寸降噪导出 **1119.1s**、超分导出 **3070.2s**、降噪+超分导出 **4058.6s（约 67.6 分钟）**。
   - MOD 在同机同图同参、QNN HTP FP16 后端实测：精细预览 **1.9s（约 565 倍提速）**、全尺寸降噪导出 **33s（33.9 倍）**、超分导出 **16.3s（约 188 倍）**、降噪+超分导出 **41.6s（约 97.6 倍）**。
   - MOD 构建三级加速栈：**QNN HTP FP16（高通 NPU 预编译 Context）→ ncnn Vulkan GPU（覆盖联发科天玑、高通 Adreno 等）→ ORT CPU 回退**，并把重模型 CPU 线程上限提至最多 8 线程、支持 `xnnpack` 等执行配置切换。
2. **预览不再为看不到的像素做全分辨率降噪**：上游开启降噪后，精细预览直接在整块传感器全分辨率（如 24MP、126 块瓦片）上推理，且**不回调进度**（进度条不动）；MOD 精细预览与限尺寸导出改为在**目标网格**上降噪（预览约 1MP、仅约 6 块瓦片），进度条按瓦片估算与时间权重平滑推进。
3. **AI 超分换用 PurePhoto-SPAN 4× + 目标感知输入缩放**：上游用 `sr_x2_512`（2×）在 ORT CPU 上把 24MP 全图先放大到 96MP 再缩回 50MP 上限；MOD 换用 1.64MB 的 **PurePhoto-SPAN 4×** 模型（QNN NPU / ncnn Vulkan），并先把送入模型的输入缩到约 3.1MP（约 20 块瓦片）再输出 50MP。
4. **RAW 解码与首屏缩略图架构升级**：上游相机 RAW（包括 240×360 网格缩略图）只走 LibRaw `dcraw_process`（强制 `user_qual=3`、768MB 内存上限、60MP 像素上限）；MOD 改为 **FlashRaw 优先（原生支持 RAF / X-Trans 去马赛克与富士机身库）+ LibRaw OpenMP 兜底（2048MB 内存上限、尺寸感知准入）**，加入 **`:rawsandbox` 独立解码沙箱进程**，并让网格缩略图优先提取相机内嵌 JPEG（15 张首屏缩略图 **23.82s → 0.94s**，批量导出 15 张 **60.87s → 30.49s**）。
5. **独立前台导出服务**：上游导出跑在 Activity 工作线程上，离开编辑页/退后台容易中断；MOD 迁移到 `ForegroundExportService`（FIFO 排队、后台继续导出、系统通知进度与取消、部分唤醒锁防休眠、后台时自动降低导出线程优先级让前台编辑更流畅）。
6. **包体与按需分发**：上游单 APK **777.6 MiB**（4 个 ABI + 9 个 ONNX 共 430.8 MiB 全量内置）；MOD 改为**仅 `arm64-v8a`** 的轻量基础 APK（**452.3 MiB**）+ 按 HTP 代际拆分的 DRUNet QNN 离线包（V73+V75、V79+V81）与 NAFNet 离线包，在「AI 模型管理」按需导入/删除。

---

## 二、详细修改与改进清单

### 1. AI 降噪（DRUNet / NAFNet）

| 维度 | 上游 v1.2.0 | MOD 2.0.0 |
|---|---|---|
| 推理后端 | 仅 ONNX Runtime CPU | **QNN HTP FP16**（内置或外置可信包）→ **ncnn Vulkan**（DRUNet fp16、NAFNet fp32）→ **ORT CPU**（含 `xnnpack` 等 Provider 选项） |
| CPU 线程数 | 写死 `setIntraOpNumThreads(4)` | `OrtProviders` 对重模型（`drunet_rgb_512`、`nafnet_rgb_512`、`sr_x2_512`、`purephoto_span_x4`）支持最高 **8 线程** |
| 瓦片网格 | 512×512、stride 448、overlap 64、起始偏移 -32（6000×4000 共 **126 块**） | 512×512、默认 stride 480、overlap 32、起始偏移 -32（同尺寸 **117 块，减少 7.1%**；可用 `debug.cxo.denoise.stride` / `debug.cxo.denoise.offset` 调参回 A/B） |
| 精细预览 / 限尺寸导出 | 无视目标尺寸，始终在 `raw.width × raw.height` 全传感器分辨率上跑完 126 块再缩放 | **目标网格降噪（Scaled-grid denoise）**：精细预览只在目标传感器网格（约 1280px、~6 块瓦片）上降噪；限尺寸导出（设定导出长边）也只在导出目标网格降噪；全尺寸导出仍保留完整传感器网格 |
| 进度反馈 | 预览降噪不传 `progress` 回调，进度条全程停住、跑完才跳变 | 接入 `denoiseProgress` 与 `onDenoiseTiles` 瓦片数估算，配合 `ExportProgressBalance` 按权重与时间平滑推进；批量导出弹窗显示当前张缩略图 |
| 模型会话管理 | 每次任务新建 `OrtSession`，结束关闭；无跨任务复用保护 | `ModelSessionCache` 引用计数租约（`ModelLease`）：预览与导出共享会话， retire 后等最后一个租约释放才 close；缓存 key 包含 ONNX 与 ncnn `.param/.bin` 时间戳签名 |
| 前后处理开销 | Kotlin 逐像素 `ln1p`/`expm1`、Kotlin 行累加/混合 | `DenoiseLut` 查表加速对数域编解码；新增 `libcxo_depthkernels.so`（`depth_kernels.cpp`）原生执行 encode / accumulate / 混合，与 Kotlin 参考逐位一致、异常自动回退 |

> **为什么上游「预览等完、导出还要再等一遍」**：上游 `DenoiseEngine.apply` 的 `cacheDir` 只用于申请 mmap 临时输出帧，**不缓存降噪结果**；每次任务都新建 `OrtSession`、跑完全部瓦片后关闭。开启降噪后执行导出会在全传感器分辨率上**从零重算一遍**（MOD 全尺寸导出同样会重新推理，但走 QNN NPU 与复用会话，把这段重算压到几十秒；MOD 精细预览本身只在目标网格上跑约 6 块瓦片，无需先等一遍全尺寸）。若同时勾选 AI 超分（仅导出阶段生效），上游还会在降噪之后再串行跑一遍 `sr_x2_512` CPU 超分，两段耗时直接叠加。

**QNN NPU 多代际支持（自建 `cxo_qnnbridge` 原生桥）**
- 通过自定义 linker namespace（`qnn_htp_ns`）隔离加载 QNN HTP 运行库（Stub/Skel/System/Htp），避免与 App 其他原生库符号冲突；预载 `/vendor/lib64/libcdsprpc.so`，配置独立的 `ADSP_LIBRARY_PATH`。
- 按手机 SoC 自动映射 HTP 代际（来源：QAIRT 2.53.40 `htp_v2.json`）：
  - **V73**：`SM8550`（骁龙 8 Gen 2）、`SM8635`（8s Gen 3）、`SM8735`（8s Gen 4）、`SM7675`（7+ Gen 3）、`SM7750`、`SM7550` 等。
  - **V75**：`SM8650`（骁龙 8 Gen 3）。
  - **V79**：`SM8750`（骁龙 8 Elite / 8 至尊版）。
  - **V81**：`SM8850` / `SM8850L`（骁龙 8 Elite Gen 5 / 第五代骁龙 8 至尊版）、`SM7950`。
- 离线 Context 采用 `qairt-converter` + `qnn-context-binary-generator` 在主机端为每个代际单独生成自包含 FP16 Context（关闭跨 SoC 共享权重），生成后逐个校验元数据 `dspArch` / `socModel`（73/43、75/57、79/69、81/87）。
- **严格防错配与回退**：外部导入的 QNN 包只有在 `manifest.json` 声明覆盖本机 HTP 代际时才启用 QNN；否则记录 `ext_arch_mismatch` 并干净回退到 ncnn Vulkan 或 ORT CPU，绝不会跨代强跑导致崩溃或错误结果。

**外部导入 QNN 包的安全与一致性机制**
- `ModelStore` 对 zip 内 `qnn/` 目录做白名单校验（仅允许指定名称的 `.so`、对应代际 `.qnnctx` 和 `manifest.json`），检查 ELF 头、文件尺寸与 Zip-Slip 路径，单包解压总量受 512MB 上限约束；全部通过后再原子提交到 `Models/drunet_rgb_512_qnn/`。
- **防权重错配**：QNN Context 内嵌模型权重。因此用户改导普通 DRUNet zip / 单个 `.onnx` 或删除 DRUNet 模型时，会同步清理旧 QNN 目录，杜绝旧 Context 权重盖过新模型的隐性问题。

**NAFNet 画质与安全修复**
- 根因核实：NAFNet 在 tile 平均 log 亮度电平 `< ~0.07`（极暗区域）时，模型自身 `LayerNorm(eps=1e-6)` 在纯 PyTorch fp32 下也会数值发散并产生 8px/16px 周期格点；ncnn Vulkan fp16 会把该误差放大约 12 倍，造成预览花屏、导出全白（上游未做任何防护）。
- MOD 修复链：NAFNet 在 ncnn 上强制 **fp32 Vulkan**；对数域解码 LUT 输出钳位到 `[0, 1]`；提供可选 `safetyGate` 安全门（不可信瓦片自动改用 DRUNet 重算，仍不可信则保留源像素，并对暗部 `shadowGain` 做平滑淡出以消除织纹）。
- 默认降噪模型保持 **DRUNet**；`safetyGate` 默认关闭（避免正常区域触发重算拖慢速度），导入老旧 NAFNet 出现异常时可手动开启。

### 2. AI 超分辨率

| 维度 | 上游 v1.2.0 | MOD 2.0.0 |
|---|---|---|
| 模型 | `sr_x2_512`（Real-ESRGAN 2×，63.97 MiB ONNX） | **PurePhoto-SPAN 4×**（`purephoto_span_x4`，仅 **1.64 MiB** ONNX），16-bit 线性亮度细节传递 |
| 推理后端 | 仅 ORT CPU（4 线程） | QNN HTP FP16（APK 默认内置 V79 超分 Context）→ ncnn Vulkan → ORT CPU |
| 50MP 上限处理（以 24MP 输入为例） | 把完整 24MP 跑 2× 得到 **96MP 中间图**，再重采样压缩到约 50MP，计算浪费大 | **目标感知（Target-aware，默认开）**：4× 模型输出是输入像素数的 16 倍，因此先把送入模型的输入缩到 `output/4`（如 `1443×2165` ≈ 3.1MP），只需约 **20 块**瓦片而非 117 块；最终输出仍收敛到 50MP（`5772×8660`），Lanczos-3 细节基底始终取自原图 |
| 前后处理性能 | Kotlin 逐像素 SPAN 准备、亮度转换、Lanczos 与合成；每个 padded tile 重复做最多 4 次 sRGB→线性→L16 转换 | 每个 tile 的 L16 转换只做一次并复用缓存；`libcxo_depthkernels.so` 原生 SPAN prep / luma / blit；Lanczos 双 pass 与 SPAN blend 按行 4 线程并行 |
| 界面文案 | 「超分细节保留」等 | 改为「亮度细节强度」；超分摘要显示原图真实尺寸 |

- 可用 `setprop debug.cxo.sr.target_aware 0` 做旧路径 A/B 对比（默认 `1`）。
- 注意：本版基础 APK 默认 `-PcxoQnnArches=79`，即**内置的超分 QNN Context 仅对应 V79（骁龙 8 Elite）**；其他代际手机跑超分时会自动跳过 QNN、走 ncnn Vulkan 或 ORT，不会报错或闪退。

### 3. RAW 解码、预览与格式支持

**解码器路径与速度**
- **上游 1.2.0**：`decodeCamera` 固定走 LibRaw `open_file → unpack → dcraw_process`（`user_qual=3` AHD 去马赛克，`max_raw_memory_mb=768`，硬编码 `60MP` 像素上限）。富士 RAF（X-Trans 阵列）在该路径下实测单张 `dcraw_process` 耗时高达 **4.1–5.3 秒**。
- **MOD 2.0.0**：默认 `flashRawPreferred()` **优先走 FlashRaw 解码器**（FlashRaw 同步到 0.7.2 分支代码，原生支持 RAF / X-Trans 去马赛克滤波表与 430+ 条富士机身配置），失败或超准入时自动回退 LibRaw；LibRaw 路径静态链接 **OpenMP**（默认线程数对齐核心数）、64 位内存上限提升至 **`kLibRawMaxMemoryMb = 2048`**，并支持**尺寸感知准入**（按像素估算内存而非一刀切拒绝 200MP 级中画幅）。

**`:rawsandbox` 解码进程隔离沙箱（上游无此架构）**
- 原生解码移到独立 `:rawsandbox` 进程：native 崩溃（SIGSEGV 等）不再杀死主应用；服务崩溃自动重绑并重试一次；取消请求经 Binder 传播到解码进程。
- 同 UID 路径直传（`decodePath` 等接口）免去整文件复制输入/输出，单张解码省约 **240–550ms**；内嵌 JPEG 缩略图提取也纳入沙箱并使用独立许可（不被全量解码阻塞），不可用时自动回退进程内。
- 并发许可按设备内存档位限制为 1/2/3；取消合并为单线程 25ms 泵，bind 失败有 10s 冷却与 120s 总超时保护。

**全链路 C++ / NEON 内核下沉（相对上游 1.2.0 新增的 native 内核）**
- `cxo_post`：后处理调色（曝光/对比/色温等）四面体求值下沉 C++（相比 Kotlin `rawPrepMs` 提速 3.9–6.7 倍量级）。
- `cxo_grain` / `cxo_rawrgb`：颗粒内核与 RAW 胶片 RGB 内核 NEON 化；颗粒方向变换去掉逐像素 switch。
- 输出 CMM 与打包融合 `renderArgb`（33³ LCMS 四面体 + 8-bit ARGB 打包单内核），预览按 32 行 band 打包；导出 ARGB 打包移入各 worker（`packInWorkers`）。
- Lanczos 缩放重采样下沉 C++/NEON，缩放均值与透明像素混白改在**线性光域**计算（修复 sRGB 域平均导致的半透明边缘偏暗）。

**DNG、GPR 与 HEIC**
- **单色 DNG 全尺寸支持（上游 1.2.0 无）**：支持徕卡 Q3 43M 等 `colors == 1`、无 CFA 的单色 DNG，按真实像素解出完整 60.5MP 黑白画面（不再退到 1.7MP 内嵌 JPEG），强制中性白平衡、显示徽章「黑白 DNG · 无相机标定」。
- **有损 DNG 全形态支持（上游 1.2.0 无）**：支持 Compression=34892（有损 JPEG、8bit LinearRaw）与 52546（JPEG XL）DNG，补齐 `HueSatMap` / `LookTable` 并按 DNG SDK 渲染顺序执行；DNG SDK 采用多线程宿主 `CxoThreadedHost`（最多 8 线程，60MP 16bit JXL DNG 解码由 ~5.5s 降到 ~2.2s）。Indigo 门禁前置（Adobe DNG SDK 校验后再走 LibRaw）并移除全解码 fallback，修复 Sony ARW 误入 Indigo 路径导致闪退的问题。
- **GPR（GoPro RAW）**：加入 RAW 扩展表，经 FlashRaw 解码（暂无 GoPro 机身标定，走嵌入预览渲染；旧库 GPR 记录需重导）。
- **HEIC 直解（上游落盘中转 JPEG）**：上游通过 `heifStore.normalize()` 把 HEIC 转成缓存目录里的全尺寸中转 JPEG 再解码；MOD 改为 `decodeTarget` / `decodeLevel` / `openRows` 平台直解，省去落盘全尺寸 q100 中转，直接从源 HEIC 读取 Make/Model/拍摄时间/GPS 元数据，并支持 1:1 细节瓦片。

**网格首屏缩略图独立快取管线（上游无 `LIB_THUMB` 路径）**
- **上游 1.2.0**：图库网格的 240×360 缩略图直接走完整 LibRaw 显影管线（`RAW_PREVIEW output=240x360`），每张都要跑全分辨率去马赛克，15 张冷导入实测 **23.82s**（其中两张 RAF 各卡约 4.5–4.6s）。
- **MOD 2.0.0**：新增独立缩略图管线（`PhotoLibraryStore.loadOrBuildThumbnail`）：磁盘缓存优先 → 非 RAW 采样解码 → **提取 RAW 内嵌 JPEG 预览（`decodeRawEmbeddedPreview`，按 LibRaw `flip` 校正竖拍方向）**，单张约 **30–127ms**，仅在没有内嵌 JPEG 时才回退完整显影；构建后落盘为 q85 JPEG 缓存（RAW 刻意跳过 MediaProvider 缩略图，避免丢失 DNG EXIF 方向导致竖拍歪倒）。

- **降噪开关与模型状态一致性加固（19:20 真机验证）**：未导入所选降噪模型时点「AI 降噪」开关（或点击模型芯片），立即 Toast 提示未安装并将开关回弹保持关闭状态（`enabled=false`，不触发无效推理）；`refreshAiUi` 兜底修正旧存档中 `enabled=true` 但模型已删除/缺失的状态。同时修复 `LiquidToggle` 内部 `fraction` 乐观置位与外部同步回滚在同一帧内被 `snapshotFlow` 去重吞掉导致开关视觉卡在开启态的问题。模型导入 / 链接下载 / 删除回调统一清空内存 `previewBaseCache` 与 `diskPreviews` 并作废在途预览屏障，避免缺模型时跳过的未降噪结果被缓存在 `denoise.enabled=true` 键下、导致导入后再开开关不重算的问题。

**缓存与批量流水线**
- RAW 内存缓存改为纯字节预算：相机池与 ProRAW 池各 800MiB 预算、最少保底 2 张（解决 60MP 与 105MP 来回切换互相淘汰重解的问题）；ProRAW 滑走再滑回命中 keyed slots 缓存不再全帧重解。
- 新增统一落盘预览缓存预算 `PreviewCacheBudget`（三类缓存共用一个默认 **1 GiB** 预算，超过后保留 75% 低水位按组 LRU 淘汰；设为 `0` 可关闭并清空），设置弹窗提供可视化选项。
- 批量导出每张照片只完整解码一次：当前张 JPEG 编码/写 EXIF 时深度为 1 预取下一张，颗粒几何只做 metadata-only 探针（不再为颗粒预览多解一次全图）；源文件暂存缓冲 64KB → 512KB 并去掉临时副本 `fsync`；`readRows` 改 `ShortBuffer` 批量读取、JNI critical 零拷贝。

### 4. 导出服务、写盘、交互与隐私

- **独立前台导出服务 `ForegroundExportService`**：导出任务与 Activity 解耦，FIFO 队列串行/调度执行；通知按剩余张数聚合更新（250ms 节流），支持通知栏取消；用户退到后台时继续持有 `PARTIAL_WAKE_LOCK` 并降低 worker 优先级，前台继续编辑不被卡顿。批量导出弹窗展示当前处理张的缩略图。
- **导出写盘与色彩管理**：JPEG 导出补写 **sRGB ICC（APP2）**；`ExportExif` 单趟写入元数据（每张 JPEG 少一次全文件复制，TIFF 直接跳过 EXIF 拷贝）；EXIF 阶段支持中途取消；写回 EXIF 半途失败自动删除残留输出，不留下「假成功」的半截照片；JPEG 编码改生产者-消费者流水线隐藏编码耗时；编码/预取线程 `join` 加 15s 上限，防止异常 fd 永久卡在「正在取消…」。
- **浏览与 1:1 细节**：修复 1:1 放大矩阵拼接顺序错误导致的细节错位/重影；细节瓦片自带尺寸校验、去抖 140→90ms、平移余量 28%，覆盖可见区时复用瓦片；修复打不开的照片卡死横滑手势；全屏放大状态横扫可直接切换上一张/下一张；人像祛瑕覆盖层把缩放/双击手势交还预览控件。
- **隐私与加固**：诊断日志对 URI/文件路径/异常消息脱敏（`DiagSanitizer`），GPS 只记录 `present/absent`；Release 默认只打 logcat 不落盘 `diag.log`（可在设置中开启）；正式版 `stable` 开启 **R8 minify + resource shrink**。

### 5. 打包体积与离线模型分发方案

| 项目 | 上游 v1.2.0 官方 APK | MOD 2.0.0 基础正式版 APK |
|---|---:|---:|
| 文件体积 | **777.6 MiB**（815.4 MB） | **452.3 MiB**（474.2 MB） |
| 支持 ABI | `arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64` | **仅 `arm64-v8a`** |
| 内置 AI 模型 | 全部 9 个 ONNX（解压共 **430.8 MiB**）：DRUNet(124.5M) + NAFNet(111.7M) + `sr_x2_512`(64.0M) + 6 个景深/人像模型 | 6 个景深/人像模型 + **PurePhoto-SPAN 4×**(1.64M) + V79 超分 QNN Context/Runtime（共约 160 MiB 解压）；**不内置 DRUNet / NAFNet** |
| 降噪模型获取 | 开箱即用（但仅 CPU 慢速跑） | 打开一张图 → 切到底部「AI」→「外置 AI 模型管理」（或直接点导入提示）导入对应离线 zip |

**三件套离线包（本次交付）**

| 离线包文件 | 压缩体积 | 解压总量 | 适用机型 / 内容 |
|---|---:|---:|---|
| `drunet_rgb_512_qnn_v73_v75.zip` | 320.3 MB（305.5 MiB） | 372.6 MB（355.4 MiB） | 骁龙 **8 Gen 2 / 8s Gen 3 / 8s Gen 4 / 7+ Gen 3**（V73）与 **8 Gen 3**（V75）。含 `drunet_rgb_512.onnx`、`.ncnn.param/.bin`（可回退 ncnn/ORT）+ V73/V75 两套 Stub/Skel + 公共 `libQnnHtp.so`/`libQnnSystem.so` + 两份对应代际 Context + manifest |
| `drunet_rgb_512_qnn_v79_v81.zip` | 320.9 MB（306.1 MiB） | 374.4 MB（357.1 MiB） | 骁龙 **8 Elite / 8 至尊版**（V79）与 **8 Elite Gen 5 / 第五代骁龙 8 至尊版**（V81）。内容结构同上（V79/V81 两套） |
| `nafnet_rgb_512.zip` | 162.4 MB（154.9 MiB） | 175.8 MB（167.7 MiB） | 通用 NAFNet 离线模型（含 `onnx` 与 `ncnn.param/bin`，不含 QNN Context，走 ncnn / ORT） |

- 导入过程走真实 UI（SAF 文件选择器），带进度横幅与「已导入 · 体积」状态显示；支持覆盖导入、一键删除（连带清理 QNN 目录）。非高通或代际不符的手机导入 QNN zip 后仍可正常使用其中的 `onnx` / `ncnn` 模型（自动走 ncnn Vulkan 或 ORT）。
- 若希望出「开箱即带 DRUNet（ncnn/ORT 加速）、免导入」的变体包，构建时加 `-PcxoBundleDenoise=drunet` 即可（本版正式发版选择 `none` 以保持基础包精简）。

---

## 三、真机性能对比测试（同一台设备 A/B）

- **测试设备**：小米 24122RKC7C（骁龙 8 Elite / SM8750，HTP V79），HyperOS，电量充足、机身初始温度约 30.7°C（电池 29°C）。
- **被测版本**：
  - 上游官方 **v1.2.0**（`dev.cxo.filmpack.app`，versionCode 36，安装包 SHA-256 与参考 APK 完全一致）
  - MOD **2.0.0** 基础正式版 + 导入 `drunet_rgb_512_qnn_v79_v81.zip`（`dev.cxo.filmpack.mod`，versionCode 41，正式签名，R8 开启）
- **计时方式**：`adb` 全量 logcat（`CXOPerf` / `CXOPERF` / `CXOExport` / `CXODENOISE` / `CXOSR` / `CXOQNN` 等标签）精确到毫秒 + 前台 Activity 切换轮询 + **1 秒级 CPU 负载采样** + 导出完成弹窗截图与 UI 读数交叉核对。AI 项测试全程保持单一被测 App 前台亮屏，无其他重负载抢占 CPU。
- **测试图**：15 张混合格式 RAW（ARW / DNG / NEF / RAF / CR3 / RW2 及 48MP Apple ProRAW 等）；AI 单项与组合导出统一为同一张索尼 `01-A6000.ARW`（DRUNet RGB 512，亮度 35% / 色彩 85%）。

### 1. 上游 v1.2.0 实测结果（2026-12-29 实测）

测试图：AI 项统一为同一张索尼 `01-A6000.ARW`（DRUNet RGB 512，亮度 35% / 色彩 85%）。

| 测试项 | 用户读数 / 体感 | 日志精确核对 | 备注 |
|---|---|---|---|
| 导入 15 张 → 首屏全部显示完成 | 20 多秒 | **23.82s**（18:16:55.425 选图返回 → 18:17:19.249 第 15 张缩略图完成） | 第 1 张缩略图 0.93s 即出 |
| 批量导出 15 张（KodakPortra400，`workers=4`） | **60.9 秒**（UI 显示） | **60.87s**（18:17:34.635 首张引擎开始 → 18:18:35.503 末张完成），逐张引擎 `totalMs` 均值 4.05s | 普通 ARW 单张约 2.7–4.0s；ProRAW 48MP 一张 5.29s；两张 `6240×4155` RAF 最慢（7.38s / 7.55s，其中 LibRaw `developUs` 高达 5.19s / 5.33s） |
| 普通相机 RAW 精细预览 | 约 2–3 秒 | 冷解码 `nativeMs` 约 624–1342ms；解码到胶片预览完成约 **1.0–1.6s** | 含大图载入与首次交互渲染的体感约 2–3s |
| RAF（X-Trans）精细预览 | 比较久 | 冷解码 `nativeMs` **4234 / 4311ms**，到胶片预览完成约 **4.6–4.7s** | 瓶颈在 LibRaw `user_qual=3` 去马赛克 |
| 回看恢复预览（缓存命中） | 约 1–2 秒 | `cacheHit=true elapsedMs=0`，单帧胶片渲染 ~0.26s | 体感时间主要来自界面与布局恢复 |
| AI 降噪 · 精细预览（`01-A6000.ARW`） | **1074 秒**（17 分 54 秒） | 开始 **18:20:49.34** → 18:38:43.34 满 1074s；1s CPU 采样在 **18:38:44.95** 跌至 1.59 核、随后归零 | 全程 CPU ~390%（吃满 4 核）；全传感器 **126 块瓦片**推理；进度条无真实进度回调 |
| AI 降噪 · 单张导出（同图，仅降噪） | **1119.1 秒**（18 分 39.1 秒） | 2026-12-28 14:09:47 截图核实「用时 1119.1 秒」，失败 0 | 导出**不复用**预览降噪结果，从零重算全尺寸瓦片 |
| AI 超分 · 单张导出（同图，仅超分） | **3070.2 秒**（51 分 10.2 秒） | 2026-12-28 15:02:40 截图核实「用时 3070.2 秒」，失败 0 | `sr_x2_512` ORT CPU 4 线程，24MP 放大 96MP 再缩到 **5778×8650**（约 50MP） |
| AI 降噪 + 超分 · 单张导出（同图） | **4058.6 秒**（1 小时 7 分 38.6 秒） | 2026-12-28 16:42:35 截图核实：「失败 0 · 用时 4058.6 秒」，提示「AI 超分输出已按 50MP 上限等比约束至 5778×8650」 | 降噪与超分在导出阶段串行执行；合并导出比两次单独之和（4189.3s）少 130.7s |

### 2. MOD 2.0.0 实测结果与倍率对比

> MOD 阶段于 2026-12-29 18:44–18:55 实测。AI 项均已核实后端为 **QNN HTP FP16**（`libQnnHtpV79Skel` 成功加载，`DENOISE_BACKEND ... backend=qnn_htp_fp16`、`SR_BACKEND model=purephoto_span_x4 backend=qnn_htp_fp16`，`fallback=0` 零 CPU 回退）。

| 测试项 | 上游 v1.2.0 | MOD 2.0.0 | 加速倍率 / 变化 |
|---|---:|---:|---:|
| 导入 15 张 → 首屏网格缩略图全部显示 | **23.82s**（逐张 LibRaw 全尺寸显影生成 240×360） | **0.94s**（18:45:16.459 → 18:45:17.397；15/15 全新提取相机内嵌 JPEG 并落盘，非缓存命中） | **25.4×** |
| 批量导出 15 张（KodakPortra400，不开 AI） | **60.87s**（UI 60.9s，`workers=4`） | **30.49s**（UI **30.5s**，18:46:16.845 → 18:46:47.333，`ForegroundExportService` 执行，`workers=8`） | **2.00×**（快 49.9%，省 30.38s） |
| ↳ 逐张引擎 `totalMs` 均值 | 4.05s | **1.82s** | **2.23×** |
| ↳ 最慢两张 RAF 单张导出 | 7.38s / 7.55s | **2.14s / 1.68s** | **约 3.7×** |
| 普通 RAW 冷解码到 1280px 胶片预览完成 | 1.0–1.6s（用户体感 2–3s） | **0.85–1.20s**（6000×4000 约 0.85–1.03s，`nativeMs` 696–1036ms） | 引擎段快约 1.3–1.6× |
| RAF 冷解码到 1280px 胶片预览完成 | **4.63–4.69s**（`nativeMs` 4234 / 4311ms，体感明显久） | **1.51–1.53s**（`nativeMs` 1392 / 1377ms，FlashRaw 去马赛克） | **约 3.1×** |
| 回看恢复预览 | 体感约 1–2s（渲染本身 ~0.26s） | `previewCache=hit` 直接出图，单帧渲染/读取为毫秒级（同图滑回无需重解） | 同图回看显著更跟手 |
| **AI 降噪 · 精细预览**（`01-A6000.ARW`） | **1074s**（17 分 54 秒） | **1.9s**（目标网格 1280×853、**6 块瓦片**；纯推理 1290ms + 首次 QNN Context 141ms） | **约 565×**（快 99.82%） |
| **AI 降噪 · 单张全尺寸导出**（同图同强度） | **1119.1s**（18 分 39.1 秒） | **33s**（全尺寸 6000×4000、**117 块瓦片**，纯推理 25.26s，会话缓存 `modelLoad=0ms`，`super_res=0ms`） | **33.9×**（省 1086.1s） |
| **AI 超分 · 单张导出**（同图，仅超分） | **3070.2s**（51 分 10.2 秒） | **16.3s**（PurePhoto-SPAN 4× QNN；输入缩至 `1443×2165` 仅 **20 块瓦片**，NPU 纯推理 **4.29s**） | **约 188×**（省 3053.9s） |
| **AI 降噪 + 超分 · 单张导出**（同图全开） | **4058.6s**（**1 小时 7 分 38.6 秒**） | **41.6s**（降噪 117 块 + 超分 20 块，复用热会话与热内核） | **约 97.6×**（省 4017.0 秒 ≈ 66.9 分钟） |

**测试结论与技术解读**

1. **全分辨率 AI 从「小时级不可用地步」进入「一分钟内日常可用」**：上游 `01-A6000.ARW` 开降噪预览要等近 18 分钟，导出组合 AI 要等 **67.6 分钟**；MOD 精细预览 **1.9 秒**出图，全尺寸降噪+超分导出仅 **41.6 秒**。
2. **超分的两个「狠优化」叠加（188 倍提速分解）**：
   - 上游 `sr_x2_512` 在 ORT CPU 上对完整 24MP 跑 2× 放大到 ~96MP 再缩回 50MP；MOD 换用仅 1.64MiB 的 PurePhoto-SPAN 4× 在 QNN NPU 上跑，并开启目标感知先把输入缩到 `1443×2165`（3.12MP、20 块瓦片），**NPU 纯推理只需 4.29 秒**（`SR_TIMING infer=4289ms`）。
   - 首次超分导出中，`lanczos` 高倍插值合成耗时 4.54s（二次热运行降到 1.04s），因此第一次 `super_res` 总段为 10.35s，第二次降到 **7.74s**。这也是 MOD 降噪+超分组合导出（41.6s）比两次单独冷跑之和（33 + 16.3 = 49.3s）还快 7.7 秒的原因——复用了会话缓存与热内核。
3. **50MP 输出上限同口径**：上游超分输出 `5778×8650`（49,973,450 px），MOD 目标感知输出 `5772×8660`（49,973,520 px，恰为 `1443×2165` 输入的精确 4 倍）。两者均约 50MP，总像素仅差 **70 个**（0.00014%），仅宽高比取整方式略有差异，不影响耗时对比的公平性。
4. **非 AI 日常链路同样明显更快**：首屏网格缩略图快 **25.4 倍**（内嵌 JPEG 快取路径避免逐张全尺寸 LibRaw 显影），RAF 预览快 **3.1 倍**（FlashRaw 原生 X-Trans 去马赛克 + 沙箱直传），常规 15 张批量导出快 **1 倍**（30.49s vs 60.87s，8 线程 + C++/NEON 胶片与打包内核 + 前台服务流水线）。

---

## 四、已知限制与注意事项

1. **包名与数据隔离**：MOD（`dev.cxo.filmpack.mod`）与官方版（`dev.cxo.filmpack.app`）并存但互不共享图库索引、配方和模型文件。首次使用 MOD 需要重新导入照片；降噪模型需按上述方式导入 zip（或在构建时选择 `-PcxoBundleDenoise=drunet`）。
2. **QNN 代际强绑定**：DRUNet 的 NPU 加速要求导入 zip 覆盖本机 HTP 代际（见第一节映射表）。不匹配的代际（如 V73+V75 包装到骁龙 8 Elite 上）会安全回退 ncnn Vulkan；如需 NPU 加速请换对应包。QNN Context 内嵌权重，因此导入单个自定义 `.onnx` 会清除 QNN 加速转而走自定义模型。
3. **超分 QNN 内置代际**：本版基础 APK 默认只内置 V79 超分 QNN Context（骁龙 8 Elite 直接受益）；其他代际机型的超分自动走 ncnn Vulkan / ORT。
4. **仅支持 arm64-v8a**：不再提供 armeabi-v7a 与 x86/x86_64 原生库。
5. **MTK / 非骁龙平台**：MTK 天玑、麒麟、Exynos 等没有 QNN HTP，但 MOD 的 **ncnn Vulkan GPU 加速同样支持 Mali / Immortalis GPU**，不可用或外部自定义模型再回退 ORT CPU（重模型最多 8 线程）。这也是 MOD 保留 ncnn 的原因。
6. **NAFNet 使用建议**：日常推荐默认 DRUNet。NAFNet 在极暗场景如肉眼看到网格，可在配方中打开 `safetyGate`（会引入少量 DRUNet 兜底重算耗时）。
7. **GPS 与相册导入**：从系统相册/照片选择器导入时，系统可能脱敏 GPS；保留 GPS 请使用 App 内 SAF「从文件导入」。
