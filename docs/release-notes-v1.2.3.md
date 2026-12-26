# CXO FilmPack MOD 1.2.3 · 后处理/解码/批量提速+ 稳定性修复

基于 Macchen666816/CXO-FilmPack v1.1.0 的 MOD 版，含 v1.2.2 全部改动。本版在 v1.2.2 基础上继续把后处理、批量导出、HEIC 与解码内核下沉 native，补齐 ProRAW/多图缓存，并集中修复一批正确性与稳定性问题。

## 改进

**全链路性能（真机 A/B，8 核设备）**

| 环节                                          | v1.2.2 → v1.2.3                                                                                                                                                                                                                      | 说明                                                                                                                                |
| --------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ----------------------------------------------------------------------------------------------------------------------------------- |
| 后处理导出段（post 非默认：曝光/色温/对比度） | RAW-camera `rawPrepMs` 562 → 93ms（**6.0×**）；RAW-srgb `postRgbMs` 451 → 84ms（**5.4×**）；JPEG `postMs` 426 → 108ms（**3.9×**）；ProRAW `postLinearMs` 1127 → 167ms（**6.7×**，IMG_1800 8064×6048）；indigo 286 → 46ms（**6.2×**） | `PostProcessTransform` 逐像素四面体求值下沉 C++（`cxo_post`，arm64 标量精确内核）；native vs Kotlin 两轮交叉顺序 A/B，逐位一致      |
| LibRaw 解码                                   | `P1035087.RW2` srgb 1693 → 771ms（**2.2×**）；camera 1304 → 1032ms（**1.3×**）                                                                                                                                                       | 兜底/强制 `debug.cxo.decoder=libraw` 路径启用 OpenMP，静态链接进 `libcxo_raw.so`（APK 不新增 `libomp.so`）；默认线程上限=设备核心数 |
| ProRAW 滑走再滑回                             | 每次全帧重解 → **不再重解**（`ProRAW-decode cacheHit=true`，预览缓存命中 readMs≈12ms）                                                                                                                                               | ProRAW keyed slots 缓存（800MiB 纯字节预算，至少保底 2 张，LRU）+ lease 管理                                                        |
| 多张 RAW 来回切换                             | 60MP+105MP 互斥淘汰 → **两张共存**（约 947MB）；超 800MiB 且已有 3 张时才按字节 LRU 淘汰，最少保底 2 张                                                                                                                              | 相机池改为纯字节预算 800MiB + 两张保底（ProRAW 池同规则）                                                                           |
| 颗粒内核（native/NEON）                       | Q15 路径 319 → 87ms（**3.66×**，12MP 折算 299 → 82ms）；normalized 路径 3140 → 1569ms（**2.0×**）                                                                                                                                    | `cxo_grain`（arm64 NEON）逐位一致；缓存命中复用 kernel，不再每次拷贝                                                                |
| RAW RGB0 胶片内核                             | KodakEIR 导出 11.9s → 7.1s；Portra400 8.2s → 7.3s（`P1035087.RW2`）                                                                                                                                                                  | `cxo_rawrgb`（arm64 NEON）；输出 JPEG SHA-256 与 Kotlin 参考逐字节一致                                                              |
| 批量导出                                      | 每张 RAW 只解码一次；当前张编码/写 EXIF 时预取下一张                                                                                                                                                                                 | 照片级预取深度 1 流水线 + 颗粒几何 metadata-only 探针（不再为颗粒预览多解一次完整图）                                               |
| 沙箱解码复制                                  | 每次解码省约 240–550ms（5–10%，211MB 105MP 样本）                                                                                                                                                                                    | 同 UID 路径直传（`decodePath` 等 4 个接口），不再整文件复制输入/输出；路径不合法自动回退 PFD                                        |
| 图库保存                                      | 滑杆松手/点胶片卡不再等 fsync                                                                                                                                                                                                        | 索引写盘挪到单线程队列并合并最新快照，`onPause`/`onSaveInstanceState` 同步 flush                                                    |
| 缩略图/预览/导出行读取                        | 导出每 tile 固定开销下降                                                                                                                                                                                                             | `readRows` 改 `ShortBuffer` 批量读取；JNI 侧改 critical 零拷贝、输入切片拷贝移入 worker、表校验移到 create                          |
| 颗粒方向变换                                  | 去掉每像素 switch                                                                                                                                                                                                                    | `grain_kernel.h` 8 路编译期模板分派                                                                                                 |
| ProRAW / Indigo 导出写盘                      | 串行 → 64 行 chunk 并行 + NEON 行变换                                                                                                                                                                                                | 串行/并行输出 SHA 一致                                                                                                              |

**HEIC 平台直解**
- 预览、颗粒与导出改走系统 `ImageDecoder` 直解，不再落盘全尺寸 q100 中转 JPEG；导出元数据（Make/Model/拍摄时间/GPS）直接从源 HEIC 读取（此前中转会丢元数据）
- 补齐 HEIC 的 1:1 细节瓦片，HEIC 批量导出与单张导出逐字节一致

**导出写盘与 EXIF**
- `ExportExif.stage/commit` 单趟写元数据，每张 JPEG 少一次全文件拷贝；TIFF 导出直接跳过 EXIF 拷贝
- EXIF 阶段贯穿取消：大文件写元数据中途取消数秒内返回并删除输出
- 写回 EXIF 半途失败（copy-back 截断）时删除残留输出并报失败，不再留下半截「成功」照片

**解码与缓存健壮性**
- 尺寸感知准入（`debug.cxo.raw.sizegate`，默认开）：大输入按像素估算内存，不再被固定 1GB 误拒（如 200MP 中画幅）
- 沙箱并发许可按设备内存档位（1/2/3），沙箱的内嵌 JPEG 解码接口也纳入门控（图库缩略图/占位用的内嵌 JPEG 提取与 JPEG 源解码不经过沙箱，仍在主进程）；取消轮询合并为单线程 25ms 泵
- 沙箱取消响应线程中断并加 120s 总超时；bind 超时后 10s 冷却，不再每次白等 1.5s；服务重启清理残留 staging
- 沙箱不可用时日志带 reason（disabled / bind-failed / bind-timeout / interrupted）

**画质与正确性**
- 黑白 + 强度 <100 时 native 与 Kotlin 参考顺序统一（先去饱和后混合），逐位一致
- LibRaw `adjust_maximum_thr=0` 对齐 FlashRaw 亮度域
- Apple ProRAW 探测失败/沙箱崩溃纳入降级链；Tier-1 失败自动级联 Tier-2 内嵌 JPEG，不再直接报错
- 解码窗口切换（A→B 解码中拖滑杆/点胶片卡）不再污染缓存或错显占位图，加载中控件不可编辑
- 移除图库条目不再回收共享缩略图（修复「已回收 Bitmap」崩溃）
- JPEG 编码线程/预取线程 join 加 15s 上限：失速 fd 取消后不再永久停在「正在取消…」
- HSV 色相节点 ±360 域校验、损失 DNG 表项 NaN/Inf 纵深防御、cmm in-place 释放标志修复（此前会丢弃写回结果）
- 其他审核修复：截断 JPEG 拒绝、`argb` 尺寸溢出（Long 计算）、API<28 PNG 方向兜底、F16 位图读取 OOM 回收、EdgeDefects 纹理 LRU、元数据 UTF-8 转义、`ftruncate` 失败先 close、FlashRaw open 成功才 discard、LinearEncoder 两级查表、release 构建移除调试符号、签名配置三级取值等

## 其他

- 版本号 1.2.3（versionCode 39）
- 新增调试开关：`debug.cxo.omp`（LibRaw 线程数）、`debug.cxo.post`（kotlin 强制回退参考）、`debug.cxo.threads`（1–8 进程级线程上限）、`debug.cxo.prorawwrite`（0/off 串行写盘差分）；原有开关不变
- 回归测试：修复一批UI 漂移与 MIUI 冻结等原因导致的失败用例；另做针对性回归（`NativePostKernelTest` 3、`RawSandboxTest` 6、`PostEditingProductTest` 6、`NativeExportAbParityTest`、`RawPipelineTest` 9 等）

## 注意

- 本 APK 包名为 `dev.cxo.filmpack.mod`，与官方版 `dev.cxo.filmpack.app` 不同，可并存安装；签名与 1.2.2 相同（CN=NetFire），可覆盖升级
- 行为变化：HEIC 导出元数据改为读源文件，不再生成 `heic-jpeg` 全尺寸中转文件

## 安装与资源包说明

- **真机安装**：下载本 Release 附件 `CXO-FilmPack-MOD-1.2.3-perf.apk`（295.8 MiB，310,168,632 字节，SHA-256: `bb5f6dfdf5c9fd6ca5c754ec7125b0f157e8c68d99b9d9a754f774e6758a0fb4`），直接安装到 Android 8.0+ 设备；颗粒包已内置，普通用户无需额外下载。
- **源码构建大体积资源包**：`native-grain8-v1.cxograinpack` 与 FlashRaw 各 ABI 静态库托管在 [prebuilt-libraw Release](https://github.com/NetFire2026/CXO-FilmPack-MOD/releases/tag/prebuilt-libraw)，长期不变；构建方式见仓库 README。

本项目采用非商业使用许可，详见仓库 LICENSE。
