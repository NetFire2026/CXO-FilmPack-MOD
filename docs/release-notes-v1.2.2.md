# CXO FilmPack MOD 1.2.2 · 解码/渲染/导出全面提速 + 解码沙箱 + 安全修复

基于 Macchen666816/CXO-FilmPack v1.1.0 的 MOD 版，含 v1.2.1 全部改动。本版主题是把解码、预览、1:1 细节、缩放、胶片、CMM、JPEG 编码全链路下沉 C++/NEON 并行化，并补上稳定性与安全短板。

## 新增

**解码进程隔离沙箱**
- RAW 解码挪入独立 `:rawsandbox` 进程：native 解码崩溃（SIGSEGV）不再杀主应用，服务崩溃后自动重绑并重试一次；取消请求经 binder 传播到解码服务
- 输出与进程内解码逐字节一致（真机 a6000 6000×4000 ARW MD5 对比验证：崩溃存活、输出一致、取消传播、`debug.cxo.sandbox=off` 强制回退进程内，4/4 通过）

**GPR（GoPro RAW）支持**
- `gpr` 加入 RAW 扩展表，经 FlashRaw 解码出图；当前走「FlashRaw 解码 + 嵌入预览渲染」降级路径（暂无 GoPro 机身标定档案，非回归）
- 注意：`isRaw` 在导入时持久化，旧库中的 GPR 记录需删除后重新导入才走 RAW 路径

**JPEG 导出补写 ICC**
- JPEG 导出现在写入 sRGB ICC（APP2），色彩管理更完整；TIFF 的 ICC 行为不变

## 改进

**全链路性能（真机 A/B，8 核设备）**

| 环节 | v1.2.1 → v1.2.2 | 提升 |
|---|---|---|
| 批量导出 15 张 RAW（vs 原版 1.1.0） | 120.9s → 51.8s | **2.33×**（8 核 + 细粒度分片，快核多领任务消除长尾） |
| RAW 冷解码（FlashRaw，vs 原版） | 1185 → 817ms | **1.45×**；图库横滑下一张 1.51× |
| CMM 输出色彩转换（ProRAW 48MP） | 345 → 77ms | **4.48×**（下沉 C++ + NEON 四面体，逐位一致），端到端 -27.7% |
| JPEG 导出源解码（8064×6048） | readMs 4.9s → 0.36–0.59s | **8–13×**（单遍流式解码，vendored libjpeg-turbo），整图导出省 4–5s |
| 缩放重采样 | Kotlin → C++/NEON | **5.4–7.1×**（真实导出再省 ~460ms） |
| 预览渲染 | 476–681 → 130–211ms | **2.25–3.9×**（并行分块，逐位一致 parity）；600×600 局部窗口 165→73ms |
| 1:1 细节放大瓦片（800×800） | ProRAW 1018 → 335ms | **~3×**（瓦片并行，parity 全过） |
| 胶片内核（JPEG 路径，release 端到端） | 2332 → 1557ms | **1.50×**（C++/NEON + 分支消除） |
| JPEG 编码 | 读完才编码 | 生产者-消费者流水线，满载时完全隐藏编码耗时；TIFF 改 256KB 缓冲顺序写 |

**画质与正确性修复**
- DNG tone curve 按 DNG SDK 1.7.1 重写：线性插值替代最近邻，高光 overrange 不再被无条件钳掉（对齐 `DoBaselineRGBToneOverrange`）
- 缩放均值改**线性光域**计算、透明像素改线性光域混白（此前 sRGB 域直接平均导致半透明边缘偏暗偏饱和）
- film_kernel rational 前后钳位、RAW 导出 Q15 索引改无符号、runtimeBw 顺序修正、RGB16 导出补 `isFinite` 防护
- 首批架构核验落地的 8 项低风险缺陷修复（批量导出游标、3 色 CFA 预乘、Indigo fmask 空指针、区域越界、JPEG 尺寸等）

**稳定性与安全**
- 隐私：diag.log 的 URI/路径改脱敏形式（保留扩展名与数值），GPS 日志只记 present/absent；Release 版默认不落盘 diag.log（仅 logcat），「编辑设置与同步」新增诊断开关，真机排查用 `adb logcat -s CXOPerf`
- FlashRaw 预编译库**源码化**：vendor 上游源码 + 4 ABI 重建脚本，59 项导出符号基线校验，可审计可复现
- stable 开启 R8 minify + resource shrink；新增 CI workflow（core golden 验证 + libFuzzer harness 冒烟 + indigo 渲染验证）
- 1:1 细节瓦片竞态修复（并行 chunk 共用文件游标导致的 8% 像素漂移）

## 其他

- 版本号 1.2.2（versionCode 38）

## 注意

- 本 APK 包名为 `dev.cxo.filmpack.mod`，与官方版 `dev.cxo.filmpack.app` 不同，可并存安装；签名与 1.2.1 相同（CN=NetFire），可覆盖升级
- 诊断日志行为变化：Release 版默认不写 diag.log 文件，需要文件日志请在设置中打开诊断开关
- 旧 GPR 记录需删除重导；旧缩略图/预览缓存按内容身份自动失效，无需手动清理
- 已知限制：GPR 暂无机身标定（走嵌入预览渲染）；tone curve overrange 尚无非恒等曲线真机样本覆盖

## 安装与资源包说明

- **真机安装**：下载本 Release 附件 `CXO-FilmPack-MOD-1.2.2-perf.apk`（293.8 MiB，308,052,473 字节，SHA-256: `14bbc8d40bedf54c8a4ee818b31aae178e952d76e92e2695450e806e003f1c01`），直接安装到 Android 8.0+ 设备；颗粒包已内置，普通用户无需额外下载。
- **源码构建大体积资源包**：`native-grain8-v1.cxograinpack` 与 FlashRaw 各 ABI 静态库托管在 [prebuilt-libraw Release](https://github.com/NetFire2026/CXO-FilmPack-MOD/releases/tag/prebuilt-libraw)，长期不变；构建方式见仓库 README。

本项目采用非商业使用许可，详见仓库 LICENSE。
