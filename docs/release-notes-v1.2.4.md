# CXO FilmPack MOD 1.2.4 · 基于 CXO FilmPack v1.10 的最终版本 MOD

基于 Macchen666816/CXO-FilmPack v1.1.0 的最终版本 MOD 版，含 v1.2.3 全部改动。

本版相对 v1.2.3 包含：复审报告核实后的稳定性/正确性修复、内嵌 JPEG 提取接入沙箱进程、RAW 场景统计与机身矩阵内核下沉 native、导出打包移入 worker、预览分带打包并融合 CMM+ARGB 内核）。

## 改进

**性能（真机 debug 包 A/B，8 核设备；逐位一致由内核测试保证）**

| 环节 | 改动 | 实测 / 说明 |
| --- | --- | --- |
| RAW 场景统计 | 新增 `NativeScene`（`cxo_scene`，3 线程 + NEON 直读 RGB16 缓存），保留 MOD 自有的 `rowStride`（1–4）抽样口径；接入相机 RAW 与 ProRAW 统计 | `P1035087.RW2` 6000×4000：`RAW_SCENE_SAMPLE` 605/360 ms → **189/58 ms**（debug 包）；与 Kotlin 参考逐位一致 |
| 机身矩阵/高光 | 新增 `SensorPass`（`cxo_scene`，ARM64 NEON），替换 `RawSensorToWorking.renderQ15` 逐像素 Kotlin | 同张 RAW 导出 `rawSensorMs` 1172–1216 ms → **54 ms**（debug 包）；逐位一致 |
| 导出打包 | `ParallelFilmTransform.renderPacked`：ARGB 打包（NEON）移入每个 worker，去掉聚合 FloatArray 回写与串行 pack 段；导出日志新增 `packInWorkers=true` | 24MP 导出 `packMs` 19–22 ms → **0**；32MP 23–32 ms → 0；48MP 34–42 ms → 0 |
| RAW / ProRAW 预览 | 32 行 band 打包：每 band 一次 `outputCmm.renderArgb`（CMM + 8 位 ARGB 单次遍历融合内核）与一次 `setPixels`（单线程路径）；grain 仍在每行绝对 y 上先于 CMM 施加 | 1000×1500 RAW 预览 `cmmArgbMs` 41–57 ms → **20–23 ms**（debug 包） |
| 普通图片交互预览 | `interactive` 且无颗粒、≥65536 像素时，非 RAW 预览走 `ParallelFilmTransform`（tile 1024×64） | 拖滑杆帧胶片阶段并行化 |
| 交互输入位图 | `PreviewBaseCache` 按源 Bitmap 身份 + `generationId` 复用缩小后的输入位图，拖滑杆期间只缩一次 | 每帧省一次 1280→640 缩放 |
| 颗粒几何保护 | 颗粒已开启但当前源尚无颗粒几何时，先重载照片再入队预览；回退 RAW 无颗粒几何时用 `grainUnavailable` 防止重复加载 | 修复开启颗粒后立即拖滑杆/点应用可能渲染无颗粒帧或失败 |

**稳定性与正确性修复（复审修复）**
- 隐私：诊断日志经 logcat 输出异常时改用脱敏文本（`DiagSanitizer.sanitizeThrowable`），异常消息与 `Caused by` 链中的路径/文件名不再原样落日志
- 数值：`NativePostCurves.shoulderGain` 极端 EV 饱和方向修正（此前大负/大正 EV 的饱和分支互换，两种极端都退化成同一条平坦曲线）；`RawRenderingParameters` 拒绝 |rendering EV| > 64
- 输出 CMM：`NativeOutputCmm.create` 校验网格维度 2..255 与 Long 容量，防止恶意/损坏表溢出
- 沙箱：`probeRawPath` / `probeDimensionsPath` / `decodeEmbeddedJpegPathToFile` / `withSource` 补 `activeTokens` 登记与三项清理
- `PhotoProcessor`：`tierOrNull()` 不再吞掉 `CancellationException` / `OutOfMemoryError`（取消与内存不足正确上抛）；`close()` 同步清空胶片缓存；DNG 细节瓦片行变换传全局列偏移
- 细节/预览一致性：细节瓦片统计源恒取 1280 预览网格；sRGB 瓦片、桥接 RAW 瓦片与桥接 Tier-1 导出在强度 0 统一走 `finishRgbOutput` 的 sRGB delta 法（与预览一致）；修复桥接路线颗粒回调空指针

**内嵌 JPEG 提取接入沙箱**
- RAW 图库缩略图/占位用的内嵌 JPEG 提取（LibRaw unpack_thumb）默认走 `:rawsandbox` 进程路径传输：暂存文件本就在 app cache，沙箱原地读、只回传 JPEG，不二次拷贝；沙箱不可用（未安装/超时/冷却/路径被拒/开关关闭）时回退进程内提取
- 内嵌提取使用独立单许可，不再被全量解码占用阻塞；沙箱崩溃自动重绑重试一次，不降级进程内
- `debug.cxo.sandboxEmbedded=off` 可关闭；`debug.cxo.sandbox=pfd` 仍可显式选 PFD 流拷贝做 A/B
- 实测（perf 包）：每张 RAW 缩略图多约 1–4 ms（内嵌预览达 9 MB 的 DNG 约 +8 ms），图库端到端约 +1–2 ms（约 +5%），进程首启一次性 +36 ms；换来内嵌解析与全量解码一样在沙箱进程内，崩溃只损失一张缩略图

**内核与测试**
- `cxo_cmm` 新增 `renderArgb`：33³ LCMS 四面体求值 + 8 位 ARGB 打包单内核（NEON 4 像素 / 标量），量化规则与 `pack.cpp` 完全一致，逐位等价于 `render()` + `NativeArgbPacker.quantize`
- 新增 `NativeSceneKernelTest`（2 项：相机/DNG × 5 组调色 × stride 1/2/4 × 3 种尺寸逐位对照 Kotlin + 取消）、`SensorPassKernelTest`（1 项：5 组矩阵/曝光/高光 × 18 种尺寸，原地/异地，断言全部走 native）、`EmbeddedJpegSandboxTest`（8 项）、`SrgbDetailParityTest`、`BridgeSrgbDetailParityTest`；`NativeOutputCmmTest` 新增融合打包逐位对照（共 5 项）；`DiagSanitizerTest` +1（共 8 项）

## 其他

- 版本号 1.2.4（versionCode 40）
- 新增调试开关：`debug.cxo.scene=kotlin`（场景统计强制 Kotlin 参考）、`debug.cxo.sensor=kotlin`（机身矩阵强制 Kotlin 参考）、`debug.cxo.sandboxEmbedded=off`（内嵌 JPEG 提取回到进程内）；原有 `debug.cxo.cmm`、`debug.cxo.post`、`debug.cxo.omp`、`debug.cxo.threads`、`debug.cxo.sandbox`、`debug.cxo.rawcache` 等不变
- 构建/CI：CI 最小权限、actions 锁 40 位 SHA、setup-android v4.0.4、`platforms;android-37.0`、Java 25，干净克隆改为编译 app/androidTest Kotlin（不再跑依赖本地资源的 `assembleStable`）；fuzz harness 修复只影响 CI，不影响 APK 功能；签名配置支持相对路径
- 真机回归（debug 包）：`NativeOutputCmmTest` 5、`NativeSceneKernelTest` 2、`SensorPassKernelTest` 1、`ExportPipelineTest` 4、`RawPipelineTest` 9、`RenderDngDetailParityTest` 3、`SrgbDetailParityTest` 1、`BridgeSrgbDetailParityTest` 1、`ZeroStrengthGrainAbTest` 3、`PreviewParallelTest` 4、`PreviewBaseCacheTest` 3、`GrainLiveSettingsTest` 1、`GrainUiTest` 2，共 39/39 通过；R8 perf 包 `EmbeddedJpegSandboxTest` 8/8 通过；复审轮真机 9 类 34 项与回归 45 项通过

## 注意

- 本 APK 包名为 `dev.cxo.filmpack.mod`，与官方版 `dev.cxo.filmpack.app` 不同，可并存安装；签名与 1.2.3 相同（CN=NetFire），可覆盖升级
- 本版仍基于上游 CXO FilmPack v1.10，为 1.10 版本的最终MOD
- 行为变化：内嵌 JPEG 提取默认走 `:rawsandbox` 进程（不可用时自动回退进程内）
- 性能数字来自 debug 包同设备 A/B，用于对比同一路径的原生/参考实现；release 包绝对耗时更短

## 安装与资源包说明

- **真机安装**：下载本 Release 附件 `CXO-FilmPack-MOD-1.2.4-perf.apk`（295.9 MiB，310,316,369 字节，SHA-256: `1fb48d85426dc5aeee0a2aef66f2d7e56a4ca90bcda44ac3ab4299c6c82781c0`），直接安装到 Android 8.0+ 设备；颗粒包已内置，普通用户无需额外下载。
- **源码构建大体积资源包**：`native-grain8-v1.cxograinpack` 与 FlashRaw 各 ABI 静态库托管在 [prebuilt-libraw Release](https://github.com/NetFire2026/CXO-FilmPack-MOD/releases/tag/prebuilt-libraw)，长期不变；构建方式见仓库 README。

本项目采用非商业使用许可，详见仓库 LICENSE。